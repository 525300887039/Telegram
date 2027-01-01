package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.SerializedData
import org.telegram.tgnet.TLRPC

// The row owns the exact snapshot the user tapped. Never retain a mutable TL message or compare a trimmed preview.
internal data class ScheduledMessageItem(
    val id: Int,
    val date: Int,
    val mediaKind: String?,
    private val text: String,
    private val editDate: Int,
    val repeatPeriod: Int,
    private val payload: ScheduledPayload
) {
    val preview = text.trim().ifEmpty { mediaKind?.let { "[${it}]" } ?: ExChat.scheduledMessage }
    /** With a caption, the kind of what it belongs to is not lost. */
    val summary get() = if (text.isBlank() || mediaKind == null) preview else "[${mediaKind}] ${preview}"
}

internal class ScheduledPayload(message: TLRPC.Message) {
    private val bytes = SerializedData().let { out ->
        try {
            // Preserve entity constructors, ranges and parameters (links, mentions, custom emoji, etc.).
            val entities = message.entities.orEmpty()
            out.writeInt32(entities.size)
            entities.forEach { it.serializeToStream(out) }
            out.writeInt64(message.grouped_id)
            out.writeBool(message.invert_media)
            out.writeBool(message.silent)
            message.from_id?.serializeToStream(out)
            message.reply_to?.serializeToStream(out)
            message.rich_message?.serializeToStream(out)
            when (val media = message.media) {
                // File references and thumbnail data can be renewed between the two reads.
                is TLRPC.TL_messageMediaPhoto, is TLRPC.TL_messageMediaDocument -> {
                    out.writeInt64(media.photo?.id ?: 0L)
                    out.writeInt64(media.document?.id ?: 0L)
                    out.writeInt64(media.video_cover?.id ?: 0L)
                    out.writeInt32(media.video_timestamp)
                    out.writeInt32(media.ttl_seconds)
                    out.writeBool(media.spoiler)
                    out.writeBool(media.live_photo)
                }
                is TLRPC.TL_messageMediaWebPage -> {
                    out.writeInt64(media.webpage?.id ?: 0L)
                    out.writeString(media.webpage?.url.orEmpty())
                    out.writeBool(media.force_large_media)
                    out.writeBool(media.force_small_media)
                }
                is TLRPC.TL_messageMediaGame -> out.writeInt64(media.game?.id ?: 0L)
                else -> media?.serializeToStream(out)
            }
            out.toByteArray()
        } finally {
            out.cleanup()
        }
    }

    override fun equals(other: Any?) = other is ScheduledPayload && bytes.contentEquals(other.bytes)
    override fun hashCode() = bytes.contentHashCode()
}

internal enum class ScheduledSendResult { Sent, Changed }

internal class ScheduledMessagesProvider(
    val load: suspend () -> List<ScheduledMessageItem> = { emptyList() },
    val sendNow: suspend (List<ScheduledMessageItem>) -> ScheduledSendResult = { throw NotSubmitted(ExChat.pleaseReopenTheChatToSend) },
    val delete: suspend (List<Int>) -> Unit = {},
    val reschedule: suspend (ScheduledMessageItem, Int) -> Unit = { _, _ -> throw NotSubmitted(ExChat.reopenTheChatToReschedule) }
)

internal fun scheduledSendKind(media: TLRPC.MessageMedia?): MediaKind? = when (media) {
    is TLRPC.TL_messageMediaPhoto -> MediaKind.Photo
    is TLRPC.TL_messageMediaDocument -> media.document?.let {
        if (it.mime_type == "image/gif") MediaKind.Gif else inspectDocumentMedia(it).kind
    } ?: MediaKind.Document
    is TLRPC.TL_messageMediaPoll -> MediaKind.Poll
    is TLRPC.TL_messageMediaToDo -> MediaKind.Todo
    is TLRPC.TL_messageMediaGame -> MediaKind.Game
    is TLRPC.TL_messageMediaDice -> MediaKind.Dice
    is TLRPC.TL_messageMediaContact -> MediaKind.Contact
    is TLRPC.TL_messageMediaGeo, is TLRPC.TL_messageMediaGeoLive, is TLRPC.TL_messageMediaVenue -> MediaKind.Location
    is TLRPC.TL_messageMediaWebPage -> MediaKind.WebPage
    else -> null
}

private fun TLRPC.Message.scheduledItem() = ScheduledMessageItem(
    id = id, date = date, mediaKind = scheduledSendKind(media)?.label, text = message.orEmpty(),
    editDate = edit_date, repeatPeriod = schedule_repeat_period, payload = ScheduledPayload(this)
)

internal fun mapScheduledTlMessages(messages: List<TLRPC.Message>): List<ScheduledMessageItem> =
    messages.filter { it.id > 0 && it !is TLRPC.TL_messageEmpty }.sortedBy { it.date }.map { it.scheduledItem() }

/** A scheduled message may have been edited or removed on another device since the dialog opened. */
internal suspend fun sendScheduledNow(
    items: List<ScheduledMessageItem>, business: ChatBusiness,
    readSelected: suspend (List<Int>) -> List<TLRPC.Message>,
    queueUnchanged: () -> Boolean = { true },
    submit: suspend (List<Int>) -> Unit
): ScheduledSendResult {
    val clicked = items.distinct()
    val expected = clicked.associateBy { it.id }
    val selected = expected.keys.toList()
    if (selected.isEmpty() || selected.size != clicked.size || selected.any { it <= 0 }) return ScheduledSendResult.Changed
    currentCoroutineContext().ensureActive()
    business.permissionState?.sendRestriction()?.let { throw NotSubmitted(it) }
    val permissionRevision = business.permissionState?.revision
    val messages = readSelected(selected)
    currentCoroutineContext().ensureActive()
    if (messages.size != selected.size || messages.any { it is TLRPC.TL_messageEmpty } ||
        messages.associate { it.id to it.scheduledItem() } != expected) return ScheduledSendResult.Changed
    messages.forEach { business.requireSendPermission(scheduledSendKind(it.media)) }
    currentCoroutineContext().ensureActive()
    if (business.permissionState?.revision != permissionRevision || !queueUnchanged()) return ScheduledSendResult.Changed
    submit(selected)
    return ScheduledSendResult.Sent
}

/** Observe the immediate UI update as well as the notification emitted after the storage write. */
internal suspend fun <T> watchScheduledChanges(
    center: NotificationCenter, dialogId: Long, invalidate: () -> Unit, read: suspend () -> T
): T {
    val observer = NotificationCenter.NotificationCenterDelegate { event, _, args ->
        if (args.firstOrNull() == dialogId &&
            (event == NotificationCenter.scheduledMessagesUpdated || args.getOrNull(2) == true)) invalidate()
    }
    center.addObserver(observer, NotificationCenter.didReceiveNewMessages)
    center.addObserver(observer, NotificationCenter.scheduledMessagesUpdated)
    try { return read() } finally {
        center.removeObserver(observer, NotificationCenter.didReceiveNewMessages)
        center.removeObserver(observer, NotificationCenter.scheduledMessagesUpdated)
    }
}

internal fun nativeScheduledMessagesProvider(key: ChatKey, business: ChatBusiness? = null): ScheduledMessagesProvider? {
    if (isSecretDialog(key.dialogId)) return null
    val controller = MessagesController.getInstance(key.account.slot)
    fun current() = key.account.isActive()
    var queueVersion = 0L
    return ScheduledMessagesProvider(
        load = {
            queueVersion++
            if (!current()) {
                emptyList()
            } else {
                val peer = controller.inputPeerOrNull(key.dialogId)
                if (peer == null) emptyList()
                else {
                    val req = TLRPC.TL_messages_getScheduledHistory().apply {
                        this.peer = peer
                        hash = 0L
                    }
                    val res = sendTimedExpressiveRpc(key.account.slot, req, ExChat.refreshingScheduledQueueTimedOutPlease)
                        as? TLRPC.messages_Messages ?: error(ExChat.failedToRefreshScheduledQueuePlease)
                    if (current()) {
                        controller.putUsers(res.users, false)
                        controller.putChats(res.chats, false)
                        queueVersion++
                        mapScheduledTlMessages(res.messages.orEmpty().filter { inChatSearchScope(key, it) })
                    } else {
                        emptyList()
                    }
                }
            }
        },
        sendNow = { items ->
            check(current()) { ExChat.activeAccountSwitchedOrLockedPlease }
            val sender = business ?: throw NotSubmitted(ExChat.pleaseReopenTheChatToSend)
            val peer = controller.inputPeerOrNull(key.dialogId)
                ?: error(ExChat.chatPeerIsNotLoadedYet)
            val version = queueVersion
            val center = NotificationCenter.getInstance(key.account.slot)
            sendScheduledNow(items, sender, readSelected = { selected ->
                if (!accountConnected(key.account.slot)) {
                    throw NotSubmitted(CHAT_PERMISSION_WAITING)
                }
                val request = TLRPC.TL_messages_getScheduledMessages().apply {
                    this.peer = peer
                    id.addAll(selected)
                }
                val result = watchScheduledChanges(center, key.dialogId, { queueVersion++ }) {
                    sendTimedExpressiveRpc(key.account.slot, request, ExChat.verifyingScheduledMessageTimedOutNot)
                        as? TLRPC.messages_Messages ?: error(ExChat.couldnTVerifyScheduledMessageNot)
                }
                check(current()) { ExChat.activeAccountSwitchedOrLockedPlease }
                result.messages.orEmpty().filter { inChatSearchScope(key, it) }
            }, queueUnchanged = { version == queueVersion }) { selected ->
                val req = TLRPC.TL_messages_sendScheduledMessages().apply {
                    this.peer = peer
                    id.addAll(selected)
                }
                val updates = sendTimedExpressiveRpc(key.account.slot, req, ExChat.sendNowStatusIsUnconfirmedPlease)
                    as? TLRPC.Updates ?: error(ExChat.sendNowStatusIsUnconfirmedPlease)
                if (key.account.isCurrent()) controller.processUpdates(updates, false)
            }
        },
        delete = { ids ->
            queueVersion++
            check(key.account.isActive()) {
                ExChat.activeAccountSwitchedOrLockedPlease
            }
            if (ids.isNotEmpty()) {
                val peer = controller.getInputPeer(key.dialogId) ?: error(ExChat.chatPeerIsNotLoadedYet)
                val req = TLRPC.TL_messages_deleteScheduledMessages().apply {
                    this.peer = peer
                    id.addAll(ids)
                }
                val updates = sendExpressiveRpc(key.account.slot, req) as? TLRPC.Updates
                if (updates != null) {
                    controller.processUpdates(updates, false)
                }
            }
        },
        reschedule = { item, date ->
            queueVersion++
            check(current()) { ExChat.activeAccountSwitchedOrLockedPlease }
            validateScheduleDate(date, ConnectionsManager.getInstance(key.account.slot).currentTime)?.let { error(it) }
            // Without a text it only changes the time.
            val req = TLRPC.TL_messages_editMessage().apply {
                this.peer = controller.inputPeerOrNull(key.dialogId) ?: error(ExChat.chatPeerIsNotLoadedYet)
                id = item.id
                schedule_date = date
                flags = flags or (1 shl 15)
                if (item.repeatPeriod != 0) {
                    schedule_repeat_period = item.repeatPeriod
                    flags = flags or (1 shl 18)
                }
            }
            val updates = sendTimedExpressiveRpc(key.account.slot, req, ExChat.couldnTConfirmIfTheSchedule)
                as? TLRPC.Updates ?: error(ExChat.scheduleWasnTUpdatedPleaseTry)
            if (key.account.isCurrent()) controller.processUpdates(updates, false)
        }
    )
}

@Composable
internal fun ChatScheduledQueueDialog(
    provider: ScheduledMessagesProvider,
    initialItems: List<ScheduledMessageItem>,
    onChanged: (List<ScheduledMessageItem>) -> Unit,
    onDismiss: () -> Unit
): Unit = key(provider) {
    val scope = rememberCoroutineScope()
    var items by remember(initialItems) { mutableStateOf(initialItems) }
    var loading by remember { mutableStateOf(false) }
    var busyId by remember { mutableStateOf<Int?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    /** The list did not load: nothing can be done with what it still shows. */
    var refreshRequired by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<ScheduledMessageItem?>(null) }
    var moving by remember { mutableStateOf<ScheduledMessageItem?>(null) }
    val scroll = rememberScrollState()
    LaunchedEffect(error) { if (error != null) scroll.scrollTo(0) }

    fun reload(notice: String? = null) {
        if (loading) return
        loading = true
        error = notice
        scope.launch {
            try {
                val latest = provider.load()
                currentCoroutineContext().ensureActive()
                items = latest
                onChanged(latest)
                refreshRequired = false
            } catch (c: CancellationException) {
                throw c
            } catch (err: Exception) {
                refreshRequired = true
                error = listOfNotNull(notice, failureText(err, ExCommon.couldnTLoad)).joinToString("\n")
            } finally {
                loading = false
            }
        }
    }
    fun act(item: ScheduledMessageItem, failure: String, action: suspend () -> Unit) {
        if (loading || refreshRequired || busyId != null) return
        busyId = item.id
        error = null
        scope.launch {
            try {
                action()
            } catch (c: CancellationException) {
                throw c
            } catch (err: Exception) {
                error = failureText(err, failure)
            } finally {
                busyId = null
            }
        }
    }
    /** It is not waiting any more. With the last one, there is nothing left to look at here. */
    fun gone(item: ScheduledMessageItem) {
        items = items.filterNot { it.id == item.id }
        onChanged(items)
        if (items.isEmpty()) onDismiss()
    }

    LaunchedEffect(Unit) {
        reload()
    }

    AlertDialog(
        onDismissRequest = { if (busyId == null) onDismiss() },
        title = { Text(ExChat.scheduledMessage) },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(scroll)) {
                val problem = error
                when {
                    items.isEmpty() && loading -> PageLoading()
                    items.isEmpty() -> PageNote(problem ?: ExChat.noScheduledMessages, onRetry = if (problem == null) null else ({ reload() }))
                    problem != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(problem, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        if (refreshRequired) TextButton(enabled = !loading, onClick = { reload() }) { Text(Ex.retry) }
                    }
                }
                items.forEachIndexed { index, item ->
                    if (index > 0) HorizontalDivider()
                    ScheduledRow(
                        item, enabled = !loading && !refreshRequired && busyId == null,
                        onDelete = { deleting = item },
                        onMove = { moving = item },
                        onSend = {
                            act(item, ExChat.failedToSend) {
                                when (provider.sendNow(listOf(item))) {
                                    ScheduledSendResult.Changed -> {
                                        refreshRequired = true
                                        reload(ExChat.thisMessageJustChangedAndWasn)
                                    }
                                    ScheduledSendResult.Sent -> gone(item)
                                }
                            }
                        }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(enabled = busyId == null, onClick = onDismiss) { Text(Ex.close) }
        }
    )
    deleting?.let { item ->
        AskDialog(ExChat.cancelScheduleAndDeleteThisMessage, Ex.delete, onAction = {
            deleting = null
            act(item, ExChat.couldnTDelete) { provider.delete(listOf(item.id)); gone(item) }
        }, onDismiss = { deleting = null }, dangerous = true)
    }
    moving?.let { item ->
        ScheduleTimeDialog(item.date, onDismiss = { moving = null }) { date ->
            moving = null
            act(item, ExChat.scheduleWasnTUpdated) { provider.reschedule(item, date); reload() }
        }
    }
}

@Composable
private fun ScheduledRow(item: ScheduledMessageItem, enabled: Boolean, onDelete: () -> Unit, onMove: () -> Unit, onSend: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Text(formatScheduleLabel(item.date), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Text(item.summary, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Row(Modifier.fillMaxWidth(), Arrangement.End) {
            val padding = PaddingValues(horizontal = 8.dp)
            TextButton(onClick = onDelete, enabled = enabled, contentPadding = padding) {
                Text(ExChat.cancelSchedule, color = if (enabled) MaterialTheme.colorScheme.error else LocalContentColor.current)
            }
            TextButton(onClick = onMove, enabled = enabled, contentPadding = padding) { Text(ExChat.reschedule) }
            TextButton(onClick = onSend, enabled = enabled, contentPadding = padding) { Text(ExChat.sendNow) }
        }
    }
}

/** Another time for a message that is already waiting. */
@Composable
internal fun ScheduleTimeDialog(current: Int, onDismiss: () -> Unit, onSchedule: (Int) -> Unit) {
    var date by rememberSaveable { mutableIntStateOf(current) }
    var problem by remember { mutableStateOf<String?>(null) }
    AskDialog(ExChat.reschedule, ExChat.scheduleMessage, onAction = {
        problem = validateScheduleDate(date, (System.currentTimeMillis() / 1000).toInt())
        if (problem == null) onSchedule(date)
    }, onDismiss = onDismiss, enabled = date != current) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ScheduleChoice(date, now = false) { date = it; problem = null }
            problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        }
    }
}
