package org.telegram.ui.expressive

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLoader
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC
import java.io.File
import kotlin.math.roundToInt

/** How sharp a picture is read for a whole page: more than that is not sent as a photo. */
private const val PAGE_SIDE = 2560

/** How far to either side a zoomed picture can be moved before the page would show more than its edge. */
internal fun panLimit(fitted: Float, page: Float, scale: Float): Float = ((fitted * scale - page) / 2f).coerceAtLeast(0f)

/** How far a picture is zoomed in, and which part of it is in view. */
@Stable
internal class PictureZoom {
    var scale by mutableFloatStateOf(1f)
        private set

    /** Where the middle of the picture is, from the middle of the page. */
    var offset by mutableStateOf(Offset.Zero)
        private set

    private var page = Size.Zero

    /** The size at which the whole picture fits the page. */
    private var fitted = Size.Zero

    /** What it takes to cover the page: little for most pictures, much for a long screenshot. */
    private val covering: Float
        get() = if (fitted.width <= 0f || fitted.height <= 0f) 1f else maxOf(page.width / fitted.width, page.height / fitted.height)

    fun fit(page: Size, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val share = minOf(page.width / width, page.height / height)
        this.page = page
        fitted = Size(width * share, height * share)
        offset = within(offset, scale)
    }

    /** The point of the picture under [focus] stays where it is. */
    fun zoomTo(wanted: Float, focus: Offset = page.center) {
        val next = wanted.coerceIn(1f, maxOf(5f, covering * 2f))
        val fromMiddle = focus - page.center
        offset = within(fromMiddle - (fromMiddle - offset) * (next / scale), next)
        scale = next
    }

    fun move(pan: Offset) {
        offset = within(offset + pan, scale)
    }

    fun reset() {
        scale = 1f
        offset = Offset.Zero
    }

    /** A double tap: to the size at which a long screenshot can be read, or back. */
    fun toggle(at: Offset) = if (scale > 1.05f) reset() else zoomTo(maxOf(2.5f, covering), at)

    private fun within(offset: Offset, scale: Float): Offset {
        val x = panLimit(fitted.width, page.width, scale)
        val y = panLimit(fitted.height, page.height, scale)
        return Offset(offset.x.coerceIn(-x, x), offset.y.coerceIn(-y, y))
    }
}

/** The largest copy of a photo: [file] once it is here. */
private data class Original(val size: TLRPC.PhotoSize? = null, val file: File? = null)

/**
 * A page that is a picture. A photo that is not here yet is loaded, with what came inside the message in its place until then. A timed one
 * waits to be asked for.
 */
@Composable
internal fun PicturePage(row: CachedMessage, accountSlot: Int, viewer: ViewerState, inView: Boolean) {
    val media = checkNotNull(row.media)
    val photo = if (media.kind == MediaKind.Photo) (row.source?.media as? TLRPC.TL_messageMediaPhoto)?.photo else null
    val timed = media.secretTtlSeconds > 0
    val originalSize = remember(photo, timed) { largestOriginalPhotoSize(photo.takeIf { !timed }) }
    val originalName = remember(originalSize) { originalSize?.let { FileLoader.getAttachFileName(it) } }
    // Only the arrival of this original changes the page. Other files that come in meanwhile do not.
    val loaded = rememberNotificationRevision(accountSlot, NotificationCenter.fileLoaded) { _, args -> originalName != null && args.firstOrNull() == originalName }
    val original by produceState(Original(), row.id, media.file, originalName, loaded) {
        value = withContext(Dispatchers.IO) {
            Original(originalSize, originalSize?.let { runCatching { localAttachment(accountSlot, it, FileLoader.MEDIA_DIR_IMAGE) }.getOrNull() })
        }
    }
    Box(Modifier.fillMaxSize()) {
        PictureStage(original.file ?: media.file ?: media.image, media, viewer)
        if (media.file == null && photo != null) PageDownload(row, accountSlot, ExCommon.imageNotDownloadedYet, start = inView && !timed, Modifier.align(Alignment.Center))
        val size = original.size
        val progress = if (size != null && original.file == null && media.file != null) offerOriginal(row, accountSlot, size, viewer, inView) else null
        ViewerFooter(viewer, row.caption, progress?.let { { Text(it, style = MaterialTheme.typography.labelMedium) } })
    }
}

/** Offers the original of a photo in the menu. Returns how loading it is going. */
@Composable
private fun offerOriginal(row: CachedMessage, accountSlot: Int, size: TLRPC.PhotoSize, viewer: ViewerState, inView: Boolean): String? {
    val name = remember(size) { FileLoader.getAttachFileName(size) }
    var state by rememberTransferState(accountSlot, name) { TransferState(FileLoader.getInstance(accountSlot).isLoadingFile(name)) }
    if (inView && !state.running) OfferInMenu(viewer, ExCommon.loadOriginalPhoto + if (size.size > 0) " · ${AndroidUtilities.formatFileSize(size.size.toLong())}" else "") {
        startOriginalPhotoDownload(accountSlot, row)
        state = TransferState(true)
    }
    return when {
        state.running -> ExCommon.loadingOriginalPhoto + (state.fraction?.let { " ${(it * 100).toInt()}%" } ?: "…")
        state.error != null -> ExCommon.failedToLoadOriginalPhotoRetry
        else -> null
    }
}

@Composable
private fun PictureStage(file: File?, media: CachedMedia, viewer: ViewerState) {
    var attempt by remember { mutableIntStateOf(0) }
    // Stays until a sharper one is read.
    var picture by remember { mutableStateOf<Bitmap?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(file, attempt) {
        failed = false
        if (file == null) return@LaunchedEffect
        val read = withContext(Dispatchers.IO) { runCatching { decodeCachedImage(file, PAGE_SIDE) }.getOrNull() }
        read?.setHasMipMap(true) // It is drawn smaller than it is until it is zoomed in.
        if (read != null) picture = read else failed = picture == null
    }
    val preview = rememberInlinePreview(media.preview)
    val inChat = remember(file) { ExpressiveBitmapCache.getCached(file?.absolutePath, 1024) }
    val bitmap = remember(picture) { picture?.asImageBitmap() } ?: if (failed) null else inChat ?: preview
    ViewerStage(viewer, label = if (bitmap != null) ExCommon.fullscreenLocalImage else null, width = bitmap?.width ?: 0, height = bitmap?.height ?: 0) {
        if (bitmap != null) Image(bitmap, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else if (failed) Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(ExCommon.imageFileWasRemovedOrCorrupted)
            TextButton(onClick = { attempt++ }) { Text(ExCommon.reloadImage) }
        } else if (file != null) CircularProgressIndicator()
    }
}

/** A GIF goes round for as long as its page is in view. */
@Composable
internal fun GifPage(row: CachedMessage, accountSlot: Int, active: Boolean, viewer: ViewerState, inView: Boolean) {
    val media = checkNotNull(row.media)
    val file = media.file
    val ratio = (if (media.width > 0 && media.height > 0) media.width.toFloat() / media.height else 1.4f).coerceIn(0.3f, 4f)
    var stopped by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        ViewerStage(viewer, label = media.title, width = (ratio * 1000).roundToInt(), height = 1000) {
            if (file == null) MediaPoster(media, Modifier.fillMaxSize()) else AnimatedVideoFrameView(
                file, accountSlot, active && inView && !stopped, preserveNativeSize = false, maxSidePx = 1280, fallbackImage = media.image,
                modifier = Modifier.aspectRatio(ratio).clearAndSetSemantics {}
            )
        }
        if (file == null) PageDownload(row, accountSlot, ExCommon.gifNotDownloadedYet, start = false, Modifier.align(Alignment.Center))
        else if (inView) OfferInMenu(viewer, if (stopped) ExCommon.resumeGif else ExCommon.pauseGif) { stopped = !stopped }
        ViewerFooter(viewer, row.caption)
    }
}
