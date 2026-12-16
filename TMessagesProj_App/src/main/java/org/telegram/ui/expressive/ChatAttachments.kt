package org.telegram.ui.expressive

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.media.MediaMetadataRetriever
import android.provider.OpenableColumns
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONObject
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import java.io.File
import java.util.UUID

internal fun encodeWaveformBase64(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    val out = StringBuilder((bytes.size + 2) / 3 * 4)
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i++].toInt() and 0xFF
        val hasB1 = i < bytes.size
        val b1 = if (hasB1) bytes[i++].toInt() and 0xFF else 0
        val hasB2 = i < bytes.size
        val b2 = if (hasB2) bytes[i++].toInt() and 0xFF else 0
        out.append(alphabet[b0 ushr 2])
        out.append(alphabet[((b0 and 0x03) shl 4) or (b1 ushr 4)])
        out.append(if (hasB1) alphabet[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
        out.append(if (hasB2) alphabet[b2 and 0x3F] else '=')
    }
    return out.toString()
}

internal fun decodeWaveformBase64(encoded: String): ByteArray? {
    val clean = encoded.trim()
    if (clean.isEmpty()) return null
    val table = IntArray(128) { -1 }
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    for (idx in alphabet.indices) table[alphabet[idx].code] = idx
    val out = ArrayList<Byte>(clean.length * 3 / 4)
    var i = 0
    while (i + 3 < clean.length) {
        val c0 = clean[i++].code.let { if (it < 128) table[it] else -1 }
        val c1 = clean[i++].code.let { if (it < 128) table[it] else -1 }
        val ch2 = clean[i++]
        val ch3 = clean[i++]
        if (c0 < 0 || c1 < 0) return null
        out.add(((c0 shl 2) or (c1 ushr 4)).toByte())
        if (ch2 != '=') {
            val c2 = ch2.code.let { if (it < 128) table[it] else -1 }.takeIf { it >= 0 } ?: return null
            out.add((((c1 and 0x0F) shl 4) or (c2 ushr 2)).toByte())
            if (ch3 != '=') {
                val c3 = ch3.code.let { if (it < 128) table[it] else -1 }.takeIf { it >= 0 } ?: return null
                out.add((((c2 and 0x03) shl 6) or c3).toByte())
            }
        }
    }
    return out.toByteArray()
}

internal data class DraftAttachment(
    val path: String,
    val name: String,
    val mime: String,
    val kind: MediaKind,
    val bytes: Long,
    val waveform: ByteArray? = null
) {
    fun json(): JSONObject = JSONObject()
        .put("path", path)
        .put("name", name)
        .put("mime", mime)
        .put("kind", kind.label)
        .put("bytes", bytes)
        .apply {
            if (waveform != null && waveform.isNotEmpty()) {
                put("waveform", encodeWaveformBase64(waveform))
            }
        }

    fun media(quality: PhotoQuality = PhotoQuality.Standard) = CachedMedia(
        kind = kind,
        title = name,
        detail = AndroidUtilities.formatFileSize(bytes) + " · " + when (kind) {
            MediaKind.Photo -> quality.label
            MediaKind.Gif -> "动图"
            else -> "原文件"
        },
        file = File(path),
        image = if (kind == MediaKind.Photo || kind == MediaKind.Gif) File(path) else null,
        isGif = kind == MediaKind.Gif,
        waveform = waveform
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DraftAttachment) return false
        return path == other.path &&
            name == other.name &&
            mime == other.mime &&
            kind == other.kind &&
            bytes == other.bytes &&
            waveform.contentEquals(other.waveform)
    }

    override fun hashCode(): Int {
        var result = path.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + mime.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + bytes.hashCode()
        result = 31 * result + (waveform?.contentHashCode() ?: 0)
        return result
    }

    companion object {
        fun fromJson(json: JSONObject): DraftAttachment {
            val wf = json.optString("waveform", "").takeIf { it.isNotEmpty() }?.let(::decodeWaveformBase64)
            return DraftAttachment(
                json.getString("path"),
                json.getString("name"),
                json.getString("mime"),
                MediaKind.fromLabel(json.getString("kind")) ?: MediaKind.Document,
                json.getLong("bytes"),
                wf
            )
        }
    }
}

internal const val MAX_DRAFT_ATTACHMENTS = 10

internal fun LocalChatDraft.canAddCapture(): Boolean = submission.isEmpty() &&
    allAttachments.size < MAX_DRAFT_ATTACHMENTS && allAttachments.all { it.kind in GALLERY_KINDS }

internal val LocalAttachmentPicker = staticCompositionLocalOf<(suspend (MediaKind) -> Uri?)?> { null }
internal val LocalMultiAttachmentPicker = staticCompositionLocalOf<(suspend (MediaKind) -> List<Uri>)?> { null }
internal fun attachmentIntent(kind: MediaKind) = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
    addCategory(Intent.CATEGORY_OPENABLE)
    type = when (kind) { MediaKind.Photo -> "*/*"; MediaKind.Video -> "video/*"; else -> "*/*" }
    if (kind == MediaKind.Photo) {
        // P1-4: the album picker mixes photos and videos.
        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
    }
    putExtra(Intent.EXTRA_LOCAL_ONLY, true)
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}
internal fun attachmentDirectory(context: Context, key: ChatKey) = File(context.filesDir, "expressive-attachments/${key.storageKey}")

internal fun maxAttachmentBytes(isPremium: Boolean): Long =
    if (isPremium) FileLoader.DEFAULT_MAX_FILE_SIZE_PREMIUM else FileLoader.DEFAULT_MAX_FILE_SIZE

internal fun maxAttachmentBytesForAccount(accountSlot: Int): Long {
    if (accountSlot < 0 || ApplicationLoader.applicationContext == null) return FileLoader.DEFAULT_MAX_FILE_SIZE
    return runCatching { maxAttachmentBytes(UserConfig.getInstance(accountSlot).isPremium) }
        .getOrDefault(FileLoader.DEFAULT_MAX_FILE_SIZE)
}

/** Copy the granted content stream, never a provider-supplied filesystem path. Originals are untouched. */
internal suspend fun importAttachment(context: Context, key: ChatKey, uri: Uri, kind: MediaKind): DraftAttachment {
    val file = File(attachmentDirectory(context, key), UUID.randomUUID().toString())
    // Cancellation can discard a finished IO result on the way back to the caller.
    return try {
        withContext(Dispatchers.IO) { copyAttachment(context, key, uri, kind, file) }
    } catch (error: Throwable) {
        file.delete()
        throw error
    }
}

private suspend fun copyAttachment(context: Context, key: ChatKey, uri: Uri, kind: MediaKind, file: File): DraftAttachment {
    require(uri.scheme == "content") { "请选择系统文件提供器中的文件。" }
    require(kind in listOf(MediaKind.Photo, MediaKind.Video, MediaKind.Gif, MediaKind.Document))
    val resolver = context.contentResolver
    val mime = resolver.getType(uri)?.takeIf { it.length <= 128 && it.matches(Regex("[a-zA-Z0-9!#$&^_.+-]+/[a-zA-Z0-9!#$&^_.+-]+")) }
        ?.lowercase(java.util.Locale.ROOT) ?: "application/octet-stream"
    val type = when (kind) {
        MediaKind.Photo -> "image/"
        MediaKind.Gif -> "image/gif"
        MediaKind.Video -> "video/"
        else -> ""
    }
    require(mime.startsWith(type)) { "所选文件类型不匹配。" }
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }.orEmpty().replace(Regex("[\\p{Cntrl}/\\\\]"), "_").take(200).ifBlank { "附件" }
    val dir = checkNotNull(file.parentFile)
    check(dir.mkdirs() || dir.isDirectory)
    val maxBytes = maxAttachmentBytesForAccount(key.account.slot)
    resolver.openInputStream(uri)?.use { input -> file.outputStream().use { output ->
        val buffer = ByteArray(65536)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total < maxBytes) { "附件超过当前账号上限（${maxBytes / (1024L * 1024L)} MiB），请压缩后重试。" }
            output.write(buffer, 0, count)
        }
        output.fd.sync()
    } } ?: error("无法读取所选文件。")
    require(file.length() > 0) { "不能发送空文件。" }
    return DraftAttachment(file.absolutePath, name, mime, kind, file.length())
}

internal fun validateAttachment(context: Context, key: ChatKey, attachment: DraftAttachment) {
    val file = File(attachment.path)
    val maxBytes = maxAttachmentBytesForAccount(key.account.slot)
    require(file.canonicalFile.parentFile == attachmentDirectory(context, key).canonicalFile) { "附件不属于当前会话。" }
    require(file.isFile && file.length() == attachment.bytes && attachment.bytes in 1 until maxBytes) { "附件已移除或超出大小限制，请重新选择。" }
    require(attachment.kind in listOf(MediaKind.Photo, MediaKind.Video, MediaKind.Gif, MediaKind.Document, MediaKind.Voice))
}

/** An album out of [part] of the attachments, each with its place in the draft. The first of them all has the text. */
internal suspend fun prepareGroupedMediaInfo(
    context: Context,
    key: ChatKey,
    draft: LocalChatDraft,
    token: String,
    part: List<IndexedValue<DraftAttachment>> = draft.allAttachments.withIndex().toList()
): ArrayList<SendMessagesHelper.SendingMediaInfo> = withContext(Dispatchers.IO) {
    require(part.size in 2..MAX_DRAFT_ATTACHMENTS) { "批量相册支持 2 至 $MAX_DRAFT_ATTACHMENTS 个媒体附件。" }
    val captionLimit = serverCaptionLimit(key.account.slot)
    require(draft.text.length <= captionLimit) { "媒体说明最多 $captionLimit 字符，草稿保留。" }
    val result = ArrayList<SendMessagesHelper.SendingMediaInfo>(part.size)
    val builtEntities = buildTlMessageEntities(draft.text, draft.entitySpans) { uid ->
        MessagesController.getInstance(key.account.slot).getInputUser(uid)
    }
    part.forEach { (idx, att) ->
        validateAttachment(context, key, att)
        val info = SendMessagesHelper.SendingMediaInfo().apply {
            path = att.path
            isVideo = att.kind == MediaKind.Video
            forceImage = att.kind == MediaKind.Photo
            highQuality = att.photoQuality() in setOf(PhotoQuality.Sharp, PhotoQuality.Original)
            if (idx == 0 && draft.text.isNotBlank()) {
                caption = draft.text
                if (builtEntities.isNotEmpty()) entities = builtEntities
            }
            params = hashMapOf("expressive_submission" to token, "expressive_media_kind" to att.kind.label,
                "expressive_album_index" to idx.toString(), "expressive_keep_draft" to "1")
        }
        result.add(info)
    }
    result
}

/**
 * Builds local TL media only. sendMessage remains the sole native handoff after final identity checks. Without [files], which not every
 * chat takes, a long picture is not made one.
 */
internal suspend fun attachmentSendParams(
    context: Context,
    key: ChatKey,
    draft: LocalChatDraft,
    reply: TLRPC.Message?,
    top: TLRPC.Message?,
    token: String,
    options: SendOptions = SendOptions(),
    files: Boolean = true
): SendMessagesHelper.SendMessageParams = withContext(Dispatchers.IO) {
    val attachment = checkNotNull(draft.primaryAttachment)
    validateAttachment(context, key, attachment)
    val quality = attachment.photoQuality(files)
    val kind = if (quality == PhotoQuality.Original) MediaKind.Document else attachment.kind
    val captionLimit = serverCaptionLimit(key.account.slot)
    require(draft.text.length <= captionLimit) { "媒体说明最多 $captionLimit 字符，草稿保留。" }
    val result = withContext(Dispatchers.Main) { textSendParams(key, draft, reply, top, token, options) }
    result.message = null
    result.caption = draft.text
    result.path = attachment.path
    result.params["expressive_media_kind"] = kind.label
    if (kind == MediaKind.Document) result.params["forceDocument"] = "1"
    if (kind == MediaKind.Photo) {
        val sharp = quality == PhotoQuality.Sharp
        result.photo = SendMessagesHelper.getInstance(key.account.slot).generatePhotoSizes(null, attachment.path, null, sharp)
            ?: error("图片无法解码，请作为文件发送。")
        result.sendingHighQuality = sharp
    } else {
        result.document = TLRPC.TL_document().apply {
            file_reference = byteArrayOf(); size = attachment.bytes; mime_type = attachment.mime
            date = (System.currentTimeMillis() / 1000).toInt()
            if (kind == MediaKind.Gif) describeGif(File(attachment.path), isSecretDialog(key.dialogId))
            else attributes.add(TLRPC.TL_documentAttributeFilename().apply { file_name = attachment.name })
            if (kind == MediaKind.Voice) {
                val reader = MediaMetadataRetriever()
                val durationSec = try {
                    java.io.FileInputStream(attachment.path).use { reader.setDataSource(it.fd) }
                    ((reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 1000L) / 1000.0).coerceAtLeast(1.0)
                } catch (_: Exception) { 1.0 } finally { reader.release() }
                val isOpus = attachment.mime == "audio/ogg" || attachment.path.endsWith(".ogg", ignoreCase = true)
                val wf = if (!isOpus) null else attachment.waveform?.takeIf { it.isNotEmpty() }
                    ?: ExpressiveOpusCoordinator.waveform(attachment.path)
                attributes.add(TLRPC.TL_documentAttributeAudio().apply {
                    // P0-5: AAC fallback recordings are sent as plain audio, never as an Opus voice note.
                    voice = isOpus
                    duration = durationSec
                    if (!isOpus) {
                        flags = flags or 1
                        title = "语音录音"
                    }
                    if (wf != null) {
                        flags = flags or 4
                        waveform = wf
                    }
                })
            } else if (kind == MediaKind.Video) {
                val reader = MediaMetadataRetriever()
                try {
                    java.io.FileInputStream(attachment.path).use { reader.setDataSource(it.fd) }
                    val width = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    val height = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    val millis = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                    require(width > 0 && height > 0 && millis > 0) { "无法识别视频，请作为文件发送。" }
                    val rotation = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    attributes.add(TLRPC.TL_documentAttributeVideo().apply {
                        w = if (rotation % 180 == 0) width else height; h = if (rotation % 180 == 0) height else width
                        duration = millis / 1000.0
                        // P1-7: only a faststart MP4 (moov before mdat) can be streamed by receivers.
                        supports_streaming = isMp4FastStart(File(attachment.path))
                    })
                    // P1-7: receivers need a real cover; 90px + 320px JPEG thumbs like the native video path.
                    reader.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { frame ->
                        try {
                            val small = ImageLoader.scaleAndSaveImage(frame, 90f, 90f, 55, false)
                            val big = ImageLoader.scaleAndSaveImage(frame, 320f, 320f, 80, false)
                            listOfNotNull(big, small).forEach { thumbs.add(it) }
                            if (thumbs.isNotEmpty()) flags = flags or 1
                        } finally {
                            frame.recycle()
                        }
                    }
                } finally { reader.release() }
            }
        }
    }
    result
}

/** Top-level MP4/MOV box types in file order (stops at the first malformed box). */
internal fun readMp4TopLevelBoxes(file: File, maxBoxes: Int = 64): List<String> {
    if (!file.isFile) return emptyList()
    val types = ArrayList<String>()
    java.io.RandomAccessFile(file, "r").use { raf ->
        val length = raf.length()
        var pos = 0L
        val header = ByteArray(8)
        while (pos + 8 <= length && types.size < maxBoxes) {
            raf.seek(pos)
            raf.readFully(header)
            var size = ((header[0].toLong() and 0xff) shl 24) or ((header[1].toLong() and 0xff) shl 16) or
                ((header[2].toLong() and 0xff) shl 8) or (header[3].toLong() and 0xff)
            val type = String(header, 4, 4, Charsets.ISO_8859_1)
            if (size == 1L) {
                if (pos + 16 > length) break
                size = raf.readLong()
            } else if (size == 0L) {
                size = length - pos
            }
            if (size < 8) break
            types.add(type)
            pos += size
        }
    }
    return types
}

internal fun mp4BoxesAreFastStart(types: List<String>): Boolean {
    val moov = types.indexOf("moov")
    val mdat = types.indexOf("mdat")
    return moov >= 0 && (mdat < 0 || moov < mdat)
}

internal fun isMp4FastStart(file: File): Boolean =
    runCatching { mp4BoxesAreFastStart(readMp4TopLevelBoxes(file)) }.getOrDefault(false)

internal class AttachmentPickerController(
    val selecting: Boolean,
    val error: String?,
    val pick: (MediaKind) -> Unit,
    val capture: ((Boolean) -> Unit)? = null,
    val canCapture: Boolean = false,
    val previewIndex: Int?,
    val openPreview: (Int) -> Unit,
    val closePreview: () -> Unit
)

@Composable
internal fun rememberAttachmentPickerController(
    key: ChatKey,
    draft: LocalChatDraft,
    onDraft: (LocalChatDraft) -> Unit
): AttachmentPickerController = key(key) {
    val singlePicker = LocalAttachmentPicker.current
    val multiPicker = LocalMultiAttachmentPicker.current
    val cameraCapturer = LocalCameraCapturer.current
    val recoveredCapture = LocalRecoveredCameraCaptures.current.firstOrNull { it.target == key.cameraTarget }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(draft)
    var selecting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun captureAllowed() = current.canAddCapture() && UserConfig.selectedAccount == key.account.slot && permissionIdentityValid(key)
    var previewIndex by remember { mutableStateOf<Int?>(null) }
    // Consume only after import: clearing the CompositionLocal earlier cancels this effect during the copy.
    LaunchedEffect(recoveredCapture, draft.canAddCapture()) {
        val capture = recoveredCapture ?: return@LaunchedEffect
        if (!captureAllowed()) return@LaunchedEffect
        selecting = true
        try {
            val kind = if (capture.isVideo) MediaKind.Video else MediaKind.Photo
            val imported = importAttachment(context, key, capture.uri, kind)
            if (!captureAllowed()) {
                File(imported.path).delete()
                error("账号或草稿已变化，拍摄内容未加入。")
            }
            val items = current.allAttachments + imported
            onDraft(current.withAttachments(items))
            previewIndex = items.lastIndex
            capture.onConsumed()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "恢复拍摄内容失败。"
        } finally {
            selecting = false
        }
    }
    val hasPicker = singlePicker != null || multiPicker != null
    AttachmentPickerController(
        selecting = selecting,
        error = error,
        pick = { kind ->
            if (hasPicker && !selecting && current.submission.isEmpty()) {
                selecting = true
                error = null
                scope.launch {
                    try {
                        val original = current.allAttachments
                        val uris = if (multiPicker != null) multiPicker(kind) else listOfNotNull(singlePicker?.invoke(kind))
                        if (uris.isNotEmpty()) {
                            val existing = if (kind == MediaKind.Photo && original.all { it.kind in GALLERY_KINDS }) original else emptyList()
                            if (existing.size + uris.size > MAX_DRAFT_ATTACHMENTS) {
                                error("单组相册最多支持 $MAX_DRAFT_ATTACHMENTS 个媒体附件，已拒绝超限选择。")
                            }
                            val imported = ArrayList<DraftAttachment>(uris.size)
                            try {
                                for (uri in uris) {
                                    imported.add(importAttachment(context, key, uri, pickedKind(kind, context.contentResolver.getType(uri))))
                                }
                            } catch (e: Throwable) {
                                imported.forEach { File(it.path).delete() }
                                throw e
                            }
                            if (current.submission.isNotEmpty() || current.allAttachments != original) {
                                imported.forEach { File(it.path).delete() }
                                error("草稿已变化，所选附件未加入。")
                            }
                            val nextList = if (kind == MediaKind.Photo && existing.isNotEmpty()) existing + imported else imported
                            onDraft(current.withAttachments(nextList))
                            previewIndex = if (nextList.size == 1) 0 else null
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = failure.message
                    } finally {
                        selecting = false
                    }
                }
            }
        },
        capture = if (cameraCapturer != null) ({ isVideo ->
            if (!selecting && current.submission.isEmpty()) {
                selecting = true
                error = null
                scope.launch {
                    try {
                        check(current.canAddCapture()) { "请先移除非照片/视频附件或为相册留出空位。" }
                        cameraCapturer(key, isVideo)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = failure.message ?: "拍摄失败，请重试。"
                    } finally {
                        selecting = false
                    }
                }
            }
        }) else null,
        canCapture = cameraCapturer != null,
        previewIndex = previewIndex,
        openPreview = { previewIndex = it },
        closePreview = { previewIndex = null }
    )
}

@Composable
internal fun AttachmentBannerAndPreview(
    draft: LocalChatDraft,
    controller: AttachmentPickerController,
    onDraft: (LocalChatDraft) -> Unit,
    files: Boolean = true
) {
    if (controller.selecting) {
        Text("正在读取所选文件…", Modifier.padding(horizontal = 16.dp, vertical = 2.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    controller.error?.let {
        Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp), style = MaterialTheme.typography.bodySmall)
    }
    val all = draft.allAttachments
    val qualities = rememberPhotoQualities(all, files)
    if (all.isNotEmpty()) {
        val totalBytes = all.sumOf { it.bytes }
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (all.size == 1) {
                    val attachment = all.first()
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val icon = when (attachment.kind) {
                            MediaKind.Photo, MediaKind.Gif -> ExpressiveIcons.Image
                            MediaKind.Video -> ExpressiveIcons.Video
                            MediaKind.Voice -> ExpressiveIcons.Mic
                            else -> ExpressiveIcons.File
                        }
                        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        TextButton(onClick = { controller.openPreview(0) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)) {
                            Text("预览：${attachment.name}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        TextButton(enabled = draft.submission.isEmpty(), onClick = {
                            val removed = draft.allAttachments
                            onDraft(draft.withAttachments(emptyList()))
                            releaseDraftAttachmentFiles(removed)
                        }) { Text("移除附件") }
                    }
                } else {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("已选 ${all.size} 个附件 · ${AndroidUtilities.formatFileSize(totalBytes)}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        TextButton(enabled = draft.submission.isEmpty(), onClick = {
                            val removed = draft.allAttachments
                            onDraft(draft.withAttachments(emptyList()))
                            releaseDraftAttachmentFiles(removed)
                        }) { Text("清空全部") }
                    }
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        all.forEachIndexed { idx, att ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surface,
                                modifier = Modifier.widthIn(min = 120.dp, max = 180.dp)
                            ) {
                                Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("${idx + 1}. ${att.name}", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
                                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                        TextButton(onClick = { controller.openPreview(idx) }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) { Text("预览", style = MaterialTheme.typography.labelSmall) }
                                        if (idx > 0) {
                                            TextButton(
                                                enabled = draft.submission.isEmpty(),
                                                onClick = {
                                                    val reordered = all.toMutableList()
                                                    val moved = reordered.removeAt(idx)
                                                    reordered.add(idx - 1, moved)
                                                    onDraft(draft.withAttachments(reordered))
                                                },
                                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                                            ) { Text("前移", style = MaterialTheme.typography.labelSmall) }
                                        }
                                        TextButton(
                                            enabled = draft.submission.isEmpty(),
                                            onClick = {
                                                onDraft(draft.withAttachments(all.filterIndexed { i, _ -> i != idx }))
                                                releaseDraftAttachmentFiles(listOf(att))
                                            },
                                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                                        ) { Text("移除", style = MaterialTheme.typography.labelSmall) }
                                    }
                                }
                            }
                        }
                    }
                }
                attachmentNote(all, qualities)?.let {
                    Text(it, Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        controller.previewIndex?.let { idx ->
            val selectedAtt = all.getOrNull(idx)
            if (selectedAtt != null) {
                LocalMediaViewer(listOf(CachedMessage(1, draft.text, 0, true, false, media = selectedAtt.media(qualities[selectedAtt.path] ?: PhotoQuality.Standard))), 1) { controller.closePreview() }
            }
        }
    }
}

