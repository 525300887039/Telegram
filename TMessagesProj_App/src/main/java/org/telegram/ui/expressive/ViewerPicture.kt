package org.telegram.ui.expressive

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLoader
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC
import java.io.File
import kotlin.math.abs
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
 * A page that is a picture: it has the whole page, and everything else is on top of it and goes away with a tap. A photo that is not
 * here yet is loaded, with what came inside the message in its place until then. A timed one waits to be asked for.
 */
@Composable
internal fun PicturePage(
    row: CachedMessage,
    accountSlot: Int,
    /** It is the page in view. */
    current: Boolean,
    /** Whether the controls show. */
    controls: Boolean,
    onToggleControls: () -> Unit,
    onDismiss: () -> Unit,
    onDismissFractionChange: (Float) -> Unit,
    pages: @Composable () -> Unit
) {
    val media = checkNotNull(row.media)
    val zoom = remember { PictureZoom() }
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
        ZoomablePicture(
            file = original.file ?: media.file ?: media.image,
            media = media,
            zoom = zoom,
            tapLabel = if (controls) "隐藏工具栏" else "显示工具栏",
            onTap = onToggleControls,
            onDismiss = onDismiss,
            onDismissFractionChange = onDismissFractionChange
        )
        if (media.file == null && photo != null) PhotoDownload(row, accountSlot, start = current && !timed, Modifier.align(Alignment.Center))
        if (controls) Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (!row.source?.message.isNullOrBlank()) OnPicture {
                Text(row.text, Modifier.heightIn(max = 140.dp).verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
            }
            PictureControls(zoom, pages) {
                val size = original.size
                if (size != null && original.file == null && media.file != null) OriginalDownload(row, accountSlot, size)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PictureControls(zoom: PictureZoom, pages: @Composable () -> Unit, original: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        pages()
        OnPicture {
            Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { zoom.zoomTo(zoom.scale + 1f) }) { Text("放大") }
                TextButton(onClick = zoom::reset) { Text("适合屏幕") }
                Text("${zoom.scale.roundToInt()}×", Modifier.padding(horizontal = 10.dp), style = MaterialTheme.typography.labelLarge)
            }
        }
        original()
    }
}

/** A panel that lets the picture below it show through a little. */
@Composable
internal fun OnPicture(content: @Composable () -> Unit) {
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.9f), content = content)
}

@Composable
private fun OriginalDownload(row: CachedMessage, accountSlot: Int, size: TLRPC.PhotoSize) {
    val name = remember(size) { FileLoader.getAttachFileName(size) }
    var state by rememberTransferState(accountSlot, name) { TransferState(FileLoader.getInstance(accountSlot).isLoadingFile(name)) }
    OnPicture {
        TextButton(enabled = !state.running, onClick = {
            startOriginalPhotoDownload(accountSlot, row)
            state = TransferState(true)
        }) {
            Text(
                when {
                    state.running -> "正在加载原图" + (state.fraction?.let { " ${(it * 100).toInt()}%" } ?: "…")
                    state.error != null -> "原图加载失败，点按重试"
                    else -> "加载原图" + if (size.size > 0) " · ${AndroidUtilities.formatFileSize(size.size.toLong())}" else ""
                }
            )
        }
    }
}

/** Loads a photo, on its own as soon as [start] is true, and says how that is going. */
@Composable
private fun PhotoDownload(row: CachedMessage, accountSlot: Int, start: Boolean, modifier: Modifier) {
    val name = remember(row.id) { (downloadAttachment(row, accountSlot) as? TLRPC.PhotoSize)?.let { FileLoader.getAttachFileName(it) } } ?: return
    var state by rememberTransferState(accountSlot, name) { TransferState(FileLoader.getInstance(accountSlot).isLoadingFile(name)) }
    fun load() {
        startViewerDownload(accountSlot, row)
        state = TransferState(true)
    }
    LaunchedEffect(start, name) { if (start) load() }
    Box(modifier) {
        OnPicture {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state.running) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text("下载中" + state.fraction?.let { " ${(it * 100).toInt()}%" }.orEmpty())
                } else {
                    Text(if (state.error == null) "图片未在本机缓存" else "下载失败")
                    TextButton(onClick = ::load) { Text("在此下载") }
                }
            }
        }
    }
}

@Composable
private fun ZoomablePicture(
    file: File?,
    media: CachedMedia,
    zoom: PictureZoom,
    tapLabel: String,
    onTap: () -> Unit,
    onDismiss: () -> Unit,
    onDismissFractionChange: (Float) -> Unit
) {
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
    var page by remember { mutableStateOf(IntSize.Zero) }
    LaunchedEffect(page, bitmap?.width, bitmap?.height) { if (bitmap != null && page != IntSize.Zero) zoom.fit(page.toSize(), bitmap.width, bitmap.height) }

    var dragged by remember { mutableFloatStateOf(0f) }
    val threshold = with(LocalDensity.current) { 140.dp.toPx() }
    val tap by rememberUpdatedState(onTap)
    val dismiss by rememberUpdatedState(onDismiss)
    DisposableEffect(Unit) { onDispose { onDismissFractionChange(0f) } }
    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { page = it }
            .clipToBounds()
            .pointerInput(zoom) { detectTapGestures(onDoubleTap = zoom::toggle, onTap = { tap() }) }
            .pointerInput(zoom, threshold) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var dismissing = false
                    fun drag(to: Float) {
                        dragged = to
                        onDismissFractionChange((to / (threshold * 1.6f)).coerceIn(0f, 1f))
                    }
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        if (fingers == 0) break
                        val pan = event.calculatePan()
                        if (fingers > 1 || zoom.scale > 1.02f) {
                            if (dismissing) { dismissing = false; drag(0f) }
                            val focus = event.calculateCentroid()
                            if (focus.isSpecified) zoom.zoomTo(zoom.scale * event.calculateZoom(), focus)
                            zoom.move(pan)
                            event.changes.forEach { if (it.pressed) it.consume() }
                        } else {
                            if (pan.y > 4f && pan.y > abs(pan.x) * 1.2f) dismissing = true
                            if (dismissing) {
                                drag((dragged + pan.y).coerceAtLeast(0f))
                                event.changes.forEach { if (it.pressed) it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                    if (dismissing) {
                        val far = dragged >= threshold
                        drag(0f)
                        if (far) dismiss()
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) Image(
            bitmap,
            contentDescription = "全屏本机图片",
            modifier = Modifier
                .fillMaxSize()
                .semantics { onClick(tapLabel) { tap(); true } }
                .graphicsLayer {
                    val shrink = 1f - (dragged / (threshold * 4f)).coerceIn(0f, 0.18f)
                    scaleX = zoom.scale * shrink
                    scaleY = zoom.scale * shrink
                    translationX = zoom.offset.x
                    translationY = zoom.offset.y + dragged
                },
            contentScale = ContentScale.Fit
        ) else if (failed) Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("图片文件已移除或损坏。恢复本机文件后可重试。")
            TextButton(onClick = { attempt++ }) { Text("重新读取图片") }
        } else if (file != null) CircularProgressIndicator()
    }
}
