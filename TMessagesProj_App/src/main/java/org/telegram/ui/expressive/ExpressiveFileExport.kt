package org.telegram.ui.expressive


import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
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

private val EXPORT_EXT_MIME = mapOf(
    "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif",
    "webp" to "image/webp", "heic" to "image/heic", "mp4" to "video/mp4", "mov" to "video/quicktime",
    "webm" to "video/webm", "mkv" to "video/x-matroska", "ogg" to "audio/ogg", "oga" to "audio/ogg",
    "opus" to "audio/ogg", "m4a" to "audio/mp4", "mp3" to "audio/mpeg", "aac" to "audio/aac",
    "flac" to "audio/flac", "wav" to "audio/wav", "tgs" to "application/x-tgsticker",
    "pdf" to "application/pdf", "zip" to "application/zip", "txt" to "text/plain", "apk" to "application/vnd.android.package-archive"
)

/** P1-8: concrete MIME only — MediaStore rejects / misfiles wildcard MIME types (image-star). */
internal fun resolveExportMime(fileName: String, mimeHint: String, kind: MediaKind): String {
    val normalizedHint = mimeHint.trim().lowercase(Locale.ROOT)
    if (normalizedHint.contains('/') && '*' !in normalizedHint && normalizedHint != "application/octet-stream") {
        return normalizedHint
    }
    val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    if (ext.isNotEmpty()) {
        EXPORT_EXT_MIME[ext]?.let { return it }
        runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) }.getOrNull()
            ?.takeIf { '*' !in it }?.let { return it }
    }
    return when (kind) {
        MediaKind.Photo -> "image/jpeg"
        MediaKind.Video, MediaKind.Gif -> "video/mp4"
        MediaKind.Voice -> "audio/ogg"
        MediaKind.Audio -> "audio/mp4"
        MediaKind.Sticker -> "image/webp"
        else -> "application/octet-stream"
    }
}

/** P1-8: extension for a nameless export; stickers are told apart by magic bytes (webp / tgs / webm). */
internal fun exportFallbackExt(kind: MediaKind, mimeHint: String, header: ByteArray): String {
    val mime = mimeHint.trim().lowercase(Locale.ROOT)
    return when (kind) {
        MediaKind.Photo -> if (mime == "image/png") "png" else "jpg"
        MediaKind.Video, MediaKind.Gif -> "mp4"
        MediaKind.Voice -> "ogg"
        MediaKind.Audio -> when (mime) { "audio/mpeg" -> "mp3"; "audio/ogg" -> "ogg"; "audio/flac" -> "flac"; else -> "m4a" }
        MediaKind.Sticker -> when {
            header.size >= 2 && header[0] == 0x1f.toByte() && header[1] == 0x8b.toByte() -> "tgs"
            header.size >= 4 && header[0] == 0x1A.toByte() && header[1] == 0x45.toByte() && header[2] == 0xDF.toByte() && header[3] == 0xA3.toByte() -> "webm"
            header.size >= 12 && String(header, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(header, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "webp"
            mime == "application/x-tgsticker" -> "tgs"
            mime == "video/webm" -> "webm"
            else -> "webp"
        }
        else -> EXPORT_EXT_MIME.entries.firstOrNull { it.value == mime }?.key ?: "bin"
    }
}

internal fun isMessageProtectedFromExport(
    target: ChatKey,
    message: CachedMessage,
    repeatViewOnceEnabled: Boolean = SharedConfig.repeatViewOnceEnabled
): Boolean {
    if (message.secretMediaTtlSeconds > 0 && !repeatViewOnceEnabled) return true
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
        check(mkdirs() || isDirectory) { ExCommon.couldnTCreateCacheDirectoryFor }
    }
    val existing = cacheDir.listFiles().orEmpty().sortedBy { it.lastModified() }
    if (existing.size > 20) {
        existing.take(existing.size - 20).forEach { runCatching { it.delete() } }
    }
    val safeName = sanitizeExportFileName(displayName, source.name.ifBlank { "file" })
    val staged = File(cacheDir, "${System.currentTimeMillis()}_${safeName}")
    source.inputStream().use { input ->
        staged.outputStream().use { output -> input.copyTo(output) }
    }
    return staged
}

/** Where another app can read [file]. */
private suspend fun uriForOthers(context: Context, file: File, displayName: String): Uri {
    require(withContext(Dispatchers.IO) { file.isFile && file.length() > 0L }) { ExCommon.localFileDoesnTExistOr }
    val authority = "${context.packageName}.provider"
    return runCatching { FileProvider.getUriForFile(context, authority, file) }.getOrElse {
        // P1-8: copying a large file must not block the main thread.
        val staged = withContext(Dispatchers.IO) { stageFileInProviderCache(context, file, displayName) }
        FileProvider.getUriForFile(context, authority, staged)
    }
}

private fun Context.start(intent: Intent) {
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    if (this !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    startActivity(intent)
}

/** Opens a file with the app that the system has for it, and which the system asks for if there are several. */
internal suspend fun openFileWithSystemApp(
    context: Context,
    file: File,
    displayName: String,
    mimeHint: String,
    kind: MediaKind
): Result<Unit> = runCatching {
    val uri = uriForOthers(context, file, displayName)
    try {
        context.start(Intent(Intent.ACTION_VIEW).setDataAndType(uri, resolveExportMime(displayName.ifBlank { file.name }, mimeHint, kind)))
    } catch (_: ActivityNotFoundException) {
        error(ExCommon.noAppCanOpenThisFile)
    }
}

/** Hands a file to an app that is chosen from those that can send it on or keep it. */
internal suspend fun shareFileWithOtherApps(context: Context, file: File, displayName: String, mimeHint: String, kind: MediaKind) {
    val uri = uriForOthers(context, file, displayName)
    val share = Intent(Intent.ACTION_SEND).setType(resolveExportMime(displayName.ifBlank { file.name }, mimeHint, kind)).putExtra(Intent.EXTRA_STREAM, uri)
    // The chooser shows what it is about, and passes the right to read it on.
    share.clipData = ClipData.newRawUri(null, uri)
    context.start(Intent.createChooser(share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
}

/** The name of a saved file: its own, or else when it was sent. Pictures would all have the same one, and the system takes only 32 of those. */
internal fun exportName(message: CachedMessage): String {
    val own = (message.source?.media as? TLRPC.TL_messageMediaDocument)?.document?.let { FileLoader.getDocumentFileName(it) }.orEmpty()
    if (own.isNotBlank() && message.media?.isSticker != true) return own
    return "Telegram_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(message.date * 1000L))}_${message.id}"
}

internal suspend fun saveFileToLocalStorage(
    context: Context,
    file: File,
    displayName: String,
    mimeHint: String,
    kind: MediaKind
): Result<String> {
    // P1-8: API 23–28 need WRITE_EXTERNAL_STORAGE for the public folders; never silently fall back to a private dir.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        val perm = android.Manifest.permission.WRITE_EXTERNAL_STORAGE
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(context, perm) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
            ((context as? ExpressiveActivity)?.let { act -> withContext(Dispatchers.Main) { act.requestPermissions(arrayOf(perm)) } } == true)
        if (!granted) return Result.failure(IllegalStateException(ExCommon.storagePermissionIsNeededToSave))
    }
    return saveFileToLocalStorageGranted(context, file, displayName, mimeHint, kind)
}

private suspend fun saveFileToLocalStorageGranted(
    context: Context,
    file: File,
    displayName: String,
    mimeHint: String,
    kind: MediaKind
): Result<String> = withContext(Dispatchers.IO) {
    runCatching {
        require(file.isFile && file.length() > 0L) { ExCommon.localFileDoesnTExistOr }
        val header = runCatching { file.inputStream().use { s -> ByteArray(12).also { s.read(it) } } }.getOrDefault(ByteArray(0))
        val fallbackExt = exportFallbackExt(kind, mimeHint, header)
        val safeName = sanitizeExportFileName(
            displayName.ifBlank { file.name },
            "telegram_${System.currentTimeMillis()}.${fallbackExt}"
        )
        val finalName = if ('.' in safeName) safeName else "${safeName}.${fallbackExt}"
        val mime = resolveExportMime(finalName, mimeHint, kind)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val (collection, relativeDir) = when {
                kind == MediaKind.Photo || mime.startsWith("image/") ->
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to "${Environment.DIRECTORY_PICTURES}/Telegram"
                kind == MediaKind.Video || kind == MediaKind.Gif || mime.startsWith("video/") ->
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
            val inserted = runCatching { resolver.insert(collection, values) }.getOrElse {
                // The system numbers files of the same name, but only up to 32.
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, "${finalName.substringBeforeLast('.')}_${System.currentTimeMillis()}.${finalName.substringAfterLast('.')}")
                resolver.insert(collection, values)
            } ?: error(ExCommon.systemRejectedThisFilePleaseTry)
            try {
                resolver.openOutputStream(inserted)?.use { out ->
                    file.inputStream().use { input -> input.copyTo(out) }
                } ?: error(ExCommon.systemRejectedThisFilePleaseTry)
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(inserted, values, null, null)
            } catch (err: Throwable) {
                runCatching { resolver.delete(inserted, null, null) }
                throw if (err is IOException) IllegalStateException(ExCommon.writeIncompleteCheckStorageSpaceAnd, err) else err
            }
            savedNote(kind, mime)
        } else {
            val publicType = when {
                kind == MediaKind.Photo || mime.startsWith("image/") -> Environment.DIRECTORY_PICTURES
                kind == MediaKind.Video || kind == MediaKind.Gif || mime.startsWith("video/") -> Environment.DIRECTORY_MOVIES
                else -> Environment.DIRECTORY_DOWNLOADS
            }
            @Suppress("DEPRECATION")
            val primaryDir = File(Environment.getExternalStoragePublicDirectory(publicType), "Telegram")
            val targetDir = primaryDir.apply {
                check(mkdirs() || isDirectory) { ExCommon.couldnTCreatePublicDirectoryPlease(primaryDir.absolutePath) }
            }
            var dest = File(targetDir, finalName)
            if (dest.exists()) {
                val base = finalName.substringBeforeLast('.')
                val ext = finalName.substringAfterLast('.', "")
                dest = File(targetDir, if (ext.isNotEmpty()) "${base}_${System.currentTimeMillis()}.${ext}" else "${base}_${System.currentTimeMillis()}")
            }
            file.inputStream().use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            MediaScannerConnection.scanFile(context.applicationContext, arrayOf(dest.absolutePath), arrayOf(mime), null)
            savedNote(kind, mime)
        }
    }
}

private fun savedNote(kind: MediaKind, mime: String): String =
    if (kind == MediaKind.Photo || kind == MediaKind.Video || kind == MediaKind.Gif || mime.startsWith("image/") || mime.startsWith("video/")) ExCommon.savedToGallery
    else ExCommon.savedToDownloadsTelegram

/** Applies EXIF rotation (degrees) and mirroring (1 = horizontal, 2 = vertical) to a decoded bitmap. */
internal fun applyExifOrientation(bitmap: android.graphics.Bitmap, rotation: Int, invert: Int): android.graphics.Bitmap {
    if (rotation == 0 && invert == 0) return bitmap
    val matrix = android.graphics.Matrix()
    if (invert == 1) matrix.postScale(-1f, 1f) else if (invert == 2) matrix.postScale(1f, -1f)
    if (rotation != 0) matrix.postRotate(rotation.toFloat())
    return runCatching {
        android.graphics.Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }.getOrDefault(bitmap)
}
