package org.telegram.messenger;

import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;

/**
 * Coordinates asynchronous batched prefetching of users, chats, channel PTS, and dialog read-max
 * values for {@link MessagesController#processUpdates(TLRPC.Updates, boolean)}, enforces strict
 * per-account FIFO update ordering on {@link Utilities#stageQueue}, and provides non-blocking
 * UI-thread peer lookup helpers for voice actions and notification callbacks.
 */
final class UpdatePrefetchHelper {

    private UpdatePrefetchHelper() {
    }

    static final class UpdatePrefetchRequest {
        final LinkedHashSet<Long> userIds = new LinkedHashSet<>();
        final LinkedHashSet<Long> chatIds = new LinkedHashSet<>();
        final LinkedHashSet<Long> channelPtsIds = new LinkedHashSet<>();
        final LinkedHashSet<Long> readInboxDialogIds = new LinkedHashSet<>();
        final LinkedHashSet<Long> readOutboxDialogIds = new LinkedHashSet<>();

        void addUser(long userId) {
            if (userId > 0) {
                userIds.add(userId);
            }
        }

        void addChat(long chatId) {
            if (chatId != 0) {
                chatIds.add(chatId);
            }
        }

        void addChannelPts(long channelId) {
            if (channelId != 0) {
                channelPtsIds.add(channelId);
            }
        }

        void addReadInbox(long dialogId) {
            if (dialogId != 0) {
                readInboxDialogIds.add(dialogId);
            }
        }

        void addReadOutbox(long dialogId) {
            if (dialogId != 0) {
                readOutboxDialogIds.add(dialogId);
            }
        }

        boolean isEmpty() {
            return userIds.isEmpty()
                    && chatIds.isEmpty()
                    && channelPtsIds.isEmpty()
                    && readInboxDialogIds.isEmpty()
                    && readOutboxDialogIds.isEmpty();
        }

        boolean hasDialogQueries() {
            return !channelPtsIds.isEmpty()
                    || !readInboxDialogIds.isEmpty()
                    || !readOutboxDialogIds.isEmpty();
        }
    }

    static final class UpdatePrefetchResult {
        final ArrayList<TLRPC.User> users = new ArrayList<>();
        final ArrayList<TLRPC.Chat> chats = new ArrayList<>();
        final HashMap<Long, Integer> channelPts = new HashMap<>();
        final HashMap<Long, Integer> readInboxMax = new HashMap<>();
        final HashMap<Long, Integer> readOutboxMax = new HashMap<>();

        final HashSet<Long> requestedUserIds;
        final HashSet<Long> requestedChatIds;
        final HashSet<Long> requestedChannelPtsIds;
        final HashSet<Long> requestedReadInboxDialogIds;
        final HashSet<Long> requestedReadOutboxDialogIds;

        UpdatePrefetchResult(UpdatePrefetchRequest request) {
            this.requestedUserIds = new HashSet<>(request.userIds);
            this.requestedChatIds = new HashSet<>(request.chatIds);
            this.requestedChannelPtsIds = new HashSet<>(request.channelPtsIds);
            this.requestedReadInboxDialogIds = new HashSet<>(request.readInboxDialogIds);
            this.requestedReadOutboxDialogIds = new HashSet<>(request.readOutboxDialogIds);
        }

        boolean wasUserRequested(long userId) {
            return requestedUserIds.contains(userId);
        }

        boolean wasChatRequested(long chatId) {
            return requestedChatIds.contains(chatId);
        }

        boolean wasChannelPtsRequested(long channelId) {
            return requestedChannelPtsIds.contains(channelId);
        }
    }

    interface CacheLookup {
        TLRPC.User getUser(long userId);
        TLRPC.Chat getChat(long chatId);
        int getChannelPts(long channelId);
        Integer getReadInboxMax(long dialogId);
        Integer getReadOutboxMax(long dialogId);
        long getClientUserId();
        boolean isSendAsPeerOut(long dialogId, long fromId);
        int getUpdateType(TLRPC.Update update);
        long getUpdateChannelId(TLRPC.Update update);
    }

    interface LoginCheck {
        boolean isCurrent();
    }

    static String joinLongs(Collection<Long> ids) {
        StringBuilder sb = new StringBuilder(ids.size() * 12);
        boolean first = true;
        for (Long id : ids) {
            if (id == null) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            sb.append(id.longValue());
            first = false;
        }
        return sb.toString();
    }

    /**
     * Builds a single batched SQLite query over {@code dialogs} to fetch {@code pts},
     * {@code outbox_max}, {@code last_mid}, and {@code inbox_max} for all requested channel PTS
     * and dialog read-max IDs. Returns {@code null} if no dialog rows are needed.
     */
    static String buildDialogsPrefetchQuery(UpdatePrefetchRequest request) {
        if (request == null || !request.hasDialogQueries()) {
            return null;
        }
        LinkedHashSet<Long> dialogIds = new LinkedHashSet<>();
        for (Long channelId : request.channelPtsIds) {
            if (channelId != null && channelId != 0) {
                dialogIds.add(-channelId);
            }
        }
        for (Long did : request.readInboxDialogIds) {
            if (did != null && did != 0) {
                dialogIds.add(did);
            }
        }
        for (Long did : request.readOutboxDialogIds) {
            if (did != null && did != 0) {
                dialogIds.add(did);
            }
        }
        if (dialogIds.isEmpty()) {
            return null;
        }
        return "SELECT did, pts, outbox_max, last_mid, inbox_max FROM dialogs WHERE did IN (" + joinLongs(dialogIds) + ")";
    }

    static void applyDialogRow(UpdatePrefetchRequest request, UpdatePrefetchResult result,
                               long did, int pts, int outboxMax, int lastMid, int inboxMax) {
        if (did < 0 && request.channelPtsIds.contains(-did) && pts != 0) {
            result.channelPts.put(-did, pts);
        }
        if (request.readOutboxDialogIds.contains(did)) {
            result.readOutboxMax.put(did, outboxMax);
        }
        if (request.readInboxDialogIds.contains(did)) {
            result.readInboxMax.put(did, inboxMax > lastMid ? 0 : inboxMax);
        }
    }

    static void fillMissingDialogDefaults(UpdatePrefetchRequest request, UpdatePrefetchResult result) {
        for (Long did : request.readOutboxDialogIds) {
            if (!result.readOutboxMax.containsKey(did)) {
                result.readOutboxMax.put(did, 0);
            }
        }
        for (Long did : request.readInboxDialogIds) {
            if (!result.readInboxMax.containsKey(did)) {
                result.readInboxMax.put(did, 0);
            }
        }
    }

    static UpdatePrefetchRequest collectMissingEntities(TLRPC.Updates updates, CacheLookup cache) {
        UpdatePrefetchRequest request = new UpdatePrefetchRequest();
        if (updates == null || cache == null) {
            return request;
        }
        if (updates instanceof TLRPC.TL_updateShort) {
            scanUpdate(updates.update, null, null, cache, request);
        } else if (updates instanceof TLRPC.TL_updateShortChatMessage || updates instanceof TLRPC.TL_updateShortMessage) {
            scanShortMessage(updates, cache, request);
        } else if (updates instanceof TLRPC.TL_updatesCombined || updates instanceof TLRPC.TL_updates) {
            scanUpdatesBatch(updates, cache, request);
        }
        return request;
    }

    private static void scanShortMessage(TLRPC.Updates updates, CacheLookup cache, UpdatePrefetchRequest request) {
        boolean isChat = updates instanceof TLRPC.TL_updateShortChatMessage;
        long userId = isChat ? updates.from_id : updates.user_id;
        TLRPC.User user = cache.getUser(userId);
        if (user == null || user.min) {
            request.addUser(userId);
        }

        if (updates.fwd_from != null && updates.fwd_from.from_id != null) {
            if (updates.fwd_from.from_id instanceof TLRPC.TL_peerUser) {
                long fwdUid = updates.fwd_from.from_id.user_id;
                if (cache.getUser(fwdUid) == null) {
                    request.addUser(fwdUid);
                }
            } else if (updates.fwd_from.from_id instanceof TLRPC.TL_peerChannel) {
                long fwdCid = updates.fwd_from.from_id.channel_id;
                if (cache.getChat(fwdCid) == null) {
                    request.addChat(fwdCid);
                }
            } else if (updates.fwd_from.from_id instanceof TLRPC.TL_peerChat) {
                long fwdCid = updates.fwd_from.from_id.chat_id;
                if (cache.getChat(fwdCid) == null) {
                    request.addChat(fwdCid);
                }
            }
        }

        if (updates.via_bot_id != 0 && cache.getUser(updates.via_bot_id) == null) {
            request.addUser(updates.via_bot_id);
        }

        if (isChat && updates.chat_id != 0 && cache.getChat(updates.chat_id) == null) {
            request.addChat(updates.chat_id);
        }

        if (updates.entities != null && !updates.entities.isEmpty()) {
            for (int a = 0, size = updates.entities.size(); a < size; a++) {
                TLRPC.MessageEntity entity = updates.entities.get(a);
                if (entity instanceof TLRPC.TL_messageEntityMentionName) {
                    long uid = ((TLRPC.TL_messageEntityMentionName) entity).user_id;
                    TLRPC.User entityUser = cache.getUser(uid);
                    if (entityUser == null || entityUser.min) {
                        request.addUser(uid);
                    }
                }
            }
        }

        long dialogId = isChat ? -updates.chat_id : userId;
        if (dialogId != 0) {
            if (updates.out) {
                if (cache.getReadOutboxMax(dialogId) == null) {
                    request.addReadOutbox(dialogId);
                }
            } else {
                if (cache.getReadInboxMax(dialogId) == null) {
                    request.addReadInbox(dialogId);
                }
            }
        }
    }

    private static void scanUpdatesBatch(TLRPC.Updates updates, CacheLookup cache, UpdatePrefetchRequest request) {
        HashMap<Long, TLRPC.User> payloadUsers = null;
        if (updates.users != null && !updates.users.isEmpty()) {
            payloadUsers = new HashMap<>(updates.users.size());
            for (int a = 0, size = updates.users.size(); a < size; a++) {
                TLRPC.User u = updates.users.get(a);
                if (u != null) {
                    payloadUsers.put(u.id, u);
                }
            }
        }
        HashMap<Long, TLRPC.Chat> payloadChats = null;
        if (updates.chats != null && !updates.chats.isEmpty()) {
            payloadChats = new HashMap<>(updates.chats.size());
            for (int a = 0, size = updates.chats.size(); a < size; a++) {
                TLRPC.Chat c = updates.chats.get(a);
                if (c != null) {
                    payloadChats.put(c.id, c);
                    if (c instanceof TLRPC.TL_channel && c.min) {
                        TLRPC.Chat existChat = cache.getChat(c.id);
                        if (existChat == null || existChat.min) {
                            request.addChat(c.id);
                        }
                    }
                }
            }
        }

        if (updates.updates == null) {
            return;
        }
        for (int a = 0, size = updates.updates.size(); a < size; a++) {
            TLRPC.Update update = updates.updates.get(a);
            if (update == null) {
                continue;
            }
            if (cache.getUpdateType(update) == 2) {
                long channelId = cache.getUpdateChannelId(update);
                if (channelId != 0 && cache.getChannelPts(channelId) == 0) {
                    request.addChannelPts(channelId);
                }
            }
            scanUpdate(update, payloadUsers, payloadChats, cache, request);
        }
    }

    private static void scanUpdate(TLRPC.Update baseUpdate,
                                   HashMap<Long, TLRPC.User> payloadUsers,
                                   HashMap<Long, TLRPC.Chat> payloadChats,
                                   CacheLookup cache,
                                   UpdatePrefetchRequest request) {
        if (baseUpdate == null) {
            return;
        }
        long clientUserId = cache.getClientUserId();
        if (baseUpdate instanceof TL_update.TL_updateNewMessage
                || baseUpdate instanceof TL_update.TL_updateNewChannelMessage
                || baseUpdate instanceof TL_update.TL_updateNewScheduledMessage) {
            TLRPC.Message message;
            boolean isChannel = false;
            boolean isScheduled = false;
            if (baseUpdate instanceof TL_update.TL_updateNewMessage) {
                message = ((TL_update.TL_updateNewMessage) baseUpdate).message;
            } else if (baseUpdate instanceof TL_update.TL_updateNewScheduledMessage) {
                message = ((TL_update.TL_updateNewScheduledMessage) baseUpdate).message;
                isScheduled = true;
            } else {
                message = ((TL_update.TL_updateNewChannelMessage) baseUpdate).message;
                isChannel = true;
            }
            if (message == null || message instanceof TLRPC.TL_messageEmpty) {
                return;
            }
            long chatId = 0;
            long peerUserId = 0;
            if (message.peer_id != null) {
                if (message.peer_id.channel_id != 0) {
                    chatId = message.peer_id.channel_id;
                } else if (message.peer_id.chat_id != 0) {
                    chatId = message.peer_id.chat_id;
                } else if (message.peer_id.user_id != 0) {
                    peerUserId = message.peer_id.user_id;
                }
            }
            if (chatId != 0) {
                TLRPC.Chat chat = payloadChats != null ? payloadChats.get(chatId) : null;
                if (chat == null || chat.min) {
                    chat = cache.getChat(chatId);
                }
                if (chat == null || chat.min) {
                    request.addChat(chatId);
                }
            }

            checkUserMissing(peerUserId, false, payloadUsers, cache, request);
            long fromUserId = message.from_id instanceof TLRPC.TL_peerUser ? message.from_id.user_id : 0;
            checkUserMissing(fromUserId, message.post, payloadUsers, cache, request);
            long fwdUserId = message.fwd_from != null && message.fwd_from.from_id instanceof TLRPC.TL_peerUser
                    ? message.fwd_from.from_id.user_id : 0;
            checkUserMissing(fwdUserId, false, payloadUsers, cache, request);

            if (message.entities != null) {
                for (int i = 0, count = message.entities.size(); i < count; i++) {
                    TLRPC.MessageEntity entity = message.entities.get(i);
                    if (entity instanceof TLRPC.TL_messageEntityMentionName) {
                        checkUserMissing(((TLRPC.TL_messageEntityMentionName) entity).user_id, false, payloadUsers, cache, request);
                    }
                }
            }

            if (!isScheduled) {
                long dialogId = getMessageDialogId(message);
                boolean isOut = message.out || (isChannel && fromUserId != 0 && fromUserId == clientUserId);
                checkReadMaxMissing(dialogId, isOut, cache, request);
            }
        } else if (baseUpdate instanceof TL_update.TL_updateReadHistoryInbox) {
            TL_update.TL_updateReadHistoryInbox update = (TL_update.TL_updateReadHistoryInbox) baseUpdate;
            long dialogId = getPeerDialogId(update.peer);
            if (dialogId != 0 && update.max_id > 0 && update.top_msg_id == 0 && (update.flags & 2) == 0) {
                checkReadMaxMissing(dialogId, false, cache, request);
            }
        } else if (baseUpdate instanceof TL_update.TL_updateReadHistoryOutbox) {
            TL_update.TL_updateReadHistoryOutbox update = (TL_update.TL_updateReadHistoryOutbox) baseUpdate;
            if (update.peer != null) {
                long dialogId = update.peer.chat_id != 0 ? -update.peer.chat_id : update.peer.user_id;
                checkReadMaxMissing(dialogId, true, cache, request);
            }
        } else if (baseUpdate instanceof TL_update.TL_updateChannelTooLong) {
            TL_update.TL_updateChannelTooLong update = (TL_update.TL_updateChannelTooLong) baseUpdate;
            if (update.channel_id != 0 && cache.getChannelPts(update.channel_id) == 0) {
                request.addChannelPts(update.channel_id);
                TLRPC.Chat chat = payloadChats != null ? payloadChats.get(update.channel_id) : null;
                if (chat == null || chat.min) {
                    chat = cache.getChat(update.channel_id);
                }
                if (chat == null || chat.min) {
                    request.addChat(update.channel_id);
                }
            }
        } else if (baseUpdate instanceof TL_update.TL_updateReadChannelInbox) {
            TL_update.TL_updateReadChannelInbox update = (TL_update.TL_updateReadChannelInbox) baseUpdate;
            checkReadMaxMissing(-update.channel_id, false, cache, request);
        } else if (baseUpdate instanceof TL_update.TL_updateReadChannelOutbox) {
            TL_update.TL_updateReadChannelOutbox update = (TL_update.TL_updateReadChannelOutbox) baseUpdate;
            checkReadMaxMissing(-update.channel_id, true, cache, request);
        } else if (baseUpdate instanceof TL_update.TL_updateEditChannelMessage
                || baseUpdate instanceof TL_update.TL_updateEditMessage) {
            TLRPC.Message message;
            if (baseUpdate instanceof TL_update.TL_updateEditChannelMessage) {
                message = ((TL_update.TL_updateEditChannelMessage) baseUpdate).message;
                if (message != null && message.peer_id != null && message.peer_id.channel_id != 0) {
                    long channelId = message.peer_id.channel_id;
                    TLRPC.Chat chat = payloadChats != null ? payloadChats.get(channelId) : null;
                    if (chat == null) {
                        chat = cache.getChat(channelId);
                    }
                    if (chat == null) {
                        request.addChat(channelId);
                    }
                }
            } else {
                message = ((TL_update.TL_updateEditMessage) baseUpdate).message;
            }
            if (message == null) {
                return;
            }
            if (message.entities != null) {
                for (int i = 0, count = message.entities.size(); i < count; i++) {
                    TLRPC.MessageEntity entity = message.entities.get(i);
                    if (entity instanceof TLRPC.TL_messageEntityMentionName) {
                        checkUserMissing(((TLRPC.TL_messageEntityMentionName) entity).user_id, false, payloadUsers, cache, request);
                    }
                }
            }
            long dialogId = getMessageDialogId(message);
            boolean isOut = message.out;
            if (!isOut) {
                long fromId = getPeerDialogId(message.from_id);
                if (fromId == clientUserId || cache.isSendAsPeerOut(dialogId, fromId)) {
                    isOut = true;
                }
            }
            checkReadMaxMissing(dialogId, isOut, cache, request);
        }
    }

    private static void checkUserMissing(long userId, boolean allowMin,
                                         HashMap<Long, TLRPC.User> payloadUsers,
                                         CacheLookup cache,
                                         UpdatePrefetchRequest request) {
        if (userId <= 0) {
            return;
        }
        TLRPC.User user = payloadUsers != null ? payloadUsers.get(userId) : null;
        if (user == null || (!allowMin && user.min)) {
            user = cache.getUser(userId);
        }
        if (user == null || (!allowMin && user.min)) {
            request.addUser(userId);
        }
    }

    private static void checkReadMaxMissing(long dialogId, boolean outbox, CacheLookup cache, UpdatePrefetchRequest request) {
        if (dialogId == 0) {
            return;
        }
        if (outbox) {
            if (cache.getReadOutboxMax(dialogId) == null) {
                request.addReadOutbox(dialogId);
            }
        } else {
            if (cache.getReadInboxMax(dialogId) == null) {
                request.addReadInbox(dialogId);
            }
        }
    }

    private static long getMessageDialogId(TLRPC.Message message) {
        if (message == null) {
            return 0;
        }
        if (message.dialog_id != 0) {
            return message.dialog_id;
        }
        return getPeerDialogId(message.peer_id);
    }

    private static long getPeerDialogId(TLRPC.Peer peer) {
        if (peer == null) {
            return 0;
        }
        if (peer.user_id != 0) {
            return peer.user_id;
        } else if (peer.chat_id != 0) {
            return -peer.chat_id;
        } else {
            return -peer.channel_id;
        }
    }

    /**
     * Per-account FIFO coordinator executed on {@link Utilities#stageQueue}. Ensures that while
     * one update for this account is waiting on an asynchronous {@code storageQueue} prefetch (or
     * {@code TL_updateMessageID} barrier), subsequent updates for the same account are buffered in
     * arrival order without blocking {@link Utilities#stageQueue} for other accounts.
     */
    static final class PerAccountUpdateQueue {

        interface Host {
            boolean handleMessageIdUpdates(TLRPC.Updates updates, Runnable onBarrierComplete);
            UpdatePrefetchRequest scanMissing(TLRPC.Updates updates);
            void prefetch(UpdatePrefetchRequest request, Utilities.Callback<UpdatePrefetchResult> onResult);
            void postToStageQueue(Runnable runnable);
            void applyPrefetchResult(UpdatePrefetchResult result);
            void processUpdatesInternal(TLRPC.Updates updates, boolean fromQueue, LoginCheck login,
                                        UpdatePrefetchResult prefetched, boolean resumedFromAsync);
        }

        private static final class PendingUpdate {
            final TLRPC.Updates updates;
            final boolean fromQueue;
            final LoginCheck login;

            PendingUpdate(TLRPC.Updates updates, boolean fromQueue, LoginCheck login) {
                this.updates = updates;
                this.fromQueue = fromQueue;
                this.login = login;
            }
        }

        private final ArrayDeque<PendingUpdate> pending = new ArrayDeque<>();
        private boolean inFlight;

        void enqueueOrProcess(TLRPC.Updates updates, boolean fromQueue, LoginCheck login, Host host) {
            if (inFlight) {
                pending.addLast(new PendingUpdate(updates, fromQueue, login));
                return;
            }
            dispatchNow(updates, fromQueue, login, host, false);
        }

        private void dispatchNow(TLRPC.Updates updates, boolean fromQueue, LoginCheck login, Host host, boolean resumedFromBarrier) {
            if (!login.isCurrent()) {
                drainPending(host);
                return;
            }
            if (!resumedFromBarrier && host.handleMessageIdUpdates(updates, () ->
                    host.postToStageQueue(() -> {
                        inFlight = false;
                        if (login.isCurrent()) {
                            dispatchNow(updates, fromQueue, login, host, true);
                        } else {
                            drainPending(host);
                        }
                    }))) {
                inFlight = true;
                return;
            }

            UpdatePrefetchRequest request = host.scanMissing(updates);
            if (request == null || request.isEmpty()) {
                host.processUpdatesInternal(updates, fromQueue, login, null, resumedFromBarrier);
                if (!inFlight) {
                    drainPending(host);
                }
                return;
            }

            inFlight = true;
            host.prefetch(request, result -> host.postToStageQueue(() -> {
                inFlight = false;
                if (login.isCurrent()) {
                    if (result != null) {
                        host.applyPrefetchResult(result);
                    }
                    host.processUpdatesInternal(updates, fromQueue, login, result, true);
                }
                if (!inFlight) {
                    drainPending(host);
                }
            }));
        }

        private void drainPending(Host host) {
            while (!inFlight && !pending.isEmpty()) {
                PendingUpdate next = pending.pollFirst();
                if (next == null || !next.login.isCurrent()) {
                    continue;
                }
                dispatchNow(next.updates, next.fromQueue, next.login, host, false);
            }
        }

        void clear() {
            pending.clear();
            inFlight = false;
        }

        boolean isInFlight() {
            return inFlight;
        }

        int pendingCount() {
            return pending.size();
        }
    }

    // --- Non-blocking UI-thread peer lookup helpers ---

    interface VoiceActionHost {
        boolean isStillValid();
        TLRPC.User getCachedUser(long uid);
        void loadUserAsync(long uid, Utilities.Callback<TLRPC.User> callback);
        void postToUiThread(Runnable runnable);
        void putUser(TLRPC.User user);
        void deliverVoiceMessage(TLRPC.User user);
    }

    static void performGoogleVoiceActionAsync(long uid, VoiceActionHost host) {
        TLRPC.User user = host.getCachedUser(uid);
        if (user != null) {
            host.deliverVoiceMessage(user);
            return;
        }
        host.loadUserAsync(uid, loadedUser -> host.postToUiThread(() -> {
            if (!host.isStillValid()) {
                return;
            }
            if (loadedUser != null) {
                host.putUser(loadedUser);
                host.deliverVoiceMessage(loadedUser);
            }
        }));
    }

    interface NotificationCallbackHost {
        boolean isLoginCurrent();
        boolean isUserDialog(long dialogId);
        TLRPC.User getCachedUser(long userId);
        TLRPC.Chat getCachedChat(long chatId);
        void loadUserAsync(long userId, Utilities.Callback<TLRPC.User> callback);
        void loadChatAsync(long chatId, Utilities.Callback<TLRPC.Chat> callback);
        void postToUiThread(Runnable runnable);
        void putUser(TLRPC.User user);
        void putChat(TLRPC.Chat chat);
        void sendCallbackRequest();
        void cancelPending();
    }

    static void performNotificationCallbackAsync(long dialogId, NotificationCallbackHost host) {
        if (host.isUserDialog(dialogId)) {
            TLRPC.User user = host.getCachedUser(dialogId);
            if (user != null) {
                host.sendCallbackRequest();
                return;
            }
            host.loadUserAsync(dialogId, loadedUser -> host.postToUiThread(() -> {
                if (!host.isLoginCurrent()) {
                    host.cancelPending();
                    return;
                }
                if (loadedUser != null) {
                    host.putUser(loadedUser);
                }
                host.sendCallbackRequest();
            }));
        } else {
            long chatId = -dialogId;
            TLRPC.Chat chat = host.getCachedChat(chatId);
            if (chat != null) {
                host.sendCallbackRequest();
                return;
            }
            host.loadChatAsync(chatId, loadedChat -> host.postToUiThread(() -> {
                if (!host.isLoginCurrent()) {
                    host.cancelPending();
                    return;
                }
                if (loadedChat != null) {
                    host.putChat(loadedChat);
                }
                host.sendCallbackRequest();
            }));
        }
    }
}
