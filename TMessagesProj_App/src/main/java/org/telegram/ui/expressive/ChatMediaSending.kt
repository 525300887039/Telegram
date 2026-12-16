package org.telegram.ui.expressive

import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.telegram.messenger.ImageLoader
import org.telegram.tgnet.TLRPC
import java.io.File

/** The most pixels that a photo may have along its longer side. */
internal const val SHARP_PHOTO_SIDE = 2560

/** What has to be left of the shorter side for the text of a screenshot to be read with ease, and to be read at all. */
internal const val EASY_PHOTO_SIDE = 540
private const val LEGIBLE_PHOTO_SIDE = 360

/** Compared to its width, anything longer than this is sent as a file in any case: see ImageLoader.shouldSendImageAsDocument. */
private const val LONGEST_PHOTO = 10

/** What becomes of a picture that is picked to be sent as a photo. */
internal enum class PhotoQuality(val label: String) {
    /** No more than 1280 pixels along its longer side, as usual. */
    Standard("压缩图片"),
    /** Up to 2560 pixels. */
    Sharp("高清图片"),
    /** A file, with every pixel that it has. */
    Original("原图文件")
}

/**
 * A long screenshot that is made to fit 1280 pixels is a strip that nobody can read. It is sent sharper, or as the file that it is
 * if that would not do either. Not every chat takes [files]: there, it is sharper at best.
 */
internal fun photoQuality(width: Int, height: Int, files: Boolean = true): PhotoQuality {
    val longer = maxOf(width, height)
    val shorter = minOf(width, height)
    if (shorter <= 0) return PhotoQuality.Standard
    /** Made to fit [limit] pixels, it is still [side] pixels wide, or as wide as it was. */
    fun keeps(side: Int, limit: Int) = longer <= limit || shorter.toLong() * limit / longer >= minOf(side, shorter)
    return when {
        longer > shorter.toLong() * LONGEST_PHOTO -> PhotoQuality.Original
        keeps(EASY_PHOTO_SIDE, EXPRESSIVE_PHOTO_SIDE) -> PhotoQuality.Standard
        !files || keeps(LEGIBLE_PHOTO_SIDE, SHARP_PHOTO_SIDE) -> PhotoQuality.Sharp
        else -> PhotoQuality.Original
    }
}

/** Reads only how large the picture is, but that from its file. */
internal fun photoQuality(file: File, files: Boolean = true): PhotoQuality {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    return photoQuality(bounds.outWidth, bounds.outHeight, files)
}

/** Null for everything that is no photo. */
internal fun DraftAttachment.photoQuality(files: Boolean = true): PhotoQuality? =
    if (kind == MediaKind.Photo) photoQuality(File(path), files) else null

/** The photos among [attachments], by their path. Empty until their files have been looked at. */
@Composable
internal fun rememberPhotoQualities(attachments: List<DraftAttachment>, files: Boolean = true): Map<String, PhotoQuality> {
    val qualities by produceState(emptyMap<String, PhotoQuality>(), attachments, files) {
        value = withContext(Dispatchers.IO) { attachments.mapNotNull { item -> item.photoQuality(files)?.let { item.path to it } }.toMap() }
    }
    return qualities
}

/** Only photos and videos make up an album. A GIF, or a picture that goes out as a file, is a message of its own. */
internal fun DraftAttachment.standsAlone(quality: PhotoQuality?): Boolean = when (kind) {
    MediaKind.Video -> false
    MediaKind.Photo -> quality == PhotoQuality.Original
    else -> true
}

/** Splits what is sent at once into albums and single messages, without changing the order. */
internal fun <T> albumParts(items: List<T>, alone: (T) -> Boolean): List<List<IndexedValue<T>>> {
    val parts = ArrayList<MutableList<IndexedValue<T>>>()
    var open = false
    for (item in items.withIndex()) {
        val single = alone(item.value)
        if (open && !single) parts.last().add(item) else parts.add(mutableListOf(item))
        open = !single
    }
    return parts
}

/** Says what is not sent the way that photos usually are. */
internal fun attachmentNote(attachments: List<DraftAttachment>, qualities: Map<String, PhotoQuality>): String? {
    val parts = albumParts(attachments) { it.standsAlone(qualities[it.path]) }
    return when {
        parts.size > 1 -> "动图和很长的图片不能放进相册，会分成 ${parts.size} 条消息发送。"
        attachments.any { qualities[it.path] == PhotoQuality.Original } -> "图片很长，缩小后看不清文字，会作为原图文件发送。"
        attachments.any { qualities[it.path] == PhotoQuality.Sharp } -> "长图会以高清发送，文字可以看清。"
        else -> null
    }
}

/** What the gallery of the system calls a photo may as well be a video or a GIF. */
internal fun pickedKind(wanted: MediaKind, type: String?): MediaKind {
    val mime = type.orEmpty().lowercase(java.util.Locale.ROOT)
    return when {
        wanted != MediaKind.Photo -> wanted
        mime.startsWith("video/") -> MediaKind.Video
        mime == "image/gif" -> MediaKind.Gif
        else -> wanted
    }
}

/** Makes this a GIF that plays on its own, and not a file that has to be opened. */
internal fun TLRPC.Document.describeGif(file: File, encrypted: Boolean) {
    val picture = ImageLoader.loadBitmap(file.absolutePath, null, 90f, 90f, true) ?: error("动图无法读取，请作为文件发送。")
    mime_type = "image/gif"
    attributes.add(TLRPC.TL_documentAttributeFilename().apply { file_name = "animation.gif" })
    attributes.add(TLRPC.TL_documentAttributeAnimated())
    try {
        ImageLoader.scaleAndSaveImage(picture, 90f, 90f, 55, encrypted)?.let { thumbs.add(it); flags = flags or 1 }
    } finally {
        picture.recycle()
    }
}
