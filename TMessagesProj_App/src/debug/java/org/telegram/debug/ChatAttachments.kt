package org.telegram.debug

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.media.MediaMetadataRetriever
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.*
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

internal data class DraftAttachment(val path: String, val name: String, val mime: String, val kind: String, val bytes: Long) {
    fun json() = JSONObject().put("path", path).put("name", name).put("mime", mime).put("kind", kind).put("bytes", bytes)
    fun media() = CachedMedia(kind, name, AndroidUtilities.formatFileSize(bytes) + if (kind == "图片") " · 压缩图片" else " · 原文件", File(path), if (kind == "图片") File(path) else null)
    companion object {
        fun fromJson(json: JSONObject) = DraftAttachment(json.getString("path"), json.getString("name"), json.getString("mime"), json.getString("kind"), json.getLong("bytes"))
    }
}

internal val LocalAttachmentPicker = staticCompositionLocalOf<(suspend (String) -> Uri?)?> { null }
internal fun attachmentIntent(kind: String) = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
    addCategory(Intent.CATEGORY_OPENABLE)
    type = when (kind) { "图片" -> "image/*"; "视频" -> "video/*"; else -> "*/*" }
    putExtra(Intent.EXTRA_LOCAL_ONLY, true)
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
}
internal fun attachmentDirectory(context: Context, key: ChatKey) = File(context.filesDir, "expressive-attachments/${key.storageKey}")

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
                require(total < FileLoader.DEFAULT_MAX_FILE_SIZE) { "附件超过当前支持的 2000 MiB，请在原会话发送。" }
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
    require(file.canonicalFile.parentFile == attachmentDirectory(context, key).canonicalFile) { "附件不属于当前会话。" }
    require(file.isFile && file.length() == attachment.bytes && attachment.bytes in 1 until FileLoader.DEFAULT_MAX_FILE_SIZE) { "附件已移除或变化，请重新选择。" }
    require(attachment.kind in listOf("图片", "视频", "文件"))
}

/** Builds local TL media only. sendMessage remains the sole native handoff after final identity checks. */
internal suspend fun attachmentSendParams(context: Context, key: ChatKey, draft: LocalChatDraft,
    reply: TLRPC.Message?, top: TLRPC.Message?, token: String): SendMessagesHelper.SendMessageParams = withContext(Dispatchers.IO) {
    val attachment = checkNotNull(draft.attachment)
    validateAttachment(context, key, attachment)
    require(draft.text.length <= 1024) { "媒体说明最多 1024 字符，草稿保留。" }
    val result = withContext(Dispatchers.Main) { textSendParams(key, draft, reply, top, token) }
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
            if (attachment.kind == "视频") {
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
                        supports_streaming = false // Original file; no assumption about MP4 atom order.
                    })
                } finally { reader.release() }
            }
        }
    }
    result
}

@Composable internal fun AttachmentActions(key: ChatKey, draft: LocalChatDraft, onDraft: (LocalChatDraft) -> Unit) {
    val picker = LocalAttachmentPicker.current ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(draft)
    var selecting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf(false) }
    FlowRow(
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
                enabled = !selecting && draft.submission.isEmpty(),
                shape = RoundedCornerShape(16.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.heightIn(min = 36.dp),
                onClick = {
                    selecting = true; error = null
                    scope.launch {
                        try {
                            val uri = picker(kind)
                            if (uri != null) {
                                val attachment = importAttachment(context, key, uri, kind)
                                if (current.submission.isNotEmpty()) { File(attachment.path).delete(); error("草稿已提交，所选附件未加入。") }
                                onDraft(current.copy(attachment = attachment))
                                preview = true
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { error = failure.message }
                        finally { selecting = false }
                    }
                }
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("选择$kind", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
    if (selecting) Text("正在读取所选文件…", Modifier.padding(horizontal = 16.dp, vertical = 2.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp), style = MaterialTheme.typography.bodySmall) }
    draft.attachment?.let { attachment ->
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                val icon = when (attachment.kind) {
                    "图片" -> ExpressiveIcons.Image
                    "视频" -> ExpressiveIcons.Video
                    else -> ExpressiveIcons.File
                }
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                TextButton(onClick = { preview = true }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)) {
                    Text("预览：${attachment.name}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                TextButton(enabled = draft.submission.isEmpty(), onClick = { onDraft(draft.copy(attachment = null)) }) { Text("移除附件") }
            }
        }
        if (preview) LocalMediaViewer(listOf(CachedMessage(1, draft.text, 0, true, false, media = attachment.media())), 1) { preview = false }
    }
}
