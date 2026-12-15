package org.telegram.messenger;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.SQLite.SQLitePreparedStatement;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.InputSerializedData;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.OutputSerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLParseException;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.HashSet;

/**
 * New logins and business bots that still wait for the owner to say "yes, it's me". The UI sends the answer and then
 * calls {@link #forget(long)}. Main thread only; database work runs on the storage queue.
 * <p>
 * Derived from upstream's class of the same name. Unlike upstream, entries expire (its formula never reaches zero), a
 * bot is still a bot after a restart, an answer that arrives while the cache loads is kept, and the last save wins.
 */
public class UnconfirmedAuthController {

    private static final int MAGIC_LOGIN = 0x7ab6618c;
    private static final int MAGIC_BOT = 0x7ab6618d;

    public final ArrayList<UnconfirmedAuth> auths = new ArrayList<>();

    private final int currentAccount;
    private final HashSet<Long> answeredWhileLoading = new HashSet<>();
    private boolean loading;
    private boolean saveAfterLoad;
    private int generation;

    private final Runnable dropExpired = () -> {
        boolean changed = false;
        for (int i = auths.size() - 1; i >= 0; i--) {
            if (auths.get(i).expired()) {
                auths.remove(i);
                changed = true;
            }
        }
        if (changed) {
            onChanged();
        } else {
            scheduleExpiry();
        }
    };

    public UnconfirmedAuthController(int currentAccount) {
        this.currentAccount = currentAccount;
        load();
    }

    /** Seconds until the server confirms a login on its own; zero or less once it has. */
    public static long secondsUntilAutoConfirm(long loginDate, long periodSeconds, long now) {
        return loginDate + periodSeconds - now;
    }

    public void processUpdate(TL_update.TL_updateNewAuthorization update) {
        remove(update.hash);
        if (update.unconfirmed) {
            add(new UnconfirmedAuth(false, update.hash, update.date, update.device, update.location));
        }
        onChanged();
    }

    public void processUpdate(TL_update.TL_updateNewBotConnection update) {
        remove(update.bot_id);
        if (!update.confirmed) {
            add(new UnconfirmedAuth(true, update.bot_id, update.date, update.device, update.location));
        }
        onChanged();
    }

    /** The login or bot with this hash was confirmed or ended. */
    public void forget(long hash) {
        if (remove(hash)) {
            onChanged();
        }
    }

    public void cleanup() {
        generation++;
        loading = false;
        saveAfterLoad = false;
        answeredWhileLoading.clear();
        auths.clear();
        onChanged();
    }

    private void add(UnconfirmedAuth auth) {
        // A bot update without a date asks nothing, and an update from a long absence may be past its deadline.
        if (!auth.expired()) {
            auths.add(auth);
        }
    }

    private boolean remove(long hash) {
        if (loading) {
            answeredWhileLoading.add(hash);
        }
        boolean removed = false;
        for (int i = auths.size() - 1; i >= 0; i--) {
            if (auths.get(i).hash == hash) {
                auths.remove(i);
                removed = true;
            }
        }
        return removed;
    }

    private void onChanged() {
        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.unconfirmedAuthUpdate);
        scheduleExpiry();
        save();
    }

    private void scheduleExpiry() {
        AndroidUtilities.cancelRunOnUIThread(dropExpired);
        long next = Long.MAX_VALUE;
        for (int i = 0; i < auths.size(); i++) {
            next = Math.min(next, auths.get(i).expiresAfter());
        }
        if (next != Long.MAX_VALUE) {
            AndroidUtilities.runOnUIThread(dropExpired, Math.max(0, next * 1000L));
        }
    }

    private void load() {
        loading = true;
        final int loadGeneration = generation;
        final MessagesStorage storage = MessagesStorage.getInstance(currentAccount);
        storage.getStorageQueue().postRunnable(() -> {
            final ArrayList<UnconfirmedAuth> stored = new ArrayList<>();
            final ArrayList<TLRPC.User> bots = new ArrayList<>();
            SQLiteCursor cursor = null;
            try {
                final ArrayList<Long> botIds = new ArrayList<>();
                cursor = storage.getDatabase().queryFinalized("SELECT data FROM unconfirmed_auth");
                while (cursor.next()) {
                    final NativeByteBuffer data = cursor.byteBufferValue(0);
                    if (data == null) {
                        continue;
                    }
                    try {
                        final UnconfirmedAuth auth = new UnconfirmedAuth(data);
                        stored.add(auth);
                        if (auth.bot) {
                            botIds.add(auth.hash);
                        }
                    } catch (Exception e) {
                        FileLog.e(e);
                    } finally {
                        data.reuse();
                    }
                }
                if (!botIds.isEmpty()) {
                    storage.getUsersInternal(botIds, bots);
                }
            } catch (Exception e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (loadGeneration != generation) { // logged out meanwhile
                    return;
                }
                loading = false;
                MessagesController.getInstance(currentAccount).putUsers(bots, true);
                for (UnconfirmedAuth auth : stored) {
                    if (!auth.expired() && !answeredWhileLoading.contains(auth.hash)) {
                        auths.add(auth);
                    }
                }
                answeredWhileLoading.clear();
                if (saveAfterLoad || !stored.isEmpty()) {
                    saveAfterLoad = false;
                    onChanged();
                }
            });
        });
    }

    private void save() {
        if (loading) {
            saveAfterLoad = true;
            return;
        }
        final ArrayList<UnconfirmedAuth> snapshot = new ArrayList<>(auths);
        final MessagesStorage storage = MessagesStorage.getInstance(currentAccount);
        storage.getStorageQueue().postRunnable(() -> {
            SQLitePreparedStatement state = null;
            try {
                final SQLiteDatabase database = storage.getDatabase();
                database.executeFast("DELETE FROM unconfirmed_auth").stepThis().dispose();
                state = database.executeFast("REPLACE INTO unconfirmed_auth VALUES(?)");
                for (UnconfirmedAuth auth : snapshot) {
                    final NativeByteBuffer data = new NativeByteBuffer(auth.getObjectSize());
                    auth.serializeToStream(data);
                    state.requery();
                    state.bindByteBuffer(1, data);
                    state.step();
                    data.reuse();
                }
            } catch (Exception e) {
                FileLog.e(e);
            } finally {
                if (state != null) {
                    state.dispose();
                }
            }
        });
    }

    public class UnconfirmedAuth extends TLObject {

        public final boolean bot;
        /** The login's hash, or the bot's user id. */
        public final long hash;
        public final int date;
        public final String device;
        public final String location;

        private UnconfirmedAuth(boolean bot, long hash, int date, String device, String location) {
            this.bot = bot;
            this.hash = hash;
            this.date = date;
            this.device = device == null ? "" : device;
            this.location = location == null ? "" : location;
        }

        private UnconfirmedAuth(InputSerializedData stream) {
            final int magic = stream.readInt32(true);
            if (magic != MAGIC_LOGIN && magic != MAGIC_BOT) {
                TLParseException.doThrowOrLog(stream, "UnconfirmedAuth", magic, true);
            }
            bot = magic == MAGIC_BOT;
            hash = stream.readInt64(true);
            date = stream.readInt32(true);
            device = stream.readString(true);
            location = stream.readString(true);
        }

        @Override
        public void serializeToStream(OutputSerializedData stream) {
            stream.writeInt32(bot ? MAGIC_BOT : MAGIC_LOGIN);
            stream.writeInt64(hash);
            stream.writeInt32(date);
            stream.writeString(device);
            stream.writeString(location);
        }

        public long expiresAfter() {
            return secondsUntilAutoConfirm(
                date,
                MessagesController.getInstance(currentAccount).config.authorizationAutoconfirmPeriod.getSeconds(),
                ConnectionsManager.getInstance(currentAccount).getCurrentTime()
            );
        }

        public boolean expired() {
            return expiresAfter() <= 0;
        }
    }
}
