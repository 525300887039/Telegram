package org.telegram.ui.expressive

import androidx.compose.runtime.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.support.LongSparseIntArray
import org.telegram.tgnet.TLRPC

/** Event classes a chat screen reacts to. */
internal enum class ChatEventKind { Ignore, Reload, Media }

/** updateInterfaces masks that change a peer's name, picture or chat info (not typing / online status). */
internal val PEER_INFO_UPDATE_MASK: Int
    get() = MessagesController.UPDATE_MASK_NAME or MessagesController.UPDATE_MASK_AVATAR or
        MessagesController.UPDATE_MASK_CHAT or MessagesController.UPDATE_MASK_CHAT_NAME or
        MessagesController.UPDATE_MASK_CHAT_AVATAR

/** updateInterfaces masks that can change an avatar picture. */
internal val AVATAR_UPDATE_MASK: Int
    get() = MessagesController.UPDATE_MASK_AVATAR or MessagesController.UPDATE_MASK_CHAT_AVATAR

/** updateInterfaces masks that can change something rendered inside a chat (typing/online live in the header). */
internal val CHAT_RELEVANT_UPDATE_MASK: Int
    get() = PEER_INFO_UPDATE_MASK or MessagesController.UPDATE_MASK_SEND_STATE or MessagesController.UPDATE_MASK_REACTIONS_READ

/** True for an updateInterfaces notification whose mask (args[0]) intersects [mask]; typing / online pulses usually do not. */
internal fun isInterfaceUpdate(id: Int, args: Array<out Any?>, mask: Int): Boolean =
    id == NotificationCenter.updateInterfaces && ((args.getOrNull(0) as? Int ?: 0) and mask) != 0

/**
 * Registers a [NotificationCenter.NotificationCenterDelegate] on [center] for [events] while [enabled] is true
 * and [center] is non-null, removing it cleanly on disposal. [onEvent] is tracked via [rememberUpdatedState]
 * and [events] is keyed by structural list equality so recompositions do not re-register observers.
 */
@Composable
internal fun ObserveNotificationCenter(
    center: NotificationCenter?,
    vararg events: Int,
    enabled: Boolean = true,
    onEvent: (id: Int, account: Int, args: Array<out Any?>) -> Unit
) {
    val latestOnEvent by rememberUpdatedState(onEvent)
    val eventList = events.toList()
    DisposableEffect(center, eventList, enabled) {
        if (!enabled || center == null || eventList.isEmpty()) return@DisposableEffect onDispose {}
        val observer = NotificationCenter.NotificationCenterDelegate { id, account, args ->
            latestOnEvent(id, account, args)
        }
        eventList.forEach { center.addObserver(observer, it) }
        onDispose { eventList.forEach { center.removeObserver(observer, it) } }
    }
}

/**
 * Multi-center variant of [ObserveNotificationCenter] for observing the same [events] across multiple
 * [NotificationCenter] instances (for example, all account slots).
 */
@Composable
internal fun ObserveNotificationCenters(
    centers: List<NotificationCenter>,
    vararg events: Int,
    enabled: Boolean = true,
    onEvent: (id: Int, account: Int, args: Array<out Any?>) -> Unit
) {
    val latestOnEvent by rememberUpdatedState(onEvent)
    val eventList = events.toList()
    DisposableEffect(centers, eventList, enabled) {
        if (!enabled || centers.isEmpty() || eventList.isEmpty()) return@DisposableEffect onDispose {}
        val observer = NotificationCenter.NotificationCenterDelegate { id, account, args ->
            latestOnEvent(id, account, args)
        }
        centers.forEach { center -> eventList.forEach { center.addObserver(observer, it) } }
        onDispose {
            centers.forEach { center -> eventList.forEach { center.removeObserver(observer, it) } }
        }
    }
}

/**
 * Revision counter bumped whenever one of [events] fires on [slot]'s NotificationCenter and [accept] (when
 * given) returns true. Use it as a `remember` key to re-read controller state after those events.
 */
@Composable
internal fun rememberNotificationRevision(
    slot: Int,
    vararg events: Int,
    accept: ((id: Int, args: Array<out Any?>) -> Boolean)? = null
): Int {
    var revision by remember(slot) { mutableIntStateOf(0) }
    ObserveNotificationCenter(NotificationCenter.getInstance(slot), *events) { id, _, args ->
        if (accept?.invoke(id, args) != false) revision++
    }
    return revision
}

/**
 * Revision counter bumped whenever one of [events] fires on the global NotificationCenter and [accept] (when
 * given) returns true.
 */
@Composable
internal fun rememberGlobalNotificationRevision(
    vararg events: Int,
    accept: ((id: Int, args: Array<out Any?>) -> Boolean)? = null
): Int {
    var revision by remember { mutableIntStateOf(0) }
    ObserveNotificationCenter(NotificationCenter.getGlobalInstance(), *events) { id, _, args ->
        if (accept?.invoke(id, args) != false) revision++
    }
    return revision
}

/** Pure classification used by the chat observer (P2-A1: no unbounded "else -> true" reloads). */
internal fun classifyChatEvent(id: Int, args: Array<out Any?>, dialogId: Long): ChatEventKind {
    fun reloadIf(condition: Boolean) = if (condition) ChatEventKind.Reload else ChatEventKind.Ignore
    return when (id) {
        NotificationCenter.fileLoaded, NotificationCenter.fileLoadFailed -> ChatEventKind.Media
        NotificationCenter.didReceiveNewMessages,
        NotificationCenter.replaceMessagesObjects,
        NotificationCenter.didUpdateReactions,
        NotificationCenter.replyMessagesDidLoad,
        NotificationCenter.pinnedInfoDidLoad,
        NotificationCenter.didLoadPinnedMessages -> reloadIf((args.getOrNull(0) as? Long) == dialogId)
        NotificationCenter.threadMessagesRead -> reloadIf((args.getOrNull(0) as? Long) == dialogId)
        NotificationCenter.didUpdateMessagesViews -> reloadIf(countsChanged(args, dialogId))
        NotificationCenter.messagesReadContent -> {
            // 0 stands for any private chat or basic group: the server names only the messages.
            val did = args.getOrNull(0) as? Long ?: 0L
            reloadIf(did == 0L || did == dialogId)
        }
        NotificationCenter.messagesDeleted -> {
            val channelId = args.getOrNull(1) as? Long ?: 0L
            reloadIf(channelId == 0L || channelId == -dialogId)
        }
        NotificationCenter.messagesRead -> {
            val inbox = args.getOrNull(0) as? LongSparseIntArray
            val outbox = args.getOrNull(1) as? LongSparseIntArray
            reloadIf((inbox?.indexOfKey(dialogId) ?: -1) >= 0 || (outbox?.indexOfKey(dialogId) ?: -1) >= 0)
        }
        NotificationCenter.messageReceivedByServer, NotificationCenter.messageSendError -> {
            // args: oldId, newId, newMsgObj, did, … ; older call sites may omit the dialog id.
            val did = args.getOrNull(3) as? Long
            reloadIf(did == null || did == dialogId)
        }
        NotificationCenter.chatInfoDidLoad -> {
            val full = args.getOrNull(0) as? TLRPC.ChatFull
            reloadIf(full == null || full.id == -dialogId)
        }
        NotificationCenter.userInfoDidLoad -> {
            val uid = args.getOrNull(0) as? Long
            reloadIf(uid == null || uid == dialogId)
        }
        NotificationCenter.updateInterfaces -> {
            val mask = args.getOrNull(0) as? Int ?: 0
            reloadIf(mask and CHAT_RELEVANT_UPDATE_MASK != 0)
        }
        NotificationCenter.didReceivedWebpages -> {
            val changed = args.getOrNull(0) as? List<*>
            reloadIf(changed.orEmpty().any { it is TLRPC.Message && MessageObject.getDialogId(it) == dialogId })
        }
        NotificationCenter.updateMessageMedia -> {
            val msg = args.getOrNull(0) as? TLRPC.Message
            reloadIf(msg == null || msg.dialog_id == 0L || msg.dialog_id == dialogId)
        }
        NotificationCenter.encryptedChatUpdated -> {
            val chat = args.getOrNull(0) as? TLRPC.EncryptedChat
            reloadIf(chat == null || org.telegram.messenger.DialogObject.makeEncryptedDialogId(chat.id.toLong()) == dialogId)
        }
        NotificationCenter.adFilterChanged, NotificationCenter.adFreeSettingsChanged,
        NotificationCenter.didUpdatePollResults,
        NotificationCenter.dialogsNeedReload, NotificationCenter.appDidLogout, NotificationCenter.topicsDidLoaded,
        NotificationCenter.blockedUsersDidLoad, NotificationCenter.channelRightsUpdated,
        NotificationCenter.contentSettingsLoaded -> ChatEventKind.Reload
        else -> ChatEventKind.Ignore
    }
}

internal val CHAT_OBSERVED_EVENTS: IntArray get() = intArrayOf(
    NotificationCenter.adFilterChanged, NotificationCenter.adFreeSettingsChanged,
    NotificationCenter.dialogsNeedReload, NotificationCenter.didReceiveNewMessages,
    NotificationCenter.replaceMessagesObjects, NotificationCenter.messagesDeleted, NotificationCenter.appDidLogout,
    NotificationCenter.topicsDidLoaded, NotificationCenter.updateInterfaces, NotificationCenter.updateMessageMedia,
    NotificationCenter.fileLoaded, NotificationCenter.fileLoadFailed, NotificationCenter.messageReceivedByServer,
    NotificationCenter.messageSendError, NotificationCenter.chatInfoDidLoad, NotificationCenter.userInfoDidLoad,
    NotificationCenter.blockedUsersDidLoad, NotificationCenter.channelRightsUpdated,
    NotificationCenter.contentSettingsLoaded,
    NotificationCenter.encryptedChatUpdated,
    // The preview of a link, and what a message replies to, are looked up only after the message is here.
    NotificationCenter.didReceivedWebpages, NotificationCenter.replyMessagesDidLoad,
    // P1-1: read receipts, reactions, polls, pins and view counts.
    NotificationCenter.messagesRead, NotificationCenter.threadMessagesRead, NotificationCenter.messagesReadContent,
    NotificationCenter.didUpdateReactions, NotificationCenter.didUpdateMessagesViews,
    NotificationCenter.didUpdatePollResults, NotificationCenter.didLoadPinnedMessages, NotificationCenter.pinnedInfoDidLoad
)

/**
 * P0-6: shared NotificationCenter observer for normal chats and channel comment threads. Returns the
 * generation counter (callers may also bump it); media-only events go to [onMediaChanged] instead of
 * triggering a full SQLite reload.
 */
@Composable
internal fun rememberChatNotificationGeneration(
    account: DialogAccount,
    dialogId: Long,
    onMediaChanged: (() -> Unit)? = null
): MutableIntState {
    val generation = remember(account, dialogId) { mutableIntStateOf(0) }
    val pulse = remember(account, dialogId) { Channel<Unit>(Channel.CONFLATED) }
    val mediaPulse = remember(account, dialogId) { Channel<Unit>(Channel.CONFLATED) }
    val latestMedia by rememberUpdatedState(onMediaChanged)
    LaunchedEffect(pulse) {
        for (ignored in pulse) {
            delay(120)
            generation.intValue++
        }
    }
    LaunchedEffect(mediaPulse) {
        for (ignored in mediaPulse) {
            delay(250)
            val handler = latestMedia
            if (handler != null) handler() else generation.intValue++
        }
    }
    ObserveNotificationCenter(NotificationCenter.getInstance(account.slot), *CHAT_OBSERVED_EVENTS) { id, _, args ->
        when (classifyChatEvent(id, args, dialogId)) {
            ChatEventKind.Reload -> pulse.trySend(Unit)
            ChatEventKind.Media -> mediaPulse.trySend(Unit)
            ChatEventKind.Ignore -> Unit
        }
    }
    return generation
}
