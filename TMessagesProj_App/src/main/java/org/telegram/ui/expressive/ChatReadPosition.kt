package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.suspendCancellableCoroutine
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.*
import kotlin.coroutines.resume

/** How long a message has to stay on screen before it and all messages before it count as read. */
internal const val READ_DWELL_MS = 300L

/** What was not read of a chat. [readUpTo] is the last message that was, or null where only the whole chat can be marked. */
internal data class ChatReadState(val unread: Int = 0, val marked: Boolean = false, val readUpTo: Int? = null)

/** A message on its way has a negative id. In a secret chat all ids are negative, and the state tells. */
private fun CachedMessage.delivered(secret: Boolean): Boolean =
    if (secret) id < 0 && sendState == MessageObject.MESSAGE_SEND_STATE_SENT else id > 0

/** Newest delivered message: secret chats use negative local ids, cloud chats positive server ids. */
internal fun List<CachedMessage>.newestReadable(secret: Boolean): CachedMessage? = firstOrNull { it.delivered(secret) }

internal fun ChatDisplayItem.newestReadable(secret: Boolean): CachedMessage? = messages.lastOrNull { it.delivered(secret) }

/** How many messages of others came after [readUpTo], counting no further than [upTo]. */
internal fun List<CachedMessage>.unreadAfter(readUpTo: Int, secret: Boolean, upTo: Int? = null): Int = count {
    !it.mine && it.delivered(secret) && isNewerMessage(it.id, readUpTo, secret) && (upTo == null || !isNewerMessage(it.id, upTo, secret))
}

/** The position in front of the last [unread] messages of others, for a chat of which nothing was read yet. Null if they are not all here. */
internal fun List<CachedMessage>.readUpToBefore(unread: Int, secret: Boolean): Int? {
    val first = filter { !it.mine && it.delivered(secret) }.getOrNull(unread - 1) ?: return null
    return if (secret) first.id + 1 else first.id - 1
}

/** The oldest row of others that came after [readUpTo], or -1. */
internal fun firstUnreadRow(items: List<ChatDisplayItem>, readUpTo: Int, secret: Boolean): Int {
    var first = -1
    for ((index, item) in items.withIndex()) {
        val newest = item.newestReadable(secret) ?: continue
        if (!isNewerMessage(newest.id, readUpTo, secret)) break
        if (!item.lead.mine) first = index
    }
    return first
}

/**
 * Whether a chat opens at its first unread message. It does not if it was left among older ones: [anchor] tells where,
 * 0 being the end of the chat. Without [marksRead] messages stay unread when they were seen, so there only the place counts.
 */
internal fun opensAtUnread(state: ChatReadState, anchor: Int, marksRead: Boolean, secret: Boolean): Boolean {
    val readUpTo = state.readUpTo ?: return false
    return state.unread > 0 && (anchor == 0 || marksRead && !isNewerMessage(readUpTo, anchor, secret))
}

/** How a visit began: the last message that was read before it, if others were waiting, and whether the list starts behind that one. */
internal data class ChatOpening(
    val unreadAfter: Int? = null,
    val atUnread: Boolean = false,
    val restored: ChatReadingPlace? = null,
    val anchorId: Int = 0
)

/** Opens at the first unread message, or at [anchor], where the chat was left. */
internal suspend fun CachedHistory.openChat(state: ChatReadState, anchor: Int, marksRead: Boolean, secret: Boolean): ChatOpening {
    val readUpTo = state.readUpTo
    val atUnread = opensAtUnread(state, anchor, marksRead, secret)
    if (atUnread && readUpTo != null && readUpTo != 0) openAfter(readUpTo) else open(anchor)
    if (state.unread <= 0 || readUpTo == null) return ChatOpening()
    return ChatOpening(if (readUpTo != 0) readUpTo else messages.readUpToBefore(state.unread, secret), atUnread)
}

/** Whether it changes anything to mark a chat as read up to [seenId]. [latest]: nothing newer is known. */
internal fun shouldMarkRead(state: ChatReadState, seenId: Int, latest: Boolean, secret: Boolean): Boolean =
    seenId != 0 && (state.unread > 0 || state.marked) &&
        (latest || state.readUpTo != null && isNewerMessage(seenId, state.readUpTo, secret))

/** From memory: null before the chat list is loaded, and for a chat that is not in it. */
internal fun nativeChatReadState(key: ChatKey): ChatReadState? {
    if (!key.account.isCurrent() || key.isCommentThread) return null
    val controller = MessagesController.getInstance(key.account.slot)
    if (key.topicId != 0L) {
        val topic = controller.topicsController.findTopic(-key.dialogId, key.topicId) ?: return null
        return ChatReadState(topic.unread_count, readUpTo = topic.read_inbox_max_id)
    }
    val dialog = controller.dialogs_dict.get(key.dialogId) ?: return null
    // The memory has no position for a secret chat, and a forum has one for every topic instead, with a count of its own.
    if (ChatObject.isForum(controller.getChat(-key.dialogId))) {
        val topics = controller.topicsController.getTopics(-key.dialogId).orEmpty()
        return ChatReadState(maxOf(dialog.unread_count, topics.sumOf { it.unread_count }), dialog.unread_mark)
    }
    val readUpTo = if (isSecretDialog(key.dialogId)) null else maxOf(dialog.read_inbox_max_id, controller.dialogs_read_inbox_max.get(key.dialogId) ?: 0)
    return ChatReadState(dialog.unread_count, dialog.unread_mark, readUpTo)
}

/** The same for a chat that is about to be opened, if need be from the database. */
internal suspend fun loadChatReadState(key: ChatKey): ChatReadState {
    val known = nativeChatReadState(key)
    if (key.isCommentThread || known != null && !isSecretDialog(key.dialogId)) return known ?: ChatReadState()
    return readStorage(key, known ?: ChatReadState()) { database ->
        val cursor = if (key.topicId != 0L) database.queryFinalized("SELECT unread_count, max_read_id, 0 FROM topics WHERE did = ? AND topic_id = ?", key.dialogId, key.topicId)
        else database.queryFinalized("SELECT unread_count, inbox_max, flags FROM dialogs WHERE did = ?", key.dialogId)
        try {
            if (cursor.next()) ChatReadState(cursor.intValue(0), cursor.intValue(2) and 1 != 0, cursor.intValue(1)) else known ?: ChatReadState()
        } finally { cursor.dispose() }
    }
}

/** Runs [read] on the storage queue of the chat's account. */
internal suspend fun <T> readStorage(key: ChatKey, fallback: T, read: (SQLiteDatabase) -> T): T = suspendCancellableCoroutine { continuation ->
    val storage = MessagesStorage.getInstance(key.account.slot)
    storage.storageQueue.postRunnable {
        val result = runCatching { if (key.account.isCurrent()) read(storage.database) else fallback }.onFailure { FileLog.e(it) }.getOrDefault(fallback)
        AndroidUtilities.runOnUIThread { if (continuation.isActive) continuation.resume(result) }
    }
}

private fun checkCanMarkRead(key: ChatKey) {
    check(permissionIdentityValid(key)) { ExChat.accountOrLockStateChangedPlease }
    check(UserConfig.selectedAccount == key.account.slot) { ExChat.switchToThisAccountInTelegram3 }
}

/** Marks the whole chat as read, including what is not loaded here. */
internal fun nativeMarkDialogAsRead(key: ChatKey, newest: CachedMessage?) {
    checkCanMarkRead(key)
    val controller = MessagesController.getInstance(key.account.slot)
    val dialog = controller.dialogs_dict.get(key.dialogId)
    val newestId = newest?.id ?: 0
    val maxDate = maxOf(newest?.date ?: 0, dialog?.last_message_date ?: 0)
    if (isSecretDialog(key.dialogId)) {
        val maxNegativeId = minOf(dialog?.top_message ?: 0, newestId, 0)
        check(maxNegativeId < 0 || maxDate > 0) { ExChat.noMessagesToMarkAsRead }
        controller.markDialogAsRead(key.dialogId, 0, maxNegativeId, maxDate, false, 0L, 0, true, 0)
        return
    }
    val topic = if (key.topicId != 0L) controller.topicsController.findTopic(-key.dialogId, key.topicId) else null
    val topId = maxOf(newestId, (if (key.topicId != 0L) topic?.top_message else dialog?.top_message) ?: 0)
    check(topId > 0) { ExChat.noMessagesToMarkAsRead }
    controller.markDialogAsRead(key.dialogId, topId, topId, maxDate, false, key.topicId, 0, true, 0)
    if (key.topicId == 0L) readForumTopics(key.account.slot, key.dialogId)
    clearMentionAndReactionBadges(key.account.slot, key.dialogId, key.topicId)
}

/**
 * Marks everything up to [message] as read and leaves [unreadLeft] messages. With [latest] the server hears of it at
 * once; otherwise more is likely to follow, and it goes out within seconds or with [nativeFlushRead].
 */
internal fun nativeMarkReadUpTo(key: ChatKey, message: CachedMessage, latest: Boolean, unreadLeft: Int) {
    checkCanMarkRead(key)
    val controller = MessagesController.getInstance(key.account.slot)
    if (isSecretDialog(key.dialogId)) {
        controller.markDialogAsRead(key.dialogId, 0, message.id, message.date, false, 0L, 0, true, 0)
        return
    }
    controller.markDialogAsRead(key.dialogId, message.id, message.id, message.date, false, key.topicId, 0, latest, 0, unreadLeft)
}

/** The reader leaves the chat: the server hears now what was read in it. */
internal fun nativeFlushRead(key: ChatKey) {
    if (key.isCommentThread || isSecretDialog(key.dialogId) || !key.account.isCurrent()) return
    MessagesController.getInstance(key.account.slot).markDialogAsReadNow(key.dialogId, key.topicId)
}

/** Reports the newest message that stayed on the screen, again for every newer one. */
@Composable
internal fun NewestSeenEffect(items: List<ChatDisplayItem>, position: LazyListState, active: Boolean, secret: Boolean, onSeen: (CachedMessage) -> Unit) {
    val rows by rememberUpdatedState(items)
    val latestOnSeen by rememberUpdatedState(onSeen)
    LaunchedEffect(position, active) {
        if (!active) return@LaunchedEffect
        var seen: CachedMessage? = null
        fun isNews(message: CachedMessage?) = message != null && seen.let { it == null || isNewerMessage(message.id, it.id, secret) }
        val visible = snapshotFlow<Set<Int>> {
            val current = rows
            // Scrolling among messages that were seen looks at the index alone, which changes far less than the layout.
            val first = (position.firstVisibleItemIndex until current.size).firstNotNullOfOrNull { current[it].newestReadable(secret) }
            if (!isNews(first)) emptySet() else {
                val window = position.layoutInfo
                window.visibleItemsInfo
                    .filter { isSeenOnScreen(it.offset, it.size, window.viewportStartOffset, window.viewportEndOffset) }
                    .mapNotNullTo(LinkedHashSet()) { row ->
                        current.getOrNull(row.index)?.takeIf { it.key == row.key }?.newestReadable(secret)?.takeIf { isNews(it) }?.id
                    }
            }
        }
        collectDwelled(visible, READ_DWELL_MS) { ids ->
            val message = rows.firstNotNullOfOrNull { item -> item.newestReadable(secret)?.takeIf { it.id in ids } }
            if (message != null && isNews(message)) { seen = message; latestOnSeen(message) }
        }
    }
}

/** Scrolls to row [index], gliding there if [animate]. */
internal suspend fun LazyListState.scrollToRow(index: Int, animate: Boolean, offset: Int = 0) {
    if (animate) animateScrollToItem(index, offset) else scrollToItem(index, offset)
}

/**
 * Where the reader is: the row at the lower edge, however little of it is in view, since the end of the one above it can be
 * a screen away. Its key comes with how far it is scrolled.
 */
internal fun LazyListState.readingPlace(): Pair<Any?, Int> =
    layoutInfo.visibleItemsInfo.firstOrNull { it.index == firstVisibleItemIndex }?.key to firstVisibleItemScrollOffset

/** Shows row [index] in the middle of the page, or from its top if it is longer than that. What is in view as a whole stays where it is. */
internal suspend fun LazyListState.showInMiddle(index: Int, animate: Boolean = false) {
    val room = layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding
    fun row() = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
    row()?.let { if (it.offset >= 0 && it.offset + it.size <= room) return }
    // How high it is shows once it is there.
    if (row() == null) scrollToRow(index, animate, if (animate) -room / 3 else 0)
    val size = row()?.size ?: return
    scrollToRow(index, animate, if (size < room) -(room - size) / 2 else size - room)
}

/** Shows row [index] from its top with the newer ones below it, or the end of the chat if those leave room. */
internal suspend fun LazyListState.showFromTop(index: Int, animate: Boolean = false) {
    scrollToRow(index, animate)
    val row = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    scrollToRow(index, animate, row.size - (layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding))
}

/** Where the reader was before something led to the message [target]: the row at the lower edge and how far it was scrolled, or 0 for the end. */
internal data class ChatPlace(val messageId: Int, val offset: Int, val target: Int)

private fun LazyListState.inView(items: List<ChatDisplayItem>): List<ChatDisplayItem> =
    layoutInfo.visibleItemsInfo.mapNotNull { row -> items.getOrNull(row.index)?.takeIf { it.key == row.key } }

/** Takes down where the reader is, to come back from the message [target]. One that is in view leads nowhere. */
internal fun ChatScreenState.leaveFor(target: Int, position: LazyListState, items: List<ChatDisplayItem>, atEnd: Boolean) {
    if (position.inView(items).any { it.containsMessage(target) }) return
    val (row, offset) = position.readingPlace()
    if (atEnd) cameFrom += ChatPlace(0, 0, target) else if (row is Int) cameFrom += ChatPlace(row, offset, target)
}

/**
 * The place to go back to, which is forgotten with that. The arrow at the end of the page only leads to newer messages, and the
 * back key only away from where the last jump led: whoever went on from there wants to leave the chat with it.
 */
internal fun ChatScreenState.takePlace(position: LazyListState, items: List<ChatDisplayItem>, secret: Boolean, byArrow: Boolean): ChatPlace? {
    val here = position.inView(items)
    val target = cameFrom.lastOrNull()?.target
    if (!byArrow && here.none { it.containsMessage(target) }) cameFrom = emptyList()
    while (cameFrom.isNotEmpty()) {
        val place = cameFrom.last()
        cameFrom = cameFrom.dropLast(1)
        val newer = place.messageId == 0 || here.isEmpty() || isNewerMessage(place.messageId, here.first().lead.id, secret)
        if (here.none { it.containsMessage(place.messageId) } && (newer || !byArrow)) return place
    }
    return null
}

@Composable
internal fun UnreadDivider() {
    Surface(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
    ) {
        Text(ExChat.newMessagesBelow, Modifier.padding(vertical = 2.dp), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    }
}
