package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.UserConfig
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
    private val repeatPeriod: Int,
    private val payload: ScheduledPayload
) {
    val preview = text.trim().ifEmpty { mediaKind?.let { "[$it]" } ?: "定时消息" }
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
    val sendNow: suspend (List<ScheduledMessageItem>) -> ScheduledSendResult = { throw NotSubmitted("请重新打开会话后立即发送。") },
    val delete: suspend (List<Int>) -> Unit = {}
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
    fun current() = permissionIdentityValid(key) && UserConfig.selectedAccount == key.account.slot
    var queueVersion = 0L
    return ScheduledMessagesProvider(
        load = {
            queueVersion++
            if (!current()) {
                emptyList()
            } else {
                val peer = controller.getInputPeer(key.dialogId)
                if (peer == null || peer is TLRPC.TL_inputPeerEmpty) emptyList()
                else {
                    val req = TLRPC.TL_messages_getScheduledHistory().apply {
                        this.peer = peer
                        hash = 0L
                    }
                    val res = sendTimedExpressiveRpc(key.account.slot, req, "刷新定时队列超时，请重试。")
                        as? TLRPC.messages_Messages ?: error("刷新定时队列失败，请重试。")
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
            check(current()) { "当前账号已切换或锁定，请重新打开会话。" }
            val sender = business ?: throw NotSubmitted("请重新打开会话后立即发送。")
            val peer = controller.getInputPeer(key.dialogId)?.takeUnless { it is TLRPC.TL_inputPeerEmpty }
                ?: error("会话地址尚未加载。")
            val version = queueVersion
            val center = NotificationCenter.getInstance(key.account.slot)
            sendScheduledNow(items, sender, readSelected = { selected ->
                if (!permissionConnectionReady(ConnectionsManager.getInstance(key.account.slot).connectionState)) {
                    throw NotSubmitted(CHAT_PERMISSION_WAITING)
                }
                val request = TLRPC.TL_messages_getScheduledMessages().apply {
                    this.peer = peer
                    id.addAll(selected)
                }
                val result = watchScheduledChanges(center, key.dialogId, { queueVersion++ }) {
                    sendTimedExpressiveRpc(key.account.slot, request, "核对定时消息超时，未立即发送。")
                        as? TLRPC.messages_Messages ?: error("无法核对定时消息，未立即发送。")
                }
                check(current()) { "当前账号已切换或锁定，请重新打开会话。" }
                result.messages.orEmpty().filter { inChatSearchScope(key, it) }
            }, queueUnchanged = { version == queueVersion }) { selected ->
                val req = TLRPC.TL_messages_sendScheduledMessages().apply {
                    this.peer = peer
                    id.addAll(selected)
                }
                val updates = sendTimedExpressiveRpc(key.account.slot, req, "立即发送结果尚未确认，请先刷新核对。")
                    as? TLRPC.Updates ?: error("立即发送结果尚未确认，请先刷新核对。")
                if (key.account.isCurrent()) controller.processUpdates(updates, false)
            }
        },
        delete = { ids ->
            queueVersion++
            check(permissionIdentityValid(key) && UserConfig.selectedAccount == key.account.slot) {
                "当前账号已切换或锁定，请重新打开会话。"
            }
            if (ids.isNotEmpty()) {
                val peer = controller.getInputPeer(key.dialogId) ?: error("会话地址尚未加载。")
                val req = TLRPC.TL_messages_deleteScheduledMessages().apply {
                    this.peer = peer
                    id.addAll(ids)
                }
                val updates = sendExpressiveRpc(key.account.slot, req) as? TLRPC.Updates
                if (updates != null) {
                    controller.processUpdates(updates, false)
                }
            }
        }
    )
}

@Composable
internal fun ChatScheduledQueueDialog(
    provider: ScheduledMessagesProvider,
    initialItems: List<ScheduledMessageItem>,
    onChanged: (List<ScheduledMessageItem>) -> Unit,
    onFeedback: (String) -> Unit,
    onDismiss: () -> Unit
): Unit = key(provider) {
    val scope = rememberCoroutineScope()
    var items by remember(initialItems) { mutableStateOf(initialItems) }
    var loading by remember { mutableStateOf(false) }
    var busyId by remember { mutableStateOf<Int?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var refreshRequired by remember { mutableStateOf(false) }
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
                val retry = if (refreshRequired) "请先刷新队列。" else null
                error = listOfNotNull(notice, err.message ?: "刷新定时队列失败", retry).joinToString("\n")
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) {
        reload()
    }

    AlertDialog(
        onDismissRequest = { if (busyId == null) onDismiss() },
        shape = RoundedCornerShape(26.dp),
        title = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("定时发送队列 (${items.size})", fontWeight = FontWeight.SemiBold)
                TextButton(enabled = !loading && busyId == null, onClick = { reload() }) { Text("刷新") }
            }
        },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (loading && items.isNotEmpty()) Text("正在刷新定时消息…", style = MaterialTheme.typography.bodySmall)
                if (loading && items.isEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text("正在加载定时消息…", style = MaterialTheme.typography.bodySmall)
                    }
                } else if (items.isEmpty()) {
                    Text("当前会话没有待发送的定时消息。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    items.forEach { item ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        formatScheduleLabel(item.date),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    item.mediaKind?.let { kind ->
                                        Text(kind, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Text(
                                    item.preview,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(
                                        enabled = !loading && !refreshRequired && busyId == null,
                                        onClick = {
                                            if (loading || refreshRequired || busyId != null) return@TextButton
                                            busyId = item.id
                                            error = null
                                            scope.launch {
                                                try {
                                                    provider.delete(listOf(item.id))
                                                    val next = items.filterNot { it.id == item.id }
                                                    items = next
                                                    onChanged(next)
                                                    onFeedback("已取消该定时消息")
                                                } catch (c: CancellationException) {
                                                    throw c
                                                } catch (err: Exception) {
                                                    error = err.message ?: "删除失败"
                                                } finally {
                                                    busyId = null
                                                }
                                            }
                                        }
                                    ) { Text("取消定时", color = MaterialTheme.colorScheme.error) }
                                    FilledTonalButton(
                                        enabled = !loading && !refreshRequired && busyId == null,
                                        shape = RoundedCornerShape(14.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        onClick = {
                                            if (loading || refreshRequired || busyId != null) return@FilledTonalButton
                                            busyId = item.id
                                            error = null
                                            scope.launch {
                                                try {
                                                    when (provider.sendNow(listOf(item))) {
                                                        ScheduledSendResult.Changed -> {
                                                            refreshRequired = true
                                                            reload("定时消息已变化，未立即发送。请核对最新内容后重新点击。")
                                                        }
                                                        ScheduledSendResult.Sent -> {
                                                            val next = items.filterNot { it.id == item.id }
                                                            items = next
                                                            onChanged(next)
                                                            onFeedback("已立即发送该定时消息")
                                                        }
                                                    }
                                                } catch (c: CancellationException) {
                                                    throw c
                                                } catch (err: Exception) {
                                                    error = err.message ?: "立即发送失败"
                                                } finally {
                                                    busyId = null
                                                }
                                            }
                                        }
                                    ) { Text(if (busyId == item.id) "处理中…" else "立即发送") }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = busyId == null, onClick = onDismiss) { Text(Ex.close) }
        }
    )
}
