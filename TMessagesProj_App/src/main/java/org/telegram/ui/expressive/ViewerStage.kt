package org.telegram.ui.expressive

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLoader
import org.telegram.tgnet.TLRPC
import kotlin.math.abs

/** What the pages of the viewer have in common. */
@Stable
internal class ViewerState(val close: () -> Unit = {}) {
    /** Whether anything shows besides the picture or the video itself. */
    var controls by mutableStateOf(true)

    var menuOpen by mutableStateOf(false)

    /** What only the page in view can do. The menu has it. */
    var offer by mutableStateOf<PageOffer?>(null)

    /** How far the page has been dragged down, from 0 to 1. Far enough, and the viewer closes. */
    var dismissal by mutableFloatStateOf(0f)

    // How videos play stays the same from one to the next.
    var muted by mutableStateOf(false)
    var speed by mutableFloatStateOf(1f)
    var landscape by mutableStateOf(false)
}

internal class PageOffer(val label: String, val run: () -> Unit)

/** Puts something into the menu of the viewer, for as long as this is called. */
@Composable
internal fun OfferInMenu(viewer: ViewerState, label: String, run: () -> Unit) {
    val latest by rememberUpdatedState(run)
    DisposableEffect(viewer, label) {
        val offer = PageOffer(label) { latest() }
        viewer.offer = offer
        onDispose { if (viewer.offer === offer) viewer.offer = null }
    }
}

/** Where the bars of the system and a cutout are. Bars that are hidden count as well, so nothing moves when they go. */
internal val viewerInsets: WindowInsets
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    get() = WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)

/** What was written with a picture. */
internal val CachedMessage.caption: String? get() = text.takeIf { !source?.message.isNullOrBlank() }

/**
 * A page that is a picture, a video or a GIF. Two fingers or a double tap bring it closer, a drag down closes the viewer, and a tap shows
 * or hides whatever is on top of it.
 */
@Composable
internal fun ViewerStage(
    viewer: ViewerState,
    /** What a screen reader calls it. Null while there is nothing to see. */
    label: String?,
    /** The shape of what is shown, or 0 while that is not known. */
    width: Int,
    height: Int,
    /** What it is doing, if it does anything. */
    state: String? = null,
    /** Optional override for double-tap (receives tap offset and stage size). Defaults to zoom toggle. */
    onDoubleTap: ((Offset, IntSize) -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val zoom = remember { PictureZoom() }
    var page by remember { mutableStateOf(IntSize.Zero) }
    LaunchedEffect(page, width, height) { if (page != IntSize.Zero) zoom.fit(page.toSize(), width, height) }
    var dragged by remember { mutableFloatStateOf(0f) }
    val threshold = with(LocalDensity.current) { 140.dp.toPx() }
    val latestOnDoubleTap by rememberUpdatedState(onDoubleTap)
    fun tap() { viewer.controls = !viewer.controls }
    DisposableEffect(viewer) { onDispose { viewer.dismissal = 0f } }
    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { page = it }
            .clipToBounds()
            .pointerInput(zoom, viewer) {
                detectTapGestures(
                    onDoubleTap = { offset ->
                        val custom = latestOnDoubleTap
                        if (custom != null) custom(offset, page) else zoom.toggle(offset)
                    },
                    onTap = { tap() }
                )
            }
            .pointerInput(zoom, viewer, threshold) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var dismissing = false
                    fun drag(to: Float) {
                        dragged = to
                        viewer.dismissal = (to / (threshold * 1.6f)).coerceIn(0f, 1f)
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
                        if (far) viewer.close()
                    }
                }
            }
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .semantics {
                    if (label != null) {
                        contentDescription = label
                        if (state != null) stateDescription = state
                        onClick(if (viewer.controls) "隐藏工具栏" else "显示工具栏") { tap(); true }
                        // The gestures for these are not to be had with a screen reader.
                        customActions = listOf(
                            CustomAccessibilityAction("放大") { zoom.zoomTo(zoom.scale + 1f); true },
                            CustomAccessibilityAction("适合屏幕") { zoom.reset(); true }
                        )
                    }
                }
                .graphicsLayer {
                    val shrink = 1f - (dragged / (threshold * 4f)).coerceIn(0f, 0.18f)
                    scaleX = zoom.scale * shrink
                    scaleY = zoom.scale * shrink
                    translationX = zoom.offset.x
                    translationY = zoom.offset.y + dragged
                },
            contentAlignment = Alignment.Center,
            content = content
        )
    }
}

/** White has to be readable on it whatever the picture is, and a screenshot is mostly white. */
private val FOOTER_SHADE = Brush.verticalGradient(0f to Color.Transparent, 0.3f to Color.Black.copy(alpha = 0.6f), 1f to Color.Black.copy(alpha = 0.8f))

/** At the bottom of a page, on top of the picture: its caption, and below that what the page needs besides. */
@Composable
internal fun BoxScope.ViewerFooter(viewer: ViewerState, caption: String?, more: (@Composable () -> Unit)? = null) {
    if (caption == null && more == null) return
    AnimatedVisibility(viewer.controls, Modifier.align(Alignment.BottomCenter), enter = fadeIn(), exit = fadeOut()) {
        Column(
            Modifier
                .fillMaxWidth()
                .graphicsLayer { alpha = 1f - viewer.dismissal }
                .background(FOOTER_SHADE)
                .windowInsetsPadding(viewerInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                .padding(start = 20.dp, top = 36.dp, end = 20.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (caption != null) Text(caption, Modifier.heightIn(max = 120.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyMedium)
            more?.invoke()
        }
    }
}

/** A panel that lets the picture below it show through a little. */
@Composable
internal fun OnPicture(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(modifier, shape = RoundedCornerShape(18.dp), color = Color.Black.copy(alpha = 0.6f), contentColor = Color.White, content = content)
}

/** What a video or a GIF looks like until it moves. Of a timed one nothing shows before it is opened. */
@Composable
internal fun MediaPoster(media: CachedMedia, modifier: Modifier) {
    if (media.secretTtlSeconds > 0) return
    val picture = rememberPicture(media.image, media.imageStamp, 1024).bitmap ?: rememberInlinePreview(media.preview) ?: return
    Image(picture, contentDescription = null, modifier = modifier, contentScale = ContentScale.Fit)
}

/** Loads the file of a page, on its own as soon as [start] is true, and says how that is going. */
@Composable
internal fun PageDownload(row: CachedMessage, accountSlot: Int, missing: String, start: Boolean, modifier: Modifier) {
    val attachment = remember(row.id) { downloadAttachment(row, accountSlot) }
    if (attachment == null) {
        OnPicture(modifier) { Text(missing, Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) }
        return
    }
    val name = remember(attachment) { FileLoader.getAttachFileName(attachment) }
    var state by rememberTransferState(accountSlot, name) { TransferState(FileLoader.getInstance(accountSlot).isLoadingFile(name)) }
    fun load() {
        startViewerDownload(accountSlot, row)
        state = TransferState(true)
    }
    LaunchedEffect(start, name) { if (start) load() }
    OnPicture(modifier) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.running) {
                CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
                Text("下载中" + state.fraction?.let { " ${(it * 100).toInt()}%" }.orEmpty())
            } else {
                Text(if (state.error == null) missing else "下载失败")
                val bytes = (attachment as? TLRPC.Document)?.size ?: 0L
                TextButton(onClick = ::load) { Text("在此下载" + if (bytes > 0) " · ${AndroidUtilities.formatFileSize(bytes)}" else "") }
            }
        }
    }
}
