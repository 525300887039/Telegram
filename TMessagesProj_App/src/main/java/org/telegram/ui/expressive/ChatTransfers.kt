package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

internal fun downloadAttachment(message: CachedMessage): TLObject? {
    val source = message.source ?: return null
    if (source.id <= 0 || !message.replyable || (source.media?.ttl_seconds ?: 0) != 0) return null
    return when (val media = source.media) {
        is TLRPC.TL_messageMediaDocument -> media.document?.takeIf { it.id != 0L && it.dc_id > 0 }
        is TLRPC.TL_messageMediaPhoto -> media.photo?.takeIf { it.id != 0L }?.sizes
            ?.filter { it.location != null && it !is TLRPC.TL_photoStrippedSize && it !is TLRPC.TL_photoSizeEmpty }
            ?.maxByOrNull { it.w.toLong() * it.h }
        else -> null
    }
}
internal data class TransferState(val running: Boolean = false, val fraction: Float? = null, val error: String? = null)
internal class MediaTransfer(val state: () -> TransferState, val start: suspend () -> Unit, val cancel: suspend () -> Unit)

/** Native calls are isolated here; local viewer and media formatting never initiate network traffic. */
internal fun nativeMediaTransfer(key: ChatKey, message: CachedMessage, upload: Boolean): MediaTransfer? {
    val attachment = downloadAttachment(message)
    val source = message.source ?: return null
    if (!upload && attachment == null) return null
    if (upload && (!message.mine || message.id >= 0 || message.media == null || source.params?.containsKey("expressive_submission") != true)) return null
    val loader = FileLoader.getInstance(key.account.slot)
    val name = if (upload) uploadPath(source, key.account.slot) else FileLoader.getAttachFileName(attachment)
    fun checkIdentity() {
        check(key.account.isCurrent() && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter) { "请先解锁或重新打开账号。" }
    }
    return MediaTransfer(
        state = { TransferState(if (upload) message.sendState == MessageObject.MESSAGE_SEND_STATE_SENDING else loader.isLoadingFile(name)) },
        start = {
            checkIdentity()
            val fresh = loadCachedMessages(key, CacheQuery(anchorId = message.id, limit = 1)).firstOrNull { it.id == message.id }
            checkIdentity()
            check(fresh != null && downloadAttachment(fresh)?.let { FileLoader.getAttachFileName(it) } == name) { "媒体已变化或不可用，请刷新。" }
            if (!loader.isLoadingFile(name)) when (val media = fresh.source?.media) {
                is TLRPC.TL_messageMediaDocument -> loader.loadFile(media.document, fresh.source, FileLoader.PRIORITY_NORMAL, 0)
                is TLRPC.TL_messageMediaPhoto -> loader.loadFile(ImageLocation.getForPhoto(downloadAttachment(fresh) as TLRPC.PhotoSize, media.photo), fresh.source, "jpg", FileLoader.PRIORITY_NORMAL, 0)
            }
        },
        cancel = {
            checkIdentity()
            if (upload) {
                val fresh = loadCachedMessages(key, CacheQuery(anchorId = message.id, limit = 1)).firstOrNull { it.id == message.id }
                checkIdentity()
                check(fresh != null && fresh.mine && fresh.id < 0 && fresh.sendState == MessageObject.MESSAGE_SEND_STATE_SENDING &&
                    fresh.source?.params?.get("expressive_submission") == source.params?.get("expressive_submission")) { "发送状态已变化，请刷新核对。" }
                SendMessagesHelper.getInstance(key.account.slot).cancelSendingMessage(MessageObject(key.account.slot, fresh.source, false, false))
            } else when (attachment) {
                is TLRPC.Document -> loader.cancelLoadFile(attachment)
                is TLRPC.PhotoSize -> loader.cancelLoadFile(attachment)
            }
        }
    )
}
internal fun uploadPath(message: TLRPC.Message, account: Int): String = if (message.media is TLRPC.TL_messageMediaPhoto)
    message.media.photo?.sizes?.lastOrNull()?.let { FileLoader.getInstance(account).getPathToAttach(it, true).absolutePath }.orEmpty()
    else message.attachPath.orEmpty()

@Composable internal fun MediaTransferActions(transfer: MediaTransfer, upload: Boolean, onRefresh: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    val state = transfer.state()
    val active = LocalChatMediaActive.current
    LaunchedEffect(active) { if (!active) confirm = false }
    fun action(cancel: Boolean) {
        if (busy) return
        busy = true; error = null
        scope.launch {
            try { if (cancel) transfer.cancel() else transfer.start() }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message }
            finally { busy = false; confirm = false; onRefresh() }
        }
    }
    if (state.running) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (state.fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)))
                else LinearProgressIndicator(progress = { state.fraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        (if (upload) "上传中" else "下载中") + (state.fraction?.let { " ${(it * 100).toInt()}%" } ?: " · 等待进度"),
                        style = MaterialTheme.typography.labelMedium
                    )
                    TextButton(
                        enabled = !busy,
                        onClick = { if (upload) confirm = true else action(true) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) { Text(if (upload) "取消本次发送" else "取消下载") }
                }
            }
        }
    } else if (!upload) {
        FilledTonalButton(
            enabled = !busy,
            onClick = { action(false) },
            shape = RoundedCornerShape(14.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Icon(ExpressiveIcons.Download, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("下载 / 重试下载")
        }
    }
    (error ?: state.error)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    if (confirm) AlertDialog(onDismissRequest = { if (!busy) confirm = false }, title = { Text("取消本次发送？") }, text = {
        Text("停止原生上传并移除待发消息。本机提交副本保留；已交付服务器的消息可能无法取消，请刷新核对。")
    }, confirmButton = { TextButton(enabled = !busy, onClick = { action(true) }) { Text("确认取消发送") } },
        dismissButton = { TextButton(enabled = !busy, onClick = { confirm = false }) { Text("继续发送") } })
}

@Composable internal fun NativeMessageTransfer(key: ChatKey, message: CachedMessage, onRefresh: () -> Unit) {
    val upload = message.mine && message.id < 0 && message.sendState == MessageObject.MESSAGE_SEND_STATE_SENDING
    val source = message.source ?: return
    if (!upload && (message.id <= 0 || downloadAttachment(message)?.let {
        localAttachment(key.account.slot, it, if (it is TLRPC.PhotoSize) FileLoader.MEDIA_DIR_IMAGE else if (message.media?.kind == "视频") FileLoader.MEDIA_DIR_VIDEO else if (message.media?.kind == "语音") FileLoader.MEDIA_DIR_AUDIO else FileLoader.MEDIA_DIR_DOCUMENT)
    } != null)) return
    val native = remember(key, message) { nativeMediaTransfer(key, message, upload) } ?: return
    val filename = remember(key, message) { if (upload) uploadPath(source, key.account.slot) else downloadAttachment(message)?.let { FileLoader.getAttachFileName(it) }.orEmpty() }
    var state by remember(key, filename) { mutableStateOf(native.state()) }
    DisposableEffect(key, filename, native) {
        val center = NotificationCenter.getInstance(key.account.slot)
        val events = intArrayOf(NotificationCenter.fileUploadProgressChanged, NotificationCenter.fileLoadProgressChanged,
            NotificationCenter.fileLoaded, NotificationCenter.fileLoadFailed, NotificationCenter.fileUploaded, NotificationCenter.fileUploadFailed)
        val observer = NotificationCenter.NotificationCenterDelegate { id, _, args ->
            if (key.account.isCurrent() && args.firstOrNull() == filename) {
                state = when (id) {
                    NotificationCenter.fileUploadProgressChanged, NotificationCenter.fileLoadProgressChanged -> {
                        val done = (args.getOrNull(1) as? Number)?.toLong() ?: 0
                        val total = (args.getOrNull(2) as? Number)?.toLong() ?: 0
                        TransferState(true, if (total > 0) (done.toDouble() / total).toFloat().coerceIn(0f, 1f) else null)
                    }
                    NotificationCenter.fileLoadFailed, NotificationCenter.fileUploadFailed -> TransferState(error = "传输已停止；文件和草稿保留，可重试。")
                    else -> TransferState()
                }
            }
        }
        events.forEach { center.addObserver(observer, it) }
        onDispose { events.forEach { center.removeObserver(observer, it) } }
    }
    MediaTransferActions(MediaTransfer({ state }, { native.start(); state = TransferState(true) }, { native.cancel(); state = TransferState() }), upload, onRefresh)
}
