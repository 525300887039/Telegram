package org.telegram.messenger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.util.SparseIntArray;

import androidx.collection.LongSparseArray;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.telegram.SQLite.SQLiteException;
import org.telegram.SQLite.TestSQLiteDatabase;
import org.telegram.messenger.support.LongSparseIntArray;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class ReadReceiptBatchingTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private boolean prevLogsEnabled;
    private TestSQLiteDatabase db;
    private TestSQLiteDatabase baselineDb;

    @Before
    public void setUp() throws Exception {
        prevLogsEnabled = BuildVars.LOGS_ENABLED;
        BuildVars.LOGS_ENABLED = false;
        db = TestSQLiteDatabase.create(new File(temporaryFolder.getRoot(), "batched.db"));
        initSchema(db);
    }

    @After
    public void tearDown() {
        BuildVars.LOGS_ENABLED = prevLogsEnabled;
        if (db != null) {
            db.close();
        }
        if (baselineDb != null) {
            baselineDb.close();
        }
    }

    @Test
    public void sqliteDatabase_isInTransaction_tracksTransactionLifecycle() throws Exception {
        assertFalse(db.isInTransaction());

        db.beginTransaction();
        assertTrue(db.isInTransaction());
        assertEquals(1, db.getBeginTransactionCalls());
        assertEquals(0, db.getCommitTransactionCalls());

        db.commitTransaction();
        assertFalse(db.isInTransaction());
        assertEquals(1, db.getCommitTransactionCalls());

        // Committing outside a transaction is a no-op.
        db.commitTransaction();
        assertFalse(db.isInTransaction());
        assertEquals(1, db.getCommitTransactionCalls());
    }

    @Test
    public void multiDialogBatch_matchesBaselineDatabaseRows() throws Exception {
        baselineDb = TestSQLiteDatabase.create(new File(temporaryFolder.getRoot(), "baseline.db"));
        initSchema(baselineDb);

        seedReadReceiptData(baselineDb);
        seedReadReceiptData(db);

        LongSparseIntArray inbox = new LongSparseIntArray();
        inbox.put(101L, 10);
        inbox.put(102L, 20);
        inbox.put(103L, 5);   // messageId < oldMaxId (15) -> should skip
        inbox.put(104L, 30);  // has message hole
        inbox.put(105L, 40);  // has stillUnread override

        LongSparseIntArray stillUnread = new LongSparseIntArray();
        stillUnread.put(105L, 2);

        LongSparseIntArray outbox = new LongSparseIntArray();
        outbox.put(101L, 12);
        outbox.put(102L, 5);  // smaller than existing outbox_max (18) -> max() keeps 18
        outbox.put(104L, 35);

        SparseIntArray encrypted = createSparseIntArray(new int[]{11, 22, 33}, new int[]{1000, 2000, 3000});

        HashMap<MessagesStorage.TopicKey, Integer> topicsReadOutbox = new LinkedHashMap<>();
        topicsReadOutbox.put(MessagesStorage.TopicKey.of(-200L, 1L), 50);
        topicsReadOutbox.put(MessagesStorage.TopicKey.of(-200L, 2L), 10); // smaller than existing 25
        topicsReadOutbox.put(MessagesStorage.TopicKey.of(-201L, 3L), 80);

        // Execute pre-change baseline unbatched SQL on baselineDb
        runBaselineUnbatched(baselineDb, inbox, outbox, stillUnread, encrypted, topicsReadOutbox);

        // Execute batched production methods on db
        MessagesStorage storage = createTestStorage(db);
        storage.updateDialogsWithReadMessagesInternal(null, inbox, outbox, null, stillUnread);
        storage.markMessagesAsReadInternal(inbox, outbox, encrypted);
        storage.updateTopicsWithReadMessagesInternal(topicsReadOutbox);

        assertEquals(
                baselineDb.queryRows("SELECT did, inbox_max, outbox_max, unread_count, unread_count_i FROM dialogs ORDER BY did"),
                db.queryRows("SELECT did, inbox_max, outbox_max, unread_count, unread_count_i FROM dialogs ORDER BY did")
        );
        assertEquals(
                baselineDb.queryRows("SELECT uid, mid, read_state, out, date FROM messages_v2 ORDER BY uid, mid"),
                db.queryRows("SELECT uid, mid, read_state, out, date FROM messages_v2 ORDER BY uid, mid")
        );
        assertEquals(
                baselineDb.queryRows("SELECT did, topic_id, read_outbox FROM topics ORDER BY did, topic_id"),
                db.queryRows("SELECT did, topic_id, read_outbox FROM topics ORDER BY did, topic_id")
        );
        assertEquals(
                baselineDb.queryRows("SELECT uid, mid, topicId, is_reaction, flags FROM unread_push_messages ORDER BY uid, mid"),
                db.queryRows("SELECT uid, mid, topicId, is_reaction, flags FROM unread_push_messages ORDER BY uid, mid")
        );
    }

    @Test
    public void updateDialogsWithReadMessagesInternal_batchesInSingleTransactionAndHoistsStatements() throws Exception {
        seedReadReceiptData(db);
        db.resetCounters();

        LongSparseIntArray inbox = new LongSparseIntArray();
        inbox.put(101L, 10);
        inbox.put(102L, 20);
        inbox.put(104L, 30);
        inbox.put(105L, 40);

        LongSparseIntArray outbox = new LongSparseIntArray();
        outbox.put(101L, 12);
        outbox.put(102L, 25);
        outbox.put(104L, 35);
        outbox.put(105L, 45);

        MessagesStorage storage = createTestStorage(db);
        storage.updateDialogsWithReadMessagesInternal(null, inbox, outbox, null, null);

        assertEquals("Expected exactly one beginTransaction per call", 1, db.getBeginTransactionCalls());
        assertEquals("Expected exactly one commitTransaction per call", 1, db.getCommitTransactionCalls());
        assertFalse(db.isInTransaction());
        assertEquals("Expected hoisted inbox_max statement prepared once", 1, db.getPrepareCountForPrefix("UPDATE dialogs SET inbox_max"));
        assertEquals("Expected hoisted outbox_max statement prepared once", 1, db.getPrepareCountForPrefix("UPDATE dialogs SET outbox_max"));
        assertEquals("Expected all prepared statements to be disposed", 0, db.getActiveStatements());
    }

    @Test
    public void markMessagesAsReadInternal_batchesInSingleTransactionAndHoistsStatements() throws Exception {
        seedReadReceiptData(db);
        db.resetCounters();

        LongSparseIntArray inbox = new LongSparseIntArray();
        inbox.put(101L, 10);
        inbox.put(102L, 20);
        inbox.put(104L, 30);

        LongSparseIntArray outbox = new LongSparseIntArray();
        outbox.put(101L, 12);
        outbox.put(102L, 25);
        outbox.put(104L, 35);

        SparseIntArray encrypted = createSparseIntArray(new int[]{11, 22, 33}, new int[]{1000, 2000, 3000});

        MessagesStorage storage = createTestStorage(db);
        storage.markMessagesAsReadInternal(inbox, outbox, encrypted);

        assertEquals("Expected exactly one beginTransaction per call", 1, db.getBeginTransactionCalls());
        assertEquals("Expected exactly one commitTransaction per call", 1, db.getCommitTransactionCalls());
        assertFalse(db.isInTransaction());
        assertEquals("Expected hoisted inbox/outbox/encrypted statements prepared once each", 3, db.getPrepareCountForPrefix("UPDATE messages_v2"));
        assertEquals("Expected all prepared statements to be disposed", 0, db.getActiveStatements());
    }

    @Test
    public void updateTopicsWithReadMessagesInternal_batchesInSingleTransactionAndHoistsStatement() throws Exception {
        seedReadReceiptData(db);
        db.resetCounters();

        HashMap<MessagesStorage.TopicKey, Integer> topicsReadOutbox = new LinkedHashMap<>();
        topicsReadOutbox.put(MessagesStorage.TopicKey.of(-200L, 1L), 50);
        topicsReadOutbox.put(MessagesStorage.TopicKey.of(-200L, 2L), 60);
        topicsReadOutbox.put(MessagesStorage.TopicKey.of(-201L, 3L), 80);

        MessagesStorage storage = createTestStorage(db);
        storage.updateTopicsWithReadMessagesInternal(topicsReadOutbox);

        assertEquals("Expected exactly one beginTransaction per call", 1, db.getBeginTransactionCalls());
        assertEquals("Expected exactly one commitTransaction per call", 1, db.getCommitTransactionCalls());
        assertFalse(db.isInTransaction());
        assertEquals("Expected hoisted topics read_outbox statement prepared once", 1, db.getPrepareCountForPrefix("UPDATE topics SET read_outbox"));
        assertEquals("Expected all prepared statements to be disposed", 0, db.getActiveStatements());

        // Empty map should not start a transaction.
        db.resetCounters();
        storage.updateTopicsWithReadMessagesInternal(new HashMap<>());
        assertEquals(0, db.getBeginTransactionCalls());
        assertEquals(0, db.getCommitTransactionCalls());
    }

    @Test
    public void guardedTransactions_respectExistingOuterTransaction() throws Exception {
        seedReadReceiptData(db);
        db.resetCounters();

        LongSparseIntArray inbox = new LongSparseIntArray();
        inbox.put(101L, 10);
        LongSparseIntArray outbox = new LongSparseIntArray();
        outbox.put(101L, 12);
        HashMap<MessagesStorage.TopicKey, Integer> topics = new HashMap<>();
        topics.put(MessagesStorage.TopicKey.of(-200L, 1L), 50);

        MessagesStorage storage = createTestStorage(db);

        db.beginTransaction();
        assertTrue(db.isInTransaction());

        storage.updateDialogsWithReadMessagesInternal(null, inbox, outbox, null, null);
        storage.markMessagesAsReadInternal(inbox, outbox, null);
        storage.updateTopicsWithReadMessagesInternal(topics);

        assertTrue("Outer transaction must remain active", db.isInTransaction());
        assertEquals("No nested beginTransaction should be called", 1, db.getBeginTransactionCalls());
        assertEquals("No premature commitTransaction should be called", 0, db.getCommitTransactionCalls());
        assertEquals(0, db.getActiveStatements());

        db.commitTransaction();
        assertFalse(db.isInTransaction());
        assertEquals(1, db.getCommitTransactionCalls());
    }

    @Test
    public void exceptionDuringLoop_commitsStartedTransactionAndDisposesStatements() throws Exception {
        seedReadReceiptData(db);
        MessagesStorage storage = createTestStorage(db);

        // 1. Failure inside updateTopicsWithReadMessagesInternal
        db.resetCounters();
        db.failOnStep(2);
        HashMap<MessagesStorage.TopicKey, Integer> topics = new LinkedHashMap<>();
        topics.put(MessagesStorage.TopicKey.of(-200L, 1L), 50);
        topics.put(MessagesStorage.TopicKey.of(-200L, 2L), 60);
        storage.updateTopicsWithReadMessagesInternal(topics);
        assertFalse(db.isInTransaction());
        assertEquals(1, db.getBeginTransactionCalls());
        assertEquals(1, db.getCommitTransactionCalls());
        assertEquals(0, db.getActiveStatements());

        // 2. Failure inside markMessagesAsReadInternal (step 3 = 2nd iteration of hoisted inboxState.step())
        db.resetCounters();
        db.failOnStep(3);
        LongSparseIntArray inbox = new LongSparseIntArray();
        inbox.put(101L, 10);
        inbox.put(102L, 20);
        storage.markMessagesAsReadInternal(inbox, null, null);
        assertFalse(db.isInTransaction());
        assertEquals(1, db.getBeginTransactionCalls());
        assertEquals(1, db.getCommitTransactionCalls());
        assertEquals(0, db.getActiveStatements());

        // 3. Failure inside updateDialogsWithReadMessagesInternal
        db.resetCounters();
        db.failOnStep(4);
        storage.updateDialogsWithReadMessagesInternal(null, inbox, null, null, null);
        assertFalse(db.isInTransaction());
        assertEquals(1, db.getBeginTransactionCalls());
        assertEquals(1, db.getCommitTransactionCalls());
        assertEquals(0, db.getActiveStatements());
    }

    private static void initSchema(TestSQLiteDatabase database) throws SQLiteException {
        database.execSql("CREATE TABLE dialogs(did INTEGER PRIMARY KEY, inbox_max INTEGER, outbox_max INTEGER, unread_count INTEGER, unread_count_i INTEGER)");
        database.execSql("CREATE TABLE messages_v2(uid INTEGER, mid INTEGER, read_state INTEGER, out INTEGER, date INTEGER, is_channel INTEGER, mention INTEGER)");
        database.execSql("CREATE TABLE messages_holes(uid INTEGER, start INTEGER, end INTEGER)");
        database.execSql("CREATE TABLE topics(did INTEGER, topic_id INTEGER, read_outbox INTEGER, max_read_id INTEGER, unread_count INTEGER, top_message INTEGER, PRIMARY KEY(did, topic_id))");
        database.execSql("CREATE TABLE unread_push_messages(uid INTEGER, mid INTEGER, topicId INTEGER, is_reaction INTEGER, flags INTEGER)");
    }

    private static void seedReadReceiptData(TestSQLiteDatabase database) throws SQLiteException {
        database.execSql("INSERT INTO dialogs VALUES(101, 5, 8, 3, 0)");
        database.execSql("INSERT INTO dialogs VALUES(102, 10, 18, 2, 0)");
        database.execSql("INSERT INTO dialogs VALUES(103, 15, 10, 4, 0)");
        database.execSql("INSERT INTO dialogs VALUES(104, 20, 20, 5, 0)");
        database.execSql("INSERT INTO dialogs VALUES(105, 30, 30, 6, 0)");

        // Inbox messages (out = 0)
        database.execSql("INSERT INTO messages_v2 VALUES(101, 6, 0, 0, 100, 0, 0)");
        database.execSql("INSERT INTO messages_v2 VALUES(101, 10, 2, 0, 101, 0, 0)");
        database.execSql("INSERT INTO messages_v2 VALUES(101, 11, 0, 0, 102, 0, 0)");
        database.execSql("INSERT INTO messages_v2 VALUES(102, 15, 0, 0, 103, 0, 0)");
        database.execSql("INSERT INTO messages_v2 VALUES(102, 20, 0, 0, 104, 0, 0)");
        database.execSql("INSERT INTO messages_v2 VALUES(104, 25, 0, 0, 105, 0, 0)");
        database.execSql("INSERT INTO messages_v2 VALUES(104, 30, 0, 0, 106, 0, 0)");
        database.execSql("INSERT INTO messages_v2 VALUES(105, 35, 0, 0, 107, 0, 0)");
        database.execSql("INSERT INTO messages_v2 VALUES(105, 41, 0, 0, 108, 0, 0)");

        // Outbox messages (out = 1)
        database.execSql("INSERT INTO messages_v2 VALUES(101, 9, 0, 1, 200, 0, 0)");
        database.execSql("INSERT INTO messages_v2 VALUES(101, 12, 2, 1, 201, 0, 0)");
        database.execSql("INSERT INTO messages_v2 VALUES(101, 13, 0, 1, 202, 0, 0)");
        database.execSql("INSERT INTO messages_v2 VALUES(102, 5, 0, 1, 203, 0, 0)");
        database.execSql("INSERT INTO messages_v2 VALUES(104, 35, 0, 1, 204, 0, 0)");

        // Encrypted messages (out = 1, matched by date <= max_date)
        long enc1 = DialogObject.makeEncryptedDialogId(11);
        long enc2 = DialogObject.makeEncryptedDialogId(22);
        long enc3 = DialogObject.makeEncryptedDialogId(33);
        database.execSql("INSERT INTO messages_v2 VALUES(?, 1, 0, 1, 900, 0, 0)", enc1);
        database.execSql("INSERT INTO messages_v2 VALUES(?, 2, 0, 1, 1100, 0, 0)", enc1);
        database.execSql("INSERT INTO messages_v2 VALUES(?, 3, 2, 1, 2000, 0, 0)", enc2);
        database.execSql("INSERT INTO messages_v2 VALUES(?, 4, 0, 1, 2999, 0, 0)", enc3);

        // Hole for dialog 104
        database.execSql("INSERT INTO messages_holes VALUES(104, 21, 50)");

        // Topics
        database.execSql("INSERT INTO topics VALUES(-200, 1, 10, 0, 0, 100)");
        database.execSql("INSERT INTO topics VALUES(-200, 2, 25, 0, 0, 100)");
        database.execSql("INSERT INTO topics VALUES(-201, 3, 40, 0, 0, 100)");

        // Unread push messages
        database.execSql("INSERT INTO unread_push_messages VALUES(101, 8, 0, 0, 0)");   // deleted
        database.execSql("INSERT INTO unread_push_messages VALUES(101, 12, 0, 0, 0)");  // mid > 10 -> kept
        database.execSql("INSERT INTO unread_push_messages VALUES(101, 9, 0, 1, 0)");   // reaction -> kept
        database.execSql("INSERT INTO unread_push_messages VALUES(101, 7, 0, 0, 4)");   // flag 4 -> kept
        database.execSql("INSERT INTO unread_push_messages VALUES(102, 20, 0, 0, 0)");  // deleted
    }

    private static void runBaselineUnbatched(
            TestSQLiteDatabase baseDb,
            LongSparseIntArray inbox,
            LongSparseIntArray outbox,
            LongSparseIntArray stillUnread,
            SparseIntArray encrypted,
            HashMap<MessagesStorage.TopicKey, Integer> topicsReadOutbox
    ) throws SQLiteException {
        LongSparseIntArray dialogsToUpdate = new LongSparseIntArray();
        for (int b = 0; b < inbox.size(); b++) {
            long key = inbox.keyAt(b);
            int messageId = inbox.get(key);
            int su = stillUnread == null ? -1 : stillUnread.get(key, -1);
            List<List<Object>> rows = baseDb.queryRows("SELECT inbox_max, unread_count FROM dialogs WHERE did = " + key);
            int oldMaxId = rows.isEmpty() ? 0 : ((Number) rows.get(0).get(0)).intValue();
            int oldUnread = rows.isEmpty() ? 0 : ((Number) rows.get(0).get(1)).intValue();
            if (messageId < oldMaxId) continue;

            int newer = baseDb.executeInt("SELECT COUNT(*) FROM messages_v2 WHERE uid = ? AND mid > ? AND read_state IN(0,2) AND out = 0", key, messageId);
            if (su >= 0) {
                dialogsToUpdate.put(key, Math.max(su, newer));
            } else if (baseDb.executeInt("SELECT 1 FROM messages_holes WHERE uid = ? AND end > ? LIMIT 1", key, messageId) == null) {
                dialogsToUpdate.put(key, newer);
            } else {
                int changed = baseDb.executeInt("SELECT COUNT(*) FROM messages_v2 WHERE uid = ? AND mid > ? AND mid <= ? AND read_state IN(0,2) AND out = 0", key, oldMaxId, messageId);
                dialogsToUpdate.put(key, Math.max(newer, oldUnread - changed));
            }
            baseDb.execSql("UPDATE dialogs SET inbox_max = max((SELECT inbox_max FROM dialogs WHERE did = ?), ?) WHERE did = ?", key, messageId, key);
        }
        for (int b = 0; b < outbox.size(); b++) {
            long key = outbox.keyAt(b);
            int messageId = outbox.get(key);
            baseDb.execSql("UPDATE dialogs SET outbox_max = max((SELECT outbox_max FROM dialogs WHERE did = ?), ?) WHERE did = ?", key, messageId, key);
        }
        for (int a = 0; a < dialogsToUpdate.size(); a++) {
            long did = dialogsToUpdate.keyAt(a);
            int newCount = dialogsToUpdate.valueAt(a);
            baseDb.execSql("UPDATE dialogs SET unread_count = ? WHERE did = ?", newCount, did);
        }
        for (int b = 0; b < inbox.size(); b++) {
            long key = inbox.keyAt(b);
            int messageId = inbox.get(key);
            baseDb.execSql(String.format(Locale.US, "UPDATE messages_v2 SET read_state = read_state | 1 WHERE uid = %d AND mid > 0 AND mid <= %d AND read_state IN(0,2) AND out = 0", key, messageId));
            baseDb.execSql("DELETE FROM unread_push_messages WHERE uid = " + key + " AND mid > 0 AND mid <= " + messageId + " AND COALESCE(is_reaction, 0) = 0 AND (COALESCE(flags, 0) & 4) = 0");
        }
        for (int b = 0; b < outbox.size(); b++) {
            long key = outbox.keyAt(b);
            int messageId = outbox.get(key);
            baseDb.execSql(String.format(Locale.US, "UPDATE messages_v2 SET read_state = read_state | 1 WHERE uid = %d AND mid > 0 AND mid <= %d AND read_state IN(0,2) AND out = 1", key, messageId));
        }
        for (int a = 0; a < encrypted.size(); a++) {
            long dialogId = DialogObject.makeEncryptedDialogId(encrypted.keyAt(a));
            int maxDate = encrypted.valueAt(a);
            baseDb.execSql("UPDATE messages_v2 SET read_state = read_state | 1 WHERE uid = ? AND date <= ? AND read_state IN(0,2) AND out = 1", dialogId, maxDate);
        }
        for (Map.Entry<MessagesStorage.TopicKey, Integer> entry : topicsReadOutbox.entrySet()) {
            MessagesStorage.TopicKey tk = entry.getKey();
            int val = entry.getValue();
            baseDb.execSql(String.format(Locale.US, "UPDATE topics SET read_outbox = max((SELECT read_outbox FROM topics WHERE did = %d AND topic_id = %d), %d) WHERE did = %d AND topic_id = %d", tk.dialogId, tk.topicId, val, tk.dialogId, tk.topicId));
        }
    }

    private static MessagesStorage createTestStorage(TestSQLiteDatabase database) throws Exception {
        MessagesStorage storage = TestSQLiteDatabase.allocateInstance(MessagesStorage.class);
        StubAccountInstance accountInstance = TestSQLiteDatabase.allocateInstance(StubAccountInstance.class);
        accountInstance.stubController = TestSQLiteDatabase.allocateInstance(StubMessagesController.class);
        setField(BaseController.class, storage, "parentAccountInstance", accountInstance);
        setField(MessagesStorage.class, storage, "database", database);
        setField(MessagesStorage.class, storage, "unreadIndexedBy", "");
        setField(MessagesStorage.class, storage, "dialogIsForumTyped", new LongSparseIntArray());
        setField(MessagesStorage.class, storage, "dialogsWithUnread", new LongSparseArray<Integer>());
        setField(MessagesStorage.class, storage, "dialogsWithMentions", new LongSparseArray<Integer>());
        setField(MessagesStorage.class, storage, "dialogFilters", new ArrayList<>());
        setField(MessagesStorage.class, storage, "contacts", new int[2][2]);
        setField(MessagesStorage.class, storage, "nonContacts", new int[2][2]);
        setField(MessagesStorage.class, storage, "bots", new int[2][2]);
        setField(MessagesStorage.class, storage, "channels", new int[2][2]);
        setField(MessagesStorage.class, storage, "groups", new int[2][2]);
        setField(MessagesStorage.class, storage, "communities", new int[2][2]);
        setField(MessagesStorage.class, storage, "mentionChannels", new int[2]);
        setField(MessagesStorage.class, storage, "mentionGroups", new int[2]);
        return storage;
    }

    private static void setField(Class<?> clazz, Object target, String name, Object value) throws Exception {
        Field f = clazz.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static SparseIntArray createSparseIntArray(int[] keys, int[] values) throws Exception {
        TestSparseIntArray arr = TestSQLiteDatabase.allocateInstance(TestSparseIntArray.class);
        arr.keys = keys;
        arr.values = values;
        return arr;
    }

    static class StubAccountInstance extends AccountInstance {
        StubMessagesController stubController;

        private StubAccountInstance() {
            super(0);
        }

        @Override
        public MessagesController getMessagesController() {
            return stubController;
        }

        @Override
        public NotificationsController getNotificationsController() {
            return null;
        }
    }

    static class StubMessagesController extends MessagesController {
        private StubMessagesController() {
            super(0);
        }

        @Override
        public TLRPC.Chat getChat(Long id) {
            return null;
        }

        @Override
        public void processDialogsUpdateRead(LongSparseIntArray dialogsToUpdate, LongSparseIntArray dialogsToUpdateMentions) {
            // No-op in unit tests.
        }

        @Override
        public void reloadMentionsCountForChannels(ArrayList<Long> channels) {
            // No-op in unit tests.
        }
    }

    static class TestSparseIntArray extends SparseIntArray {
        int[] keys;
        int[] values;

        @Override
        public int size() {
            return keys.length;
        }

        @Override
        public int keyAt(int index) {
            return keys[index];
        }

        @Override
        public int valueAt(int index) {
            return values[index];
        }
    }
}
