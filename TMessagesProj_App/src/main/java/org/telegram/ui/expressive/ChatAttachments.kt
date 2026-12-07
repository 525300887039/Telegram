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
    val kind: String,
    val bytes: Long,
    val waveform: ByteArray? = null
) {
    fun json(): JSONObject = JSONObject()
        .put("path", path)
        .put("name", name)
        .put("mime", mime)
        .put("kind", kind)
        .put("bytes", bytes)
        .apply {
            if (waveform != null && waveform.isNotEmpty()) {
                put("waveform", encodeWaveformBase64(waveform))
            }
        }

    fun media() = CachedMedia(
        kind = kind,
        title = name,
        detail = AndroidUtilities.formatFileSize(bytes) + if (kind == "图片") " · 压缩图片" else " · 原文件",
        file = File(path),
        image = if (kind == "图片") File(path) else null,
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
                json.getString("kind"),
                json.getLong("bytes"),
                wf
            )
        }
    }
}

internal const val MAX_DRAFT_ATTACHMENTS = 10

internal val LocalAttachmentPicker = staticCompositionLocalOf<(suspend (String) -> Uri?)?> { null }
internal val LocalMultiAttachmentPicker = staticCompositionLocalOf<(suspend (String) -> List<Uri>)?> { null }
internal fun attachmentIntent(kind: String) = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
    addCategory(Intent.CATEGORY_OPENABLE)
    type = when (kind) { "图片" -> "*/*"; "视频" -> "video/*"; else -> "*/*" }
    if (kind == "图片") {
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
internal suspend fun importAttachment(context: Context, key: ChatKey, uri: Uri, kind: String): DraftAttachment = withContext(Dispatchers.IO) {
    require(uri.scheme == "content") { "请选择系统文件提供器中的文件。" }
    require(kind in listOf("图片", "视频", "文件"))
    val resolver = context.contentResolver
    val mime = resolver.getType(uri)?.takeIf { it.length <= 128 && it.matches(Regex("[a-zA-Z0-9!#$&^_.+-]+/[a-zA-Z0-9!#$&^_.+-]+")) }
        ?.lowercase(java.util.Locale.ROOT) ?: "application/octet-stream"
    require(kind == "文件" || mime.startsWith(if (kind == "图片") "image/" else "video/")) { "所选文件类型不匹配。" }
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }.orEmpty().replace(Regex("[\\p{Cntrl}/\\\\]"), "_").take(200).ifBlank { "附件" }
    val dir = attachmentDirectory(context, key).apply { check(mkdirs() || isDirectory) }
    val maxBytes = maxAttachmentBytesForAccount(key.account.slot)
    // ponytail: one local copy per selection, retained until logout; reference-aware pruning if storage use becomes material.
    val file = File(dir, UUID.randomUUID().toString())
    try {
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
        DraftAttachment(file.absolutePath, name, mime, kind, file.length())
    } catch (error: Throwable) { file.delete(); throw error }
}

internal fun validateAttachment(context: Context, key: ChatKey, attachment: DraftAttachment) {
    val file = File(attachment.path)
    val maxBytes = maxAttachmentBytesForAccount(key.account.slot)
    require(file.canonicalFile.parentFile == attachmentDirectory(context, key).canonicalFile) { "附件不属于当前会话。" }
    require(file.isFile && file.length() == attachment.bytes && attachment.bytes in 1 until maxBytes) { "附件已移除或超出大小限制，请重新选择。" }
    require(attachment.kind in listOf("图片", "视频", "文件", "语音"))
}

internal suspend fun prepareGroupedMediaInfo(
    context: Context,
    key: ChatKey,
    draft: LocalChatDraft,
    token: String
): ArrayList<SendMessagesHelper.SendingMediaInfo> = withContext(Dispatchers.IO) {
    val list = draft.allAttachments
    require(list.size in 2..MAX_DRAFT_ATTACHMENTS) { "批量相册支持 2 至 $MAX_DRAFT_ATTACHMENTS 个媒体附件。" }
    val captionLimit = runCatching { MessagesController.getInstance(key.account.slot).captionMaxLengthLimit }.getOrDefault(1024).coerceIn(1, 4096)
    require(draft.text.length <= captionLimit) { "媒体说明最多 $captionLimit 字符，草稿保留。" }
    val result = ArrayList<SendMessagesHelper.SendingMediaInfo>(list.size)
    val builtEntities = buildTlMessageEntities(draft.text, draft.entitySpans) { uid ->
        MessagesController.getInstance(key.account.slot).getInputUser(uid)
    }
    list.forEachIndexed { idx, att ->
        validateAttachment(context, key, att)
        val info = SendMessagesHelper.SendingMediaInfo().apply {
            path = att.path
            isVideo = att.kind == "视频"
            forceImage = att.kind == "图片"
            if (idx == 0 && draft.text.isNotBlank()) {
                caption = draft.text
                if (builtEntities.isNotEmpty()) entities = builtEntities
            }
            params = hashMapOf("expressive_submission" to token, "expressive_media_kind" to att.kind)
        }
        result.add(info)
    }
    result
}

/** Builds local TL media only. sendMessage remains the sole native handoff after final identity checks. */
internal suspend fun attachmentSendParams(
    context: Context,
    key: ChatKey,
    draft: LocalChatDraft,
    reply: TLRPC.Message?,
    top: TLRPC.Message?,
    token: String,
    options: SendOptions = SendOptions()
): SendMessagesHelper.SendMessageParams = withContext(Dispatchers.IO) {
    val attachment = checkNotNull(draft.primaryAttachment)
    validateAttachment(context, key, attachment)
    val captionLimit = runCatching { MessagesController.getInstance(key.account.slot).captionMaxLengthLimit }.getOrDefault(1024).coerceIn(1, 4096)
    require(draft.text.length <= captionLimit) { "媒体说明最多 $captionLimit 字符，草稿保留。" }
    val result = withContext(Dispatchers.Main) { textSendParams(key, draft, reply, top, token, options) }
    result.message = null
    result.caption = draft.text
    result.path = attachment.path
    result.params["expressive_media_kind"] = attachment.kind
    if (attachment.kind == "文件") result.params["forceDocument"] = "1"
    if (attachment.kind == "图片") {
        result.photo = SendMessagesHelper.getInstance(key.account.slot).generatePhotoSizes(attachment.path, null)
            ?: error("图片无法解码，请作为文件发送。")
    } else {
        result.document = TLRPC.TL_document().apply {
            file_reference = byteArrayOf(); size = attachment.bytes; mime_type = attachment.mime
            date = (System.currentTimeMillis() / 1000).toInt()
            attributes.add(TLRPC.TL_documentAttributeFilename().apply { file_name = attachment.name })
            if (attachment.kind == "语音") {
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
            } else if (attachment.kind == "视频") {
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
    val pick: (String) -> Unit,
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
): AttachmentPickerController {
    val singlePicker = LocalAttachmentPicker.current
    val multiPicker = LocalMultiAttachmentPicker.current
    val cameraCapturer = LocalCameraCapturer.current
    val recoveredCapture = LocalRecoveredCameraCapture.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(draft)
    var selecting by remember(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    // P2-A6: a photo/video taken right before the process was killed is attached once the chat is back.
    LaunchedEffect(key, recoveredCapture) {
        if (current.submission.isNotEmpty()) return@LaunchedEffect
        val (uri, isVideo) = recoveredCapture?.invoke(key.account.slot, key.dialogId) ?: return@LaunchedEffect
        runCatching {
            importAttachment(context, key, uri, if (isVideo) "视频" else "图片")
        }.onSuccess { imported ->
            onDraft(current.withAttachments(current.allAttachments + imported))
        }.onFailure { error = it.message ?: "恢复拍摄内容失败。" }
        uri.lastPathSegment?.takeIf { it.startsWith("camera_") }?.let { name ->
            withContext(Dispatchers.IO) { runCatching { File(context.filesDir, "cache/expressive-camera/$name").delete() } }
        }
    }
    var previewIndex by remember(key) { mutableStateOf<Int?>(null) }
    val hasPicker = singlePicker != null || multiPicker != null
    return AttachmentPickerController(
        selecting = selecting,
        error = error,
        pick = { kind ->
            if (hasPicker && !selecting && current.submission.isEmpty()) {
                selecting = true
                error = null
                scope.launch {
                    try {
                        val uris = if (multiPicker != null) multiPicker(kind) else listOfNotNull(singlePicker?.invoke(kind))
                        if (uris.isNotEmpty()) {
                            val existing = if (kind == "图片" && current.allAttachments.all { it.kind == "图片" || it.kind == "视频" }) current.allAttachments else emptyList()
                            if (existing.size + uris.size > MAX_DRAFT_ATTACHMENTS) {
                                error("单组相册最多支持 $MAX_DRAFT_ATTACHMENTS 个媒体附件，已拒绝超限选择。")
                            }
                            val imported = ArrayList<DraftAttachment>(uris.size)
                            try {
                                for (uri in uris) {
                                    val effectiveKind = if (kind == "图片" &&
                                        context.contentResolver.getType(uri)?.startsWith("video/") == true) "视频" else kind
                                    imported.add(importAttachment(context, key, uri, effectiveKind))
                                }
                            } catch (e: Throwable) {
                                imported.forEach { File(it.path).delete() }
                                throw e
                            }
                            if (current.submission.isNotEmpty()) {
                                imported.forEach { File(it.path).delete() }
                                error("草稿已提交，所选附件未加入。")
                            }
                            val nextList = if (kind == "图片" && existing.isNotEmpty()) existing + imported else imported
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
                        val uri = cameraCapturer.invoke(isVideo)
                        if (uri != null) {
                            val kind = if (isVideo) "视频" else "图片"
                            val imported = try {
                                importAttachment(context, key, uri, kind)
                            } finally {
                                // P2-A4: the camera temp file is no longer needed once copied (or on failure).
                                uri.lastPathSegment?.takeIf { it.startsWith("camera_") }?.let { name ->
                                    withContext(Dispatchers.IO) { runCatching { File(context.filesDir, "cache/expressive-camera/$name").delete() } }
                                }
                            }
                            if (current.submission.isNotEmpty()) {
                                File(imported.path).delete()
                                error("草稿已提交，拍摄内容未加入。")
                            }
                            onDraft(current.withAttachments(listOf(imported)))
                            previewIndex = 0
                        }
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
    onDraft: (LocalChatDraft) -> Unit
) {
    if (controller.selecting) {
        Text("正在读取所选文件…", Modifier.padding(horizontal = 16.dp, vertical = 2.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    controller.error?.let {
        Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp), style = MaterialTheme.typography.bodySmall)
    }
    val all = draft.allAttachments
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
                            "图片" -> ExpressiveIcons.Image
                            "视频" -> ExpressiveIcons.Video
                            "语音" -> ExpressiveIcons.Mic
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
            }
        }
        controller.previewIndex?.let { idx ->
            val selectedAtt = all.getOrNull(idx)
            if (selectedAtt != null) {
                LocalMediaViewer(listOf(CachedMessage(1, draft.text, 0, true, false, media = selectedAtt.media())), 1) { controller.closePreview() }
            }
        }
    }
}

@Composable internal fun AttachmentActions(
    key: ChatKey,
    draft: LocalChatDraft,
    onDraft: (LocalChatDraft) -> Unit,
    showPickerRow: Boolean = true
) {
    if (LocalAttachmentPicker.current == null && LocalMultiAttachmentPicker.current == null) return
    val controller = rememberAttachmentPickerController(key, draft, onDraft)
    if (showPickerRow) FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        listOf(
            "图片" to ExpressiveIcons.Image,
            "视频" to ExpressiveIcons.Video,
            "文件" to ExpressiveIcons.File
        ).forEach { (kind, icon) ->
            FilledTonalButton(
                enabled = !controller.selecting && draft.submission.isEmpty(),
                shape = RoundedCornerShape(16.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.heightIn(min = 36.dp),
                onClick = { controller.pick(kind) }
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("选择$kind", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
    AttachmentBannerAndPreview(draft, controller, onDraft)
}
