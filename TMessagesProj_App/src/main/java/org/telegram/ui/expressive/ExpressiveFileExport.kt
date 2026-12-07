package org.telegram.ui.expressive

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import java.io.File
import java.util.Locale

internal fun canExportOrSaveMedia(
    messageProtected: Boolean,
    chatNoForwards: Boolean,
    bypassEnabled: Boolean
): Boolean = (!messageProtected && !chatNoForwards) || bypassEnabled

internal fun sanitizeExportFileName(rawName: String, fallback: String): String {
    val clean = rawName
        .replace('/', '_')
        .replace('\\', '_')
        .replace('\u0000', '_')
        .trim()
        .trim('.', '_')
    if (clean.isEmpty() || clean == "." || clean == "..") return fallback
    return clean.take(120)
}

internal fun resolveExportMime(fileName: String, mimeHint: String, kind: String): String {
    val normalizedHint = mimeHint.trim().lowercase(Locale.ROOT)
    if (normalizedHint.contains('/') && normalizedHint != "application/octet-stream") {
        return normalizedHint
    }
    val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    if (ext.isNotEmpty()) {
        runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) }.getOrNull()?.let { return it }
    }
    return when (kind) {
        "图片" -> "image/*"
        "视频", "GIF" -> "video/mp4"
        "语音", "音频" -> "audio/*"
        else -> "*/*"
    }
}

internal fun isMessageProtectedFromExport(target: ChatKey, message: CachedMessage): Boolean {
    val source = message.source
    val msgProtected = source?.noforwards == true
    val chatNoForwards = target.dialogId < 0L && runCatching {
        val controller = MessagesController.getInstance(target.account.slot)
        controller.getChat(-target.dialogId)?.noforwards == true ||
            controller.isChatNoForwards(-target.dialogId)
    }.getOrDefault(false)
    val bypass = SharedConfig.protectedContentCopySaveEnabled || (source != null && runCatching {
        PrivacyControls.canIgnoreNoForwards(
            PrivacyControls.ProtectedContentAction.SAVE,
            MessageObject(target.account.slot, source, false, false)
        )
    }.getOrDefault(false))
    return !canExportOrSaveMedia(msgProtected, chatNoForwards, bypass)
}

private fun stageFileInProviderCache(context: Context, source: File, displayName: String): File {
    val cacheDir = File(context.filesDir, "cache/expressive-open").apply {
        check(mkdirs() || isDirectory) { "无法创建系统打开缓存目录" }
    }
    val existing = cacheDir.listFiles().orEmpty().sortedBy { it.lastModified() }
    if (existing.size > 20) {
        existing.take(existing.size - 20).forEach { runCatching { it.delete() } }
    }
    val safeName = sanitizeExportFileName(displayName, source.name.ifBlank { "file" })
    val staged = File(cacheDir, "${System.currentTimeMillis()}_$safeName")
    source.inputStream().use { input ->
        staged.outputStream().use { output -> input.copyTo(output) }
    }
    return staged
}

internal fun openFileWithSystemApp(
    context: Context,
    file: File,
    displayName: String,
    mimeHint: String,
    kind: String
): Result<Unit> = runCatching {
    require(file.isFile && file.length() > 0L) { "本机文件不存在或尚未下载完成。" }
    val authority = "${context.packageName}.provider"
    val uri = runCatching { FileProvider.getUriForFile(context, authority, file) }.getOrElse {
        val staged = stageFileInProviderCache(context, file, displayName)
        FileProvider.getUriForFile(context, authority, staged)
    }
    val mime = resolveExportMime(displayName.ifBlank { file.name }, mimeHint, kind)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val chooser = Intent.createChooser(intent, "使用其他应用打开").apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(chooser)
    } catch (_: ActivityNotFoundException) {
        error("未找到可打开此类文件的系统应用。")
    }
}

internal suspend fun saveFileToLocalStorage(
    context: Context,
    file: File,
    displayName: String,
    mimeHint: String,
    kind: String
): Result<String> = withContext(Dispatchers.IO) {
    runCatching {
        require(file.isFile && file.length() > 0L) { "本机文件不存在或尚未下载完成。" }
        val fallbackExt = when (kind) {
            "图片" -> "jpg"
            "视频", "GIF" -> "mp4"
            "贴纸" -> "webp"
            else -> "bin"
        }
        val safeName = sanitizeExportFileName(
            displayName.ifBlank { file.name },
            "telegram_${System.currentTimeMillis()}.$fallbackExt"
        )
        val finalName = if ('.' in safeName) safeName else "$safeName.$fallbackExt"
        val mime = resolveExportMime(finalName, mimeHint, kind)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val (collection, relativeDir) = when {
                kind == "图片" || mime.startsWith("image/") ->
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "${Environment.DIRECTORY_PICTURES}/Telegram"
                kind == "视频" || kind == "GIF" || mime.startsWith("video/") ->
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "${Environment.DIRECTORY_MOVIES}/Telegram"
                else ->
                    MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "${Environment.DIRECTORY_DOWNLOADS}/Telegram"
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, finalName)
                put(MediaStore.MediaColumns.MIME_TYPE, if (mime == "*/*") "application/octet-stream" else mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val inserted = resolver.insert(collection, values) ?: error("系统媒体库拒绝创建目标文件。")
            try {
                resolver.openOutputStream(inserted)?.use { out ->
                    file.inputStream().use { input -> input.copyTo(out) }
                } ?: error("无法写入系统媒体库。")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(inserted, values, null, null)
            } catch (err: Throwable) {
                runCatching { resolver.delete(inserted, null, null) }
                throw err
            }
            "已保存至 $relativeDir/$finalName"
        } else {
            val publicType = when {
                kind == "图片" || mime.startsWith("image/") -> Environment.DIRECTORY_PICTURES
                kind == "视频" || kind == "GIF" || mime.startsWith("video/") -> Environment.DIRECTORY_MOVIES
                else -> Environment.DIRECTORY_DOWNLOADS
            }
            @Suppress("DEPRECATION")
            val primaryDir = File(Environment.getExternalStoragePublicDirectory(publicType), "Telegram")
            val targetDir = runCatching {
                check(primaryDir.mkdirs() || primaryDir.isDirectory)
                primaryDir
            }.getOrElse {
                val appExt = context.getExternalFilesDir(publicType) ?: context.filesDir
                File(appExt, "Telegram").apply { check(mkdirs() || isDirectory) }
            }
            var dest = File(targetDir, finalName)
            if (dest.exists()) {
                val base = finalName.substringBeforeLast('.')
                val ext = finalName.substringAfterLast('.', "")
                dest = File(targetDir, if (ext.isNotEmpty()) "${base}_${System.currentTimeMillis()}.$ext" else "${base}_${System.currentTimeMillis()}")
            }
            file.inputStream().use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            MediaScannerConnection.scanFile(context.applicationContext, arrayOf(dest.absolutePath), arrayOf(mime), null)
            "已保存至 ${dest.absolutePath}"
        }
    }
}
