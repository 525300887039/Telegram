package org.telegram.ui.expressive

import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
    Standard(ExMedia.compressedPhoto),
    /** Up to 2560 pixels. */
    Sharp(ExMedia.hdPhoto),
    /** A file, with every pixel that it has. */
    Original(ExMedia.originalFile)
}

/**
 * A long screenshot that is made to fit 1280 pixels is a strip that nobody can read. It is sent sharper, or as the file that it is
 * if that would not do either. Without [files], sharp is the fallback up to the native 10:1 limit.
 * Beyond that limit a file is required, even if this makes the picture unsendable.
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

/** Read bounds only. A decode failure must not advertise a compressed photo. */
private fun decodedPhotoQuality(file: File, files: Boolean): PhotoQuality? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    return photoQuality(bounds.outWidth, bounds.outHeight, files)
}

internal fun photoQuality(file: File, files: Boolean = true): PhotoQuality =
    decodedPhotoQuality(file, files) ?: PhotoQuality.Standard

internal fun DraftAttachment.photoQuality(files: Boolean = true): PhotoQuality? =
    if (kind == MediaKind.Photo) decodedPhotoQuality(File(path), files) else null

/** Both the preview and the actual preparation use the same rule. */
internal fun photoSendProblem(quality: PhotoQuality?, files: Boolean): String? = when {
    quality == null -> ExMedia.couldnTReadImagePleaseSelect
    !files && quality == PhotoQuality.Original ->
        ExMedia.imageAspectRatioExceeds10And
    else -> null
}

internal val CHECKING_PHOTOS: String get() = ExMedia.checkingPhotoFormat

/** Only fall back to a sharp photo if photos are available. A shared failure (connection,
 * metadata, slow mode) supplies no evidence of a file ban. The actual kind is always checked. */
internal fun usePhotoFiles(attachments: List<DraftAttachment>, permission: (MediaKind) -> String?): Boolean =
    attachments.none { it.kind == MediaKind.Photo } || permission(MediaKind.Document) == null || permission(MediaKind.Photo) != null

private val PhotoQuality.outgoingKind: MediaKind
    get() = if (this == PhotoQuality.Original) MediaKind.Document else MediaKind.Photo

internal class PhotoReview(val qualities: Map<String, PhotoQuality>, val files: Boolean, val blockingReason: String? = null) {
    operator fun get(path: String) = qualities[path]

    fun restriction(attachments: List<DraftAttachment>, permission: (MediaKind) -> String?): String? {
        blockingReason?.let { return it }
        for (item in attachments) {
            val kind = if (item.kind == MediaKind.Photo) {
                this[item.path]?.outgoingKind ?: return ExChat.attachmentsChangedPleaseCheckAgain
            } else item.kind
            permission(kind)?.let { return it }
        }
        return null
    }

    fun matchesPreparedPhoto(item: DraftAttachment, kind: MediaKind?, sharp: Boolean): Boolean {
        if (item.kind != MediaKind.Photo) return true
        val quality = this[item.path] ?: return false
        return kind == quality.outgoingKind && sharp == (quality == PhotoQuality.Sharp)
    }
}

internal fun reviewPhotos(attachments: List<DraftAttachment>, files: Boolean, qualities: Map<String, PhotoQuality>): PhotoReview {
    for ((index, item) in attachments.withIndex()) {
        if (item.kind != MediaKind.Photo) continue
        val reason = photoSendProblem(qualities[item.path], files) ?: continue
        val prefix = if (attachments.size > 1) ExMedia.attachment(index + 1) else ""
        return PhotoReview(qualities, files, prefix + reason)
    }
    return PhotoReview(qualities, files)
}

internal suspend fun readPhotoReview(attachments: List<DraftAttachment>, files: Boolean): PhotoReview {
    if (attachments.none { it.kind == MediaKind.Photo }) return PhotoReview(emptyMap(), files)
    return withContext(Dispatchers.IO) {
        val qualities = attachments.mapNotNull { item ->
            val quality = try { item.photoQuality(files) } catch (_: SecurityException) { null }
            quality?.let { item.path to it }
        }.toMap()
        reviewPhotos(attachments, files, qualities)
    }
}

/** Recheck whenever the chat, selection or file policy changes. */
@Composable
internal fun rememberPhotoReview(attachments: List<DraftAttachment>, files: Boolean = true, owner: ChatKey? = null): PhotoReview {
    if (attachments.none { it.kind == MediaKind.Photo }) return PhotoReview(emptyMap(), files)
    return key(owner, attachments, files) {
        val review by produceState(PhotoReview(emptyMap(), files, CHECKING_PHOTOS)) {
            value = readPhotoReview(attachments, files)
        }
        review
    }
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

/** Used by the composer and the final confirmation, including mixed albums. */
internal fun attachmentNote(attachments: List<DraftAttachment>, review: PhotoReview): String? {
    review.blockingReason?.let { return it }
    val note = attachmentNote(attachments, review.qualities)
    if (attachments.size == 1 && review.files && note != null) return note
    val formats = attachments.filter { it.kind == MediaKind.Photo }.mapNotNull { review[it.path] }
    if (formats.isEmpty()) return note
    val summary = formats.groupingBy { it }.eachCount().entries.joinToString("、") { (quality, count) ->
        ExMedia.str(count, quality.label)
    }
    val split = if (attachments.size > 1 && attachments.any { it.standsAlone(review[it.path]) }) note.orEmpty() else ""
    return ExMedia.willSend(summary, split)
}

/** Says what is not sent the way that photos usually are. */
internal fun attachmentNote(attachments: List<DraftAttachment>, qualities: Map<String, PhotoQuality>): String? {
    val parts = albumParts(attachments) { it.standsAlone(qualities[it.path]) }
    return when {
        // Nobody expects files in an album.
        parts.size > 1 && attachments.any { it.kind != MediaKind.Document } -> ExMedia.gifsAndVeryTallImagesCannot(parts.size)
        attachments.any { qualities[it.path] == PhotoQuality.Original } -> ExMedia.thisImageIsVeryTallAnd
        attachments.any { qualities[it.path] == PhotoQuality.Sharp } -> ExMedia.tallImagesWillBeSentIn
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
    val picture = ImageLoader.loadBitmap(file.absolutePath, null, 90f, 90f, true) ?: error(ExMedia.couldnTReadGifPleaseSend)
    mime_type = "image/gif"
    attributes.add(TLRPC.TL_documentAttributeFilename().apply { file_name = "animation.gif" })
    attributes.add(TLRPC.TL_documentAttributeAnimated())
    try {
        ImageLoader.scaleAndSaveImage(picture, 90f, 90f, 55, encrypted)?.let { thumbs.add(it); flags = flags or 1 }
    } finally {
        picture.recycle()
    }
}
