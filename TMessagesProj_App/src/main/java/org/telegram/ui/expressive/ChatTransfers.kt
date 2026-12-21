package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

/**
 * P0-2: FileRefController only knows how to refresh an expired file_reference for whitelisted parents
 * (MessageObject, sticker sets, "gif"/"recent"/"fav", User/Chat…). Raw TLRPC.Message parents always fail.
 */
internal fun resolveFileRefParent(slot: Int, source: TLRPC.Message): MessageObject = MessageObject(slot, source, false, false)

/** Display/download photo size: 1280px like auto-download, unless the full-size original is already local. */
internal const val EXPRESSIVE_PHOTO_SIDE = 1280

internal fun largestOriginalPhotoSize(photo: TLRPC.Photo?): TLRPC.PhotoSize? =
    photo?.sizes.orEmpty()
        .filter { it.location != null && it !is TLRPC.TL_photoStrippedSize && it !is TLRPC.TL_photoSizeEmpty && it !is TLRPC.TL_photoPathSize }
        .maxByOrNull { it.w.toLong() * it.h }

internal fun startOriginalPhotoDownload(slot: Int, row: CachedMessage) {
    val source = row.source ?: return
    val media = source.media as? TLRPC.TL_messageMediaPhoto ?: return
    val size = largestOriginalPhotoSize(media.photo) ?: return
    val loader = FileLoader.getInstance(slot)
    val parent = resolveFileRefParent(slot, source)
    val cacheType = if (isTtlSecretMedia(source.media)) 1 else 0
    loader.loadFile(ImageLocation.getForPhoto(size, media.photo), parent, "jpg", FileLoader.PRIORITY_HIGH, cacheType)
}

internal fun selectDownloadPhotoSize(
    sizes: List<TLRPC.PhotoSize>?,
    side: Int = EXPRESSIVE_PHOTO_SIDE,
    largestIsLocal: (TLRPC.PhotoSize) -> Boolean = { false }
): TLRPC.PhotoSize? {
    val usable = sizes.orEmpty().filter { it.location != null && it !is TLRPC.TL_photoStrippedSize && it !is TLRPC.TL_photoSizeEmpty && it !is TLRPC.TL_photoPathSize }
    if (usable.isEmpty()) return null
    val largest = usable.maxByOrNull { it.w.toLong() * it.h }!!
    if (largestIsLocal(largest)) return largest
    val closest = usable.minByOrNull { kotlin.math.abs(maxOf(it.w, it.h) - side) + if (maxOf(it.w, it.h) < side) 1 else 0 } ?: largest
    // Of a long screenshot, 1280 pixels are a strip that nobody can read.
    return if (side == EXPRESSIVE_PHOTO_SIDE && minOf(closest.w, closest.h) in 1 until EASY_PHOTO_SIDE) largest else closest
}

/** Messages that are on the server, and those of secret chats: their ids are negative, and nobody else keeps them. */
internal fun hasRemoteMedia(source: TLRPC.Message): Boolean =
    source.id > 0 || (source.id < 0 && isSecretDialog(source.dialog_id) && source.send_state == MessageObject.MESSAGE_SEND_STATE_SENT)

internal fun downloadAttachment(message: CachedMessage, account: Int = -1): TLObject? {
    val source = message.source ?: return null
    if (!hasRemoteMedia(source) || !message.replyable || isExpiredSecretMedia(source.media)) return null
    return when (val media = source.media) {
        is TLRPC.TL_messageMediaDocument -> media.document?.takeIf { it.id != 0L && it.dc_id > 0 }
        // The photo of a secret chat has no id of its own, only its file has.
        is TLRPC.TL_messageMediaPhoto -> media.photo?.takeIf { it.id != 0L || isSecretDialog(source.dialog_id) }?.sizes?.let { sizes ->
            selectDownloadPhotoSize(sizes) { largest ->
                account >= 0 && runCatching { localAttachment(account, largest, FileLoader.MEDIA_DIR_IMAGE) != null }.getOrDefault(false)
            }
        }
        else -> null
    }
}
internal data class TransferState(val running: Boolean = false, val fraction: Float? = null, val error: String? = null, val uploaded: Boolean = false)
internal class MediaTransfer(val state: () -> TransferState, val start: suspend () -> Unit, val cancel: suspend () -> Unit)

/** Native calls are isolated here; local viewer and media formatting never initiate network traffic. */
internal fun nativeDownload(key: ChatKey, message: CachedMessage): MediaTransfer? {
    val attachment = downloadAttachment(message, key.account.slot) ?: return null
    val loader = FileLoader.getInstance(key.account.slot)
    val name = FileLoader.getAttachFileName(attachment)
    fun checkIdentity() {
        check(UserConfig.selectedAccount == key.account.slot && permissionIdentityValid(key)) { "请先解锁或重新打开账号。" }
    }
    return MediaTransfer(
        state = {
            val running = loader.isLoadingFile(name)
            TransferState(running, if (running) runCatching { ImageLoader.getInstance().getFileProgress(name) }.getOrNull() else null)
        },
        start = {
            checkIdentity()
            val fresh = loadCachedMessage(key, message.id)
            checkIdentity()
            check(fresh != null && downloadAttachment(fresh, key.account.slot)?.let { FileLoader.getAttachFileName(it) } == name) { "媒体已变化或不可用，请刷新。" }
            val freshSource = fresh.source!!
            val parent = resolveFileRefParent(key.account.slot, freshSource)
            // P1-8: view-once / timed media lands in the cache dir instead of the persistent media dirs.
            val cacheType = if (isTtlSecretMedia(freshSource.media)) 1 else 0
            if (!loader.isLoadingFile(name)) when (val media = freshSource.media) {
                is TLRPC.TL_messageMediaDocument -> loader.loadFile(media.document, parent, FileLoader.PRIORITY_NORMAL, cacheType)
                is TLRPC.TL_messageMediaPhoto -> loader.loadFile(ImageLocation.getForPhoto(downloadAttachment(fresh, key.account.slot) as TLRPC.PhotoSize, media.photo), parent, "jpg", FileLoader.PRIORITY_NORMAL, cacheType)
            }
        },
        cancel = {
            checkIdentity()
            when (attachment) {
                is TLRPC.Document -> loader.cancelLoadFile(attachment)
                is TLRPC.PhotoSize -> loader.cancelLoadFile(attachment)
            }
        }
    )
}
/** Only what comes from this device is uploaded. The server has a number for the file of a forward or a sticker already. */
internal fun hasUpload(message: TLRPC.Message): Boolean = !message.params?.get("expressive_submission").isNullOrBlank() ||
    message.media?.let { it.document?.id == 0L || it.photo?.id == 0L } == true

/** A retry reuses the message IDs. A cancellation belongs only to the upload the user saw. */
internal suspend fun cancelActiveUpload(
    key: ChatKey, message: CachedMessage, sender: SendMessagesHelper, attempt: SendMessagesHelper.UploadAttempt,
    reload: suspend () -> CachedMessage?
) {
    val fresh = reload()
    check(fresh != null && sameOutgoingSubmission(message, fresh, MessageObject.MESSAGE_SEND_STATE_SENDING)) {
        "发送状态已变化，请刷新核对。"
    }
    val source = checkNotNull(fresh.source)
    check(!attempt.isUploaded && !attempt.isFailed && sender.getUploadAttempt(fresh.id, key.dialogId, source.random_id) === attempt) {
        "本次上传已结束，请核对消息状态。"
    }
    sender.cancelSendingMessage(MessageObject(key.account.slot, source, false, false))
}

@Composable internal fun NativeUploadActions(
    key: ChatKey, message: CachedMessage, sender: SendMessagesHelper, onRefresh: () -> Unit, badge: TransferBadge? = null
) {
    val source = message.source ?: return
    val attempt = sender.getUploadAttempt(message.id, key.dialogId, source.random_id)
    val revision = rememberNotificationRevision(key.account.slot, NotificationCenter.sendingMessagesChanged,
        NotificationCenter.fileUploadProgressChanged, NotificationCenter.fileUploaded, NotificationCenter.fileUploadFailed) { id, args ->
        id == NotificationCenter.sendingMessagesChanged || args.firstOrNull() == attempt?.location
    }
    // A stored SENDING row alone provides neither upload progress nor permission to cancel.
    if (attempt == null) return
    val state = remember(attempt, revision) {
        when {
            attempt.isUploaded -> TransferState(uploaded = true)
            attempt.isFailed -> TransferState(error = "上传已停止，请核对原消息的发送状态。")
            else -> TransferState(true, attempt.progress.takeIf { it > 0f })
        }
    }
    key(attempt) {
        val transfer = MediaTransfer({ state }, {}, {
            fun checkIdentity() {
                check(UserConfig.selectedAccount == key.account.slot && permissionIdentityValid(key)) { "请先解锁或重新打开账号。" }
            }
            checkIdentity()
            cancelActiveUpload(key, message, sender, attempt) {
                loadCachedMessage(key, message.id).also { checkIdentity() }
            }
        })
        MediaTransferActions(transfer, true, onRefresh, badge)
    }
}

/** The size of what a download of the message's file would fetch, in words; empty when there is none. */
internal fun formattedFileSize(source: TLRPC.Message?): String {
    val media = source?.media
    val bytes = media?.document?.size ?: selectDownloadPhotoSize(media?.photo?.sizes)?.size?.toLong() ?: 0L
    return if (bytes > 0L) AndroidUtilities.formatFileSize(bytes) else ""
}

/** Shows a transfer on top of the picture that it belongs to: with the [size] of the file, or without any text where there is no room for it. */
internal data class TransferBadge(val size: String)

@Composable internal fun MediaTransferActions(transfer: MediaTransfer, upload: Boolean, onRefresh: () -> Unit, badge: TransferBadge? = null) {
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
    if (upload && state.uploaded) {
        // Upload completion has no message receipt yet. This file is no longer cancellable here.
        Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Text(if (badge == null) "上传完成，等待确认" else "等待确认", Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelMedium)
        }
        return
    }
    if (badge != null) {
        TransferOnPicture(state, badge, upload, failed = (error ?: state.error) != null, enabled = !busy) {
            if (upload) confirm = true else action(cancel = state.running)
        }
    } else if (state.running) {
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
                        transferLabel(upload, state.fraction),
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
    if (badge == null) (error ?: state.error)?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    if (confirm && state.running) AlertDialog(onDismissRequest = { if (!busy) confirm = false }, title = { Text("取消本次发送？") }, text = {
        Text("停止上传并移除待发消息。已交付服务器的消息可能无法取消，请刷新核对。")
    }, confirmButton = { TextButton(enabled = !busy, onClick = { action(true) }) { Text("确认取消发送") } },
        dismissButton = { TextButton(enabled = !busy, onClick = { confirm = false }) { Text("继续发送") } })
}

@Composable
private fun TransferOnPicture(state: TransferState, badge: TransferBadge, upload: Boolean, failed: Boolean, enabled: Boolean, onClick: () -> Unit) {
    var shown by remember { mutableStateOf(false) }
    // A picture that loads by itself is usually here before anyone could read this.
    LaunchedEffect(Unit) { delay(300); shown = true }
    if (!shown || (upload && !state.running)) return
    val percent = state.fraction?.takeUnless { upload && it <= 0f }?.let { "${(it * 100).toInt()}%" }.orEmpty()
    val label = when {
        state.running -> percent
        failed -> "重试"
        else -> badge.size
    }
    val description = when {
        state.running -> transferLabel(upload, state.fraction) + " · 点按取消"
        failed -> "下载失败，点按重试"
        else -> "下载 ${badge.size}"
    }.trim()
    Surface(
        onClick = onClick, enabled = enabled, shape = RoundedCornerShape(18.dp), color = Color.Black.copy(alpha = 0.6f), contentColor = Color.White,
        modifier = Modifier.semantics { contentDescription = description }
    ) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            when {
                !state.running -> Icon(if (failed) ExpressiveIcons.Refresh else ExpressiveIcons.Download, contentDescription = null, modifier = Modifier.size(20.dp))
                state.fraction == null -> CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
                else -> CircularProgressIndicator({ state.fraction.coerceIn(0f, 1f) }, Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp, trackColor = Color.White.copy(alpha = 0.3f))
            }
            if (label.isNotEmpty() && badge.size.isNotEmpty()) Text(label, Modifier.padding(end = 4.dp), style = MaterialTheme.typography.labelMedium)
        }
    }
}

private data class ResolvedTransferTarget(
    val alreadyLocal: Boolean,
    val native: MediaTransfer?,
    val filename: String
)

/** Download progress is independent of an upload using the same path. */
@Composable internal fun rememberTransferState(slot: Int, name: String, initial: () -> TransferState): MutableState<TransferState> {
    val state = remember(slot, name) { mutableStateOf(initial()) }
    DisposableEffect(slot, name) {
        val center = NotificationCenter.getInstance(slot)
        val events = intArrayOf(NotificationCenter.fileLoadProgressChanged, NotificationCenter.fileLoaded, NotificationCenter.fileLoadFailed)
        val observer = NotificationCenter.NotificationCenterDelegate { id, _, args ->
            if (args.firstOrNull() == name) state.value = when (id) {
                NotificationCenter.fileLoadProgressChanged -> {
                    val done = (args.getOrNull(1) as? Number)?.toLong() ?: 0
                    val total = (args.getOrNull(2) as? Number)?.toLong() ?: 0
                    TransferState(true, if (total > 0) (done.toDouble() / total).toFloat().coerceIn(0f, 1f) else null)
                }
                NotificationCenter.fileLoadFailed -> if (args.getOrNull(1) == 1) TransferState() else TransferState(error = "下载已停止，可重试下载。")
                else -> TransferState()
            }
        }
        events.forEach { center.addObserver(observer, it) }
        onDispose { events.forEach { center.removeObserver(observer, it) } }
    }
    return state
}

internal fun transferLabel(upload: Boolean, fraction: Float?): String = when {
    upload && (fraction == null || fraction <= 0f) -> "等待上传进度"
    upload && fraction != null && fraction >= 1f -> "等待上传确认"
    fraction == null -> "下载中 · 等待进度"
    else -> (if (upload) "上传中" else "下载中") + " ${(fraction * 100).toInt()}%"
}

@Composable internal fun NativeMessageTransfer(key: ChatKey, message: CachedMessage, onRefresh: () -> Unit, badge: TransferBadge? = null) {
    val source = message.source ?: return
    if (message.media != null && hasUpload(source) && message.isOutgoingSubmission(MessageObject.MESSAGE_SEND_STATE_SENDING)) {
        NativeUploadActions(key, message, SendMessagesHelper.getInstance(key.account.slot), onRefresh, badge)
        return
    }
    if (!hasRemoteMedia(source)) return
    // P2-A2: run file-existence/stat checks off the main thread before creating transfer state.
    val resolved by produceState<ResolvedTransferTarget?>(null, key, message.id, message.sendState, message.media?.file, message.media?.imageStamp) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val attachment = downloadAttachment(message, key.account.slot) ?: return@withContext null
            val alreadyLocal = localAttachment(
                key.account.slot,
                attachment,
                if (attachment is TLRPC.PhotoSize) FileLoader.MEDIA_DIR_IMAGE
                else if (message.media?.kind == MediaKind.Video) FileLoader.MEDIA_DIR_VIDEO
                else if (message.media?.kind == MediaKind.Voice) FileLoader.MEDIA_DIR_AUDIO
                else FileLoader.MEDIA_DIR_DOCUMENT
            ) != null
            if (alreadyLocal) {
                ResolvedTransferTarget(alreadyLocal = true, native = null, filename = "")
            } else {
                val native = nativeDownload(key, message)
                val filename = FileLoader.getAttachFileName(attachment)
                ResolvedTransferTarget(alreadyLocal = alreadyLocal, native = native, filename = filename)
            }
        }
    }
    val target = resolved ?: return
    if (target.alreadyLocal) return
    val native = target.native ?: return
    var state by rememberTransferState(key.account.slot, target.filename) { native.state() }
    MediaTransferActions(MediaTransfer({ state }, { native.start(); state = TransferState(true) }, { native.cancel(); state = TransferState() }), false, onRefresh, badge)
}
