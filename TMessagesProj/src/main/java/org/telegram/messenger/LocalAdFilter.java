package org.telegram.messenger;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import androidx.collection.LongSparseArray;

import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Account-local ad filter database and its read-only in-memory evaluation snapshot. */
public final class LocalAdFilter extends SQLiteOpenHelper {
    public enum Visibility { VISIBLE, HIDDEN_MANUAL, HIDDEN_RULE }

    public static final class Evaluation {
        public final Visibility visibility;
        public final long ruleId;

        private Evaluation(Visibility visibility, long ruleId) {
            this.visibility = visibility;
            this.ruleId = ruleId;
        }

        public boolean isHidden() {
            return visibility != Visibility.VISIBLE;
        }
    }

    public static final class Record {
        public final long dialogId, groupedId, ruleId, timestamp;
        public final int mid;
        public final String preview, dialogTitle;
        public final boolean secret;

        Record(long dialogId, int mid, long groupedId, long ruleId, long timestamp, String preview, String title, boolean secret) {
            this.dialogId = dialogId;
            this.mid = mid;
            this.groupedId = groupedId;
            this.ruleId = ruleId;
            this.timestamp = timestamp;
            this.secret = secret || DialogObject.isEncryptedDialog(dialogId);
            this.preview = redactPreview(preview, this.secret);
            this.dialogTitle = this.secret || title == null ? "" : title;
        }
    }

    public static String redactPreview(String text, boolean secret) {
        if (secret || text == null) return "";
        String preview = text.trim();
        return preview.substring(0, Math.min(180, preview.length()));
    }

    public static final class Summary {
        public final int enabledRuleCount;
        public final int hiddenCount;
        public final int blockedLogCount;

        public Summary(int enabledRuleCount, int hiddenCount, int blockedLogCount) {
            this.enabledRuleCount = enabledRuleCount;
            this.hiddenCount = hiddenCount;
            this.blockedLogCount = blockedLogCount;
        }
    }

    // Message and album keys live in separate maps. IDs are only unique within one dialog.
    private static final class Key {
        final long dialogId, id;

        Key(long dialogId, long id) {
            this.dialogId = dialogId;
            this.id = id;
        }

        @Override public boolean equals(Object other) {
            return other instanceof Key && ((Key) other).dialogId == dialogId && ((Key) other).id == id;
        }

        @Override public int hashCode() {
            return Long.hashCode(dialogId) * 31 + Long.hashCode(id);
        }
    }

    private static final class Index {
        private final Set<Key> ids = new HashSet<>(), albums = new HashSet<>();

        void add(long dialog, int mid, long group) {
            ids.add(new Key(dialog, mid));
            if (group != 0) albums.add(new Key(dialog, group));
        }

        boolean contains(long dialog, TLRPC.Message message) {
            return ids.contains(new Key(dialog, message.id)) ||
                    message.grouped_id != 0 && albums.contains(new Key(dialog, message.grouped_id));
        }
    }

    // Built privately inside the transaction, published only after commit. Readers never take the database lock.
    private static final class Snapshot {
        final Index hidden = new Index(), allowed = new Index();
        final List<AdFilterMatcher.Rule> rules = new ArrayList<>();
        final List<Record> manual = new ArrayList<>(), logs = new ArrayList<>();
        int enabled;
        boolean logFull;
    }

    private static final int DATABASE_VERSION = 1;
    public static final int LOG_LIMIT = 500;
    private static final LocalAdFilter[] instances = new LocalAdFilter[UserConfig.MAX_ACCOUNT_COUNT];
    private static final Evaluation VISIBLE = new Evaluation(Visibility.VISIBLE, 0);
    private static final Evaluation MANUAL = new Evaluation(Visibility.HIDDEN_MANUAL, 0);
    private final int currentAccount;
    private final Object databaseLock = new Object(), memoryLock = new Object();
    private final Map<Key, Long> recentAlbums = new LinkedHashMap<Key, Long>(256, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Key, Long> eldest) { return size() > 256; }
    };
    private final Map<Key, Record> pending = new LinkedHashMap<>();
    // What was entered in the log since the rules changed. An open chat asks about the same messages again and again.
    private final Set<Key> noted = Collections.newSetFromMap(new LinkedHashMap<Key, Boolean>() {
        @Override protected boolean removeEldestEntry(Map.Entry<Key, Boolean> eldest) { return size() > 4096; }
    });
    private volatile Snapshot snapshot = new Snapshot();
    private volatile UserConfig.Login owner;
    private volatile int revision;

    public static LocalAdFilter getInstance(int account) {
        LocalAdFilter filter;
        synchronized (instances) {
            filter = instances[account];
            if (filter == null) filter = instances[account] = new LocalAdFilter(ApplicationLoader.applicationContext, account);
        }
        filter.loadForLogin();
        return filter;
    }

    private LocalAdFilter(Context context, int account) {
        super(context, "local_ad_filter_" + account + ".db", null, DATABASE_VERSION);
        currentAccount = account;
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE meta (k TEXT PRIMARY KEY, v TEXT NOT NULL)");
        db.execSQL("CREATE TABLE hidden_messages (dialog_id INTEGER NOT NULL, mid INTEGER NOT NULL, grouped_id INTEGER NOT NULL DEFAULT 0, hidden_at INTEGER NOT NULL, preview TEXT NOT NULL DEFAULT '', dialog_title TEXT NOT NULL DEFAULT '', is_secret INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(dialog_id, mid))");
        db.execSQL("CREATE INDEX hidden_messages_group_idx ON hidden_messages(dialog_id, grouped_id)");
        db.execSQL("CREATE TABLE ad_rules (id INTEGER PRIMARY KEY AUTOINCREMENT, scope_dialog_id INTEGER NOT NULL, kind INTEGER NOT NULL, pattern TEXT NOT NULL, display_label TEXT NOT NULL, enabled INTEGER NOT NULL DEFAULT 1, hit_count INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, UNIQUE(scope_dialog_id, kind, pattern))");
        db.execSQL("CREATE TABLE allowed_messages (dialog_id INTEGER NOT NULL, mid INTEGER NOT NULL, grouped_id INTEGER NOT NULL DEFAULT 0, allowed_at INTEGER NOT NULL, PRIMARY KEY(dialog_id, mid))");
        db.execSQL("CREATE INDEX allowed_messages_group_idx ON allowed_messages(dialog_id, grouped_id)");
        db.execSQL("CREATE TABLE blocked_log (dialog_id INTEGER NOT NULL, mid INTEGER NOT NULL, grouped_id INTEGER NOT NULL DEFAULT 0, rule_id INTEGER NOT NULL, blocked_at INTEGER NOT NULL, preview TEXT NOT NULL DEFAULT '', dialog_title TEXT NOT NULL DEFAULT '', is_secret INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(dialog_id, mid))");
        db.execSQL("CREATE INDEX blocked_log_time_idx ON blocked_log(blocked_at DESC)");
        // Key-only receipts keep the hit counter idempotent even after the preview is evicted, and know all that was hidden.
        db.execSQL("CREATE TABLE counted_hits (dialog_id INTEGER NOT NULL, mid INTEGER NOT NULL, PRIMARY KEY(dialog_id, mid))");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    }

    private void loadForLogin() {
        UserConfig.Login current = owner;
        if (current != null && current.isCurrent()) return;
        synchronized (databaseLock) {
            if (owner != null && owner.isCurrent()) return;
            UserConfig.Login login = UserConfig.getInstance(currentAccount).captureLogin();
            publish(new Snapshot(), true);
            if (login.userId != 0) {
                try {
                    transact(db -> {
                        String saved = null;
                        try (Cursor c = db.rawQuery("SELECT v FROM meta WHERE k='owner_user_id'", null)) {
                            if (c.moveToNext()) saved = c.getString(0);
                        }
                        String id = String.valueOf(login.userId);
                        if (saved != null && !id.equals(saved)) wipe(db);
                        db.execSQL("INSERT OR REPLACE INTO meta(k,v) VALUES ('owner_user_id',?)", new Object[]{id});
                    }, true);
                } catch (Exception failure) {
                    FileLog.e(failure);
                    return;
                }
            }
            owner = login;
        }
    }

    private static Snapshot readSnapshot(SQLiteDatabase db) {
        Snapshot result = new Snapshot();
        try (Cursor c = db.rawQuery("SELECT id, scope_dialog_id, kind, pattern, display_label, enabled, hit_count, created_at FROM ad_rules ORDER BY id DESC", null)) {
            while (c.moveToNext()) {
                boolean enabled = c.getInt(5) != 0;
                result.rules.add(new AdFilterMatcher.Rule(c.getLong(0), c.getLong(1), c.getInt(2), c.getString(3),
                        c.getString(4), enabled, c.getInt(6), c.getLong(7)));
                if (enabled) result.enabled++;
            }
        }
        try (Cursor c = db.rawQuery("SELECT dialog_id, mid, grouped_id FROM allowed_messages", null)) {
            while (c.moveToNext()) result.allowed.add(c.getLong(0), c.getInt(1), c.getLong(2));
        }
        readRecords(db, result, false);
        readRecords(db, result, true);
        return result;
    }

    /** Reads what is hidden now, with an album as a single entry. */
    private static void readRecords(SQLiteDatabase db, Snapshot result, boolean log) {
        List<Record> records = log ? result.logs : result.manual;
        Map<Key, Integer> albums = new HashMap<>();
        Map<Long, AdFilterMatcher.Rule> rules = new HashMap<>();
        for (AdFilterMatcher.Rule rule : result.rules) rules.put(rule.id, rule);
        String sql = "SELECT dialog_id, mid, grouped_id, preview, dialog_title, is_secret, " + (log ?
                "rule_id, blocked_at FROM blocked_log ORDER BY blocked_at DESC, rowid DESC" :
                "0, hidden_at FROM hidden_messages ORDER BY hidden_at DESC, rowid DESC");
        try (Cursor c = db.rawQuery(sql, null)) {
            while (c.moveToNext()) {
                Record row = new Record(c.getLong(0), c.getInt(1), c.getLong(2), c.getLong(6), c.getLong(7),
                        c.getString(3), c.getString(4), c.getInt(5) != 0);
                if (log) {
                    // What a rule had hidden is back in view once the rule is off, gone or for another chat.
                    AdFilterMatcher.Rule rule = rules.get(row.ruleId);
                    if (rule == null || !rule.covers(row.dialogId)) continue;
                } else {
                    result.hidden.add(row.dialogId, row.mid, row.groupedId);
                }
                Integer shown = row.groupedId == 0 ? null : albums.putIfAbsent(new Key(row.dialogId, row.groupedId), records.size());
                if (shown == null) records.add(row);
                else if (records.get(shown).preview.isEmpty()) records.set(shown, row); // The one with the caption says more.
            }
            if (log) result.logFull = c.getCount() >= LOG_LIMIT;
        }
    }

    /** Another number whenever other messages may be hidden than before. */
    public int getRevision() { return revision; }
    public List<AdFilterMatcher.Rule> getAllRules() { return Collections.unmodifiableList(snapshot.rules); }
    public List<Record> getHiddenMessages() { return Collections.unmodifiableList(snapshot.manual); }
    public List<Record> getBlockedLogs() { return Collections.unmodifiableList(snapshot.logs); }
    /** Whether the oldest entries had to go. Clearing the log brings back their messages as well. */
    public boolean isLogFull() { return snapshot.logFull; }
    public Summary getSummary() {
        Snapshot state = snapshot;
        return new Summary(state.enabled, state.manual.size(), state.logs.size());
    }

    public static Visibility visibility(boolean enabled, boolean allowed, boolean manual, boolean matched) {
        if (!enabled || allowed) return Visibility.VISIBLE;
        if (manual) return Visibility.HIDDEN_MANUAL;
        return matched ? Visibility.HIDDEN_RULE : Visibility.VISIBLE;
    }

    public Evaluation evaluate(long dialogId, List<TLRPC.Message> messages) {
        return evaluate(dialogId, messages, false);
    }

    private Evaluation evaluate(long dialogId, List<TLRPC.Message> messages, boolean notification) {
        int asked = revision;
        Snapshot state = snapshot;
        if (!SharedConfig.localAdFilterEnabled || messages.isEmpty() || state.enabled == 0 && state.manual.isEmpty()) return VISIBLE;
        UserConfig.Login login = owner;
        // The rules are for what others send. A message of one's own can still be on its way, or have failed.
        boolean allowed = false, manual = false, own = login != null && dialogId == login.userId;
        for (TLRPC.Message message : messages) {
            allowed |= state.allowed.contains(dialogId, message);
            manual |= state.hidden.contains(dialogId, message);
            own |= message.out;
        }
        if (allowed || manual || own || state.enabled == 0) {
            return visibility(true, allowed, manual, false) == Visibility.HIDDEN_MANUAL ? MANUAL : VISIBLE;
        }
        long group = messages.get(0).grouped_id;
        Key album = group == 0 ? null : new Key(dialogId, group);
        Long cached = null;
        if (notification && album != null) {
            synchronized (memoryLock) { cached = recentAlbums.get(album); }
        }
        long ruleId;
        if (cached != null) {
            ruleId = cached;
        } else {
            TLRPC.Chat chat = dialogId < 0 ? MessagesController.getInstance(currentAccount).getChat(-dialogId) : null;
            AdFilterMatcher.MatchResult result = AdFilterMatcher.match(dialogId, messages, state.rules, chat);
            if (!result.matched) return VISIBLE;
            ruleId = result.ruleId;
        }
        synchronized (memoryLock) {
            if (asked != revision) return new Evaluation(Visibility.HIDDEN_RULE, ruleId);
            if (album != null) recentAlbums.put(album, ruleId);
            boolean start = pending.isEmpty();
            for (TLRPC.Message message : messages) {
                Key key = new Key(dialogId, message.id);
                // Pushes can lack a stable ID, or the text. Wait for the resolved message before counting it.
                if (message.id == 0 || notification && message.message == null || !noted.add(key)) continue;
                pending.put(key, new Record(dialogId, message.id, message.grouped_id, ruleId, System.currentTimeMillis(),
                        message.message, DialogObject.getName(currentAccount, dialogId), DialogObject.isEncryptedDialog(message.dialog_id)));
            }
            if (start && !pending.isEmpty()) Utilities.globalQueue.postRunnable(this::flushLogs, 100);
        }
        return new Evaluation(Visibility.HIDDEN_RULE, ruleId);
    }

    public boolean shouldHide(long dialogId, List<TLRPC.Message> messages) { return evaluate(dialogId, messages).isHidden(); }
    public boolean shouldHide(long dialogId, TLRPC.Message message) { return shouldHide(dialogId, Collections.singletonList(message)); }

    public boolean shouldHideGroup(long dialogId, List<MessageObject> rows) {
        if (rows == null || rows.isEmpty()) return false;
        ArrayList<TLRPC.Message> messages = new ArrayList<>(rows.size());
        for (MessageObject row : rows) if (row != null && row.messageOwner != null) messages.add(row.messageOwner);
        return shouldHide(dialogId, messages);
    }

    public boolean shouldBlockNotification(MessageObject row) {
        return SharedConfig.adFilterBlockNotifications && canFilter(row) &&
                evaluate(row.getDialogId(), Collections.singletonList(knownPart(row)), true).isHidden();
    }

    /** A push that keeps the text back has words about the message and its chat in place of it. No rule is about those. */
    static TLRPC.Message knownPart(MessageObject row) {
        TLRPC.Message push = row.messageOwner;
        if (!row.localNoText) return push;
        TLRPC.TL_message known = new TLRPC.TL_message();
        known.id = push.id;
        known.dialog_id = push.dialog_id;
        known.peer_id = push.peer_id;
        known.from_id = push.from_id;
        known.grouped_id = push.grouped_id;
        known.post = push.post;
        known.out = push.out;
        return known;
    }

    boolean canFilter(MessageObject row) {
        return row != null && row.currentAccount == currentAccount && row.messageOwner != null &&
                !row.isStoryPush && !row.isStoryReactionPush && !row.isLiveStoryPush && !row.isOauthPush && !row.isReactionPush;
    }

    // Used by notification restoration and paged searches. Keep the incoming sequence intact for paging.
    public Set<TLRPC.Message> hiddenInBatch(long fixedDialog, List<TLRPC.Message> messages, boolean notification) {
        if (!SharedConfig.localAdFilterEnabled || messages == null || snapshot.enabled == 0 && snapshot.manual.isEmpty()) return Collections.emptySet();
        HashSet<TLRPC.Message> removed = new HashSet<>();
        Map<Key, List<TLRPC.Message>> albums = new HashMap<>();
        for (TLRPC.Message message : messages) {
            if (message == null) continue;
            long dialog = fixedDialog != 0 ? fixedDialog : MessageObject.getDialogId(message);
            if (message.grouped_id != 0) {
                Key group = new Key(dialog, message.grouped_id);
                albums.computeIfAbsent(group, ignored -> new ArrayList<>()).add(message);
            } else if (evaluate(dialog, Collections.singletonList(message), notification).isHidden()) removed.add(message);
        }
        for (Map.Entry<Key, List<TLRPC.Message>> entry : albums.entrySet()) {
            if (evaluate(entry.getKey().dialogId, entry.getValue(), notification).isHidden()) removed.addAll(entry.getValue());
        }
        return removed;
    }

    private interface Change { void apply(SQLiteDatabase db); }

    private void transact(Change change, boolean invalidate) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        Snapshot next;
        try {
            change.apply(db);
            next = readSnapshot(db);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        publish(next, invalidate);
    }

    private void publish(Snapshot next, boolean invalidate) {
        synchronized (memoryLock) {
            if (invalidate) {
                recentAlbums.clear();
                pending.clear();
                noted.clear();
            }
            snapshot = next;
            if (invalidate) revision++;
        }
    }

    private void write(Change change) {
        synchronized (databaseLock) {
            if (owner == null || owner.userId == 0 || !owner.isCurrent()) throw new IllegalStateException("账号已切换");
            // Do not drop unrelated matches queued just before a rule edit or restoration.
            flushLogs();
            transact(change, true);
        }
        post(NotificationCenter.adFilterChanged);
    }

    private static void saveRecord(SQLiteDatabase db, Record row) {
        ContentValues values = new ContentValues();
        values.put("dialog_id", row.dialogId);
        values.put("mid", row.mid);
        values.put("grouped_id", row.groupedId);
        values.put("preview", row.preview);
        values.put("dialog_title", row.dialogTitle);
        values.put("is_secret", row.secret ? 1 : 0);
        if (row.ruleId == 0) {
            values.put("hidden_at", row.timestamp);
            db.insertWithOnConflict("hidden_messages", null, values, SQLiteDatabase.CONFLICT_REPLACE);
        } else {
            values.put("rule_id", row.ruleId);
            values.put("blocked_at", row.timestamp);
            // The rule that hid the message before can be off or gone by now.
            if (db.insertWithOnConflict("blocked_log", null, values, SQLiteDatabase.CONFLICT_IGNORE) == -1) {
                db.execSQL("UPDATE blocked_log SET rule_id=? WHERE dialog_id=? AND mid=?", new Object[]{row.ruleId, row.dialogId, row.mid});
            }
        }
    }

    private static void countHit(SQLiteDatabase db, Record row) {
        ContentValues receipt = new ContentValues();
        receipt.put("dialog_id", row.dialogId);
        receipt.put("mid", row.mid);
        if (db.insertWithOnConflict("counted_hits", null, receipt, SQLiteDatabase.CONFLICT_IGNORE) == -1) return;
        if (row.groupedId != 0) {
            // An album is one ad, however many pictures it has. They can come one by one.
            try (Cursor c = db.rawQuery("SELECT 1 FROM blocked_log WHERE dialog_id=? AND grouped_id=? LIMIT 1",
                    new String[]{String.valueOf(row.dialogId), String.valueOf(row.groupedId)})) {
                if (c.moveToNext()) return;
            }
        }
        db.execSQL("UPDATE ad_rules SET hit_count = hit_count + 1 WHERE id = ?", new Object[]{row.ruleId});
    }

    private void flushLogs() {
        synchronized (databaseLock) {
            Map<Key, Record> batch;
            synchronized (memoryLock) {
                if (pending.isEmpty() || owner == null || !owner.isCurrent()) return;
                batch = new LinkedHashMap<>(pending);
            }
            try {
                transact(db -> {
                    for (Record row : batch.values()) {
                        countHit(db, row);
                        saveRecord(db, row);
                    }
                    db.execSQL("DELETE FROM blocked_log WHERE rowid IN (SELECT rowid FROM blocked_log ORDER BY blocked_at DESC, rowid DESC LIMIT -1 OFFSET " + LOG_LIMIT + ")");
                }, false);
            } catch (Exception failure) {
                FileLog.e(failure);
                synchronized (memoryLock) { noted.removeAll(batch.keySet()); }
                return;
            } finally {
                synchronized (memoryLock) {
                    pending.keySet().removeAll(batch.keySet());
                    if (!pending.isEmpty()) Utilities.globalQueue.postRunnable(this::flushLogs, 100);
                }
            }
        }
        // Nothing is hidden or shown by this. Only a page with the log has to hear of it.
        post(NotificationCenter.adFilterLogged);
    }

    private static void remove(SQLiteDatabase db, String table, long dialog, int mid, long group) {
        String where = "dialog_id=? AND (mid=? OR (grouped_id!=0 AND grouped_id=?))";
        db.delete(table, where, new String[]{String.valueOf(dialog), String.valueOf(mid), String.valueOf(group)});
    }

    public int markAsAd(long dialogId, String dialogTitle, boolean isSecret, List<TLRPC.Message> messages,
                         List<AdFilterMatcher.RuleDraft> rules) {
        if (messages.isEmpty()) return 0;
        int[] added = {0};
        LongSparseArray<ArrayList<Integer>> deleted = new LongSparseArray<>();
        write(db -> {
            long now = System.currentTimeMillis();
            for (TLRPC.Message message : messages) {
                remove(db, "allowed_messages", dialogId, message.id, message.grouped_id);
                remove(db, "blocked_log", dialogId, message.id, message.grouped_id);
                saveRecord(db, new Record(dialogId, message.id, message.grouped_id, 0, now, message.message,
                        dialogTitle, isSecret || DialogObject.isEncryptedDialog(message.dialog_id)));
                long bucket = message.peer_id == null ? 0 : -message.peer_id.channel_id;
                ArrayList<Integer> ids = deleted.get(bucket);
                if (ids == null) deleted.put(bucket, ids = new ArrayList<>());
                ids.add(message.id);
            }
            for (AdFilterMatcher.RuleDraft rule : rules) if (upsert(db, rule)) added[0]++;
        });
        NotificationsController.getInstance(currentAccount).removeDeletedMessagesFromNotifications(deleted, false, dialogId);
        return added[0];
    }

    private static boolean upsert(SQLiteDatabase db, AdFilterMatcher.RuleDraft rule) {
        String pattern = rule.pattern.trim();
        if (rule.kind == AdFilterMatcher.KIND_KEYWORD) pattern = AdFilterMatcher.foldForKeyword(pattern).trim();
        if (rule.kind == AdFilterMatcher.KIND_LINK_TARGET) pattern = AdFilterMatcher.normalizeLinkTarget(pattern);
        if (pattern.isEmpty() || rule.kind == AdFilterMatcher.KIND_KEYWORD && pattern.length() < 2) {
            throw new IllegalArgumentException("请检查关键词或链接");
        }
        ContentValues values = new ContentValues();
        values.put("enabled", 1);
        values.put("display_label", rule.displayLabel);
        if (db.update("ad_rules", values, "scope_dialog_id=? AND kind=? AND pattern=?",
                new String[]{String.valueOf(rule.scopeDialogId), String.valueOf(rule.kind), pattern}) != 0) return false;
        values.put("scope_dialog_id", rule.scopeDialogId);
        values.put("kind", rule.kind);
        values.put("pattern", pattern);
        values.put("created_at", System.currentTimeMillis());
        db.insertOrThrow("ad_rules", null, values);
        return true;
    }

    public void addManualRule(long scopeDialogId, int kind, String pattern, String displayLabel) {
        write(db -> upsert(db, new AdFilterMatcher.RuleDraft(scopeDialogId, kind, pattern, displayLabel)));
    }

    public void setRuleEnabled(long ruleId, boolean enabled) {
        write(db -> db.execSQL("UPDATE ad_rules SET enabled=? WHERE id=?", new Object[]{enabled ? 1 : 0, ruleId}));
    }

    public void setRuleScope(long ruleId, long scopeDialogId) {
        write(db -> {
            for (AdFilterMatcher.Rule rule : snapshot.rules) {
                if (rule.id != ruleId) continue;
                for (AdFilterMatcher.Rule other : snapshot.rules) {
                    if (other.id != ruleId && other.scopeDialogId == scopeDialogId && other.kind == rule.kind && other.pattern.equals(rule.pattern)) {
                        throw new IllegalArgumentException("所选范围已有相同规则");
                    }
                }
            }
            db.execSQL("UPDATE ad_rules SET scope_dialog_id=? WHERE id=?", new Object[]{scopeDialogId, ruleId});
        });
    }

    public void deleteRule(long ruleId) {
        write(db -> db.delete("ad_rules", "id=?", new String[]{String.valueOf(ruleId)}));
    }

    public void restoreHiddenMessage(long dialogId, int mid, long groupedId) {
        // A rule can have been created together with this manual mark. Restore the album even in that case.
        allowBlockedMessage(dialogId, mid, groupedId);
    }

    public void allowBlockedMessage(long dialogId, int mid, long groupedId) {
        write(db -> {
            long now = System.currentTimeMillis();
            if (groupedId != 0) {
                // Some push previews omit grouped_id. Keep each known member individually visible as well.
                for (String table : new String[]{"hidden_messages", "blocked_log"}) {
                    db.execSQL("INSERT OR REPLACE INTO allowed_messages SELECT dialog_id, mid, grouped_id, ? FROM " + table +
                            " WHERE dialog_id=? AND grouped_id=?", new Object[]{now, dialogId, groupedId});
                }
            }
            db.execSQL("INSERT OR REPLACE INTO allowed_messages VALUES (?,?,?,?)", new Object[]{dialogId, mid, groupedId, now});
            remove(db, "hidden_messages", dialogId, mid, groupedId);
            remove(db, "blocked_log", dialogId, mid, groupedId);
        });
    }

    public void clearAllHiddenAndLogs() {
        write(db -> {
            Object[] now = {System.currentTimeMillis()};
            // The log has only the latest of what the rules hid, the receipts have all of it.
            db.execSQL("INSERT OR IGNORE INTO allowed_messages SELECT dialog_id, mid, 0, ? FROM counted_hits", now);
            for (String table : new String[]{"hidden_messages", "blocked_log"}) {
                db.execSQL("INSERT OR REPLACE INTO allowed_messages SELECT dialog_id, mid, grouped_id, ? FROM " + table, now);
                db.delete(table, null, null);
            }
            db.delete("counted_hits", null, null);
        });
    }

    public void clearAllRules() {
        write(db -> db.delete("ad_rules", null, null));
    }

    private static void wipe(SQLiteDatabase db) {
        for (String table : new String[]{"hidden_messages", "ad_rules", "allowed_messages", "blocked_log", "counted_hits", "meta"}) {
            db.delete(table, null, null);
        }
    }

    public void clearAll() {
        synchronized (databaseLock) {
            try {
                transact(LocalAdFilter::wipe, true);
            } catch (Exception failure) {
                publish(new Snapshot(), true);
                FileLog.e(failure);
            }
            owner = null;
        }
        post(NotificationCenter.adFilterChanged);
    }

    private void post(int event) {
        AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(currentAccount).postNotificationName(event));
    }

    public static void setGlobalEnabled(boolean enabled) {
        setEnabled(enabled);
    }

    public static void setEnabled(boolean enabled) {
        if (SharedConfig.localAdFilterEnabled == enabled) return;
        SharedConfig.setLocalAdFilterEnabled(enabled);
        broadcastChanged();
    }

    public static void setBlockNotifications(boolean enabled) {
        if (SharedConfig.adFilterBlockNotifications == enabled) return;
        SharedConfig.setAdFilterBlockNotifications(enabled);
        broadcastChanged();
    }

    private static void broadcastChanged() {
        for (int account = 0; account < UserConfig.MAX_ACCOUNT_COUNT; account++) {
            final int slot = account;
            LocalAdFilter filter;
            synchronized (instances) {
                filter = instances[slot];
            }
            if (filter == null && UserConfig.getInstance(slot).isClientActivated()) {
                filter = getInstance(slot);
            }
            if (filter != null) {
                synchronized (filter.memoryLock) {
                    filter.recentAlbums.clear();
                    filter.revision++;
                }
            }
            AndroidUtilities.runOnUIThread(() -> NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.adFilterChanged));
        }
    }
}
