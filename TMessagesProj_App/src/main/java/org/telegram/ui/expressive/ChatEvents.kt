package org.telegram.ui.expressive

import android.util.SparseArray
import android.util.SparseIntArray
import androidx.collection.LongSparseArray
import androidx.compose.runtime.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.support.LongSparseIntArray
import org.telegram.tgnet.TLRPC
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** Event classes a chat screen reacts to. */
internal enum class ChatEventKind { Ignore, Reload, Media, PeerInfo }

/** Incremental patch payloads extracted from chat-scoped NotificationCenter events. */
internal sealed interface ChatEventPatch {
    data class Reactions(val messageId: Int, val reactions: TLRPC.TL_messageReactions?) : ChatEventPatch
    data class Views(
        val views: Map<Int, Int>,
        val forwards: Map<Int, Int>,
        val replies: Map<Int, TLRPC.MessageReplies>
    ) : ChatEventPatch
    data class PollResults(val pollId: Long, val poll: TLRPC.Poll?, val results: TLRPC.PollResults?) : ChatEventPatch
    data class MessagesRead(val outboxMaxId: Int) : ChatEventPatch
    data class ThreadMessagesRead(val topMsgId: Int, val readOutboxMaxId: Int) : ChatEventPatch
    data class MessagesReadContent(val messageIds: Set<Int>) : ChatEventPatch
    data class ReplacedMessages(val messageIds: Set<Int>) : ChatEventPatch
    data class UpdatedMedia(val message: TLRPC.Message) : ChatEventPatch
    data class Webpages(val messageIds: Set<Int>) : ChatEventPatch
    data object PeersChanged : ChatEventPatch
}

/** updateInterfaces masks that change a peer's name, picture or chat info (not typing / online status). */
internal val PEER_INFO_UPDATE_MASK: Int
    get() = MessagesController.UPDATE_MASK_NAME or MessagesController.UPDATE_MASK_AVATAR or
        MessagesController.UPDATE_MASK_CHAT or MessagesController.UPDATE_MASK_CHAT_NAME or
        MessagesController.UPDATE_MASK_CHAT_AVATAR

/** updateInterfaces masks that can change an avatar picture. */
internal val AVATAR_UPDATE_MASK: Int
    get() = MessagesController.UPDATE_MASK_AVATAR or MessagesController.UPDATE_MASK_CHAT_AVATAR

/** updateInterfaces masks that require reloading chat message state (peer-only updates refresh in-memory). */
internal val CHAT_RELEVANT_UPDATE_MASK: Int
    get() = MessagesController.UPDATE_MASK_SEND_STATE or MessagesController.UPDATE_MASK_REACTIONS_READ

/** True for an updateInterfaces notification whose mask (args[0]) intersects [mask]; typing / online pulses usually do not. */
internal fun isInterfaceUpdate(id: Int, args: Array<out Any?>, mask: Int): Boolean =
    id == NotificationCenter.updateInterfaces && ((args.getOrNull(0) as? Int ?: 0) and mask) != 0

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
    val latestAccept by rememberUpdatedState(accept)
    val eventList = events.toList()
    DisposableEffect(slot, eventList) {
        val center = NotificationCenter.getInstance(slot)
        val observer = NotificationCenter.NotificationCenterDelegate { id, _, args ->
            if (latestAccept?.invoke(id, args) != false) revision++
        }
        eventList.forEach { center.addObserver(observer, it) }
        onDispose { eventList.forEach { center.removeObserver(observer, it) } }
    }
    return revision
}

/** Pure classification used by the chat observer (P2-A1: no unbounded "else -> true" reloads). */
internal fun classifyChatEvent(
    id: Int,
    args: Array<out Any?>,
    dialogId: Long,
    activePollIds: Set<Long>? = null,
    activeMediaFileNames: Set<String>? = null
): ChatEventKind {
    fun reloadIf(condition: Boolean) = if (condition) ChatEventKind.Reload else ChatEventKind.Ignore
    return when (id) {
        NotificationCenter.fileLoaded, NotificationCenter.fileLoadFailed -> {
            val fileName = (args.getOrNull(0) as? String)?.takeIf { it.isNotBlank() }
            if (fileName == null || activeMediaFileNames == null || fileName in activeMediaFileNames) ChatEventKind.Media
            else ChatEventKind.Ignore
        }
        NotificationCenter.didReceiveNewMessages,
        NotificationCenter.replaceMessagesObjects,
        NotificationCenter.didUpdateReactions,
        NotificationCenter.replyMessagesDidLoad,
        NotificationCenter.pinnedInfoDidLoad,
        NotificationCenter.didLoadPinnedMessages -> reloadIf((args.getOrNull(0) as? Long) == dialogId)
        NotificationCenter.threadMessagesRead -> reloadIf((args.getOrNull(0) as? Long) == dialogId)
        NotificationCenter.removeAllMessagesFromDialog,
        NotificationCenter.historyCleared -> {
            val did = args.getOrNull(0) as? Long
            reloadIf(did == null || did == dialogId)
        }
        NotificationCenter.topicsDidLoaded -> {
            val chatId = args.getOrNull(0) as? Long
            reloadIf(chatId == null || chatId == -dialogId)
        }
        NotificationCenter.didUpdatePollResults -> {
            val pollId = args.getOrNull(0) as? Long
            reloadIf(pollId == null || activePollIds == null || pollId in activePollIds)
        }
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
            when {
                mask and CHAT_RELEVANT_UPDATE_MASK != 0 -> ChatEventKind.Reload
                mask and PEER_INFO_UPDATE_MASK != 0 -> ChatEventKind.PeerInfo
                else -> ChatEventKind.Ignore
            }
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
        NotificationCenter.appDidLogout,
        NotificationCenter.blockedUsersDidLoad, NotificationCenter.channelRightsUpdated,
        NotificationCenter.contentSettingsLoaded -> ChatEventKind.Reload
        else -> ChatEventKind.Ignore
    }
}

private fun SparseIntArray?.toIntMap(): Map<Int, Int> {
    if (this == null || size() == 0) return emptyMap()
    val out = LinkedHashMap<Int, Int>(size())
    for (i in 0 until size()) out[keyAt(i)] = valueAt(i)
    return out
}

private fun <T> SparseArray<T>?.toTypedMap(): Map<Int, T> {
    if (this == null || size() == 0) return emptyMap()
    val out = LinkedHashMap<Int, T>(size())
    for (i in 0 until size()) {
        val value = valueAt(i)
        if (value != null) out[keyAt(i)] = value
    }
    return out
}

/**
 * Extracts a targeted [ChatEventPatch] for non-structural chat events. Returns `null` for structural events
 * (which require a full `refresh()`) or when required dialog/message arguments are missing so callers safely
 * fall back to a reload.
 */
@Suppress("UNCHECKED_CAST")
internal fun extractChatPatch(id: Int, args: Array<out Any?>, dialogId: Long): ChatEventPatch? = when (id) {
    NotificationCenter.didUpdateReactions -> {
        if ((args.getOrNull(0) as? Long) != dialogId || args.size < 3) null
        else {
            val messageId = (args.getOrNull(1) as? Number)?.toInt() ?: return null
            val reactions = args.getOrNull(2) as? TLRPC.TL_messageReactions
            ChatEventPatch.Reactions(messageId, reactions)
        }
    }
    NotificationCenter.didUpdateMessagesViews -> {
        val views = (args.getOrNull(0) as? LongSparseArray<SparseIntArray>)?.get(dialogId).toIntMap()
        val forwards = (args.getOrNull(1) as? LongSparseArray<SparseIntArray>)?.get(dialogId).toIntMap()
        val replies = (args.getOrNull(2) as? LongSparseArray<SparseArray<TLRPC.MessageReplies>>)?.get(dialogId).toTypedMap()
        if (views.isEmpty() && forwards.isEmpty() && replies.isEmpty()) null
        else ChatEventPatch.Views(views, forwards, replies)
    }
    NotificationCenter.didUpdatePollResults -> {
        val pollId = args.getOrNull(0) as? Long ?: return null
        val poll = args.getOrNull(1) as? TLRPC.Poll
        val results = args.getOrNull(2) as? TLRPC.PollResults
        ChatEventPatch.PollResults(pollId, poll, results)
    }
    NotificationCenter.messagesRead -> {
        val inbox = args.getOrNull(0) as? LongSparseIntArray
        val outbox = args.getOrNull(1) as? LongSparseIntArray
        if (inbox == null && outbox == null) null
        else {
            val outboxMax = if (outbox != null && outbox.indexOfKey(dialogId) >= 0) outbox.get(dialogId) else 0
            ChatEventPatch.MessagesRead(outboxMax)
        }
    }
    NotificationCenter.threadMessagesRead -> {
        if ((args.getOrNull(0) as? Long) != dialogId) null
        else {
            val topMsgId = (args.getOrNull(1) as? Number)?.toInt() ?: return null
            val readOutboxMaxId = (args.getOrNull(3) as? Number)?.toInt() ?: return null
            ChatEventPatch.ThreadMessagesRead(topMsgId, readOutboxMaxId)
        }
    }
    NotificationCenter.messagesReadContent -> {
        val rawIds = args.getOrNull(1) as? List<*> ?: return null
        val ids = rawIds.mapNotNullTo(LinkedHashSet()) { (it as? Number)?.toInt() }
        if (ids.isEmpty()) null else ChatEventPatch.MessagesReadContent(ids)
    }
    NotificationCenter.replaceMessagesObjects -> {
        if ((args.getOrNull(0) as? Long) != dialogId) null
        else {
            val rawObjs = args.getOrNull(1) as? List<*> ?: return null
            val ids = LinkedHashSet<Int>()
            for (obj in rawObjs) {
                when (obj) {
                    is MessageObject -> if (obj.id != 0) ids.add(obj.id)
                    is TLRPC.Message -> if (obj.id != 0) ids.add(obj.id)
                }
            }
            if (ids.isEmpty()) null else ChatEventPatch.ReplacedMessages(ids)
        }
    }
    NotificationCenter.updateMessageMedia -> {
        val msg = args.getOrNull(0) as? TLRPC.Message ?: return null
        if (msg.id == 0) null else ChatEventPatch.UpdatedMedia(msg)
    }
    NotificationCenter.didReceivedWebpages -> {
        val rawMsgs = args.getOrNull(0) as? List<*> ?: return null
        val ids = LinkedHashSet<Int>()
        for (item in rawMsgs) {
            if (item is TLRPC.Message && MessageObject.getDialogId(item) == dialogId && item.id != 0) {
                ids.add(item.id)
            }
        }
        if (ids.isEmpty()) null else ChatEventPatch.Webpages(ids)
    }
    else -> null
}

internal val CHAT_OBSERVED_EVENTS: IntArray get() = intArrayOf(
    NotificationCenter.adFilterChanged, NotificationCenter.adFreeSettingsChanged,
    NotificationCenter.removeAllMessagesFromDialog, NotificationCenter.historyCleared,
    NotificationCenter.didReceiveNewMessages,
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
 * generation counter (callers may also bump it); media-only events go to [onMediaChanged] with the
 * changed attachment filenames, and non-structural message updates go to [onPatch] instead of triggering
 * a full SQLite reload.
 */
@Composable
internal fun rememberChatNotificationGeneration(
    account: DialogAccount,
    dialogId: Long,
    activePollIds: (() -> Set<Long>)? = null,
    activeMediaFileNames: (() -> Set<String>)? = null,
    onPatch: ((ChatEventPatch) -> Unit)? = null,
    onMediaChanged: ((Set<String>?) -> Unit)? = null
): MutableIntState {
    val generation = remember(account, dialogId) { mutableIntStateOf(0) }
    val pulse = remember(account, dialogId) { Channel<Unit>(Channel.CONFLATED) }
    val mediaPulse = remember(account, dialogId) { Channel<Unit>(Channel.CONFLATED) }
    val peerPulse = remember(account, dialogId) { Channel<Unit>(Channel.CONFLATED) }
    val pendingMediaFiles = remember(account, dialogId) { Collections.synchronizedSet(LinkedHashSet<String>()) }
    val pendingMediaAll = remember(account, dialogId) { AtomicBoolean(false) }
    val latestPollIds by rememberUpdatedState(activePollIds)
    val latestMediaFileNames by rememberUpdatedState(activeMediaFileNames)
    val latestPatch by rememberUpdatedState(onPatch)
    val latestMedia by rememberUpdatedState(onMediaChanged)
    LaunchedEffect(pulse) {
        for (ignored in pulse) {
            delay(120)
            generation.intValue++
        }
    }
    LaunchedEffect(peerPulse) {
        for (ignored in peerPulse) {
            delay(120)
            val patchHandler = latestPatch
            if (patchHandler != null) patchHandler(ChatEventPatch.PeersChanged) else generation.intValue++
        }
    }
    LaunchedEffect(mediaPulse) {
        for (ignored in mediaPulse) {
            delay(250)
            val all = pendingMediaAll.getAndSet(false)
            val files = synchronized(pendingMediaFiles) {
                if (pendingMediaFiles.isEmpty()) emptySet()
                else LinkedHashSet(pendingMediaFiles).also { pendingMediaFiles.clear() }
            }
            val handler = latestMedia
            if (handler != null) {
                if (all || files.isNotEmpty()) handler(if (all) null else files)
            } else {
                generation.intValue++
            }
        }
    }
    DisposableEffect(account, dialogId) {
        val center = NotificationCenter.getInstance(account.slot)
        val events = CHAT_OBSERVED_EVENTS
        val observer = NotificationCenter.NotificationCenterDelegate { id, _, args ->
            val pollIds = if (id == NotificationCenter.didUpdatePollResults) latestPollIds?.invoke() else null
            val mediaNames = if (id == NotificationCenter.fileLoaded || id == NotificationCenter.fileLoadFailed) latestMediaFileNames?.invoke() else null
            when (classifyChatEvent(id, args, dialogId, activePollIds = pollIds, activeMediaFileNames = mediaNames)) {
                ChatEventKind.Reload -> {
                    val patchHandler = latestPatch
                    val patch = if (patchHandler != null) extractChatPatch(id, args, dialogId) else null
                    if (patch != null && patchHandler != null) {
                        patchHandler(patch)
                    } else {
                        pulse.trySend(Unit)
                    }
                }
                ChatEventKind.Media -> {
                    val fileName = (args.getOrNull(0) as? String)?.takeIf { it.isNotBlank() }
                    if (fileName == null) pendingMediaAll.set(true) else pendingMediaFiles.add(fileName)
                    mediaPulse.trySend(Unit)
                }
                ChatEventKind.PeerInfo -> peerPulse.trySend(Unit)
                ChatEventKind.Ignore -> Unit
            }
        }
        events.forEach { center.addObserver(observer, it) }
        onDispose { events.forEach { center.removeObserver(observer, it) } }
    }
    return generation
}
