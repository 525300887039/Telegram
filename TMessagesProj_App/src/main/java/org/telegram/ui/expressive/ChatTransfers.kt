package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
        check(key.account.isActive()) { ExChat.pleaseUnlockOrReopenYourAccount }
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
            check(fresh != null && downloadAttachment(fresh, key.account.slot)?.let { FileLoader.getAttachFileName(it) } == name) { ExChat.mediaChangedOrIsUnavailablePlease }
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
        ExChat.sendStatusChangedPleaseRefreshTo
    }
    val source = checkNotNull(fresh.source)
    check(!attempt.isUploaded && !attempt.isFailed && sender.getUploadAttempt(fresh.id, key.dialogId, source.random_id) === attempt) {
        ExChat.uploadFinishedPleaseVerifyMessageStatus
    }
    sender.cancelSendingMessage(MessageObject(key.account.slot, source, false, false))
}

@Composable internal fun NativeUploadActions(
    key: ChatKey, message: CachedMessage, sender: SendMessagesHelper, badge: TransferBadge, onRefresh: () -> Unit, onFailure: (String) -> Unit = {}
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
            attempt.isFailed -> TransferState(error = ExChat.uploadStoppedPleaseVerifyTheOriginal)
            else -> TransferState(true, attempt.progress.takeIf { it > 0f })
        }
    }
    key(attempt) {
        val transfer = MediaTransfer({ state }, {}, {
            fun checkIdentity() {
                check(key.account.isActive()) { ExChat.pleaseUnlockOrReopenYourAccount }
            }
            checkIdentity()
            cancelActiveUpload(key, message, sender, attempt) {
                loadCachedMessage(key, message.id).also { checkIdentity() }
            }
        })
        MediaTransferActions(transfer, true, badge, onRefresh, onFailure)
    }
}

/** The size of what a download of the message's file would fetch, in words; empty when there is none. */
internal fun formattedFileSize(source: TLRPC.Message?): String {
    val media = source?.media
    val bytes = media?.document?.size ?: selectDownloadPhotoSize(media?.photo?.sizes)?.size?.toLong() ?: 0L
    return if (bytes > 0L) AndroidUtilities.formatFileSize(bytes) else ""
}

/**
 * Shows a transfer on top of the picture or the icon that it belongs to: with the [size] of the file, or without any text where that stands
 * beside it or there is no room.
 */
internal data class TransferBadge(val size: String, val onPicture: Boolean = true)

/** Lets a tap anywhere on a file start its download, and not only one on the small button. */
internal class TransferTap { var start by mutableStateOf<(() -> Unit)?>(null) }
internal val LocalTransferTap = compositionLocalOf<TransferTap?> { null }

/** A tap starts a download or stops what is under way. [onFailure] is told why if that does not work. */
@Composable internal fun MediaTransferActions(
    transfer: MediaTransfer, upload: Boolean, badge: TransferBadge, onRefresh: () -> Unit, onFailure: (String) -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val state = transfer.state()
    val latest by rememberUpdatedState(transfer)
    val active = LocalChatMediaActive.current
    LaunchedEffect(active) { if (!active) confirm = false }
    fun action(cancel: Boolean) {
        if (busy) return
        busy = true; failed = false
        scope.launch {
            try { if (cancel) latest.cancel() else latest.start() }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { failed = true; onFailure(failureText(failure, if (cancel) ExChat.couldnTStop else ExChat.notStarted)) }
            finally { busy = false; confirm = false; onRefresh() }
        }
    }
    val tap = LocalTransferTap.current
    if (tap != null) DisposableEffect(tap, upload, state.running) {
        tap.start = if (upload || state.running) null else ({ action(cancel = false) })
        onDispose { tap.start = null }
    }
    TransferOnPicture(state, badge, upload, failed = failed || state.error != null, enabled = !busy) {
        if (upload) confirm = true else action(cancel = state.running)
    }
    if (confirm && state.running) AskDialog(
        ExChat.stopSending2, ExChat.stopSending, onAction = { action(true) }, onDismiss = { if (!busy) confirm = false }, dangerous = true, enabled = !busy
    ) { Text(ExChat.thisMessageWillBeDeletedIf) }
}

@Composable
private fun TransferOnPicture(state: TransferState, badge: TransferBadge, upload: Boolean, failed: Boolean, enabled: Boolean, onClick: () -> Unit) {
    var shown by remember { mutableStateOf(false) }
    // A picture that loads by itself is usually here before anyone could read this.
    LaunchedEffect(Unit) { delay(300); shown = true }
    // Once a file is up, nothing can stop it here, and there is no receipt of the message yet.
    if (!shown || upload && !state.running && !state.uploaded) return
    val percent = state.fraction?.takeUnless { upload && it <= 0f }?.let { "${(it * 100).toInt()}%" }.orEmpty()
    val label = when {
        state.running -> percent
        failed -> Ex.retry
        else -> badge.size
    }
    val description = when {
        state.uploaded -> ExChat.waitingForConfirmation
        state.running -> transferLabel(upload, state.fraction) + ExChat.tapToCancel
        failed -> ExChat.downloadFailedTapToRetry
        else -> ExChat.download(badge.size)
    }.trim()
    val ink = if (badge.onPicture) Color.White else MaterialTheme.colorScheme.onPrimary
    Surface(
        onClick = onClick, enabled = enabled && !state.uploaded, shape = RoundedCornerShape(21.dp), contentColor = ink,
        color = if (badge.onPicture) Color.Black.copy(alpha = 0.6f) else MaterialTheme.colorScheme.primary,
        modifier = Modifier.semantics { contentDescription = description }
    ) {
        Row(Modifier.padding(if (badge.onPicture) 8.dp else 11.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            when {
                !state.running && !state.uploaded -> Icon(if (failed) ExpressiveIcons.Refresh else ExpressiveIcons.Download, contentDescription = null, modifier = Modifier.size(20.dp))
                state.fraction == null -> CircularProgressIndicator(Modifier.size(20.dp), color = ink, strokeWidth = 2.dp)
                else -> CircularProgressIndicator({ state.fraction.coerceIn(0f, 1f) }, Modifier.size(20.dp), color = ink, strokeWidth = 2.dp, trackColor = ink.copy(alpha = 0.3f))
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
                NotificationCenter.fileLoadFailed -> if (args.getOrNull(1) == 1) TransferState() else TransferState(error = ExChat.downloadStoppedTapToRetry)
                else -> TransferState()
            }
        }
        events.forEach { center.addObserver(observer, it) }
        onDispose { events.forEach { center.removeObserver(observer, it) } }
    }
    return state
}

internal fun transferLabel(upload: Boolean, fraction: Float?): String = when {
    upload && (fraction == null || fraction <= 0f) -> ExChat.waitingForUploadProgress
    upload && fraction != null && fraction >= 1f -> ExChat.waitingForUploadConfirmation
    fraction == null -> ExChat.downloadingWaitingForProgress
    else -> (if (upload) ExChat.uploading else ExMedia.downloading) + " ${(fraction * 100).toInt()}%"
}

@Composable internal fun NativeMessageTransfer(
    key: ChatKey, message: CachedMessage, badge: TransferBadge, onRefresh: () -> Unit, onFailure: (String) -> Unit = {}
) {
    val source = message.source ?: return
    if (message.media != null && hasUpload(source) && message.isOutgoingSubmission(MessageObject.MESSAGE_SEND_STATE_SENDING)) {
        NativeUploadActions(key, message, SendMessagesHelper.getInstance(key.account.slot), badge, onRefresh, onFailure)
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
    MediaTransferActions(
        MediaTransfer({ state }, { native.start(); state = TransferState(true) }, { native.cancel(); state = TransferState() }), false, badge, onRefresh, onFailure
    )
}
