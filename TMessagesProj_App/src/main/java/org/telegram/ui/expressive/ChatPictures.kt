package org.telegram.ui.expressive

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ImageLoader
import org.telegram.tgnet.TLRPC
import java.io.File

/** A picture longer than this, such as a tall screenshot, keeps the width that one of this shape would have. */
private const val LONG_PICTURE = 2.5f

/** A larger bitmap does not fit into one texture everywhere. */
private const val MAX_DECODED_SIDE = 4096

/** What a picture may take up while it is read, in pixels. */
private const val MAX_PIXELS_READ = 16_000_000L

/** How to read a picture: every [sample]th pixel of it, drawn to [side] pixels along its longest side. */
internal data class PictureScale(val sample: Int, val side: Int)

/** Halving alone would leave a picture of 1280 pixels with 640 where 1024 were asked for. */
internal fun pictureScale(width: Int, height: Int, maxSize: Int): PictureScale {
    val longest = maxOf(width, height)
    val stretch = (longest / (minOf(width, height).coerceAtLeast(1) * LONG_PICTURE)).coerceAtLeast(1f)
    val side = (maxSize * stretch).toInt().coerceAtMost(maxOf(maxSize, MAX_DECODED_SIDE)).coerceAtMost(longest)
    var sample = 1
    while (longest / (sample * 2) >= side || width.toLong() / sample * (height / sample) > MAX_PIXELS_READ) sample *= 2
    return PictureScale(sample, minOf(side, longest / sample))
}

internal fun decodeCachedImage(file: File, maxSize: Int = 1024): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return null
    val scale = pictureScale(options.outWidth, options.outHeight, maxSize)
    val read = maxOf(options.outWidth, options.outHeight) / scale.sample
    options.inJustDecodeBounds = false
    options.inSampleSize = scale.sample
    if (scale.side < read) {
        // The decoder draws from one density to another, here from the pixels read to those wanted: rounded, never more than that.
        options.inScaled = true
        options.inDensity = read + 1
        options.inTargetDensity = scale.side
    }
    val bitmap = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
    bitmap.density = Bitmap.DENSITY_NONE
    val orientation = AndroidUtilities.getImageOrientation(file.absolutePath)
    if (orientation.first == 0 && orientation.second == 0) return bitmap
    val matrix = Matrix().apply {
        if (orientation.second != 0) postScale(if (orientation.second == 1) -1f else 1f, if (orientation.second == 2) -1f else 1f)
        if (orientation.first != 0) postRotate(orientation.first.toFloat())
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        .also { if (it !== bitmap) bitmap.recycle() }
}

/** The tiny picture that comes inside the message itself, if any. */
internal fun inlinePreview(sizes: List<TLRPC.PhotoSize>?): ByteArray? = sizes.orEmpty()
    .firstOrNull { (it is TLRPC.TL_photoStrippedSize || it is TLRPC.TL_photoCachedSize) && (it.bytes?.size ?: 0) > 3 }?.bytes

/** A stripped one comes without the header that all of them share, and blurred; others are complete files. */
internal fun decodeInlinePreview(bytes: ByteArray): Bitmap? = runCatching {
    if (bytes[0] == 1.toByte()) ImageLoader.getStrippedPhotoBitmap(bytes, "b") else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
}.getOrNull()

/** Small enough to be read on the spot, so that the first frame has it. */
@Composable
internal fun rememberInlinePreview(bytes: ByteArray?): ImageBitmap? =
    remember(bytes) { bytes?.let(::decodeInlinePreview)?.asImageBitmap() }

@Stable
internal class PictureState(first: ImageBitmap?) {
    var bitmap by mutableStateOf(first)
    var failed by mutableStateOf(false)
}

/** The picture in [file]. The last one stays until its successor is read, so a sharper copy replaces a small one without a gap. */
@Composable
internal fun rememberPicture(file: File?, stamp: Long, maxPx: Int, attempt: Int = 0): PictureState {
    val state = remember { PictureState(ExpressiveBitmapCache.getCached(file?.absolutePath, maxPx)) }
    LaunchedEffect(file, stamp, maxPx, attempt) {
        val ready = if (file == null || attempt > 0) null else withContext(Dispatchers.IO) { ExpressiveBitmapCache.get(file, maxPx) }
        state.bitmap = ready ?: file?.let { ExpressiveBitmapCache.getOrDecode(it, maxPx, bypassCache = attempt > 0) }
        state.failed = file != null && state.bitmap == null
    }
    return state
}

/** The shape a picture gets in a chat: its own, unless so little of it would be wide or tall that a part has to do. Null when unknown. */
internal fun pictureRatio(width: Int, height: Int): Float? =
    if (width > 0 && height > 0) (width.toFloat() / height).coerceIn(0.5f, 3f) else null

/** How much of a picture is cut for the words below it, which are no wider than the picture is. */
internal enum class PictureRoom(val leastRatio: Float, val leastWidth: Dp) {
    Alone(0.5f, 0.dp),
    FewWords(0.75f, 0.dp),
    ManyWords(0.9f, 360.dp);

    companion object {
        fun above(words: Int) = if (words == 0) Alone else if (words <= 60) FewWords else ManyWords
    }
}

/** As large as there is room, in the shape [ratio], but no taller than [tallest], unless the words below it need it to be. */
internal fun Modifier.pictureBounds(ratio: Float, tallest: Dp = 320.dp, room: PictureRoom = PictureRoom.Alone): Modifier {
    val shown = ratio.coerceAtLeast(room.leastRatio)
    return heightIn(max = maxOf(tallest, room.leastWidth / shown)).aspectRatio(shown)
}

/**
 * A photo or a video's cover in a chat. It has its place from the start: first with the preview that came inside the message,
 * then with the picture itself. [transfer] shows how the file is coming along, on the picture instead of below it.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MessagePicture(
    media: CachedMedia,
    onOpen: (() -> Unit)?,
    onLongPress: (() -> Unit)?,
    modifier: Modifier = Modifier,
    tallest: Dp = 320.dp,
    video: Boolean = media.kind == MediaKind.Video,
    description: String = media.title,
    transfer: (@Composable () -> Unit)? = null,
    room: PictureRoom = PictureRoom.Alone
) {
    var attempt by remember(media.image) { mutableIntStateOf(0) }
    val picture = rememberPicture(media.image, media.imageStamp, 1024, attempt)
    val preview = rememberInlinePreview(media.preview)
    val bitmap = picture.bitmap ?: preview
    val ratio = pictureRatio(media.width, media.height) ?: picture.bitmap?.let { pictureRatio(it.width, it.height) } ?: (4f / 3f)
    val shape = RoundedCornerShape(if (room != PictureRoom.Alone) 14.dp else 16.dp)
    Box(
        modifier.pictureBounds(ratio, tallest, room).clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .semantics { contentDescription = description }
            .then(
                // The picture covers most of the bubble, so it also passes the bubble's long press on.
                if (onOpen == null) Modifier
                else Modifier.combinedClickable(onClickLabel = Ex.open, onLongClick = onLongPress, onClick = onOpen)
            ),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) Image(
            bitmap,
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            // Of a tall screenshot, the beginning.
            alignment = if (bitmap.height > bitmap.width * 2) Alignment.TopCenter else Alignment.Center,
            contentScale = ContentScale.Crop
        )
        when {
            picture.failed -> TextButton(onClick = { attempt++ }) { Text(ExChat.couldnTDisplayImageTapTo) }
            video -> PlayMark()
            bitmap == null && transfer == null -> Icon(ExpressiveIcons.Image, null, Modifier.size(28.dp), MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (video && media.durationSeconds > 0) PictureNote(formatClock(media.durationSeconds), Modifier.align(Alignment.BottomStart).padding(6.dp))
        if (transfer != null) Box(Modifier.align(if (video) Alignment.TopStart else Alignment.Center).padding(8.dp)) { transfer() }
    }
}

@Composable
internal fun PlayMark() {
    Surface(Modifier.size(44.dp), shape = CircleShape, color = Color.Black.copy(alpha = 0.5f), contentColor = Color.White) {
        Box(contentAlignment = Alignment.Center) { Icon(ExpressiveIcons.Play, null, Modifier.size(22.dp)) }
    }
}
