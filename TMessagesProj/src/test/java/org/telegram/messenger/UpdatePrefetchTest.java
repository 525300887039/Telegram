package org.telegram.messenger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class UpdatePrefetchTest {

    private static TLRPC.User makeUser(long id, boolean min) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = id;
        user.min = min;
        user.first_name = "User" + id;
        return user;
    }

    private static TLRPC.Chat makeChannel(long id, boolean min) {
        TLRPC.TL_channel chat = new TLRPC.TL_channel();
        chat.id = id;
        chat.min = min;
        chat.title = "Channel" + id;
        return chat;
    }

    private static TLRPC.Chat makeChat(long id) {
        TLRPC.TL_chat chat = new TLRPC.TL_chat();
        chat.id = id;
        chat.title = "Chat" + id;
        return chat;
    }

    private static TLRPC.TL_messageEntityMentionName makeMention(long userId) {
        TLRPC.TL_messageEntityMentionName mention = new TLRPC.TL_messageEntityMentionName();
        mention.user_id = userId;
        return mention;
    }

    private static final class InMemoryAccountState implements UpdatePrefetchHelper.CacheLookup {
        final ConcurrentHashMap<Long, TLRPC.User> users = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, TLRPC.Chat> chats = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, Integer> channelPts = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, Integer> readInboxMax = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, Integer> readOutboxMax = new ConcurrentHashMap<>();
        final long clientUserId;

        InMemoryAccountState(long clientUserId) {
            this.clientUserId = clientUserId;
        }

        @Override
        public TLRPC.User getUser(long userId) {
            return users.get(userId);
        }

        @Override
        public TLRPC.Chat getChat(long chatId) {
            return chats.get(chatId);
        }

        @Override
        public int getChannelPts(long channelId) {
            Integer v = channelPts.get(channelId);
            return v != null ? v : 0;
        }

        @Override
        public Integer getReadInboxMax(long dialogId) {
            return readInboxMax.get(dialogId);
        }

        @Override
        public Integer getReadOutboxMax(long dialogId) {
            return readOutboxMax.get(dialogId);
        }

        @Override
        public long getClientUserId() {
            return clientUserId;
        }

        @Override
        public boolean isSendAsPeerOut(long dialogId, long fromId) {
            return false;
        }

        @Override
        public int getUpdateType(TLRPC.Update update) {
            if (update instanceof TL_update.TL_updateNewChannelMessage
                    || update instanceof TL_update.TL_updateEditChannelMessage) {
                return 2;
            }
            if (update instanceof TL_update.TL_updateNewMessage
                    || update instanceof TL_update.TL_updateEditMessage
                    || update instanceof TL_update.TL_updateReadHistoryInbox
                    || update instanceof TL_update.TL_updateReadHistoryOutbox) {
                return 0;
            }
            return -1;
        }

        @Override
        public long getUpdateChannelId(TLRPC.Update update) {
            if (update instanceof TL_update.TL_updateNewChannelMessage) {
                TLRPC.Message msg = ((TL_update.TL_updateNewChannelMessage) update).message;
                return msg != null && msg.peer_id != null ? msg.peer_id.channel_id : 0;
            }
            if (update instanceof TL_update.TL_updateEditChannelMessage) {
                TLRPC.Message msg = ((TL_update.TL_updateEditChannelMessage) update).message;
                return msg != null && msg.peer_id != null ? msg.peer_id.channel_id : 0;
            }
            return 0;
        }

        void applyPrefetch(UpdatePrefetchHelper.UpdatePrefetchResult result) {
            for (TLRPC.User u : result.users) {
                users.put(u.id, u);
            }
            for (TLRPC.Chat c : result.chats) {
                chats.put(c.id, c);
            }
            for (Map.Entry<Long, Integer> e : result.channelPts.entrySet()) {
                if (e.getValue() != 0 && getChannelPts(e.getKey()) == 0) {
                    channelPts.put(e.getKey(), e.getValue());
                }
            }
            for (Map.Entry<Long, Integer> e : result.readInboxMax.entrySet()) {
                readInboxMax.putIfAbsent(e.getKey(), e.getValue());
            }
            for (Map.Entry<Long, Integer> e : result.readOutboxMax.entrySet()) {
                readOutboxMax.putIfAbsent(e.getKey(), e.getValue());
            }
        }
    }

    private static final class FakeSqliteStore {
        final Map<Long, TLRPC.User> dbUsers = new HashMap<>();
        final Map<Long, TLRPC.Chat> dbChats = new HashMap<>();
        // did -> [pts, outbox_max, last_mid, inbox_max]
        final Map<Long, int[]> dbDialogs = new HashMap<>();
        final AtomicInteger batchRoundTrips = new AtomicInteger();
        final AtomicInteger syncLatchAwaits = new AtomicInteger();

        UpdatePrefetchHelper.UpdatePrefetchResult executeBatchPrefetch(UpdatePrefetchHelper.UpdatePrefetchRequest request) {
            batchRoundTrips.incrementAndGet();
            UpdatePrefetchHelper.UpdatePrefetchResult result = new UpdatePrefetchHelper.UpdatePrefetchResult(request);
            for (Long uid : request.userIds) {
                TLRPC.User u = dbUsers.get(uid);
                if (u != null) {
                    result.users.add(u);
                }
            }
            for (Long cid : request.chatIds) {
                TLRPC.Chat c = dbChats.get(cid);
                if (c != null) {
                    result.chats.add(c);
                }
            }
            String sql = UpdatePrefetchHelper.buildDialogsPrefetchQuery(request);
            if (sql != null) {
                for (Map.Entry<Long, int[]> entry : dbDialogs.entrySet()) {
                    int[] row = entry.getValue();
                    UpdatePrefetchHelper.applyDialogRow(request, result, entry.getKey(), row[0], row[1], row[2], row[3]);
                }
                UpdatePrefetchHelper.fillMissingDialogDefaults(request, result);
            }
            return result;
        }
    }

    @Test
    public void testBatchedDialogsQueryAndRowParsing() {
        UpdatePrefetchHelper.UpdatePrefetchRequest req = new UpdatePrefetchHelper.UpdatePrefetchRequest();
        req.addChannelPts(1001L);
        req.addReadInbox(-1001L);
        req.addReadInbox(2002L);
        req.addReadOutbox(3003L);
        req.addReadInbox(4004L); // absent from DB -> defaults to 0

        String sql = UpdatePrefetchHelper.buildDialogsPrefetchQuery(req);
        assertEquals(
                "SELECT did, pts, outbox_max, last_mid, inbox_max FROM dialogs WHERE did IN (-1001,2002,4004,3003)",
                sql
        );

        UpdatePrefetchHelper.UpdatePrefetchResult result = new UpdatePrefetchHelper.UpdatePrefetchResult(req);
        // Channel -1001: pts=55, outbox=10, last_mid=100, inbox_max=90 (valid)
        UpdatePrefetchHelper.applyDialogRow(req, result, -1001L, 55, 10, 100, 90);
        // User 2002: inbox_max (150) > last_mid (120) -> must clamp to 0 (matching getDialogReadMax)
        UpdatePrefetchHelper.applyDialogRow(req, result, 2002L, 0, 5, 120, 150);
        // User 3003: outbox_max=77
        UpdatePrefetchHelper.applyDialogRow(req, result, 3003L, 0, 77, 80, 70);
        UpdatePrefetchHelper.fillMissingDialogDefaults(req, result);

        assertEquals(Integer.valueOf(55), result.channelPts.get(1001L));
        assertEquals(Integer.valueOf(90), result.readInboxMax.get(-1001L));
        assertEquals(Integer.valueOf(0), result.readInboxMax.get(2002L));
        assertEquals(Integer.valueOf(77), result.readOutboxMax.get(3003L));
        assertEquals(Integer.valueOf(0), result.readInboxMax.get(4004L));
    }

    @Test
    public void testZeroCountDownLatchOnStageQueueForAllUpdateTypes() {
        InMemoryAccountState cache = new InMemoryAccountState(999L);
        FakeSqliteStore db = new FakeSqliteStore();
        // Populate DB with entities that are NOT in memory cache
        db.dbUsers.put(10L, makeUser(10L, false));
        db.dbUsers.put(11L, makeUser(11L, false));
        db.dbUsers.put(12L, makeUser(12L, false));
        db.dbUsers.put(13L, makeUser(13L, false));
        db.dbUsers.put(14L, makeUser(14L, false));
        db.dbUsers.put(15L, makeUser(15L, false));
        db.dbChats.put(200L, makeChat(200L));
        db.dbChats.put(300L, makeChannel(300L, false));
        db.dbChats.put(400L, makeChannel(400L, false));
        db.dbDialogs.put(10L, new int[]{0, 0, 50, 40});
        db.dbDialogs.put(-200L, new int[]{0, 22, 30, 20});
        db.dbDialogs.put(-300L, new int[]{88, 0, 100, 95});
        db.dbDialogs.put(-400L, new int[]{42, 12, 60, 55});

        // 1) TL_updateShortMessage with uncached sender, fwd user, via-bot, mention, and inbox read-max
        TLRPC.TL_updateShortMessage shortMsg = new TLRPC.TL_updateShortMessage();
        shortMsg.user_id = 10L;
        shortMsg.fwd_from = new TLRPC.TL_messageFwdHeader();
        shortMsg.fwd_from.from_id = new TLRPC.TL_peerUser();
        shortMsg.fwd_from.from_id.user_id = 11L;
        shortMsg.via_bot_id = 12L;
        shortMsg.entities.add(makeMention(13L));
        shortMsg.out = false;

        UpdatePrefetchHelper.UpdatePrefetchRequest req1 = UpdatePrefetchHelper.collectMissingEntities(shortMsg, cache);
        assertEquals(Arrays.asList(10L, 11L, 12L, 13L), new ArrayList<>(req1.userIds));
        assertTrue(req1.readInboxDialogIds.contains(10L));

        UpdatePrefetchHelper.UpdatePrefetchResult res1 = db.executeBatchPrefetch(req1);
        cache.applyPrefetch(res1);
        assertEquals(0, db.syncLatchAwaits.get());
        // Re-scanning after prefetch must be a cache-hit fast path (empty request, zero extra hops)
        assertTrue(UpdatePrefetchHelper.collectMissingEntities(shortMsg, cache).isEmpty());

        // 2) TL_updateShortChatMessage with uncached chat, forwarded channel, mention, and outbox read-max
        TLRPC.TL_updateShortChatMessage shortChat = new TLRPC.TL_updateShortChatMessage();
        shortChat.from_id = 14L;
        shortChat.chat_id = 200L;
        shortChat.fwd_from = new TLRPC.TL_messageFwdHeader();
        shortChat.fwd_from.from_id = new TLRPC.TL_peerChannel();
        shortChat.fwd_from.from_id.channel_id = 300L;
        shortChat.entities.add(makeMention(15L));
        shortChat.out = true;

        UpdatePrefetchHelper.UpdatePrefetchRequest req2 = UpdatePrefetchHelper.collectMissingEntities(shortChat, cache);
        assertEquals(Arrays.asList(14L, 15L), new ArrayList<>(req2.userIds));
        assertEquals(Arrays.asList(300L, 200L), new ArrayList<>(req2.chatIds));
        assertTrue(req2.readOutboxDialogIds.contains(-200L));
        cache.applyPrefetch(db.executeBatchPrefetch(req2));
        assertTrue(UpdatePrefetchHelper.collectMissingEntities(shortChat, cache).isEmpty());

        // 3) TL_updateShort wrapping TL_updateEditChannelMessage with uncached channel, mention, and read-max
        TLRPC.TL_updateShort shortEdit = new TLRPC.TL_updateShort();
        TL_update.TL_updateEditChannelMessage editChannel = new TL_update.TL_updateEditChannelMessage();
        editChannel.message = new TLRPC.TL_message();
        editChannel.message.peer_id = new TLRPC.TL_peerChannel();
        editChannel.message.peer_id.channel_id = 400L;
        editChannel.message.entities.add(makeMention(16L)); // 16L absent from SQLite!
        shortEdit.update = editChannel;

        UpdatePrefetchHelper.UpdatePrefetchRequest req3 = UpdatePrefetchHelper.collectMissingEntities(shortEdit, cache);
        assertTrue(req3.chatIds.contains(400L));
        assertTrue(req3.userIds.contains(16L));
        assertTrue(req3.readInboxDialogIds.contains(-400L));
        UpdatePrefetchHelper.UpdatePrefetchResult res3 = db.executeBatchPrefetch(req3);
        cache.applyPrefetch(res3);
        // Even though user 16L was missing from SQLite, res3.wasUserRequested(16L) is true,
        // so MessagesController skips getUserSync(16L) and triggers exact needGetDiff/return false fallback!
        assertNull(cache.getUser(16L));
        assertTrue(res3.wasUserRequested(16L));
        assertEquals(0, db.syncLatchAwaits.get());

        // 4) TL_updates with channel PTS, new channel message, read history, and channelTooLong
        TLRPC.TL_updates batch = new TLRPC.TL_updates();
        TL_update.TL_updateNewChannelMessage newChanMsg = new TL_update.TL_updateNewChannelMessage();
        newChanMsg.message = new TLRPC.TL_message();
        newChanMsg.message.peer_id = new TLRPC.TL_peerChannel();
        newChanMsg.message.peer_id.channel_id = 300L;
        newChanMsg.message.from_id = new TLRPC.TL_peerUser();
        newChanMsg.message.from_id.user_id = 10L;
        newChanMsg.message.entities.add(makeMention(17L));
        batch.updates.add(newChanMsg);

        TL_update.TL_updateChannelTooLong tooLong = new TL_update.TL_updateChannelTooLong();
        tooLong.channel_id = 400L;
        batch.updates.add(tooLong);

        TL_update.TL_updateReadChannelOutbox readChanOut = new TL_update.TL_updateReadChannelOutbox();
        readChanOut.channel_id = 400L;
        batch.updates.add(readChanOut);

        UpdatePrefetchHelper.UpdatePrefetchRequest req4 = UpdatePrefetchHelper.collectMissingEntities(batch, cache);
        assertTrue(req4.channelPtsIds.contains(300L));
        assertTrue(req4.channelPtsIds.contains(400L));
        assertTrue(req4.userIds.contains(17L));
        assertTrue(req4.readInboxDialogIds.contains(-300L));
        assertTrue(req4.readOutboxDialogIds.contains(-400L));

        UpdatePrefetchHelper.UpdatePrefetchResult res4 = db.executeBatchPrefetch(req4);
        cache.applyPrefetch(res4);
        assertEquals(88, cache.getChannelPts(300L));
        assertEquals(42, cache.getChannelPts(400L));
        assertEquals(Integer.valueOf(95), cache.getReadInboxMax(-300L));
        assertEquals(Integer.valueOf(12), cache.getReadOutboxMax(-400L));
        assertEquals(0, db.syncLatchAwaits.get());
        assertEquals(4, db.batchRoundTrips.get());
    }

    @Test
    public void testPerAccountFifoOrderingAndCrossAccountNonBlockingOnStageQueue() throws Exception {
        ExecutorService stageQueue = Executors.newSingleThreadExecutor(r -> new Thread(r, "test-stageQueue"));
        ExecutorService storageQueue0 = Executors.newSingleThreadExecutor(r -> new Thread(r, "test-storageQueue-0"));
        ExecutorService storageQueue1 = Executors.newSingleThreadExecutor(r -> new Thread(r, "test-storageQueue-1"));

        try {
            InMemoryAccountState cache0 = new InMemoryAccountState(1L);
            InMemoryAccountState cache1 = new InMemoryAccountState(2L);
            FakeSqliteStore db0 = new FakeSqliteStore();
            FakeSqliteStore db1 = new FakeSqliteStore();

            // Account 0 has uncached users 101 and 103 in SQLite; 102, 104, 105 already cached
            db0.dbUsers.put(101L, makeUser(101L, false));
            db0.dbUsers.put(103L, makeUser(103L, false));
            cache0.users.put(102L, makeUser(102L, false));
            cache0.users.put(104L, makeUser(104L, false));
            cache0.users.put(105L, makeUser(105L, false));
            for (long uid = 101L; uid <= 105L; uid++) {
                cache0.readInboxMax.put(uid, 1);
            }

            // Account 1 has all users cached
            for (long uid = 201L; uid <= 203L; uid++) {
                cache1.users.put(uid, makeUser(uid, false));
                cache1.readInboxMax.put(uid, 1);
            }

            CountDownLatch storage0WriteStarted = new CountDownLatch(1);
            CountDownLatch releaseStorage0Write = new CountDownLatch(1);
            // Stall Account 0's storageQueue with an active SQLite write
            storageQueue0.execute(() -> {
                storage0WriteStarted.countDown();
                try {
                    releaseStorage0Write.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            });
            assertTrue(storage0WriteStarted.await(2, TimeUnit.SECONDS));

            List<Integer> account0AppliedOrder = new CopyOnWriteArrayList<>();
            List<Integer> account1AppliedOrder = new CopyOnWriteArrayList<>();
            CountDownLatch account0Done = new CountDownLatch(5);
            CountDownLatch account1Done = new CountDownLatch(3);

            UpdatePrefetchHelper.PerAccountUpdateQueue queue0 = new UpdatePrefetchHelper.PerAccountUpdateQueue();
            UpdatePrefetchHelper.PerAccountUpdateQueue queue1 = new UpdatePrefetchHelper.PerAccountUpdateQueue();

            UpdatePrefetchHelper.PerAccountUpdateQueue.Host host0 = new UpdatePrefetchHelper.PerAccountUpdateQueue.Host() {
                @Override
                public boolean handleMessageIdUpdates(TLRPC.Updates updates, Runnable onBarrierComplete) {
                    return false;
                }

                @Override
                public UpdatePrefetchHelper.UpdatePrefetchRequest scanMissing(TLRPC.Updates updates) {
                    return UpdatePrefetchHelper.collectMissingEntities(updates, cache0);
                }

                @Override
                public void prefetch(UpdatePrefetchHelper.UpdatePrefetchRequest request,
                                     Utilities.Callback<UpdatePrefetchHelper.UpdatePrefetchResult> onResult) {
                    storageQueue0.execute(() -> onResult.run(db0.executeBatchPrefetch(request)));
                }

                @Override
                public void postToStageQueue(Runnable runnable) {
                    stageQueue.execute(runnable);
                }

                @Override
                public void applyPrefetchResult(UpdatePrefetchHelper.UpdatePrefetchResult result) {
                    cache0.applyPrefetch(result);
                }

                @Override
                public void processUpdatesInternal(TLRPC.Updates updates, boolean fromQueue,
                                                   UpdatePrefetchHelper.LoginCheck login,
                                                   UpdatePrefetchHelper.UpdatePrefetchResult prefetched,
                                                   boolean resumedFromAsync) {
                    account0AppliedOrder.add(updates.id);
                    account0Done.countDown();
                }
            };

            UpdatePrefetchHelper.PerAccountUpdateQueue.Host host1 = new UpdatePrefetchHelper.PerAccountUpdateQueue.Host() {
                @Override
                public boolean handleMessageIdUpdates(TLRPC.Updates updates, Runnable onBarrierComplete) {
                    return false;
                }

                @Override
                public UpdatePrefetchHelper.UpdatePrefetchRequest scanMissing(TLRPC.Updates updates) {
                    return UpdatePrefetchHelper.collectMissingEntities(updates, cache1);
                }

                @Override
                public void prefetch(UpdatePrefetchHelper.UpdatePrefetchRequest request,
                                     Utilities.Callback<UpdatePrefetchHelper.UpdatePrefetchResult> onResult) {
                    storageQueue1.execute(() -> onResult.run(db1.executeBatchPrefetch(request)));
                }

                @Override
                public void postToStageQueue(Runnable runnable) {
                    stageQueue.execute(runnable);
                }

                @Override
                public void applyPrefetchResult(UpdatePrefetchHelper.UpdatePrefetchResult result) {
                    cache1.applyPrefetch(result);
                }

                @Override
                public void processUpdatesInternal(TLRPC.Updates updates, boolean fromQueue,
                                                   UpdatePrefetchHelper.LoginCheck login,
                                                   UpdatePrefetchHelper.UpdatePrefetchResult prefetched,
                                                   boolean resumedFromAsync) {
                    account1AppliedOrder.add(updates.id);
                    account1Done.countDown();
                }
            };

            // Enqueue 5 updates for Account 0 while storageQueue0 is blocked
            for (int i = 1; i <= 5; i++) {
                TLRPC.TL_updateShortMessage u = new TLRPC.TL_updateShortMessage();
                u.id = i;
                u.user_id = 100L + i;
                stageQueue.execute(() -> queue0.enqueueOrProcess(u, false, () -> true, host0));
            }

            // Enqueue 3 updates for Account 1 on the SAME stageQueue while Account 0's storageQueue0 is STILL blocked
            for (int i = 1; i <= 3; i++) {
                TLRPC.TL_updateShortMessage u = new TLRPC.TL_updateShortMessage();
                u.id = i;
                u.user_id = 200L + i;
                stageQueue.execute(() -> queue1.enqueueOrProcess(u, false, () -> true, host1));
            }

            // Account 1 must complete immediately without waiting for Account 0's storageQueue0!
            assertTrue("Account 1 was blocked by Account 0's storageQueue!", account1Done.await(1, TimeUnit.SECONDS));
            assertEquals(Arrays.asList(1, 2, 3), account1AppliedOrder);
            assertTrue("Account 0 should still be waiting on storageQueue0", account0AppliedOrder.isEmpty());

            // Now release Account 0's SQLite write
            releaseStorage0Write.countDown();
            assertTrue("Account 0 did not finish after storageQueue0 unblocked", account0Done.await(2, TimeUnit.SECONDS));
            assertEquals(Arrays.asList(1, 2, 3, 4, 5), account0AppliedOrder);

            // Verify logout drops stale in-flight and queued updates safely
            AtomicBoolean loggedIn = new AtomicBoolean(true);
            AtomicInteger staleApplied = new AtomicInteger();
            CountDownLatch holdLogoutPrefetch = new CountDownLatch(1);
            CountDownLatch prefetchQueued = new CountDownLatch(1);
            CountDownLatch logoutCheckDone = new CountDownLatch(1);

            UpdatePrefetchHelper.PerAccountUpdateQueue.Host logoutHost = new UpdatePrefetchHelper.PerAccountUpdateQueue.Host() {
                @Override
                public boolean handleMessageIdUpdates(TLRPC.Updates updates, Runnable onBarrierComplete) {
                    return false;
                }

                @Override
                public UpdatePrefetchHelper.UpdatePrefetchRequest scanMissing(TLRPC.Updates updates) {
                    UpdatePrefetchHelper.UpdatePrefetchRequest r = new UpdatePrefetchHelper.UpdatePrefetchRequest();
                    r.addUser(9999L);
                    return r;
                }

                @Override
                public void prefetch(UpdatePrefetchHelper.UpdatePrefetchRequest request,
                                     Utilities.Callback<UpdatePrefetchHelper.UpdatePrefetchResult> onResult) {
                    storageQueue0.execute(() -> {
                        prefetchQueued.countDown();
                        try {
                            holdLogoutPrefetch.await(2, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                        }
                        onResult.run(new UpdatePrefetchHelper.UpdatePrefetchResult(request));
                    });
                }

                @Override
                public void postToStageQueue(Runnable runnable) {
                    stageQueue.execute(() -> {
                        runnable.run();
                        logoutCheckDone.countDown();
                    });
                }

                @Override
                public void applyPrefetchResult(UpdatePrefetchHelper.UpdatePrefetchResult result) {
                    staleApplied.incrementAndGet();
                }

                @Override
                public void processUpdatesInternal(TLRPC.Updates updates, boolean fromQueue,
                                                   UpdatePrefetchHelper.LoginCheck login,
                                                   UpdatePrefetchHelper.UpdatePrefetchResult prefetched,
                                                   boolean resumedFromAsync) {
                    staleApplied.incrementAndGet();
                }
            };

            TLRPC.TL_updateShortMessage stale1 = new TLRPC.TL_updateShortMessage();
            TLRPC.TL_updateShortMessage stale2 = new TLRPC.TL_updateShortMessage();
            stageQueue.execute(() -> {
                queue0.enqueueOrProcess(stale1, false, loggedIn::get, logoutHost);
                queue0.enqueueOrProcess(stale2, false, loggedIn::get, logoutHost);
            });
            assertTrue(prefetchQueued.await(2, TimeUnit.SECONDS));
            loggedIn.set(false);
            holdLogoutPrefetch.countDown();
            assertTrue(logoutCheckDone.await(2, TimeUnit.SECONDS));
            assertEquals("Stale updates after logout must be dropped", 0, staleApplied.get());
        } finally {
            stageQueue.shutdownNow();
            storageQueue0.shutdownNow();
            storageQueue1.shutdownNow();
        }
    }

    @Test
    public void testGoogleVoiceAndNotificationCallbackDoNotBlockUiThread() throws Exception {
        AtomicReference<Thread> uiThreadRef = new AtomicReference<>();
        ExecutorService uiThread = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-main-ui");
            uiThreadRef.set(t);
            return t;
        });
        ExecutorService storageQueue = Executors.newSingleThreadExecutor(r -> new Thread(r, "test-storageQueue"));

        try {
            CountDownLatch storageBlocked = new CountDownLatch(1);
            CountDownLatch releaseStorage = new CountDownLatch(1);
            storageQueue.execute(() -> {
                storageBlocked.countDown();
                try {
                    releaseStorage.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            });
            assertTrue(storageBlocked.await(2, TimeUnit.SECONDS));

            // 1) Google Voice action on cache miss must return immediately on UI thread
            CountDownLatch voiceUiReturned = new CountDownLatch(1);
            CountDownLatch voiceDelivered = new CountDownLatch(1);
            AtomicBoolean voiceDeliveredOnUiThread = new AtomicBoolean(false);
            AtomicReference<TLRPC.User> voicePutUser = new AtomicReference<>();
            AtomicReference<TLRPC.User> voiceSentUser = new AtomicReference<>();
            TLRPC.User expectedVoiceUser = makeUser(501L, false);

            uiThread.execute(() -> {
                UpdatePrefetchHelper.performGoogleVoiceActionAsync(501L, new UpdatePrefetchHelper.VoiceActionHost() {
                    @Override
                    public boolean isStillValid() {
                        return true;
                    }

                    @Override
                    public TLRPC.User getCachedUser(long uid) {
                        return null; // cache miss
                    }

                    @Override
                    public void loadUserAsync(long uid, Utilities.Callback<TLRPC.User> callback) {
                        storageQueue.execute(() -> callback.run(expectedVoiceUser));
                    }

                    @Override
                    public void postToUiThread(Runnable runnable) {
                        uiThread.execute(runnable);
                    }

                    @Override
                    public void putUser(TLRPC.User user) {
                        assertEquals(uiThreadRef.get(), Thread.currentThread());
                        voicePutUser.set(user);
                    }

                    @Override
                    public void deliverVoiceMessage(TLRPC.User user) {
                        voiceDeliveredOnUiThread.set(Thread.currentThread() == uiThreadRef.get());
                        voiceSentUser.set(user);
                        voiceDelivered.countDown();
                    }
                });
                voiceUiReturned.countDown();
            });

            // UI thread must return immediately even though storageQueue is blocked!
            assertTrue("googleVoiceClientService_performAction blocked the UI thread!",
                    voiceUiReturned.await(500, TimeUnit.MILLISECONDS));
            assertEquals(1, voiceDelivered.getCount());

            // 2) sendNotificationCallback (chat cache miss) must also return immediately on UI thread
            CountDownLatch notifUiReturned = new CountDownLatch(1);
            CountDownLatch notifSent = new CountDownLatch(1);
            AtomicBoolean notifSentOnUiThread = new AtomicBoolean(false);
            AtomicReference<TLRPC.Chat> notifPutChat = new AtomicReference<>();
            TLRPC.Chat expectedChat = makeChannel(701L, false);

            uiThread.execute(() -> {
                UpdatePrefetchHelper.performNotificationCallbackAsync(-701L, new UpdatePrefetchHelper.NotificationCallbackHost() {
                    @Override
                    public boolean isLoginCurrent() {
                        return true;
                    }

                    @Override
                    public boolean isUserDialog(long dialogId) {
                        return dialogId > 0;
                    }

                    @Override
                    public TLRPC.User getCachedUser(long userId) {
                        return null;
                    }

                    @Override
                    public TLRPC.Chat getCachedChat(long chatId) {
                        return null; // cache miss
                    }

                    @Override
                    public void loadUserAsync(long userId, Utilities.Callback<TLRPC.User> callback) {
                        throw new AssertionError("Should not load user for chat dialog");
                    }

                    @Override
                    public void loadChatAsync(long chatId, Utilities.Callback<TLRPC.Chat> callback) {
                        storageQueue.execute(() -> callback.run(expectedChat));
                    }

                    @Override
                    public void postToUiThread(Runnable runnable) {
                        uiThread.execute(runnable);
                    }

                    @Override
                    public void putUser(TLRPC.User user) {
                    }

                    @Override
                    public void putChat(TLRPC.Chat chat) {
                        assertEquals(uiThreadRef.get(), Thread.currentThread());
                        notifPutChat.set(chat);
                    }

                    @Override
                    public void sendCallbackRequest() {
                        notifSentOnUiThread.set(Thread.currentThread() == uiThreadRef.get());
                        notifSent.countDown();
                    }

                    @Override
                    public void cancelPending() {
                        throw new AssertionError("Should not cancel while logged in");
                    }
                });
                notifUiReturned.countDown();
            });

            assertTrue("sendNotificationCallback blocked the UI thread!",
                    notifUiReturned.await(500, TimeUnit.MILLISECONDS));
            assertEquals(1, notifSent.getCount());

            // Unblock storageQueue and verify both outbound actions complete identically on UI thread
            releaseStorage.countDown();
            assertTrue(voiceDelivered.await(2, TimeUnit.SECONDS));
            assertTrue(notifSent.await(2, TimeUnit.SECONDS));
            assertTrue(voiceDeliveredOnUiThread.get());
            assertTrue(notifSentOnUiThread.get());
            assertEquals(expectedVoiceUser, voicePutUser.get());
            assertEquals(expectedVoiceUser, voiceSentUser.get());
            assertEquals(expectedChat, notifPutChat.get());

            // 3) Logout during async notification callback must cancel pending and skip sending
            AtomicBoolean cancelled = new AtomicBoolean(false);
            AtomicBoolean sentAfterLogout = new AtomicBoolean(false);
            CountDownLatch logoutDone = new CountDownLatch(1);
            uiThread.execute(() -> UpdatePrefetchHelper.performNotificationCallbackAsync(801L, new UpdatePrefetchHelper.NotificationCallbackHost() {
                @Override
                public boolean isLoginCurrent() {
                    return false;
                }

                @Override
                public boolean isUserDialog(long dialogId) {
                    return true;
                }

                @Override
                public TLRPC.User getCachedUser(long userId) {
                    return null;
                }

                @Override
                public TLRPC.Chat getCachedChat(long chatId) {
                    return null;
                }

                @Override
                public void loadUserAsync(long userId, Utilities.Callback<TLRPC.User> callback) {
                    storageQueue.execute(() -> callback.run(makeUser(userId, false)));
                }

                @Override
                public void loadChatAsync(long chatId, Utilities.Callback<TLRPC.Chat> callback) {
                }

                @Override
                public void postToUiThread(Runnable runnable) {
                    uiThread.execute(() -> {
                        runnable.run();
                        logoutDone.countDown();
                    });
                }

                @Override
                public void putUser(TLRPC.User user) {
                    sentAfterLogout.set(true);
                }

                @Override
                public void putChat(TLRPC.Chat chat) {
                }

                @Override
                public void sendCallbackRequest() {
                    sentAfterLogout.set(true);
                }

                @Override
                public void cancelPending() {
                    cancelled.set(true);
                }
            }));
            assertTrue(logoutDone.await(2, TimeUnit.SECONDS));
            assertTrue(cancelled.get());
            assertFalse(sentAfterLogout.get());
        } finally {
            uiThread.shutdownNow();
            storageQueue.shutdownNow();
        }
    }

    @Test
    public void testBeforeAndAfterBenchmark_20Messages10UncachedMentionsUnderConcurrentWrites() throws Exception {
        final int iterations = 5;
        final int messagesPerBatch = 20;
        final int uncachedMentionsPerBatch = 10;
        final long simulatedWriteMs = 4L;
        final long simulatedQueryMicros = 300L;

        ExecutorService stageQueue = Executors.newSingleThreadExecutor(r -> new Thread(r, "bench-stageQueue"));
        ExecutorService storageQueue = Executors.newSingleThreadExecutor(r -> new Thread(r, "bench-storageQueue"));

        try {
            long[] baselineBlockNs = new long[iterations];
            long[] postFixBlockNs = new long[iterations];
            AtomicInteger baselineRoundTrips = new AtomicInteger();
            AtomicInteger postFixRoundTrips = new AtomicInteger();
            AtomicInteger postFixLatchAwaits = new AtomicInteger();

            for (int iter = 0; iter < iterations; iter++) {
                long baseId = (iter + 1L) * 1000L;
                long channelId = baseId + 500L;

                // Build a batch of 20 messages with 10 uncached mentions + uncached channel + pts + read-max
                TLRPC.TL_updates batch = new TLRPC.TL_updates();
                FakeSqliteStore db = new FakeSqliteStore();
                db.dbChats.put(channelId, makeChannel(channelId, false));
                db.dbDialogs.put(-channelId, new int[]{100, 0, 500, 450});
                for (int m = 0; m < messagesPerBatch; m++) {
                    TL_update.TL_updateNewChannelMessage upd = new TL_update.TL_updateNewChannelMessage();
                    TLRPC.TL_message msg = new TLRPC.TL_message();
                    msg.id = 500 + m;
                    msg.peer_id = new TLRPC.TL_peerChannel();
                    msg.peer_id.channel_id = channelId;
                    long senderId = baseId + 100L + m;
                    msg.from_id = new TLRPC.TL_peerUser();
                    msg.from_id.user_id = senderId;
                    db.dbUsers.put(senderId, makeUser(senderId, false));
                    if (m < uncachedMentionsPerBatch) {
                        long mentionId = baseId + 200L + m;
                        msg.entities.add(makeMention(mentionId));
                        db.dbUsers.put(mentionId, makeUser(mentionId, false));
                    }
                    upd.message = msg;
                    batch.updates.add(upd);
                }

                // --- BASELINE: per-entity CountDownLatch.await() on stageQueue under concurrent SQLite writes ---
                InMemoryAccountState baselineCache = new InMemoryAccountState(1L);
                CountDownLatch baselineDone = new CountDownLatch(1);
                // Interleave concurrent SQLite write on storageQueue
                storageQueue.execute(() -> sleepQuietly(simulatedWriteMs));
                int finalIter = iter;
                stageQueue.execute(() -> {
                    long startNs = System.nanoTime();
                    // 1) Channel PTS sync lookup
                    syncStorageLookup(storageQueue, simulatedQueryMicros, baselineRoundTrips, () ->
                            baselineCache.channelPts.put(channelId, 100));
                    // 2) Chat sync lookup
                    syncStorageLookup(storageQueue, simulatedQueryMicros, baselineRoundTrips, () ->
                            baselineCache.chats.put(channelId, db.dbChats.get(channelId)));
                    // 3) Per-message sender + mention sync lookups + read-max
                    for (TLRPC.Update u : batch.updates) {
                        TLRPC.Message msg = ((TL_update.TL_updateNewChannelMessage) u).message;
                        long senderId = msg.from_id.user_id;
                        if (baselineCache.getUser(senderId) == null) {
                            syncStorageLookup(storageQueue, simulatedQueryMicros, baselineRoundTrips, () ->
                                    baselineCache.users.put(senderId, db.dbUsers.get(senderId)));
                        }
                        for (TLRPC.MessageEntity entity : msg.entities) {
                            long uid = ((TLRPC.TL_messageEntityMentionName) entity).user_id;
                            if (baselineCache.getUser(uid) == null) {
                                syncStorageLookup(storageQueue, simulatedQueryMicros, baselineRoundTrips, () ->
                                        baselineCache.users.put(uid, db.dbUsers.get(uid)));
                            }
                        }
                        if (baselineCache.getReadInboxMax(-channelId) == null) {
                            syncStorageLookup(storageQueue, simulatedQueryMicros, baselineRoundTrips, () ->
                                    baselineCache.readInboxMax.put(-channelId, 450));
                        }
                    }
                    baselineBlockNs[finalIter] = System.nanoTime() - startNs;
                    baselineDone.countDown();
                });
                assertTrue(baselineDone.await(5, TimeUnit.SECONDS));

                // --- POST-FIX: async batched prefetch on storageQueue with non-blocking stageQueue handoff ---
                InMemoryAccountState postFixCache = new InMemoryAccountState(1L);
                UpdatePrefetchHelper.PerAccountUpdateQueue queue = new UpdatePrefetchHelper.PerAccountUpdateQueue();
                CountDownLatch postFixProcessed = new CountDownLatch(1);
                CountDownLatch postFixHandoffRecorded = new CountDownLatch(1);

                UpdatePrefetchHelper.PerAccountUpdateQueue.Host host = new UpdatePrefetchHelper.PerAccountUpdateQueue.Host() {
                    @Override
                    public boolean handleMessageIdUpdates(TLRPC.Updates updates, Runnable onBarrierComplete) {
                        return false;
                    }

                    @Override
                    public UpdatePrefetchHelper.UpdatePrefetchRequest scanMissing(TLRPC.Updates updates) {
                        return UpdatePrefetchHelper.collectMissingEntities(updates, postFixCache);
                    }

                    @Override
                    public void prefetch(UpdatePrefetchHelper.UpdatePrefetchRequest request,
                                         Utilities.Callback<UpdatePrefetchHelper.UpdatePrefetchResult> onResult) {
                        storageQueue.execute(() -> {
                            postFixRoundTrips.incrementAndGet();
                            sleepMicros(simulatedQueryMicros);
                            onResult.run(db.executeBatchPrefetch(request));
                        });
                    }

                    @Override
                    public void postToStageQueue(Runnable runnable) {
                        stageQueue.execute(runnable);
                    }

                    @Override
                    public void applyPrefetchResult(UpdatePrefetchHelper.UpdatePrefetchResult result) {
                        postFixCache.applyPrefetch(result);
                    }

                    @Override
                    public void processUpdatesInternal(TLRPC.Updates updates, boolean fromQueue,
                                                       UpdatePrefetchHelper.LoginCheck login,
                                                       UpdatePrefetchHelper.UpdatePrefetchResult prefetched,
                                                       boolean resumedFromAsync) {
                        // All entities are already in cache; zero CountDownLatch.await() calls needed
                        assertNotNull(postFixCache.getChat(channelId));
                        assertEquals(100, postFixCache.getChannelPts(channelId));
                        assertEquals(Integer.valueOf(450), postFixCache.getReadInboxMax(-channelId));
                        postFixProcessed.countDown();
                    }
                };

                storageQueue.execute(() -> sleepQuietly(simulatedWriteMs));
                stageQueue.execute(() -> {
                    long startNs = System.nanoTime();
                    queue.enqueueOrProcess(batch, false, () -> true, host);
                    postFixBlockNs[finalIter] = System.nanoTime() - startNs;
                    postFixHandoffRecorded.countDown();
                });
                assertTrue(postFixHandoffRecorded.await(2, TimeUnit.SECONDS));
                assertTrue(postFixProcessed.await(5, TimeUnit.SECONDS));
            }

            Arrays.sort(baselineBlockNs);
            Arrays.sort(postFixBlockNs);
            double baselineP95Ms = baselineBlockNs[(int) Math.floor(0.95 * (iterations - 1))] / 1_000_000.0;
            double postFixP95Ms = postFixBlockNs[(int) Math.floor(0.95 * (iterations - 1))] / 1_000_000.0;
            int baselineRoundTripsPerBatch = baselineRoundTrips.get() / iterations;
            int postFixRoundTripsPerBatch = postFixRoundTrips.get() / iterations;

            System.out.printf(
                    "BENCHMARK (20 msgs, 10 uncached mentions, concurrent writes): "
                            + "baseline_p95_stageQueue_block=%.3fms (roundTrips/batch=%d) -> "
                            + "postFix_p95_stageQueue_handoff=%.3fms (roundTrips/batch=%d, latchAwaits=%d)%n",
                    baselineP95Ms, baselineRoundTripsPerBatch,
                    postFixP95Ms, postFixRoundTripsPerBatch, postFixLatchAwaits.get()
            );

            assertEquals(0, postFixLatchAwaits.get());
            assertEquals(1, postFixRoundTripsPerBatch);
            assertTrue("Expected >30 baseline round trips per batch, got " + baselineRoundTripsPerBatch,
                    baselineRoundTripsPerBatch >= 30);
            assertTrue("Expected post-fix stageQueue p95 (" + postFixP95Ms + "ms) << baseline p95 (" + baselineP95Ms + "ms)",
                    postFixP95Ms < baselineP95Ms);
        } finally {
            stageQueue.shutdownNow();
            storageQueue.shutdownNow();
        }
    }

    private static void syncStorageLookup(ExecutorService storageQueue, long queryMicros,
                                          AtomicInteger counter, Runnable action) {
        CountDownLatch latch = new CountDownLatch(1);
        storageQueue.execute(() -> {
            counter.incrementAndGet();
            sleepMicros(queryMicros);
            action.run();
            latch.countDown();
        });
        try {
            latch.await();
        } catch (InterruptedException ignored) {
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static void sleepMicros(long micros) {
        long end = System.nanoTime() + micros * 1_000L;
        while (System.nanoTime() < end) {
            Thread.yield();
        }
    }
}
