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
import kotlinx.coroutines.launch
import org.telegram.messenger.MessagesController
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC

internal data class ScheduledMessageItem(
    val id: Int,
    val date: Int,
    val preview: String,
    val mediaKind: String? = null
)

internal class ScheduledMessagesProvider(
    val load: suspend () -> List<ScheduledMessageItem> = { emptyList() },
    val sendNow: suspend (List<Int>) -> Unit = {},
    val delete: suspend (List<Int>) -> Unit = {}
)

internal fun mapScheduledTlMessages(messages: List<TLRPC.Message>): List<ScheduledMessageItem> =
    messages
        .filter { it.id > 0 }
        .sortedBy { it.date }
        .map { msg ->
            val kind = when (msg.media) {
                is TLRPC.TL_messageMediaPhoto -> "图片"
                is TLRPC.TL_messageMediaDocument -> {
                    val doc = (msg.media as TLRPC.TL_messageMediaDocument).document
                    when {
                        doc?.attributes?.any { it is TLRPC.TL_documentAttributeVideo } == true -> "视频"
                        doc?.attributes?.any { it is TLRPC.TL_documentAttributeAudio && it.voice } == true -> "语音"
                        doc?.attributes?.any { it is TLRPC.TL_documentAttributeSticker } == true -> "贴纸"
                        else -> "文件"
                    }
                }
                is TLRPC.TL_messageMediaPoll -> "投票"
                else -> null
            }
            val body = msg.message.orEmpty().trim().ifEmpty {
                kind?.let { "[$it]" } ?: "定时消息"
            }
            ScheduledMessageItem(
                id = msg.id,
                date = msg.date,
                preview = body,
                mediaKind = kind
            )
        }

internal fun nativeScheduledMessagesProvider(key: ChatKey): ScheduledMessagesProvider? {
    if (isSecretDialog(key.dialogId)) return null
    val controller = MessagesController.getInstance(key.account.slot)
    return ScheduledMessagesProvider(
        load = {
            if (!permissionIdentityValid(key) || UserConfig.selectedAccount != key.account.slot) {
                emptyList()
            } else {
                val peer = controller.getInputPeer(key.dialogId)
                if (peer == null || peer is TLRPC.TL_inputPeerEmpty) emptyList()
                else {
                    val req = TLRPC.TL_messages_getScheduledHistory().apply {
                        this.peer = peer
                        hash = 0L
                    }
                    val res = sendExpressiveRpc(key.account.slot, req) as? TLRPC.messages_Messages
                    if (res != null) {
                        controller.putUsers(res.users, false)
                        controller.putChats(res.chats, false)
                        mapScheduledTlMessages(res.messages.orEmpty())
                    } else {
                        emptyList()
                    }
                }
            }
        },
        sendNow = { ids ->
            check(permissionIdentityValid(key) && UserConfig.selectedAccount == key.account.slot) {
                "当前账号已切换或锁定，请重新打开会话。"
            }
            if (ids.isNotEmpty()) {
                val peer = controller.getInputPeer(key.dialogId) ?: error("会话地址尚未加载。")
                val req = TLRPC.TL_messages_sendScheduledMessages().apply {
                    this.peer = peer
                    id.addAll(ids)
                }
                val updates = sendExpressiveRpc(key.account.slot, req) as? TLRPC.Updates
                if (updates != null) {
                    controller.processUpdates(updates, false)
                }
            }
        },
        delete = { ids ->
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
) {
    val scope = rememberCoroutineScope()
    var items by remember(initialItems) { mutableStateOf(initialItems) }
    var loading by remember { mutableStateOf(false) }
    var busyId by remember { mutableStateOf<Int?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    fun reload() {
        loading = true
        error = null
        scope.launch {
            try {
                val latest = provider.load()
                items = latest
                onChanged(latest)
            } catch (c: CancellationException) {
                throw c
            } catch (err: Exception) {
                error = err.message ?: "刷新定时队列失败"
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
                Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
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
                                        enabled = busyId == null,
                                        onClick = {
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
                                        enabled = busyId == null,
                                        shape = RoundedCornerShape(14.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        onClick = {
                                            busyId = item.id
                                            error = null
                                            scope.launch {
                                                try {
                                                    provider.sendNow(listOf(item.id))
                                                    val next = items.filterNot { it.id == item.id }
                                                    items = next
                                                    onChanged(next)
                                                    onFeedback("已立即发送该定时消息")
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
