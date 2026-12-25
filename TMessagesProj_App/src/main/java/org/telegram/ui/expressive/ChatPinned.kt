package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocalAdFilter
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC
import kotlin.math.abs

/** The newest pinned message, and what it says once that is known. */
@Immutable
internal data class PinnedMessage(val id: Int, val text: String? = null)

/** [current] is false when the server may know better. */
internal data class StoredPin(val message: PinnedMessage?, val current: Boolean, val nativeId: Int = message?.id ?: 0)

/** So many are asked for at once. When the newest is taken down, the next one is known already. */
private const val PINS = 20

/** A forum keeps the pins of all its topics together. So many of them are looked at for one that belongs to the topic. */
private const val FORUM_PINS = 100

/**
 * The newest pinned message that the database has for the chat, or for the topic. The data of the chat names one as well, which is
 * newer where no news of the pins came in: that is [named], or else the copy in the database from an earlier session. It does not
 * count any more once the pins are [settled]. Storage queue only.
 */
internal fun readPinnedMessage(database: SQLiteDatabase, key: ChatKey, named: Int?, settled: Boolean): StoredPin {
    val spec = cachedMessagesSqlSpec(key)
    val ignored = ignoredRestrictionReasonsForAccount(key.account.slot)
    val filter = LocalAdFilter.getInstance(key.account.slot)
    fun read(id: Int, fallback: () -> TLRPC.Message?): PinnedMessage? {
        // An edit in history takes precedence over the older copy in the pin table.
        val cursor = database.queryFinalized("SELECT data, ttl FROM ${spec.replyTable} WHERE ${spec.replyScope} AND mid = ?", *(spec.replyArgsPrefix + id).toTypedArray())
        var ttl = 0
        val cached = try {
            if (cursor.next()) {
                ttl = cursor.intValue(1)
                cursor.message(0)
            } else null
        } finally { cursor.dispose() }
        val message = cached ?: fallback()
        val source = message ?: TLRPC.TL_messageEmpty()
        source.id = id
        source.dialog_id = key.dialogId
        if (key.topicId != 0L && cached == null && (message == null ||
                MessageObject.getTopicId(key.account.slot, message, MessagesStorage.FORUM_TYPE_CHAT) != key.topicId)) return null
        val album = mutableListOf<TLRPC.Message>(source)
        if (source.grouped_id != 0L && filter.summary.enabledRuleCount > 0) {
            val siblings = database.queryFinalized("SELECT data FROM messages_v2 WHERE uid = ? AND group_id = ? AND mid != ? LIMIT 10", key.dialogId, source.grouped_id, id)
            try { while (siblings.next()) siblings.message(0)?.let(album::add) } finally { siblings.dispose() }
        }
        if (filter.shouldHide(key.dialogId, album)) return null
        return PinnedMessage(id, message?.let { cachedMessage(it, id, it.date, it.out, ttl, ignored).preview })
    }
    var newest: PinnedMessage? = null
    var known = 0
    val pins = database.queryFinalized("SELECT mid, data FROM chat_pinned_v2 WHERE uid = ? ORDER BY mid DESC LIMIT $FORUM_PINS", key.dialogId)
    try {
        while (newest == null && pins.next()) {
            val id = pins.intValue(0)
            if (known == 0) known = id
            newest = read(id) { pins.message(1) }
        }
    } finally { pins.dispose() }
    if (key.topicId != 0L) return StoredPin(newest, current = newest != null)
    // A local filter must never replace Telegram's actual pinned ID with the visible fallback.
    if (settled) return StoredPin(newest, current = true, nativeId = known)
    val name = named ?: storedName(database, key)
    val shown = if (name != null && name > known) read(name) { null } ?: newest else newest
    return StoredPin(shown, current = (shown == null || shown.text != null) && (name == null || name == known), nativeId = maxOf(known, name ?: 0))
}

private fun storedName(database: SQLiteDatabase, key: ChatKey): Int? {
    val details = if (key.dialogId > 0) "user_settings" else "chat_settings_v2"
    val cursor = database.queryFinalized("SELECT pinned FROM $details WHERE uid = ?", abs(key.dialogId))
    return try { if (cursor.next()) cursor.intValue(0) else null } finally { cursor.dispose() }
}

/** The pin that the data of the chat names, 0 for none, or null while that is not loaded. It mostly stays in memory: see [loadPermissionMetadata]. */
private fun namedPin(key: ChatKey): Int? {
    if (!key.account.isCurrent() || key.topicId != 0L || isSecretDialog(key.dialogId)) return null
    val controller = MessagesController.getInstance(key.account.slot)
    return if (key.dialogId > 0) controller.getUserFull(key.dialogId)?.pinned_msg_id else controller.getChatFull(-key.dialogId)?.pinned_msg_id
}

/** The data of a chat is loaded once, and does not hear of later pins by itself. */
private fun namePin(key: ChatKey, id: Int) {
    if (key.topicId != 0L) return
    val controller = MessagesController.getInstance(key.account.slot)
    if (key.dialogId > 0) controller.getUserFull(key.dialogId)?.pinned_msg_id = id else controller.getChatFull(-key.dialogId)?.pinned_msg_id = id
}

/** Asks the server what is pinned in the chat, or in the topic. Returns the newest of them, or 0. */
private suspend fun fetchPinnedMessages(key: ChatKey): Int = keepPinnedMessages(key, nativeSearchMessages(key, "", pinnedOnly = true, limit = PINS))

/** Writes the [answer] of the server to the database. The chat hears from there that something has changed. */
internal fun keepPinnedMessages(key: ChatKey, answer: TLRPC.messages_Messages): Int {
    val slot = key.account.slot
    val messages = answer.messages.filter { it.id > 0 && it !is TLRPC.TL_messageEmpty && it !is TLRPC.TL_messageService }
        .associateTo(HashMap()) { it.id to MessageObject(slot, it, false, false) }
    val wholeChat = key.topicId == 0L
    if (messages.isEmpty() && !wholeChat) return 0 // Says nothing about the pins of the other topics.
    MessagesStorage.getInstance(slot).updatePinnedMessages(
        key.dialogId, ArrayList(messages.keys.sortedDescending()), true, maxOf(answer.count, messages.size),
        if (wholeChat) 0 else 1, // 0 replaces all the pins of the chat.
        wholeChat && answer.messages.size < PINS, messages
    )
    return messages.keys.maxOrNull() ?: 0
}

/** What can change the pinned message: news of the pins, the data of the chat, edits or deletions of messages, and a cleared history. */
private val PIN_EVENTS: IntArray get() = intArrayOf(
    NotificationCenter.adFilterChanged, NotificationCenter.adFreeSettingsChanged,
    NotificationCenter.didLoadPinnedMessages, NotificationCenter.pinnedInfoDidLoad, NotificationCenter.chatInfoDidLoad,
    NotificationCenter.userInfoDidLoad, NotificationCenter.replaceMessagesObjects, NotificationCenter.messagesDeleted,
    NotificationCenter.removeAllMessagesFromDialog, NotificationCenter.historyCleared
)

/** Goes up when the pinned message of the chat may have changed. The other events of the chat leave it alone. */
@Composable
internal fun rememberPinNews(key: ChatKey): Int = rememberNotificationRevision(key.account.slot, *PIN_EVENTS) { id, args ->
    when (id) {
        // A cleared history takes its pins along. The rest of the chat hears of that as dialogsNeedReload, which every new message sends.
        NotificationCenter.removeAllMessagesFromDialog, NotificationCenter.historyCleared -> args.firstOrNull() == key.dialogId
        else -> classifyChatEvent(id, args, key.dialogId) == ChatEventKind.Reload
    }
}

/**
 * What is pinned in the chat, or in the topic. The message is mostly far above those that are loaded, and may not be on this device at
 * all. While the chat is open, the server is asked once about whatever the data of the chat names. It is looked up again whenever one of
 * [changes] is another.
 */
@Composable
internal fun rememberPinnedMessage(key: ChatKey, vararg changes: Any?, fetch: suspend (ChatKey) -> Int = ::fetchPinnedMessages): PinnedMessage? {
    val scope = rememberCoroutineScope()
    var pinned by remember(key) { mutableStateOf(namedPin(key)?.takeIf { it > 0 }?.let { PinnedMessage(it) }) }
    var asked by remember(key) { mutableStateOf<Int?>(null) }
    // What the data of the chat names since it agrees with the database, or since the server has answered. Until it names something else, because it
    // was loaded again, the database is right: that is where updates go.
    var agreed by remember(key) { mutableStateOf<Int?>(null) }
    fun agree(id: Int) { namePin(key, id); agreed = id }
    LaunchedEffect(key, *changes) {
        if (isSecretDialog(key.dialogId)) return@LaunchedEffect
        val named = namedPin(key)
        val settled = agreed != null && (named == null || named == agreed)
        val stored = readStorage(key, StoredPin(pinned, current = true)) { readPinnedMessage(it, key, named, settled) }
        pinned = stored.message
        if (stored.current && named != null && named == namedPin(key)) agree(stored.nativeId)
        val question = named ?: -1
        if (stored.current || asked == question || !permissionIdentityValid(key)) return@LaunchedEffect
        asked = question
        scope.launch {
            try { agree(fetch(key)) } catch (cancelled: CancellationException) { throw cancelled } catch (failure: Exception) { FileLog.e(failure) }
        }
    }
    return pinned
}

/** The pinned message over the chat. A tap goes to it. */
@Composable
internal fun PinnedMessageBar(text: String?, onJump: () -> Unit, onShowAll: (() -> Unit)?) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth().clickable(onClickLabel = "跳转到置顶消息", onClick = onJump)
    ) {
        Row(
            Modifier.fillMaxWidth().height(IntrinsicSize.Min).heightIn(min = 40.dp).padding(start = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(ExpressiveIcons.Pin, contentDescription = "置顶消息", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
            Text(
                text?.replace('\n', ' ') ?: "置顶消息",
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            // As high as the bar, so that a finger finds it although the bar is low.
            if (onShowAll != null) Box(Modifier.fillMaxHeight().clickable(role = Role.Button, onClick = onShowAll).padding(horizontal = 14.dp), Alignment.Center) {
                Text("全部", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}
