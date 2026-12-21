package org.telegram.ui.expressive

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

/** How long a message has to stay on screen before it counts as seen. */
internal const val SEEN_DWELL_MS = 600L

/**
 * Names the mention this message still has to be reported for, or null. Being on screen is enough for most messages;
 * voice and round video have to be [opened]. A voice message played in its bubble and self-destructing media report
 * themselves, and a deleted message that is only kept here no longer counts anywhere.
 */
internal fun CachedMessage.unseenMention(opened: Boolean = false): String? {
    val message = source ?: return null
    if (mine || id <= 0 || antiDeleted || !message.mentioned || !message.media_unread) return null
    if ((message.media?.ttl_seconds ?: 0) > 0) return null
    if (!opened && (MessageObject.isVoiceMessage(message) || MessageObject.isRoundVideoMessage(message))) return null
    return "mention:$id"
}

/** Names the unread reactions themselves, so that one more reaction to the same message is reported again. */
internal fun CachedMessage.unseenReactions(): String? {
    val unread = source?.reactions?.recent_reactions?.filter { it.unread }.orEmpty()
    if (id <= 0 || antiDeleted || unread.isEmpty()) return null
    return unread.joinToString(",", "reactions:$id:") { "${MessageObject.getPeerId(it.peer_id)}@${it.date}" }
}

/** What is still unseen, by list item key and then by name, [topicEnds] being messages that close an unread topic. Empty for nearly every chat. */
internal fun unseenContent(
    items: List<ChatDisplayItem>, topicEnds: Set<Int> = emptySet(), unreadFromJump: CachedMessage? = null
): Map<Any, Map<String, CachedMessage>> {
    val out = HashMap<Any, Map<String, CachedMessage>>()
    for (item in items) {
        val names = LinkedHashMap<String, CachedMessage>()
        for (row in if (item is ChatDisplayItem.Album) item.items else listOf(item.lead)) {
            // A cached copy can predate a server mention or reaction. Bind evidence to this exact row,
            // never a replacement for a missing, deleted or merely requested message.
            val evidence = unreadFromJump?.takeIf {
                it.id == row.id && !row.antiDeleted && (it.unseenMention() != null || it.unseenReactions() != null)
            } ?: row
            evidence.unseenMention()?.let { names[it] = evidence }
            evidence.unseenReactions()?.let { names[it] = evidence }
            if (row.id in topicEnds) names["topic:${row.id}"] = row
        }
        if (names.isNotEmpty()) out[item.key] = names
    }
    return out
}

/** Half of a message is enough, or half of the window for a message taller than the window. */
internal fun isSeenOnScreen(offset: Int, size: Int, viewportStart: Int, viewportEnd: Int): Boolean {
    val visible = minOf(offset + size, viewportEnd) - maxOf(offset, viewportStart)
    return visible > 0 && (visible * 2 >= size || visible * 2 >= viewportEnd - viewportStart)
}

/** Calls [onSeen] with whatever stayed in [visible] for [dwellMs] without leaving it in between. */
internal suspend fun <T> collectDwelled(visible: Flow<Set<T>>, dwellMs: Long, onSeen: (Set<T>) -> Unit) = coroutineScope {
    val arrivals = HashMap<T, Any>()
    visible.collect { now ->
        arrivals.keys.retainAll(now)
        val fresh = now - arrivals.keys
        if (fresh.isNotEmpty()) {
            val arrival = Any()
            fresh.forEach { arrivals[it] = arrival }
            launch {
                delay(dwellMs)
                val stayed = fresh.filterTo(LinkedHashSet()) { arrivals[it] === arrival }
                if (stayed.isNotEmpty()) onSeen(stayed)
            }
        }
    }
}

/** Hands messages with unseen mentions or reactions, and in a forum those that end a topic, to [onSeen] once they have been on screen for a moment. */
@Composable
internal fun SeenContentEffect(
    items: List<ChatDisplayItem>, position: LazyListState, active: Boolean, key: ChatKey? = null,
    unreadFromJump: CachedMessage? = null, onSeen: (List<CachedMessage>) -> Unit
) {
    val topicEnds = rememberUnreadTopicEnds(key)
    val unseen by rememberUpdatedState(remember(items, topicEnds, unreadFromJump) { unseenContent(items, topicEnds, unreadFromJump) })
    val latestOnSeen by rememberUpdatedState(onSeen)
    LaunchedEffect(position, active) {
        if (!active) return@LaunchedEffect
        val visible = snapshotFlow<Set<String>> {
            val waiting = unseen
            // The layout is only looked at while something waits, so scrolling an ordinary chat costs nothing here.
            if (waiting.isEmpty()) emptySet() else {
                val window = position.layoutInfo
                window.visibleItemsInfo
                    .filter { isSeenOnScreen(it.offset, it.size, window.viewportStartOffset, window.viewportEndOffset) }
                    .flatMapTo(LinkedHashSet<String>()) { waiting[it.key]?.keys.orEmpty() }
            }
        }
        collectDwelled(visible, SEEN_DWELL_MS) { names ->
            val rows = unseen.values.flatMap { waiting -> waiting.filterKeys { it in names }.values }.distinctBy { it.id }
            if (rows.isNotEmpty()) latestOnSeen(rows)
        }
    }
}

/**
 * Tells the server which mentions and reactions were seen in one open chat, and takes them off the badges in the chat
 * list. Main thread only.
 */
internal class SeenContentReporter(private val key: ChatKey) {
    private val reported = HashSet<String>()
    private var unanswered = 0

    fun report(rows: List<CachedMessage>, opened: Boolean = false) {
        val slot = key.account.slot
        if (isSecretDialog(key.dialogId) || !permissionIdentityValid(key) || UserConfig.selectedAccount != slot) return
        if (key.topicId == 0L) readForumTopics(slot, key.dialogId) { topic -> rows.any { it.id == topic.top_message } }
        val mentions = rows.filter { row -> row.unseenMention(opened)?.let(reported::add) == true }
        val reacted = rows.filter { row -> row.unseenReactions()?.let(reported::add) == true }
        if (mentions.isEmpty() && reacted.isEmpty()) return
        // The badges go down at once by what was seen here, which is only a guess: the local counts miss some reads, such
        // as those in a forum topic. The server's own counts follow once it has heard of this.
        if (mentions.isNotEmpty()) subtractMentions(key, mentions)
        if (reacted.isNotEmpty()) subtractReactions(key, reacted)
        val controller = MessagesController.getInstance(slot)
        val chat = controller.getChat(-key.dialogId)
        val ids = (mentions + reacted).mapTo(ArrayList()) { it.id }
        val request: TLObject = if (ChatObject.isChannel(chat)) TLRPC.TL_channels_readMessageContents().apply {
            channel = MessagesController.getInputChannel(chat)
            id = ids
        } else TLRPC.TL_messages_readMessageContents().apply { id = ids }
        unanswered++
        ConnectionsManager.getInstance(slot).sendRequest(request) { response, _ ->
            (response as? TLRPC.TL_messages_affectedMessages)?.let { controller.processNewDifferenceParams(-1, it.pts, -1, it.pts_count) }
            // Counts fetched while another report is under way would be out of date on arrival.
            AndroidUtilities.runOnUIThread { if (--unanswered == 0 && key.account.isCurrent()) refreshBadges(key) }
        }
    }
}

private fun subtractMentions(key: ChatKey, rows: List<CachedMessage>) {
    val slot = key.account.slot
    for (row in rows) {
        row.source?.media_unread = false
        MessagesStorage.getInstance(slot).markMentionMessageAsRead(key.dialogId, row.id, key.dialogId)
    }
    NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.messagesReadContent, key.dialogId, rows.mapTo(ArrayList()) { it.id })
}

private fun subtractReactions(key: ChatKey, rows: List<CachedMessage>) {
    val slot = key.account.slot
    val controller = MessagesController.getInstance(slot)
    val storage = MessagesStorage.getInstance(slot)
    for (row in rows) {
        val source = row.source ?: continue
        source.reactions?.recent_reactions?.forEach { it.unread = false }
        // A forum keeps a copy of the message and a count of its own for every topic.
        val topicId = MessageObject(slot, source, false, false).getTopicId()
        storage.markMessageReactionsAsRead(key.dialogId, topicId, row.id)
        if (topicId != 0L) {
            controller.topicsController.updateReactionsUnread(key.dialogId, topicId, -1, true)
            storage.updateUnreadReactionsCount(key.dialogId, topicId, -1, true)
        }
    }
    val known = controller.dialogs_dict.get(key.dialogId)?.unread_reactions_count ?: 0
    setUnreadReactions(slot, key.dialogId, (known - rows.size).coerceAtLeast(0))
}

private fun refreshBadges(key: ChatKey) {
    val slot = key.account.slot
    val controller = MessagesController.getInstance(slot)
    if (controller.dialogs_dict.get(key.dialogId) == null) return
    val request = TLRPC.TL_messages_getPeerDialogs().apply {
        peers.add(TLRPC.TL_inputDialogPeer().apply { peer = controller.getInputPeer(key.dialogId) })
    }
    ConnectionsManager.getInstance(slot).sendRequest(request) { response, _ ->
        val dialog = (response as? TLRPC.TL_messages_peerDialogs)?.dialogs?.firstOrNull() ?: return@sendRequest
        AndroidUtilities.runOnUIThread {
            if (key.account.isCurrent()) {
                MessagesStorage.getInstance(slot).resetMentionsCount(key.dialogId, 0L, dialog.unread_mentions_count)
                setUnreadReactions(slot, key.dialogId, dialog.unread_reactions_count)
            }
        }
    }
}

private fun setUnreadReactions(slot: Int, dialogId: Long, count: Int) {
    val dialog = MessagesController.getInstance(slot).dialogs_dict.get(dialogId) ?: return
    if (dialog.unread_reactions_count == count) return
    dialog.unread_reactions_count = count
    MessagesStorage.getInstance(slot).updateUnreadReactionsCount(dialogId, 0L, count)
    NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_REACTIONS_READ)
}

/** Marking a chat as read by hand leaves no badge behind, wherever the mentions and reactions are. [only] one kind of them, if given. */
internal fun clearMentionAndReactionBadges(slot: Int, dialogId: Long, topicId: Long = 0L, only: UnreadJump? = null) {
    if (isSecretDialog(dialogId)) return
    val controller = MessagesController.getInstance(slot)
    val dialog = controller.dialogs_dict.get(dialogId) ?: return
    // A comment thread has no counters of its own, and neither does a topic that is not loaded.
    val topic = if (topicId == 0L) null else controller.topicsController.findTopic(-dialogId, topicId) ?: return
    val mentions = topic?.unread_mentions_count ?: dialog.unread_mentions_count
    val reactions = topic?.unread_reactions_count ?: dialog.unread_reactions_count
    if (mentions > 0 && only != UnreadJump.Reaction) {
        controller.markMentionsAsRead(dialogId, topicId)
        // The list shows the count of the whole forum, which reading a single topic leaves alone.
        if (topic != null) MessagesStorage.getInstance(slot).resetMentionsCount(dialogId, 0L, (dialog.unread_mentions_count - mentions).coerceAtLeast(0))
    }
    if (reactions > 0 && only != UnreadJump.Mention) {
        controller.markReactionsAsRead(dialogId, topicId)
        if (topic != null) setUnreadReactions(slot, dialogId, (dialog.unread_reactions_count - reactions).coerceAtLeast(0))
    }
}
