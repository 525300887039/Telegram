package org.telegram.messenger;

import android.content.SharedPreferences;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.text.TextUtils;

import androidx.collection.LongSparseArray;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.messenger.support.LongSparseIntArray;
import org.telegram.messenger.support.LongSparseLongArray;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_forum;
import org.telegram.tgnet.tl.TL_update;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

public class TopicsController extends BaseController {

    public static final int TOPIC_FLAG_TITLE = 1;
    public static final int TOPIC_FLAG_ICON = 2;
    public static final int TOPIC_FLAG_PIN = 4;
    public static final int TOPIC_FLAG_CLOSE = 8;
    public static final int TOPIC_FLAG_TOTAL_MESSAGES_COUNT = 16;
    public static final int TOPIC_FLAG_HIDE = 32;

    private static final int MAX_PRELOAD_COUNT = 20;

    public static final int LOAD_TYPE_PRELOAD = 0;
    public static final int LOAD_TYPE_LOAD_NEXT = 1;
    public static final int LOAD_TYPE_LOAD_UNKNOWN = 2;
    public static final int LOAD_TYPE_HASH_CHECK = 3;

    LongSparseArray<ArrayList<TLRPC.TL_forumTopic>> topicsByChatId = new LongSparseArray<>();
    LongSparseArray<LongSparseArray<TLRPC.TL_forumTopic>> topicsMapByChatId = new LongSparseArray<>();
    private final LongSparseArray<TopicLoad> topicLoads = new LongSparseArray<>();
    private final LongSparseArray<ForumPages> forumPages = new LongSparseArray<>();
    LongSparseIntArray endIsReached = new LongSparseIntArray();
    LongSparseArray<TLRPC.TL_forumTopic> topicsByTopMsgId = new LongSparseArray<>();
    // the most used icons of the forum's recent topics, from the first page of its topics; the server keeps them for 300 seconds
    LongSparseArray<ArrayList<Long>> topIconsByChatId = new LongSparseArray<>();
    LongSparseLongArray topIconsTime = new LongSparseLongArray();
    LongSparseIntArray topIconsLoading = new LongSparseIntArray();

    LongSparseIntArray currentOpenTopicsCounter = new LongSparseIntArray();
    LongSparseIntArray openedTopicsByChatId = new LongSparseIntArray();

    private UserConfig.Login cacheLogin;

    private UserConfig.Login currentLogin() {
        if (cacheLogin != null && !cacheLogin.isCurrent()) clearTopicCache();
        if (cacheLogin == null) cacheLogin = getUserConfig().captureLogin();
        return cacheLogin;
    }

    private void clearTopicCache() {
        cacheLogin = null;
        topicsByChatId.clear();
        topicsMapByChatId.clear();
        topicsByTopMsgId.clear();
        topicLoads.clear();
        forumPages.clear();
        endIsReached.clear();
        offsets.clear();
    }

    private static final class TopicLoad {
        final UserConfig.Login login;
        final boolean fromCache;
        int afterCache = -1;

        TopicLoad(UserConfig.Login login, boolean fromCache) {
            this.login = login;
            this.fromCache = fromCache;
        }
    }

    private boolean finishLoad(long chatId, TopicLoad load) {
        if (topicLoads.get(chatId) != load) return false;
        topicLoads.remove(chatId);
        return load.login.isCurrent();
    }

    // Cache, by-ID and search results can overlap the pages or contain topics no longer in the forum.
    // A null entry means the ID was on a page, but its counters could not safely be applied.
    static final class ForumPages {
        private final HashMap<Integer, TLRPC.TL_forumTopic> seen = new HashMap<>();
        private int count = -1, pts;
        private boolean retry;

        void invalidate() {
            seen.clear();
            count = -1;
        }

        boolean needsFirstPage() {
            return count < 0;
        }

        boolean begin(boolean first, int total, int serverPts) {
            if (serverPts > 0 && serverPts < pts) return false;
            if (!first && (needsFirstPage() || total != count)) {
                invalidate();
                return false;
            }
            if (first) seen.clear();
            count = total;
            pts = Math.max(pts, serverPts);
            return true;
        }

        void record(TLRPC.TL_forumTopic topic, boolean applied) {
            if (topic.id > 0) seen.put(topic.id, applied && hasValidTopicCounters(topic) ? topic : null);
        }

        boolean reachedEnd() {
            return count >= 0 && seen.size() >= count;
        }

        boolean complete(List<TLRPC.TL_forumTopic> topics) {
            if (count <= 0 || topics == null || topics.size() != count || seen.size() != count) return false;
            for (TLRPC.TL_forumTopic topic : topics) {
                if (seen.get(topic.id) != topic || !hasValidTopicCounters(topic)) return false;
            }
            return true;
        }
    }

    public static boolean hasValidTopicCounters(TLRPC.TL_forumTopic topic) {
        return topic.id > 0 && !topic.isShort && !(topic instanceof TLRPC.TL_forumTopicDeleted) &&
                topic.top_message > 0 && topic.top_message < Integer.MAX_VALUE &&
                topic.read_inbox_max_id >= 0 && topic.read_inbox_max_id < Integer.MAX_VALUE &&
                topic.unread_count >= 0 && topic.unread_mentions_count >= 0 && topic.unread_reactions_count >= 0 &&
                (topic.unread_count == 0 || topic.read_inbox_max_id < topic.top_message);
    }

    public boolean hasCompleteTopicCounters(long chatId) {
        ForumPages pages = forumPages.get(chatId);
        return pages != null && endIsReached(chatId) && pages.complete(getTopics(chatId));
    }

    // Counters can change without moving either cursor (for example, marking reactions read).
    static final class TopicSnapshot {
        final TLRPC.TL_forumTopic topic;
        final int top, read, unread, mentions, reactions;

        TopicSnapshot(TLRPC.TL_forumTopic topic) {
            this.topic = topic;
            top = topic.top_message;
            read = topic.read_inbox_max_id;
            unread = topic.unread_count;
            mentions = topic.unread_mentions_count;
            reactions = topic.unread_reactions_count;
        }

        // A receipt can run on storageQueue before the page is saved but reach the UI after merge().
        // Only reconcile the fields still owned by this page or by that same receipt.
        boolean reconcile(TLRPC.TL_forumTopic local, TLRPC.TL_forumTopic saved, boolean contentRead) {
            if (local != topic || local.id != saved.id || top != saved.top_message || local.top_message != top ||
                    (local.topMessage != null && local.topMessage.id != top)) return false;
            if (saved.read_inbox_max_id > read &&
                    (local.read_inbox_max_id == read && local.unread_count == unread ||
                     local.read_inbox_max_id == saved.read_inbox_max_id &&
                             local.unread_count == unreadLimit(local, saved.read_inbox_max_id, unread))) {
                local.read_inbox_max_id = saved.read_inbox_max_id;
                local.unread_count = saved.unread_count;
                if (local.topMessage != null && !local.topMessage.out && !local.topMessage.from_scheduled) {
                    local.topMessage.unread = top > saved.read_inbox_max_id && saved.unread_count > 0;
                }
            }
            if (mentions != saved.unread_mentions_count && local.unread_mentions_count == mentions) {
                local.unread_mentions_count = saved.unread_mentions_count;
            }
            if (contentRead && local.topMessage != null) local.topMessage.media_unread = false;
            return true;
        }

        boolean merge(TLRPC.TL_forumTopic local, TLRPC.TL_forumTopic remote, TLRPC.Message message) {
            if (topic != local || local.id != remote.id || !hasValidTopicCounters(remote) || top < 0 ||
                    (local.topMessage != null && (local.topMessage.id < 0 || local.topMessage.id > remote.top_message)) ||
                    local.top_message != top || local.read_inbox_max_id != read || local.unread_count != unread ||
                    local.unread_mentions_count != mentions || local.unread_reactions_count != reactions ||
                    remote.top_message < top || remote.read_inbox_max_id < read ||
                    (remote.top_message > top && (message == null || message.id != remote.top_message))) return false;
            if (remote.top_message > top) {
                local.top_message = remote.top_message;
                local.topMessage = message;
                local.groupedMessages = null;
            } else if ((local.topMessage == null || local.topMessage.id != top) && message != null && message.id == top) {
                local.topMessage = message;
            }
            local.isShort = false;
            local.read_inbox_max_id = remote.read_inbox_max_id;
            local.read_outbox_max_id = Math.max(local.read_outbox_max_id, remote.read_outbox_max_id);
            local.unread_count = remote.unread_count;
            local.unread_mentions_count = remote.unread_mentions_count;
            local.unread_reactions_count = remote.unread_reactions_count;
            return true;
        }
    }

    private final NotificationCenter.NotificationCenterDelegate connectionObserver =
            (event, account, args) -> onForumConnectionChanged();

    public TopicsController(int num) {
        super(num);
        AndroidUtilities.runOnUIThread(() -> getNotificationCenter().addWeakObserver(
                connectionObserver, NotificationCenter.didUpdateConnectionState));
    }

    // NotificationCenter delivers this on the UI thread, like the page response and its offset.
    private void onForumConnectionChanged() {
        if (cacheLogin == null || !cacheLogin.isCurrent()) return;
        int state = getConnectionsManager().getConnectionState();
        boolean online = state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating;
        ArrayList<Long> changed = new ArrayList<>();
        for (int i = 0; i < forumPages.size(); i++) {
            long chatId = forumPages.keyAt(i);
            ForumPages pages = forumPages.valueAt(i);
            if (online) {
                if (pages.retry) changed.add(chatId);
                continue;
            }
            // Keep cached rows for offline use. A matching total after reconnect proves nothing about membership.
            TopicLoad running = topicLoads.get(chatId);
            if (running != null && !running.fromCache) {
                topicLoads.remove(chatId); // finishLoad rejects its late response, even after a new first page.
                pages.retry = true;
            }
            if (pages.needsFirstPage()) continue;
            pages.invalidate();
            clearLoadingOffset(chatId);
            if (endIsReached(chatId)) {
                endIsReached.delete(chatId);
                getUserConfig().getPreferences().edit().remove("topics_end_reached_" + chatId).apply();
            }
            changed.add(chatId);
        }
        for (long chatId : changed) {
            if (online) loadTopics(chatId);
            else getNotificationCenter().postNotificationName(NotificationCenter.topicsDidLoaded, chatId, false);
        }
    }

    public void preloadTopics(long chatId) {
        loadTopics(chatId, true, LOAD_TYPE_PRELOAD);
    }

    public void loadTopics(long chatId) {
        loadTopics(chatId, false, LOAD_TYPE_LOAD_NEXT);
    }

    public void loadTopics(long chatId, boolean fromCache, int loadType) {
        final UserConfig.Login login = currentLogin();
        TopicLoad running = topicLoads.get(chatId);
        if (running != null) {
            if (running.fromCache && !fromCache && !getMessagesController().isMonoForum(-chatId)) running.afterCache = loadType;
            return;
        }

        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("load topics " + chatId + " fromCache=" + fromCache + " loadType=" + loadType);
        }
        final TopicLoad load = new TopicLoad(login, fromCache);
        topicLoads.put(chatId, load);

        if (fromCache) {
            getMessagesStorage().loadTopics(-chatId, topics -> {
                AndroidUtilities.runOnUIThread(() -> {
                    if (BuildVars.LOGS_ENABLED) {
                        FileLog.d("loaded from cache " + chatId + " topics_count=" + (topics == null ? 0 : topics.size()));
                    }

                    if (!finishLoad(chatId, load)) return;
                    processTopics(chatId, topics, null, fromCache, loadType, -1);
                    sortTopics(chatId);
                    if (load.afterCache >= 0) loadTopics(chatId, false, load.afterCache);
                });
            });
            return;
        }

        final boolean isMonoForum = getMessagesController().isMonoForum(-chatId);
        final HashMap<Integer, TopicSnapshot> before = new HashMap<>();
        if (!isMonoForum && forumPages.get(chatId) == null) forumPages.put(chatId, new ForumPages());
        final ForumPages pages = isMonoForum ? null : forumPages.get(chatId);
        final MessagesStorage.ForumPageReceipts receipts = pages == null ? null : getMessagesStorage().beginForumPage(-chatId);
        if (pages != null) {
            pages.retry = false;
            if (getTopics(chatId) != null) {
                for (TLRPC.TL_forumTopic topic : getTopics(chatId)) before.put(topic.id, new TopicSnapshot(topic));
            }
        }
        final boolean firstPage = loadType != LOAD_TYPE_LOAD_NEXT || endIsReached(chatId) ||
                getLoadOffset(chatId).lastTopicId == 0 || (pages != null && pages.needsFirstPage());
        TLObject request;
        if (isMonoForum) {
            TLRPC.TL_messages_getSavedDialogs getForumTopics = new TLRPC.TL_messages_getSavedDialogs();

            getForumTopics.parent_peer = MessagesController.getInstance(currentAccount).getInputPeer(-chatId);
            getForumTopics.flags |= 2;
            TopicsLoadOffset loadOffsets = getLoadOffset(chatId);
            if (loadType == LOAD_TYPE_PRELOAD || loadType == LOAD_TYPE_HASH_CHECK || loadType != LOAD_TYPE_LOAD_NEXT && loadOffsets.lastTopicId == 0) {
                final ArrayList<TLRPC.TL_forumTopic> expected = getTopics(chatId);
                getForumTopics.limit = MAX_PRELOAD_COUNT;
                getForumTopics.offset_id = Integer.MAX_VALUE;
                getForumTopics.offset_date = 0;
                getForumTopics.offset_peer = new TLRPC.TL_inputPeerEmpty();
                getForumTopics.hash = expected != null ?
                    calculateHashSavedDialogs(expected, 0, Math.min(expected.size(), MAX_PRELOAD_COUNT)): 0;
            } else if (loadType == LOAD_TYPE_LOAD_NEXT) {
                getForumTopics.limit = 100;
                getForumTopics.offset_date = loadOffsets.lastMessageDate;
                getForumTopics.offset_id = loadOffsets.lastMessageId;
                getForumTopics.offset_peer = MessagesController.getInstance(currentAccount).getInputPeer(loadOffsets.lastTopicId);

                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("offset_date=" + loadOffsets.lastMessageDate + " offset_id=" + loadOffsets.lastMessageId + " offset_topic=" + loadOffsets.lastTopicId);
                }
            }

            request = getForumTopics;
        } else {
            TL_forum.TL_messages_getForumTopics getForumTopics = new TL_forum.TL_messages_getForumTopics();
            getForumTopics.peer = getMessagesController().getInputPeer(-chatId);
            if (loadType == LOAD_TYPE_PRELOAD) {
                getForumTopics.limit = MAX_PRELOAD_COUNT;
            } else if (loadType == LOAD_TYPE_LOAD_NEXT) {
                getForumTopics.limit = 100;
                TopicsLoadOffset loadOffsets = firstPage ? new TopicsLoadOffset() : getLoadOffset(chatId);
                getForumTopics.offset_date = loadOffsets.lastMessageDate;
                getForumTopics.offset_id = loadOffsets.lastMessageId;
                getForumTopics.offset_topic = (int) loadOffsets.lastTopicId;

                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("offset_date=" + loadOffsets.lastMessageDate + " offset_id=" + loadOffsets.lastMessageId + " offset_topic=" + loadOffsets.lastTopicId);
                }
            }
            request = getForumTopics;
        }

        getConnectionsManager().sendRequest(request, (response, error) -> {
            LongSparseArray<TLRPC.Message> messagesMap = new LongSparseArray<>();
            if (response instanceof TLRPC.TL_messages_savedDialogs) {
                TLRPC.TL_messages_savedDialogs topics = (TLRPC.TL_messages_savedDialogs) response;
                for (int i = 0; i < topics.messages.size(); i++) {
                    messagesMap.put(topics.messages.get(i).id, topics.messages.get(i));
                }

                AndroidUtilities.runOnUIThread(() -> {
                    if (!finishLoad(chatId, load)) return;
                    getMessagesStorage().putUsersAndChats(topics.users, topics.chats, true, true);
                    getMessagesController().putUsers(topics.users, false);
                    getMessagesController().putChats(topics.chats, false);

                    processTopics(chatId, monoForumTopicToTopic(topics.dialogs), messagesMap, false, loadType, topics.dialogs.size());
                    sortTopics(chatId);
                    getMessagesStorage().saveTopics(-chatId, topicsByChatId.get(chatId), true, true, getConnectionsManager().getCurrentTime());
                    getMessagesStorage().putMessages(topics.messages, false, true, false, 0, false, 0, 0);

                    if (!topics.dialogs.isEmpty() && loadType == LOAD_TYPE_LOAD_NEXT) {
                        TLRPC.TL_monoForumDialog lastTopic = (TLRPC.TL_monoForumDialog) topics.dialogs.get(topics.dialogs.size() - 1);
                        TLRPC.Message lastTopicMessage = messagesMap.get(lastTopic.top_message);
                        saveLoadOffset(chatId, lastTopic.top_message, lastTopicMessage == null ? 0 : lastTopicMessage.date, DialogObject.getPeerDialogId(lastTopic.peer));
                    } else if (getTopics(chatId) == null || getTopics(chatId).size() < topics.dialogs.size()) {
                        clearLoadingOffset(chatId);
                        loadTopics(chatId);
                    }
                });
            } else if (response instanceof TLRPC.TL_messages_savedDialogsSlice) {
                TLRPC.TL_messages_savedDialogsSlice topics = (TLRPC.TL_messages_savedDialogsSlice) response;
                for (int i = 0; i < topics.messages.size(); i++) {
                    messagesMap.put(topics.messages.get(i).id, topics.messages.get(i));
                }

                AndroidUtilities.runOnUIThread(() -> {
                    if (!finishLoad(chatId, load)) return;
                    getMessagesStorage().putUsersAndChats(topics.users, topics.chats, true, true);
                    getMessagesController().putUsers(topics.users, false);
                    getMessagesController().putChats(topics.chats, false);

                    processTopics(chatId, monoForumTopicToTopic(topics.dialogs), messagesMap, false, loadType, topics.count);
                    sortTopics(chatId);
                    getMessagesStorage().saveTopics(-chatId, topicsByChatId.get(chatId), true, true, getConnectionsManager().getCurrentTime());
                    getMessagesStorage().putMessages(topics.messages, false, true, false, 0, false, 0, 0);

                    if (!topics.dialogs.isEmpty() && loadType == LOAD_TYPE_LOAD_NEXT) {
                        TLRPC.TL_monoForumDialog lastTopic = (TLRPC.TL_monoForumDialog) topics.dialogs.get(topics.dialogs.size() - 1);
                        TLRPC.Message lastTopicMessage = messagesMap.get(lastTopic.top_message);
                        saveLoadOffset(chatId, lastTopic.top_message, lastTopicMessage == null ? 0 : lastTopicMessage.date, DialogObject.getPeerDialogId(lastTopic.peer));
                    } else if (getTopics(chatId) == null || getTopics(chatId).size() < topics.count) {
                        clearLoadingOffset(chatId);
                        loadTopics(chatId);
                    }
                });
            } else if (response instanceof TLRPC.TL_messages_savedDialogsNotModified) {
                TLRPC.TL_messages_savedDialogsNotModified res = (TLRPC.TL_messages_savedDialogsNotModified) response;
                AndroidUtilities.runOnUIThread(() -> {
                    if (!finishLoad(chatId, load)) return;
                    ArrayList<TLRPC.TL_forumTopic> topics = getTopics(chatId);
                    long count = topics != null ? topics.size() : 0;
                    if (count >= res.count) {
                        endIsReached.put(chatId, 1);
                        getUserConfig().getPreferences().edit().putBoolean("topics_end_reached_" + chatId, true).apply();
                    }

                    getNotificationCenter().postNotificationName(NotificationCenter.topicsDidLoaded, chatId, false);
                });
            } else if (response instanceof TLRPC.TL_messages_forumTopics) {
                TLRPC.TL_messages_forumTopics topics = (TLRPC.TL_messages_forumTopics) response;
                for (int i = 0; i < topics.messages.size(); i++) {
                    messagesMap.put(topics.messages.get(i).id, topics.messages.get(i));
                }
                AndroidUtilities.runOnUIThread(() -> {
                    if (!finishLoad(chatId, load)) return;
                    if (pages == null || pages != forumPages.get(chatId) || !pages.begin(firstPage, topics.count, topics.pts)) {
                        getNotificationCenter().postNotificationName(NotificationCenter.topicsDidLoaded, chatId, false);
                        return;
                    }
                    getMessagesStorage().putUsersAndChats(topics.users, topics.chats, true, true);
                    getMessagesController().putUsers(topics.users, false);
                    getMessagesController().putChats(topics.chats, false);
                    putTopIcons(chatId, topics.top_icons);
                    processTopics(chatId, topics.topics, messagesMap, false, loadType, topics.count, pages, before);
                    sortTopics(chatId);
                    // Never replace the forum with a partial page or persist an unverified, older counter.
                    boolean complete = hasCompleteTopicCounters(chatId);
                    List<TLRPC.TL_forumTopic> save = complete ? getTopics(chatId) : new ArrayList<>();
                    if (!complete) {
                        for (TLRPC.TL_forumTopic topic : topics.topics) {
                            TLRPC.TL_forumTopic applied = pages.seen.get(topic.id);
                            if (applied != null) save.add(applied);
                        }
                    }
                    if (!save.isEmpty()) {
                        getMessagesStorage().saveForumPage(-chatId, save, complete, topics.messages, getConnectionsManager().getCurrentTime(), receipts);
                    }

                    if (!topics.topics.isEmpty() && loadType == LOAD_TYPE_LOAD_NEXT) {
                        TLRPC.TL_forumTopic lastTopic = topics.topics.get(topics.topics.size() - 1);
                        TLRPC.Message lastTopicMessage = messagesMap.get(lastTopic.top_message);
                        saveLoadOffset(chatId, lastTopic.top_message, lastTopicMessage == null ? 0 : lastTopicMessage.date, lastTopic.id);
                    } else if (topics.topics.isEmpty()) {
                        clearLoadingOffset(chatId);
                    } else if (getTopics(chatId) == null || getTopics(chatId).size() < topics.count) {
                        clearLoadingOffset(chatId);
                        loadTopics(chatId);
                    }
                });
            } else {
                AndroidUtilities.runOnUIThread(() -> {
                    if (!finishLoad(chatId, load)) return;
                    getNotificationCenter().postNotificationName(NotificationCenter.topicsDidLoaded, chatId, false);
                });
            }

        });
    }

    public void processTopics(long chatId, ArrayList<TLRPC.TL_forumTopic> newTopics, LongSparseArray<TLRPC.Message> messagesMap, boolean fromCache, int loadType, int totalCount) {
        processTopics(chatId, newTopics, messagesMap, fromCache, loadType, totalCount, null, null);
    }

    private void processTopics(long chatId, ArrayList<TLRPC.TL_forumTopic> newTopics, LongSparseArray<TLRPC.Message> messagesMap,
                               boolean fromCache, int loadType, int totalCount, ForumPages pages, HashMap<Integer, TopicSnapshot> before) {
        if (loadType == LOAD_TYPE_HASH_CHECK && getMessagesController().isMonoForum(-chatId)) {
            getUserConfig().getPreferences().edit().remove("topics_end_reached_" + chatId).apply();
            topicsByChatId.remove(chatId);
            topicsMapByChatId.remove(chatId);
            endIsReached.delete(chatId);
            clearLoadingOffset(chatId);
        }

        if (BuildVars.LOGS_ENABLED) {
            FileLog.d("processTopics=" + "new_topics_size=" + (newTopics == null ? 0 : newTopics.size()) + " fromCache=" + fromCache + " load_type=" + loadType + " totalCount=" + totalCount);
        }
        ArrayList<TLRPC.TL_forumTopic> topics = topicsByChatId.get(chatId);
        ArrayList<TLRPC.TL_forumTopic> topicsToReload = null;
        ArrayList<Long> deletedTopics = null;
        LongSparseArray<TLRPC.TL_forumTopic> topicsMap = topicsMapByChatId.get(chatId);

        if (topics == null) {
            topics = new ArrayList<>();
            topicsByChatId.put(chatId, topics);
        }
        if (topicsMap == null) {
            topicsMap = new LongSparseArray<>();
            topicsMapByChatId.put(chatId, topicsMap);
        }

        boolean changed = false;
        if (newTopics != null) {
            for (int i = 0; i < newTopics.size(); i++) {
                TLRPC.TL_forumTopic newTopic = newTopics.get(i);
                if (pages != null) {
                    pages.record(newTopic, false);
                    // A deletion while this request was in flight must not resurrect the topic.
                    if (before.containsKey(newTopic.id) && !topicsMap.containsKey(newTopic.id)) continue;
                }
                if (newTopic instanceof TLRPC.TL_forumTopicDeleted) {
                    if (deletedTopics == null) {
                        deletedTopics = new ArrayList<>();
                    }
                    deletedTopics.add((long) newTopic.id);
                    continue;
                }
                if (!topicsMap.containsKey(newTopic.id)) {
                    if (messagesMap != null) {
                        newTopic.topMessage = messagesMap.get(newTopic.top_message);
                        newTopic.topicStartMessage = messagesMap.get(newTopic.id);
                    }
                    if (newTopic.topMessage == null && !newTopic.isShort) {
                        if (topicsToReload == null) {
                            topicsToReload = new ArrayList<>();
                        }
                        topicsToReload.add(newTopic);
                    }
                    if (newTopic.topicStartMessage == null) {
                        newTopic.topicStartMessage = new TLRPC.TL_message();
                        newTopic.topicStartMessage.message = "";
                        newTopic.topicStartMessage.id = newTopic.id;
                        newTopic.topicStartMessage.peer_id = getMessagesController().getPeer(-chatId);
                        newTopic.topicStartMessage.action = new TLRPC.TL_messageActionTopicCreate();
                        newTopic.topicStartMessage.action.title = newTopic.title;
                    }
                    topics.add(newTopic);
                    topicsMap.put(newTopic.id, newTopic);
                    if (pages != null) pages.record(newTopic, true);
                    topicsByTopMsgId.put(messageHash(newTopic.top_message, chatId), newTopic);
                    changed = true;
                } else if (!newTopic.isShort) {
                    TLRPC.TL_forumTopic oldTopic = topicsMap.get(newTopic.id);
                    if (oldTopic != null) {
                        if (pages != null) {
                            TopicSnapshot snapshot = before.get(newTopic.id);
                            TLRPC.Message top = messagesMap.get(newTopic.top_message);
                            boolean applied = snapshot != null && snapshot.merge(oldTopic, newTopic, top);
                            pages.record(oldTopic, applied);
                            if (applied && snapshot.top != oldTopic.top_message) {
                                topicsByTopMsgId.remove(messageHash(snapshot.top, chatId));
                                topicsByTopMsgId.put(messageHash(oldTopic.top_message, chatId), oldTopic);
                                changed = true;
                            }
                        } else if (!fromCache && forumPages.get(chatId) != null &&
                                (oldTopic.top_message != newTopic.top_message || oldTopic.read_inbox_max_id != newTopic.read_inbox_max_id ||
                                 oldTopic.unread_count != newTopic.unread_count || oldTopic.unread_mentions_count != newTopic.unread_mentions_count ||
                                 oldTopic.unread_reactions_count != newTopic.unread_reactions_count)) {
                            // A by-ID lookup has no request snapshot. Recheck it on the next page instead.
                            forumPages.get(chatId).record(oldTopic, false);
                        }
                        if (oldTopic.closed != newTopic.closed) {
                            oldTopic.closed = newTopic.closed;
                            getMessagesStorage().updateTopicData(-chatId, newTopic, TOPIC_FLAG_CLOSE);
                            changed = true;
                        }
                        if (!fromCache && oldTopic.pinned != newTopic.pinned) {
                            oldTopic.pinned = newTopic.pinned;
                            changed = true;
                        }
                        if (!fromCache) {
                            int updateFlags = 0;
                            if (!TextUtils.equals(oldTopic.title, newTopic.title)) {
                                oldTopic.title = newTopic.title;
                                updateFlags |= TOPIC_FLAG_TITLE;
                            }
                            if (oldTopic.icon_emoji_id != newTopic.icon_emoji_id || oldTopic.icon_color != newTopic.icon_color) {
                                oldTopic.icon_emoji_id = newTopic.icon_emoji_id;
                                oldTopic.icon_color = newTopic.icon_color;
                                updateFlags |= TOPIC_FLAG_ICON;
                            }
                            if (oldTopic.hidden != newTopic.hidden) {
                                oldTopic.hidden = newTopic.hidden;
                                updateFlags |= TOPIC_FLAG_HIDE;
                            }
                            if (updateFlags != 0) {
                                getMessagesStorage().updateTopicData(-chatId, newTopic, updateFlags);
                                changed = true;
                            }
                        }
                    }
                }
            }
        }

        int pinnedTopics = 0;
        for (int i = 0; i < topics.size(); ++i) {
            TLRPC.TL_forumTopic topic = topics.get(i);
            if (topic != null && topic.pinned) {
                int newPinnedOrder = pinnedTopics++;
                if (topic.pinnedOrder != newPinnedOrder) {
                    topic.pinnedOrder = newPinnedOrder;
                    changed = true;
                }
            }
        }

        if (deletedTopics != null && loadType == LOAD_TYPE_LOAD_UNKNOWN) {
            for (int i = 0; i < deletedTopics.size(); i++) {
                for (int j = 0; j < topics.size(); j++) {
                    if (topics.get(j).id == deletedTopics.get(i)) {
                        topics.remove(j);
                        break;
                    }
                }
            }
            getMessagesStorage().removeTopics(chatId, deletedTopics);
        }
        if (topicsToReload != null && loadType != LOAD_TYPE_LOAD_UNKNOWN) {
            reloadTopics(chatId, topicsToReload, null);
        }
        if (pages != null && !pages.reachedEnd()) {
            if (endIsReached(chatId)) {
                endIsReached.delete(chatId);
                getUserConfig().getPreferences().edit().remove("topics_end_reached_" + chatId).apply();
            }
        } else if ((pages != null || topicsToReload == null) && !fromCache && loadType != LOAD_TYPE_LOAD_UNKNOWN &&
                topics.size() >= totalCount && totalCount >= 0 && !endIsReached(chatId)) {
            endIsReached.put(chatId, 1);
            getUserConfig().getPreferences().edit().putBoolean("topics_end_reached_" + chatId, true).apply();
            changed = true;
        }

        if (topicsMap.size() > topics.size()) {
            FileLog.e("[TopicsController]: cache desynchronization");

            final HashSet<Long> keys = new HashSet<>(topicsMap.size());
            for (int a = 0; a < topicsMap.size(); a++) {
                keys.add(topicsMap.keyAt(a));
            }
            for (TLRPC.TL_forumTopic topic: topics) {
                if (topic == null) {
                    continue;
                }
                keys.remove((long) topic.id);
            }
            for (long key: keys) {
                topicsMap.remove(key);
            }
            changed = true;
        }

        if (changed) {
            sortTopics(chatId, false);
        }

        getNotificationCenter().postNotificationName(NotificationCenter.topicsDidLoaded, chatId, true);

        if (loadType == LOAD_TYPE_PRELOAD && fromCache && topicsByChatId.get(chatId).isEmpty()) {
            UserConfig.Login owner = currentLogin();
            AndroidUtilities.runOnUIThread(() -> {
                if (owner == cacheLogin && owner.isCurrent()) loadTopics(chatId, false, LOAD_TYPE_PRELOAD);
            });
        }
    }

    private long messageHash(int messageId, long chatId) {
        return chatId + ((long) messageId << 12);
    }


    public ArrayList<TLRPC.TL_forumTopic> getTopics(long chatId) {
        if (cacheLogin != null && !cacheLogin.isCurrent()) return null;
        return topicsByChatId.get(chatId);
    }

    private void sortTopics(long chatId) {
        sortTopics(chatId, true);
    }

    public void sortTopics(long chatId, boolean notify) {
        ArrayList<TLRPC.TL_forumTopic> topics = topicsByChatId.get(chatId);
        if (topics != null) {
            if (openedTopicsByChatId.get(chatId, 0) > 0) {
                Collections.sort(topics, (a, b) -> {
                    if (a.hidden != b.hidden) {
                        return a.hidden ? -1 : 1;
                    }
                    if (a.pinned != b.pinned) {
                        return a.pinned ? -1 : 1;
                    }
                    if (a.pinned && b.pinned) {
                        return a.pinnedOrder - b.pinnedOrder;
                    }
                    return (b.topMessage != null ? b.topMessage.date : 0) - (a.topMessage != null ? a.topMessage.date : 0);
                });
            }
            if (notify) {
                getNotificationCenter().postNotificationName(NotificationCenter.topicsDidLoaded, chatId, true);
            }
        }
    }

    public void updateTopicsWithDeletedMessages(long dialogId, ArrayList<Integer> messages) {
        if (dialogId > 0) {
            return;
        }
        long chatId = -dialogId;
        final boolean monoforum = ChatObject.isMonoForum(getMessagesController().getChat(chatId));
        AndroidUtilities.runOnUIThread(() -> {
            getMessagesStorage().getStorageQueue().postRunnable(() -> {
                ArrayList<TLRPC.TL_forumTopic> topicsToUpdate = null;
                try {
                    SQLiteCursor cursor = getMessagesStorage().getDatabase().queryFinalized(String.format(Locale.US, "SELECT topic_id, top_message FROM topics WHERE did = %d AND top_message IN (%s)", dialogId, TextUtils.join(",", messages)));
                    while (cursor.next()) {
                        if (topicsToUpdate == null) {
                            topicsToUpdate = new ArrayList<>();
                        }

                        TLRPC.TL_forumTopic topic = new TLRPC.TL_forumTopic();
                        topic.id = cursor.intValue(0);
                        topic.top_message = cursor.intValue(1);
                        if (monoforum) {
                            topic.from_id = getMessagesController().getPeer(topic.id);
                        } else {
                            topic.from_id = getMessagesController().getPeer(getUserConfig().getClientUserId());
                        }
                        topic.notify_settings = new TLRPC.TL_peerNotifySettings();
                        topicsToUpdate.add(topic);
                    }
                    cursor.dispose();

                    if (topicsToUpdate != null) {
                        for (int i = 0; i < topicsToUpdate.size(); i++) {
                            TLRPC.TL_forumTopic topic = topicsToUpdate.get(i);
                            cursor = getMessagesStorage().getDatabase().queryFinalized(String.format(Locale.US, "SELECT mid, data FROM messages_topics WHERE uid = %d AND topic_id = %d ORDER BY mid DESC LIMIT 1", dialogId, topic.id));

                            if (cursor.next()) {
                                NativeByteBuffer data = cursor.byteBufferValue(1);
                                if (data != null) {
                                    TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                                    message.readAttachPath(data, getUserConfig().clientUserId);
                                    data.reuse();
                                    topicsByTopMsgId.remove(messageHash(topic.top_message, chatId));
                                    topic.top_message = message.id;
                                    topic.topMessage = message;
                                    topic.groupedMessages = null;
                                    topicsByTopMsgId.put(messageHash(topic.top_message, chatId), topic);
                                }
                            }
                            cursor.dispose();
                        }

                        for (int i = 0; i < topicsToUpdate.size(); i++) {
                            getMessagesStorage().getDatabase().executeFast(String.format(Locale.US, "UPDATE topics SET top_message = %d WHERE did = %d AND topic_id = %d", topicsToUpdate.get(i).top_message, dialogId, topicsToUpdate.get(i).id)).stepThis().dispose();
                        }
                    }


                } catch (Exception e) {
                    e.printStackTrace();
                }
                ArrayList<TLRPC.TL_forumTopic> finalTopicsToUpdate = topicsToUpdate;
                getMessagesStorage().loadGroupedMessagesForTopics(dialogId, finalTopicsToUpdate);
                if (finalTopicsToUpdate != null) {
                    AndroidUtilities.runOnUIThread(() -> {
                        boolean changed = false;
                        ArrayList<TLRPC.TL_forumTopic> topicsToReload = null;

                        for (int i = 0; i < finalTopicsToUpdate.size(); i++) {
                            TLRPC.TL_forumTopic fromUpdate = finalTopicsToUpdate.get(i);
                            LongSparseArray<TLRPC.TL_forumTopic> map = topicsMapByChatId.get(chatId);
                            TLRPC.TL_forumTopic toUpdate;
                            if (map != null) {
                                toUpdate = map.get(fromUpdate.id);
                                if (toUpdate != null && fromUpdate.top_message != -1 && fromUpdate.topMessage != null) {
                                    topicsByTopMsgId.remove(messageHash(toUpdate.top_message, chatId));
                                    toUpdate.top_message = fromUpdate.topMessage.id;
                                    toUpdate.topMessage = fromUpdate.topMessage;
                                    toUpdate.groupedMessages = fromUpdate.groupedMessages;

                                    topicsByTopMsgId.put(messageHash(toUpdate.top_message, chatId), toUpdate);
                                    changed = true;
                                } else if (fromUpdate.top_message == -1 || fromUpdate.topMessage == null) {
                                    if (topicsToReload == null) {
                                        topicsToReload = new ArrayList<>();
                                    }
                                    topicsToReload.add(fromUpdate);
                                }
                            }
                        }
                        if (changed) {
                            sortTopics(chatId);
                        }
                        if (topicsToReload != null) {
                            reloadTopics(chatId, topicsToReload, null);
                        }
                    });
                }
            });
        });
    }

    public void reloadTopics(long chatId, ArrayList<TLRPC.TL_forumTopic> topicsToReload, Runnable callback) {
        final UserConfig.Login owner = currentLogin();
        final boolean isMonoForum = getMessagesController().isMonoForum(-chatId);
        TLObject request;

        HashSet<Long> ids = new HashSet<>();
        if (isMonoForum) {
            TLRPC.TL_messages_getSavedDialogsByID req = new TLRPC.TL_messages_getSavedDialogsByID();
            for (int i = 0; i < topicsToReload.size(); i++) {
                long topicId = DialogObject.getPeerDialogId(topicsToReload.get(i).from_id);
                ids.add(topicId);
                req.ids.add(getMessagesController().getInputPeer(topicId));
            }
            req.parent_peer = getMessagesController().getInputPeer(-chatId);
            request = req;
        } else {
            TL_forum.TL_messages_getForumTopicsByID req = new TL_forum.TL_messages_getForumTopicsByID();
            for (int i = 0; i < topicsToReload.size(); i++) {
                req.topics.add(topicsToReload.get(i).id);
            }
            req.peer = getMessagesController().getInputPeer(-chatId);
            request = req;
        }
        getConnectionsManager().sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (response != null && isMonoForum) {
                LongSparseArray<TLRPC.Message> messagesMap = new LongSparseArray<>();
                TLRPC.TL_messages_savedDialogs dialogs = (TLRPC.TL_messages_savedDialogs) response;
                ArrayList<TLRPC.TL_forumTopic> topics = monoForumTopicToTopic(dialogs.dialogs);
                for (int i = 0; i < dialogs.messages.size(); i++) {
                    messagesMap.put(dialogs.messages.get(i).id, dialogs.messages.get(i));
                }

                AndroidUtilities.runOnUIThread(() -> {
                    if (owner != cacheLogin || !owner.isCurrent()) return;
                    getMessagesController().putUsers(dialogs.users, false);
                    getMessagesController().putChats(dialogs.chats, false);

                    processTopics(chatId, topics, messagesMap, false, LOAD_TYPE_LOAD_UNKNOWN, -1);
                    getMessagesStorage().saveTopics(-chatId, topicsByChatId.get(chatId), true, true, getConnectionsManager().getCurrentTime());
                    getMessagesStorage().putMessages(dialogs.messages, false, true, false, 0, false, 0, 0);

                    for (TLRPC.TL_forumTopic topic: topics) {
                        ids.remove(DialogObject.getPeerDialogId(topic.from_id));
                    }
                    for (long topicId: ids) {
                        getMessagesStorage().removeTopic(-chatId, topicId);
                        onTopicsDeletedServerSide(chatId, topicId);
                    }


                    if (callback != null) {
                        callback.run();
                    }
                });
            } else if (response != null) {
                LongSparseArray<TLRPC.Message> messagesMap = new LongSparseArray<>();
                TLRPC.TL_messages_forumTopics topics = (TLRPC.TL_messages_forumTopics) response;
                for (int i = 0; i < topics.messages.size(); i++) {
                    messagesMap.put(topics.messages.get(i).id, topics.messages.get(i));
                }
                AndroidUtilities.runOnUIThread(() -> {
                    if (owner != cacheLogin || !owner.isCurrent()) return;
                    getMessagesController().putUsers(((TLRPC.TL_messages_forumTopics) response).users, false);
                    getMessagesController().putChats(((TLRPC.TL_messages_forumTopics) response).chats, false);

                    processTopics(chatId, topics.topics, messagesMap, false, LOAD_TYPE_LOAD_UNKNOWN, -1);
                    getMessagesStorage().saveTopics(-chatId, topicsByChatId.get(chatId), false, true, getConnectionsManager().getCurrentTime());
                    getMessagesStorage().putMessages(topics.messages, false, true, false, 0, false, 0, 0);
                    if (callback != null) {
                        callback.run();
                    }
                });
            }
        }));
    }

    /** Where the next page of a search goes on from: past its last topic, by creation date or by the last message's. */
    public static class TopicsSearchOffset {
        public int date, id, topic;
    }

    /** The forum's topics matching the query, icon and closed state on the server, also the ones not loaded yet; they are kept like the loaded ones. */
    public int searchTopics(long chatId, String query, long iconEmojiId, Boolean closed, TopicsSearchOffset offset, int limit, Utilities.Callback3<ArrayList<TLRPC.TL_forumTopic>, TopicsSearchOffset, Integer> onResult) {
        final UserConfig.Login owner = currentLogin();
        final TL_forum.TL_messages_getForumTopics req = new TL_forum.TL_messages_getForumTopics();
        req.peer = getMessagesController().getInputPeer(-chatId);
        req.q = TextUtils.isEmpty(query) ? null : query;
        req.icon_emoji_id = iconEmojiId != 0 ? iconEmojiId : null;
        req.closed = closed;
        if (offset != null) {
            req.offset_date = offset.date;
            req.offset_id = offset.id;
            req.offset_topic = offset.topic;
        }
        req.limit = limit;
        return getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (owner != cacheLogin || !owner.isCurrent()) return;
            final ArrayList<TLRPC.TL_forumTopic> result = new ArrayList<>();
            TopicsSearchOffset next = null;
            int count = 0;
            if (response instanceof TLRPC.TL_messages_forumTopics) {
                final TLRPC.TL_messages_forumTopics topics = (TLRPC.TL_messages_forumTopics) response;
                final LongSparseArray<TLRPC.Message> messagesMap = new LongSparseArray<>();
                for (int i = 0; i < topics.messages.size(); i++) {
                    messagesMap.put(topics.messages.get(i).id, topics.messages.get(i));
                }
                getMessagesController().putUsers(topics.users, false);
                getMessagesController().putChats(topics.chats, false);

                processTopics(chatId, topics.topics, messagesMap, false, LOAD_TYPE_LOAD_UNKNOWN, -1);
                getMessagesStorage().saveTopics(-chatId, topicsByChatId.get(chatId), false, true, getConnectionsManager().getCurrentTime());
                getMessagesStorage().putMessages(topics.messages, false, true, false, 0, false, 0, 0);
                for (TLRPC.TL_forumTopic topic : topics.topics) {
                    final TLRPC.TL_forumTopic kept = findTopic(chatId, topic.id);
                    result.add(kept != null ? kept : topic);
                }
                count = topics.count;
                if (!topics.topics.isEmpty()) {
                    final TLRPC.TL_forumTopic last = topics.topics.get(topics.topics.size() - 1);
                    final TLRPC.Message lastMessage = messagesMap.get(last.top_message);
                    next = new TopicsSearchOffset();
                    next.date = topics.order_by_create_date ? last.date : lastMessage != null ? lastMessage.date : 0;
                    next.id = last.top_message;
                    next.topic = last.id;
                }
            }
            onResult.run(result, next, count);
        }));
    }

    private void putTopIcons(long chatId, ArrayList<Long> icons) {
        if (icons == null) return;
        topIconsByChatId.put(chatId, icons);
        topIconsTime.put(chatId, System.currentTimeMillis());
    }

    /** The forum's most used topic icons as last known, or null. */
    public ArrayList<Long> getTopIcons(long chatId) {
        return topIconsByChatId.get(chatId);
    }

    /** Asks for the forum's most used topic icons when they weren't asked for in the last 300 seconds; topicsDidLoaded tells they came. */
    public void loadTopIcons(long chatId) {
        if (getMessagesController().isMonoForum(-chatId) || topIconsLoading.get(chatId, 0) != 0) return;
        if (System.currentTimeMillis() - topIconsTime.get(chatId, 0) < 300_000) return;
        topIconsLoading.put(chatId, 1);
        final TL_forum.TL_messages_getForumTopics req = new TL_forum.TL_messages_getForumTopics();
        req.peer = getMessagesController().getInputPeer(-chatId);
        req.limit = 1;
        getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            topIconsLoading.delete(chatId);
            if (response instanceof TLRPC.TL_messages_forumTopics) {
                // no icons from the server is an empty list too: none is shown, and it isn't asked for again soon
                final ArrayList<Long> icons = ((TLRPC.TL_messages_forumTopics) response).top_icons;
                putTopIcons(chatId, icons != null ? icons : new ArrayList<>());
                getNotificationCenter().postNotificationName(NotificationCenter.topicsDidLoaded, chatId, false);
            }
        }));
    }

    public void updateMaxReadId(long chatId, long topicId, int readMaxId, int unreadCount, int mentionsUnread) {
        TLRPC.TL_forumTopic topic = findTopic(chatId, topicId);
        if (topic != null) updateMaxReadId(chatId, topicId, readMaxId, unreadCount, mentionsUnread, topic.top_message);
    }

    void updateMaxReadId(long chatId, long topicId, int readMaxId, int unreadCount, int mentionsUnread, int expectedTop) {
        TLRPC.TL_forumTopic topic = findTopic(chatId, topicId);
        if (applyRead(topic, expectedTop, readMaxId, unreadCount, mentionsUnread)) {
            if (topic.top_message != expectedTop && (topic.topMessage == null || topic.top_message - readMaxId > 1)) {
                recheckCounters(chatId, topic);
            }
            sortTopics(chatId);
        }
    }

    private void recheckCounters(long chatId, TLRPC.TL_forumTopic topic) {
        ForumPages pages = forumPages.get(chatId);
        if (pages != null && pages.seen.get(topic.id) == topic) {
            pages.record(topic, false);
            pages.retry = true; // Next visible page or reconnect, never a loop of stale responses.
        }
    }

    void reconcileForumPage(long chatId, TopicSnapshot source, TLRPC.TL_forumTopic saved, boolean contentRead, boolean incomplete) {
        TLRPC.TL_forumTopic local = findTopic(chatId, saved.id);
        if (!source.reconcile(local, saved, contentRead)) return;
        if (incomplete) recheckCounters(chatId, local);
        sortTopics(chatId);
    }

    // IDs are shared by every topic. Their distance is only an upper bound until storage checks the rows.
    private static int unreadLimit(TLRPC.TL_forumTopic topic, int readMaxId, int unread) {
        int slots = Math.max(0, topic.top_message - readMaxId);
        if (slots > 0 && topic.topMessage != null && (topic.topMessage.out || topic.topMessage.from_scheduled)) slots--;
        return Math.min(slots, unread);
    }

    static boolean applyRead(TLRPC.TL_forumTopic topic, int expectedTop, int readMaxId, int unreadCount, int mentionsUnread) {
        if (topic == null || readMaxId < topic.read_inbox_max_id ||
                (topic.topMessage != null && topic.topMessage.id != topic.top_message)) return false;
        if (topic.top_message != expectedTop) {
            // The old count describes a different suffix. Keep the cursor, never its stale count or mentions.
            if (expectedTop <= 0 || topic.top_message < expectedTop || readMaxId <= topic.read_inbox_max_id ||
                    (topic.topMessage == null && readMaxId < expectedTop)) return false;
            topic.unread_count = unreadLimit(topic, readMaxId, topic.unread_count);
            topic.read_inbox_max_id = readMaxId;
            if (topic.topMessage != null && !topic.topMessage.out && !topic.topMessage.from_scheduled) {
                topic.topMessage.unread = topic.unread_count > 0;
            }
            return true;
        }
        if (readMaxId == topic.read_inbox_max_id && (unreadCount > topic.unread_count || mentionsUnread > topic.unread_mentions_count)) {
            return false;
        }
        topic.read_inbox_max_id = readMaxId;
        topic.unread_count = unreadCount;
        if (mentionsUnread >= 0) topic.unread_mentions_count = mentionsUnread;
        return true;
    }

    public TLRPC.TL_forumTopic findTopic(long chatId, long topicId) {
        if (cacheLogin != null && !cacheLogin.isCurrent()) return null;
        LongSparseArray<TLRPC.TL_forumTopic> topicsMap = topicsMapByChatId.get(chatId);
        if (topicsMap != null) {
            TLRPC.TL_forumTopic topic = topicsMap.get(topicId);
            if (topic == null && getMessagesController().isMonoForum(-chatId)) {
                topic = topicsMap.get(monoForumTopicIdToTopicId(topicId));
            }

            return topic;
        }
        return null;
    }

    public String getTopicName(TLRPC.Chat chat, MessageObject message) {
        if (message.messageOwner.reply_to == null) {
            return null;
        }
        int topicId = message.messageOwner.reply_to.reply_to_top_id;
        if (topicId == 0) {
            topicId = message.messageOwner.reply_to.reply_to_msg_id;
        }
        if (topicId != 0) {
            TLRPC.TL_forumTopic topic = findTopic(chat.id, topicId);
            if (topic != null) {
                return topic.title;
            }
        }
        return "";
    }

    public CharSequence getTopicIconName(TLRPC.Chat chat, MessageObject message, TextPaint paint) {
        return getTopicIconName(chat, message, paint, null);
    }

    public CharSequence getTopicIconName(TLRPC.Chat chat, MessageObject message, TextPaint paint, Drawable[] drawableToSet) {
        if (message.messageOwner.reply_to == null) {
            return null;
        }
        int topicId = message.messageOwner.reply_to.reply_to_top_id;
        if (topicId == 0) {
            topicId = message.messageOwner.reply_to.reply_to_msg_id;
        }
        if (topicId != 0) {
            TLRPC.TL_forumTopic topic = findTopic(chat.id, topicId);
            if (topic != null) {
                return getTopicSpannedName(topic, paint, drawableToSet, false);
            }
        }
        return null;
    }

    private final static int[] countsTmp = new int[5];

    public int[] getForumUnreadCount(long chatId) {
        ArrayList<TLRPC.TL_forumTopic> topics = topicsByChatId.get(chatId);
        Arrays.fill(countsTmp, 0);
        if (topics != null) {
            for (int i = 0; i < topics.size(); i++) {
                TLRPC.TL_forumTopic topic = topics.get(i);
                countsTmp[0] += topic.unread_count > 0 ? 1 : 0;
                countsTmp[1] += topic.unread_mentions_count > 0 ? 1 : 0;
                countsTmp[2] += topic.unread_reactions_count > 0 ? 1 : 0;
                if (!getMessagesController().isDialogMuted(-chatId, topic.id)) {
                    countsTmp[3] += topic.unread_count;
                }
                countsTmp[4] += topic.unread_poll_votes_count;

            }
        }
        return countsTmp;
    }

    public void onTopicCreated(long dialogId, TLRPC.TL_forumTopic forumTopic, boolean saveInDatabase) {
        LongSparseArray<TLRPC.TL_forumTopic> map = topicsMapByChatId.get(-dialogId);
        if (findTopic(-dialogId, forumTopic.id) != null) {
            return;
        }
        if (map == null) {
            map = new LongSparseArray<>();
            topicsMapByChatId.put(-dialogId, map);
        }
        ArrayList<TLRPC.TL_forumTopic> list = topicsByChatId.get(-dialogId);
        if (list == null) {
            list = new ArrayList<>();
            topicsByChatId.put(-dialogId, list);
        }
        map.put(forumTopic.id, forumTopic);
        list.add(forumTopic);
        if (saveInDatabase) {
            getMessagesStorage().saveTopics(dialogId, Collections.singletonList(forumTopic), false, true, getConnectionsManager().getCurrentTime());
        }
        sortTopics(-dialogId, true);
    }

    public void saveTopics(long chatId) {
        ArrayList<TLRPC.TL_forumTopic> list = topicsByChatId.get(chatId);
        if (list != null) {
            boolean replace = getMessagesController().isMonoForum(-chatId) || hasCompleteTopicCounters(chatId);
            getMessagesStorage().saveTopics(-chatId, list, replace, true, getConnectionsManager().getCurrentTime());
        }
    }

    public void onTopicEdited(long dialogId, TLRPC.TL_forumTopic forumTopic) {
        getMessagesStorage().updateTopicData(dialogId, forumTopic, TOPIC_FLAG_ICON + TOPIC_FLAG_TITLE + TOPIC_FLAG_HIDE);
        sortTopics(-dialogId);
    }

    public void onTopicEditedServerSide(long dialogId, TL_update.TL_updateEditForumTopic update) {
        final TLRPC.TL_forumTopic forumTopic = new TLRPC.TL_forumTopic();
        forumTopic.id = update.topic_id;
        int flags = 0;
        if ((update.flags & 1) != 0) {
            forumTopic.title = update.title;
            flags |= TOPIC_FLAG_TITLE;
        }
        if ((update.flags & 2) != 0) {
            forumTopic.icon_emoji_id = update.icon_emoji_id;
            flags |= TOPIC_FLAG_ICON;
        }
        if ((update.flags & 4) != 0) {
            forumTopic.closed = update.closed;
            flags |= TOPIC_FLAG_CLOSE;
        }
        if ((update.flags & 8) != 0) {
            forumTopic.hidden = update.hidden;
            flags |= TOPIC_FLAG_HIDE;
        }
        if (flags == 0) {
            return;
        }
        updateTopicInUi(dialogId, forumTopic, flags);
        getMessagesStorage().updateTopicData(dialogId, forumTopic, flags);
    }

    public void deleteTopics(long chatId, ArrayList<Integer> topicIds) {
        ArrayList<TLRPC.TL_forumTopic> topicsArray = topicsByChatId.get(chatId);
        LongSparseArray<TLRPC.TL_forumTopic> topicsMap = topicsMapByChatId.get(chatId);
        if (topicsMap != null && topicsArray != null) {
            for (int i = 0; i < topicIds.size(); i++) {
                int topicId = topicIds.get(i);
                TLRPC.TL_forumTopic topic = topicsMap.get(topicId);
                topicsMap.remove(topicId);
                if (topic != null) {
                    topicsByTopMsgId.remove(messageHash(topic.top_message, chatId));
                    topicsArray.remove(topic);
                    forumPages.remove(chatId);
                }
            }
            sortTopics(chatId);
        }
        for (int i = 0; i < topicIds.size(); i++) {
            deleteTopic(chatId, topicIds.get(i), 0);
        }
    }

    private void deleteTopic(long chatId, int topicId, int offset) {
        TL_forum.TL_messages_deleteTopicHistory deleteTopicHistory = new TL_forum.TL_messages_deleteTopicHistory();
        deleteTopicHistory.peer = getMessagesController().getInputPeer(-chatId);
        deleteTopicHistory.top_msg_id = topicId;
        if (offset == 0) {
            getMessagesStorage().removeTopic(-chatId, topicId);
        }
        ConnectionsManager.getInstance(currentAccount).sendRequest(deleteTopicHistory, new RequestDelegate() {
            @Override
            public void run(TLObject response, TLRPC.TL_error error) {
                if (error == null) {
                    TLRPC.TL_messages_affectedHistory res = (TLRPC.TL_messages_affectedHistory) response;
                    getMessagesController().processNewChannelDifferenceParams(res.pts, res.pts_count, chatId);
                    if (res.offset > 0) {
                        deleteTopic(chatId, topicId, res.offset);
                    }
                }

            }
        });
    }

    public void toggleCloseTopic(long chatId, int topicId, boolean close) {
        TL_forum.TL_messages_editForumTopic req = new TL_forum.TL_messages_editForumTopic();
        req.peer = getMessagesController().getInputPeer(-chatId);
        req.topic_id = topicId;
        req.flags |= 4;
        req.closed = close;

        LongSparseArray<TLRPC.TL_forumTopic> topicsMap = topicsMapByChatId.get(chatId);
        if (topicsMap != null) {
            TLRPC.TL_forumTopic topic = topicsMap.get(topicId);
            if (topic != null) {
                topic.closed = close;
                getMessagesStorage().updateTopicData(-chatId, topic, TOPIC_FLAG_CLOSE);
            }
        }

        ConnectionsManager.getInstance(currentAccount).sendRequest(req, new RequestDelegate() {
            @Override
            public void run(TLObject response, TLRPC.TL_error error) {
                if (error == null) {

                }
            }
        });
    }

    public ArrayList<Integer> getCurrentPinnedOrder(long chatId) {
        ArrayList<TLRPC.TL_forumTopic> topics = getTopics(chatId);
        ArrayList<Integer> newOrder = new ArrayList<>();
        if (topics != null) {
            for (int i = 0; i < topics.size(); ++i) {
                TLRPC.TL_forumTopic topic = topics.get(i);
                if (topic == null) {
                    continue;
                }
                if (topic.pinned) {
                    newOrder.add(topic.id);
                }
            }
        }
        return newOrder;
    }

    public void applyPinnedOrder(long chatId, ArrayList<Integer> order) {
        applyPinnedOrder(chatId, order, true);
    }

    public void applyPinnedOrder(long chatId, ArrayList<Integer> order, boolean notify) {
        if (order == null) {
            return;
        }

        ArrayList<TLRPC.TL_forumTopic> topics = getTopics(chatId);
        boolean updated = false;
        if (topics != null) {
            for (int i = 0; i < topics.size(); ++i) {
                TLRPC.TL_forumTopic topic = topics.get(i);
                if (topic == null) {
                    continue;
                }
                int newPinnedOrder = order.indexOf(topic.id);
                boolean newPinned = newPinnedOrder >= 0;
                if (topic.pinned != newPinned || newPinned && topic.pinnedOrder != newPinnedOrder) {
                    updated = true;
                    topic.pinned = newPinned;
                    topic.pinnedOrder = newPinnedOrder;
                    getMessagesStorage().updateTopicData(chatId, topic, TopicsController.TOPIC_FLAG_PIN);
                }
            }
        } else {
            updated = true;
        }

        if (notify && updated) {
            AndroidUtilities.runOnUIThread(() -> {
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_SELECT_DIALOG);
            });
        }
    }

    public void toggleShowTopic(long chatId, int topicId, boolean show) {
        TL_forum.TL_messages_editForumTopic req = new TL_forum.TL_messages_editForumTopic();
        req.peer = getMessagesController().getInputPeer(-chatId);
        req.topic_id = topicId;
        req.flags = 8;
        boolean wasHidden = show;
        req.hidden = !show;

        TLRPC.TL_forumTopic topic = findTopic(chatId, topicId);
        if (topic != null) {
            wasHidden = topic.hidden;
            topic.hidden = req.hidden;
            if (topic.hidden) {
                topic.closed = true;
//                topic.pinned = true;
//                ArrayList<Integer> order = getCurrentPinnedOrder(chatId);
//                order.remove((Integer) topicId);
//                order.add(0, topicId);
//                applyPinnedOrder(chatId, order);
            }
            updateTopicInUi(-chatId, topic, TOPIC_FLAG_PIN | TOPIC_FLAG_HIDE | TOPIC_FLAG_CLOSE);
            getMessagesStorage().updateTopicData(-chatId, topic, TOPIC_FLAG_PIN | TOPIC_FLAG_HIDE | TOPIC_FLAG_CLOSE);
        }

        ConnectionsManager.getInstance(currentAccount).sendRequest(req, null);
    }

    public void toggleViewForumAsMessages(long channelId, boolean enabled) {
        TLRPC.TL_channels_toggleViewForumAsMessages request = new TLRPC.TL_channels_toggleViewForumAsMessages();
        request.channel_id = getMessagesController().getInputChannel(channelId);
        request.enabled = enabled;
        getConnectionsManager().sendRequest(request, (res, err) -> {
            if (res != null) {
                getMessagesController().processUpdates((TLRPC.Updates) res, false);
            }
        });
    }

    public void pinTopic(long chatId, int topicId, boolean pin) {
        TL_forum.TL_messages_updatePinnedForumTopic req = new TL_forum.TL_messages_updatePinnedForumTopic();
        req.peer = getMessagesController().getInputPeer(-chatId);
        req.topic_id = topicId;
        req.pinned = pin;

        ArrayList<Integer> prevOrder = getCurrentPinnedOrder(chatId);
        ArrayList<Integer> newOrder = new ArrayList<>(prevOrder);
        newOrder.remove((Integer) topicId);
        if (pin) {
            newOrder.add(0, topicId);
        }
        applyPinnedOrder(chatId, newOrder);

        ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> {
            if (error != null) {
                if ("PINNED_TOO_MUCH".equals(error.text)) {
                    applyPinnedOrder(chatId, prevOrder);
                    AndroidUtilities.runOnUIThread(() -> {
                        ExpressiveHostBridge.showToast(
                            LocaleController.formatString(R.string.LimitReachedPinnedTopics, MessagesController.getInstance(currentAccount).config.topicsPinnedLimit.get())
                        );
                    });
                } else if ("PINNED_TOPIC_NOT_MODIFIED".equals(error.text)) {
                    reloadTopics(chatId, false);
                }
            }
        });
    }

    public static int monoForumTopicIdToTopicId(long id) {
        return Long.hashCode(id);
    }

    public static ArrayList<TLRPC.TL_forumTopic> monoForumTopicToTopic(ArrayList<TLRPC.savedDialog> dialogs) {
        ArrayList<TLRPC.TL_forumTopic> result = new ArrayList<>(dialogs.size());
        for (TLRPC.savedDialog dialog : dialogs) {
            if (dialog instanceof TLRPC.TL_monoForumDialog) {
                result.add(monoForumTopicToTopic((TLRPC.TL_monoForumDialog) dialog));
            }
        }
        return result;
    }

    public static TLRPC.TL_forumTopic monoForumTopicToTopic(TLRPC.TL_monoForumDialog tlMonoForumDialog) {
        final long topicId = DialogObject.getPeerDialogId(tlMonoForumDialog.peer);
        TLRPC.TL_forumTopic result = new TLRPC.TL_forumTopic();
        result.id = monoForumTopicIdToTopicId(topicId);
        result.title = Long.toString(topicId);
        result.top_message = tlMonoForumDialog.top_message;
        result.read_inbox_max_id = tlMonoForumDialog.read_inbox_max_id;
        result.read_outbox_max_id = tlMonoForumDialog.read_outbox_max_id;
        result.unread_reactions_count = tlMonoForumDialog.unread_reactions_count;
        result.unread_count = tlMonoForumDialog.unread_count;
        result.draft = tlMonoForumDialog.draft;
        result.notify_settings = new TLRPC.TL_peerNotifySettings();
        result.from_id = tlMonoForumDialog.peer;
        result.nopaid_messages_exception = tlMonoForumDialog.nopaid_messages_exception;
        return result;
    }

    public static CharSequence getTopicSpannedName(TLRPC.ForumTopic topic, TextPaint paint, Drawable[] drawableToSet, boolean isDialog) {
        if (topic instanceof TLRPC.TL_forumTopic) {
            return ((TLRPC.TL_forumTopic) topic).title != null ? ((TLRPC.TL_forumTopic) topic).title : "";
        }
        return "";
    }

    public void reorderPinnedTopics(long chatId, ArrayList<Integer> topics) {
        TL_forum.TL_messages_reorderPinnedForumTopics req = new TL_forum.TL_messages_reorderPinnedForumTopics();
        req.peer = getMessagesController().getInputPeer(-chatId);
        if (topics != null) {
            req.order.addAll(topics);
        }
        req.force = true;
        applyPinnedOrder(chatId, topics, false);
        ConnectionsManager.getInstance(currentAccount).sendRequest(req, null);
    }

    public void updateMentionsUnread(long dialogId, long topicId, int topicMentionsCount) {
        updateMentionsUnread(dialogId, topicId, topicMentionsCount, 0, null, getUserConfig().captureLogin());
    }

    // A receipt owns its message IDs, but its absolute counter belongs only to the old top.
    static boolean applyMentionReceipt(TLRPC.TL_forumTopic topic, int top, int left, HashSet<Integer> consumed) {
        if (topic.topMessage != null && consumed.contains(topic.topMessage.id)) topic.topMessage.media_unread = false;
        if (topic.top_message != top || (topic.topMessage != null && topic.topMessage.id != top) ||
                topic.unread_mentions_count < left || topic.unread_mentions_count > (long) left + consumed.size()) return false;
        topic.unread_mentions_count = left;
        return true;
    }

    void updateMentionsUnread(long dialogId, long topicId, int topicMentionsCount, int expectedTop,
                              HashSet<Integer> consumed, UserConfig.Login owner) {
        AndroidUtilities.runOnUIThread(() -> {
            if (!owner.isCurrent()) return;
            TLRPC.TL_forumTopic topic = findTopic(-dialogId, topicId);
            if (topic != null) {
                if (consumed == null) {
                    topic.unread_mentions_count = topicMentionsCount;
                } else if (!applyMentionReceipt(topic, expectedTop, topicMentionsCount, consumed)) {
                    recheckCounters(-dialogId, topic);
                }
                sortTopics(-dialogId, true);
            }
        });
    }

    public int updateReactionsUnread(long dialogId, long topicId, int count, boolean increment) {
        TLRPC.TL_forumTopic topic = findTopic(-dialogId, topicId);
        int totalCount = -1;
        if (topic != null) {
            if (increment) {
                topic.unread_reactions_count += count;
                if (topic.unread_reactions_count < 0) {
                    topic.unread_reactions_count = 0;
                }
            } else {
                topic.unread_reactions_count = count;
            }
            totalCount = topic.unread_reactions_count;
            sortTopics(-dialogId, true);
        }
        return totalCount;
    }

    public int updatePollVotesUnread(long dialogId, long topicId, int count, boolean increment) {
        TLRPC.TL_forumTopic topic = findTopic(-dialogId, topicId);
        int totalCount = -1;
        if (topic != null) {
            if (increment) {
                topic.unread_poll_votes_count += count;
                if (topic.unread_poll_votes_count < 0) {
                    topic.unread_poll_votes_count = 0;
                }
            } else {
                topic.unread_poll_votes_count = count;
            }
            totalCount = topic.unread_poll_votes_count;
            sortTopics(-dialogId, true);
        }
        return totalCount;
    }

    public void markAllReactionsAsRead(long chatId, long topicId) {
        TLRPC.TL_forumTopic topic = findTopic(chatId, topicId);
        if (topic != null && topic.unread_reactions_count > 0) {
            topic.unread_reactions_count = 0;
            sortTopics(chatId);
        }
    }

    public void markAllPollVotesAsRead(long chatId, long topicId) {
        TLRPC.TL_forumTopic topic = findTopic(chatId, topicId);
        if (topic != null && topic.unread_poll_votes_count > 0) {
            topic.unread_poll_votes_count = 0;
            sortTopics(chatId);
        }
    }

    public void markAllReactionsAsRead(long chatId) {
        ArrayList<TLRPC.TL_forumTopic> topics = getTopics(chatId);
        if (topics != null) {
            for (int i = 0; i < topics.size(); ++i) {
                TLRPC.TL_forumTopic topic = topics.get(i);
                if (topic == null) {
                    continue;
                }
                topic.unread_reactions_count = 0;
            }
            sortTopics(chatId);
        }
    }

    public void markAllPollVotesAsRead(long chatId) {
        ArrayList<TLRPC.TL_forumTopic> topics = getTopics(chatId);
        if (topics != null) {
            for (int i = 0; i < topics.size(); ++i) {
                TLRPC.TL_forumTopic topic = topics.get(i);
                if (topic == null) {
                    continue;
                }
                topic.unread_poll_votes_count = 0;
            }
            sortTopics(chatId);
        }
    }

    LongSparseArray<TopicsLoadOffset> offsets = new LongSparseArray<>();

    public TopicsLoadOffset getLoadOffset(long chatId) {
        TopicsLoadOffset offset = offsets.get(chatId);
        if (offset != null) {
            return offset;
        }
        return new TopicsLoadOffset();
//        SharedPreferences sharedPreferences = getUserConfig().getPreferences();
//        TopicsLoadOffset topicsLoadOffset = new TopicsLoadOffset();
//        topicsLoadOffset.lastMessageId = sharedPreferences.getInt("topics_load_offset_message_id_" + chatId, 0);
//        topicsLoadOffset.lastMessageDate = sharedPreferences.getInt("topics_load_offset_date_" + chatId, 0);
//        topicsLoadOffset.lastMessageId = sharedPreferences.getInt("topics_load_offset_topic_id_" + chatId, 0);
//        return topicsLoadOffset;
    }

    public void saveLoadOffset(long chatId, int lastMessageId, int lastMessageDate, long lastTopicId) {
        TopicsLoadOffset offset = new TopicsLoadOffset();
        offset.lastMessageId = lastMessageId;
        offset.lastMessageDate = lastMessageDate;
        offset.lastTopicId = lastTopicId;
        offsets.put(chatId, offset);
//        SharedPreferences.Editor editor = getUserConfig().getPreferences().edit();
//        editor.putInt("topics_load_offset_message_id_" + chatId, lastMessageId);
//        editor.putInt("topics_load_offset_date_" + chatId, lastMessageDate);
//        editor.putInt("topics_load_offset_topic_id_" + chatId, lastTopicId);
//        editor.apply();
    }

    public void clearLoadingOffset(long chatId) {
        offsets.remove(chatId);
//        SharedPreferences.Editor editor = getUserConfig().getPreferences().edit();
//        editor.remove("topics_load_offset_message_id_" + chatId);
//        editor.remove("topics_load_offset_date_" + chatId);
//        editor.remove("topics_load_offset_topic_id_" + chatId);
//        editor.apply();
    }

    public boolean endIsReached(long chatId) {
        return endIsReached.get(chatId, 0) == 1;
    }

    public void processUpdate(List<TopicUpdate> topicUpdates) {
        AndroidUtilities.runOnUIThread(() -> {
            HashSet<Long> changedDialogs = new HashSet<>();
            LongSparseArray<ArrayList<TLRPC.TL_forumTopic>> topicsToReload = null;
            for (int i = 0; i < topicUpdates.size(); i++) {
                TopicUpdate update = topicUpdates.get(i);
                if (update.reloadTopic) {
                    if (topicsToReload == null) {
                        topicsToReload = new LongSparseArray<>();
                    }
                    ArrayList<TLRPC.TL_forumTopic> arrayList = topicsToReload.get(update.dialogId);
                    if (arrayList == null) {
                        arrayList = new ArrayList<>();
                        topicsToReload.put(update.dialogId, arrayList);
                    }
                    TLRPC.TL_forumTopic forumTopic = new TLRPC.TL_forumTopic();
                    if (ChatObject.isMonoForum(currentAccount, update.dialogId)) {
                        forumTopic.from_id = new TLRPC.TL_peerUser();
                        forumTopic.from_id.user_id = update.topicId;
                    } else {
                        forumTopic.id = (int) update.topicId;
                    }
                    arrayList.add(forumTopic);
                } else {
                    TLRPC.TL_forumTopic topic = findTopic(-update.dialogId, update.topicId);
                    if (topic != null) {
                        if (update.onlyCounters) {
                            if (update.unreadCount >= 0) {
                                topic.unread_count = update.unreadCount;
                            }
                            if (update.unreadMentions >= 0) {
                                topic.unread_mentions_count = update.unreadMentions;
                            }
                        } else {
                            topicsByTopMsgId.remove(messageHash(topic.top_message, -update.dialogId));
                            topic.topMessage = update.topMessage;
                            topic.groupedMessages = update.groupedMessages;
                            topic.top_message = update.topMessageId;
                            topic.unread_count = update.unreadCount;
                            topic.unread_mentions_count = update.unreadMentions;
                            if (topic.top_message != 0) topicsByTopMsgId.put(messageHash(topic.top_message, -update.dialogId), topic);
                        }
                        if (update.totalMessagesCount >= 0) {
                            topic.totalMessagesCount = update.totalMessagesCount;
                        }
                        changedDialogs.add(-update.dialogId);
                    }
                    if (topic != null && update.checkForDelete) {
                        topic.totalMessagesCount = 0;
                        getTopicRepliesCount(update.dialogId, update.topicId);
                    }
                }
            }
            for (Long changedDialog : changedDialogs) {
                sortTopics(changedDialog, true);
            }

            if (topicsToReload != null) {
                for (int i = 0; i < topicsToReload.size(); i++) {
                    long dialogId = topicsToReload.keyAt(i);
                    ArrayList<TLRPC.TL_forumTopic> topics = topicsToReload.valueAt(i);
                    reloadTopics(-dialogId, topics, null);
                }
            }

        });
    }

    public boolean isLoading(long chatId) {
        return topicLoads.get(chatId) != null && (topicsByChatId.get(chatId) == null || topicsByChatId.get(chatId).isEmpty());
    }

    public void onTopicsDeletedServerSide(long chatId, long topicId) {
        ArrayList<MessagesStorage.TopicKey> key = new ArrayList<>(1);
        key.add(MessagesStorage.TopicKey.of(-chatId, topicId));
        onTopicsDeletedServerSide(key);
    }

    public void onTopicsDeletedServerSide(ArrayList<MessagesStorage.TopicKey> topicsToDelete) {
        AndroidUtilities.runOnUIThread(() -> {
            HashSet<Long> changedChatId = new HashSet<>();
            for (int i = 0; i < topicsToDelete.size(); i++) {
                MessagesStorage.TopicKey topicKey = topicsToDelete.get(i);
                long chatId = -topicKey.dialogId;
                LongSparseArray<TLRPC.TL_forumTopic> topicsMap = topicsMapByChatId.get(chatId);
                if (topicsMap != null) {
                    topicsMap.remove(topicKey.topicId);
                }
                ArrayList<TLRPC.TL_forumTopic> topics = topicsByChatId.get(chatId);
                if (topics != null) {
                    for (int k = 0; k < topics.size(); k++) {
                        if ((getMessagesController().isMonoForum(topicKey.dialogId) ? DialogObject.getPeerDialogId(topics.get(k).from_id) : topics.get(k).id) == topicKey.topicId) {
                            topics.remove(k);
                            forumPages.remove(chatId);
                            getNotificationCenter().postNotificationName(NotificationCenter.dialogDeleted, -chatId, topicKey.topicId);
                            changedChatId.add(chatId);
                            break;
                        }
                    }
                }

            }
            for (Long chatId : changedChatId) {
                sortTopics(chatId, true);
            }
        });
    }

    public void reloadTopics(long chatId) {
        reloadTopics(chatId, true);
    }

    public void reloadTopics(long chatId, boolean fromCache) {
        AndroidUtilities.runOnUIThread(() -> {
            getUserConfig().getPreferences().edit().remove("topics_end_reached_" + chatId).apply();
            topicsByChatId.remove(chatId);
            topicsMapByChatId.remove(chatId);
            endIsReached.delete(chatId);
            topicLoads.remove(chatId);
            forumPages.remove(chatId);
            clearLoadingOffset(chatId);

            TLRPC.Chat chat = getMessagesController().getChat(chatId);
            if (chat != null && (chat.forum || chat.monoforum)) {
                loadTopics(chatId, fromCache, LOAD_TYPE_PRELOAD);
            }
            sortTopics(chatId);
        });
    }

    public void databaseCleared() {
        AndroidUtilities.runOnUIThread(() -> {
            clearTopicCache();

            SharedPreferences.Editor editor = getUserConfig().getPreferences().edit();
            for (String key : getUserConfig().getPreferences().getAll().keySet()) {
                if (key.startsWith("topics_load_offset_message_id_")) {
                    editor.remove(key);
                }
                if (key.startsWith("topics_load_offset_date_")) {
                    editor.remove(key);
                }
                if (key.startsWith("topics_load_offset_topic_id_")) {
                    editor.remove(key);
                }
                if (key.startsWith("topics_end_reached_")) {
                    editor.remove(key);
                }
            }
            editor.apply();
        });
    }

    public void updateReadOutbox(HashMap<MessagesStorage.TopicKey, Integer> topicsReadOutbox) {
        AndroidUtilities.runOnUIThread(() -> {
            HashSet<Long> updatedChats = new HashSet<>();
            for (MessagesStorage.TopicKey topicKey : topicsReadOutbox.keySet()) {
                int value = topicsReadOutbox.get(topicKey);
                TLRPC.TL_forumTopic topic = findTopic(-topicKey.dialogId, topicKey.topicId);
                if (topic != null) {
                    topic.read_outbox_max_id = Math.max(topic.read_outbox_max_id, value);
                    updatedChats.add(-topicKey.dialogId);
                    if (topic.topMessage != null && topic.read_outbox_max_id >= topic.topMessage.id) {
                        topic.topMessage.unread = false;
                    }
                }
            }
            //TODO topics
            // optimize move to mask update
            for (Long chatId : updatedChats) {
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.topicsDidLoaded, chatId, true);
            }
        });
    }

    public void updateTopicInUi(long dialogId, TLRPC.TL_forumTopic forumTopic, int flags) {
        TLRPC.TL_forumTopic topic = findTopic(-dialogId, forumTopic.id);
        if (topic != null) {
            if ((flags & TOPIC_FLAG_TITLE) != 0) {
                topic.title = forumTopic.title;
            }
            if ((flags & TOPIC_FLAG_ICON) != 0) {
                topic.icon_emoji_id = forumTopic.icon_emoji_id;
            }
            if ((flags & TOPIC_FLAG_CLOSE) != 0) {
                topic.closed = forumTopic.closed;
            }
            if ((flags & TOPIC_FLAG_PIN) != 0) {
                topic.pinned = forumTopic.pinned;
            }
            if ((flags & TOPIC_FLAG_HIDE) != 0) {
                topic.hidden = forumTopic.hidden;
            }
            sortTopics(-dialogId);
        }
    }

    public void processEditedMessages(LongSparseArray<ArrayList<MessageObject>> editingMessagesFinal) {
        HashSet<Long> changedChatId = new HashSet<>();
        for (int i = 0; i < editingMessagesFinal.size(); i++) {
            ArrayList<MessageObject> messageObjects = editingMessagesFinal.valueAt(i);
            for (int j = 0; j < messageObjects.size(); j++) {
                TLRPC.TL_forumTopic topic = topicsByTopMsgId.get(messageHash(messageObjects.get(j).getId(), -messageObjects.get(j).getDialogId()));
                if (topic != null) {
                    topic.topMessage = messageObjects.get(j).messageOwner;
                    changedChatId.add(-messageObjects.get(j).getDialogId());
                }
            }
        }
        for (Long chatId : changedChatId) {
            sortTopics(chatId, true);
        }
    }

    public void processEditedMessage(TLRPC.Message newMsg) {
        TLRPC.TL_forumTopic topic = topicsByTopMsgId.get(messageHash(newMsg.id, -newMsg.dialog_id));
        if (topic != null) {
            topic.topMessage = newMsg;
            sortTopics(-newMsg.dialog_id, true);
        }
    }

    public void loadTopic(long chatId, long topicId, Runnable runnable) {
        final UserConfig.Login owner = currentLogin();
        getMessagesStorage().loadTopics(-chatId, topics -> {
            AndroidUtilities.runOnUIThread(() -> {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("loaded from cache " + chatId + " topics_count=" + (topics == null ? 0 : topics.size()));
                }

                if (owner != cacheLogin || !owner.isCurrent()) return;
                processTopics(chatId, topics, null, true, LOAD_TYPE_PRELOAD, -1);
                sortTopics(chatId);
                if (findTopic(chatId, topicId) != null) {
                    runnable.run();
                } else {
                    ArrayList<TLRPC.TL_forumTopic> topicToReload = new ArrayList<>();
                    TLRPC.TL_forumTopic topic = new TLRPC.TL_forumTopic();
                    topic.id = (int) topicId;
                    reloadTopics(chatId, topicToReload, runnable);
                }
            });
        });
    }

    private class TopicsLoadOffset {
        int lastMessageId;
        int lastMessageDate;
        long lastTopicId;
    }

    public static class TopicUpdate {
        public int totalMessagesCount = -1;
        long dialogId;
        long topicId;
        int unreadMentions;
        int unreadCount;
        int topMessageId;
        TLRPC.Message topMessage;
        ArrayList<MessageObject> groupedMessages;
        boolean reloadTopic;
        boolean onlyCounters;
        boolean checkForDelete;
    }


    public void onTopicFragmentResume(long chatId) {
        int v = openedTopicsByChatId.get(chatId, 0);
        openedTopicsByChatId.put(chatId, v + 1);
        sortTopics(chatId);
    }

    public void onTopicFragmentPause(long chatId) {
        int v = openedTopicsByChatId.get(chatId, 0);
        v--;
        if (v < 0) {
            v = 0;
        }
        openedTopicsByChatId.put(chatId, v);
    }

    public void getTopicRepliesCount(long dialogId, long topicId) {
        TLRPC.TL_forumTopic topic = findTopic(-dialogId, topicId);
        if (topic != null) {
            if (topic.totalMessagesCount == 0) {
                TLObject request;
                if (getMessagesController().isMonoForum(dialogId)) {
                    TLRPC.TL_messages_getSavedHistory req = new TLRPC.TL_messages_getSavedHistory();
                    req.peer = getMessagesController().getInputPeer(topicId);
                    req.parent_peer = getMessagesController().getInputPeer(dialogId);
                    req.limit = 1;
                    request = req;
                } else {
                    TLRPC.TL_messages_getReplies req = new TLRPC.TL_messages_getReplies();
                    req.peer = getMessagesController().getInputPeer(dialogId);
                    req.msg_id = (int) topicId;
                    req.limit = 1;
                    request = req;
                }
                getConnectionsManager().sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                    if (response != null) {
                        TLRPC.messages_Messages messages = (TLRPC.messages_Messages) response;
                        topic.totalMessagesCount = messages.count;
                        getMessagesStorage().updateTopicData(dialogId, topic, TOPIC_FLAG_TOTAL_MESSAGES_COUNT);
                        if (messages.count == 0 && getMessagesController().isMonoForum(dialogId)) {
                            getMessagesStorage().removeTopic(dialogId, topicId);
                            onTopicsDeletedServerSide(-dialogId, topicId);
                        }

                        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.topicsDidLoaded, -dialogId, true);
                    }
                }));
            }
        }
    }

    public int getTopicsCount(long chatId) {
        if (endIsReached(chatId)) {
            ArrayList<TLRPC.TL_forumTopic> topics = getTopics(chatId);
            return topics != null ? topics.size() : 0;
        }
        return 0;
    }


    public static long calculateHashSavedDialogs(ArrayList<TLRPC.TL_forumTopic> topics, int start, int limit) {
        if (topics == null) {
            return 0;
        }
        if (topics.size() < start + limit) {
            return 0;
        }

        long hash = 0;
        for (int i = start; i < (start + limit); i++) {
            final TLRPC.TL_forumTopic topic = topics.get(i);
            final TLRPC.Message message = topic.topMessage;
            if (message == null || message.id != topic.top_message) {
                return 0;
            }

            final long date = (message.flags & TLRPC.MESSAGE_FLAG_EDITED) != 0 ? message.edit_date : message.date;

            hash = MediaDataController.calcHash(hash, topic.pinned ? 1 : 0);
            hash = MediaDataController.calcHash(hash, Math.abs(DialogObject.getPeerDialogId(topic.from_id)));
            hash = MediaDataController.calcHash(hash, topic.top_message);
            hash = MediaDataController.calcHash(hash, date);
        }

        return hash;
    }
}
