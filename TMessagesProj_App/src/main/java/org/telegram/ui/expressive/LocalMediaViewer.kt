package org.telegram.ui.expressive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLoader
import org.telegram.messenger.SharedConfig
import java.io.File
import java.util.Locale

internal val LocalChatMediaActive = staticCompositionLocalOf { true }

/** False while a full-screen call covers the chat, which goes on underneath but cannot be read there. */
internal val LocalChatInView = compositionLocalOf { true }

private val VIEWER_KINDS = setOf(MediaKind.Photo, MediaKind.Video, MediaKind.Voice, MediaKind.Audio, MediaKind.Document, MediaKind.Gif, MediaKind.Sticker)
/** What is picked, and paged through, together. */
internal val GALLERY_KINDS = setOf(MediaKind.Photo, MediaKind.Video, MediaKind.Gif)

/**
 * P2-B3: photos / videos / GIFs page through every loaded visual item of the chat (not only the album);
 * other kinds keep the album-only behaviour.
 */
internal fun viewerItems(messages: List<CachedMessage>, selected: Int): List<CachedMessage> {
    val row = messages.firstOrNull { it.id == selected } ?: return emptyList()
    val group = row.source?.grouped_id ?: 0
    val pool = when {
        row.media?.kind in GALLERY_KINDS && row.media?.secretTtlSeconds == 0 ->
            messages.filter { (it.media?.kind in GALLERY_KINDS && it.media?.secretTtlSeconds == 0) || it.id == row.id }
        group == 0L -> listOf(row)
        else -> messages.filter { it.source?.grouped_id == group }
    }
    return pool.filter { it.media?.kind in VIEWER_KINDS }
        .distinctBy { it.id }
        .sortedWith(compareBy<CachedMessage> { it.date }.thenBy { it.id })
}

/** Where in its album a message is. Of all the others only those are known that the chat has loaded, so there is no number for them. */
internal fun albumPlace(items: List<CachedMessage>, row: CachedMessage?): String? {
    val group = row?.source?.grouped_id ?: 0L
    if (row == null || group == 0L) return null
    val album = items.filter { it.source?.grouped_id == group }
    return if (album.size < 2) null else "${album.indexOfFirst { it.id == row.id } + 1} / ${album.size}"
}

/** Hands the file of a page to another app, or saves a copy of it where other apps find it. */
@Stable
private class ViewerExport(private val scope: CoroutineScope) {
    var allowed: (CachedMessage) -> Boolean = { false }
    var open: (suspend (CachedMessage) -> Unit)? = null
    var save: (suspend (CachedMessage) -> Result<String>)? = null

    /** The message whose file is being saved. */
    var saving by mutableStateOf<Int?>(null)
        private set

    /** How the last attempt ended. */
    var outcome by mutableStateOf<String?>(null)

    fun offers(row: CachedMessage) = row.media?.file != null && allowed(row)

    fun open(row: CachedMessage) {
        val open = open ?: return
        scope.launch { runCatching { open(row) }.onFailure { outcome = it.message ?: "无法使用系统应用打开" } }
    }

    fun save(row: CachedMessage) {
        val save = save ?: return
        if (saving != null) return
        saving = row.id
        scope.launch {
            try { outcome = save(row).getOrElse { it.message ?: "保存失败" } } finally { saving = null }
        }
    }
}

@Composable internal fun LocalMediaViewer(
    messages: List<CachedMessage>,
    selected: Int,
    protectedChat: Boolean = false,
    accountSlot: Int = 0,
    canExport: (CachedMessage) -> Boolean = { true },
    onOpenExternal: (suspend (CachedMessage) -> Unit)? = null,
    onSaveToLocal: (suspend (CachedMessage) -> Result<String>)? = null,
    onShown: (CachedMessage) -> Unit = {},
    onClose: () -> Unit
) {
    val items = remember(messages, selected) { viewerItems(messages, selected) }
    val active = LocalChatMediaActive.current
    val hostOwner = LocalLifecycleOwner.current
    // What plays is paused when the app is left, and the page is still there afterwards. Only what is timed does not stay open.
    val timed = items.any { it.secretMediaTtlSeconds > 0 }
    LaunchedEffect(active, timed) { if (!active && timed) onClose() }
    val scope = rememberCoroutineScope()
    var current by rememberSaveable(selected) { mutableIntStateOf(selected) }
    val pagerState = rememberPagerState(initialPage = items.indexOfFirst { it.id == selected }.coerceAtLeast(0)) { items.size }
    // By its key: older and newer items join the list while the page stays the same.
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.layoutInfo.visiblePagesInfo.firstOrNull { it.index == pagerState.currentPage }?.key as? Int }
            .collect { id -> if (id != null) current = id }
    }
    val row = items.firstOrNull { it.id == current }
    val latestOnShown by rememberUpdatedState(onShown)
    LaunchedEffect(row?.id) { row?.let { latestOnShown(it) } }
    val export = remember(scope) { ViewerExport(scope) }
    export.allowed = canExport
    export.open = onOpenExternal
    export.save = onSaveToLocal
    LaunchedEffect(current) { export.outcome = null }
    val forceSecure = !SharedConfig.disableFlagSecureEnabled &&
        (protectedChat || items.any { it.source?.noforwards == true || it.secretMediaTtlSeconds > 0 })
    val latestOnClose by rememberUpdatedState(onClose)
    val viewer = remember { ViewerState { latestOnClose() } }
    var barHeight by remember { mutableStateOf(72.dp) }
    val onPicture = row?.media?.fillsPage == true
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
        securePolicy = if (forceSecure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit)) {
        val density = LocalDensity.current
        // On top of a picture everything is light on dark, whatever the app looks like.
        MaterialTheme(colorScheme = if (onPicture) ExpressiveDarkColors else MaterialTheme.colorScheme) {
            ViewerWindow(viewer, onPicture)
            val background = if (onPicture) Color.Black else MaterialTheme.colorScheme.surface
            CompositionLocalProvider(LocalContentColor provides if (onPicture) Color.White else MaterialTheme.colorScheme.onSurface) {
                Box(Modifier.fillMaxSize().drawBehind { drawRect(background, alpha = 1f - viewer.dismissal * 0.55f) }) {
                    if (items.isEmpty()) Text("消息已移除，请返回聊天。", Modifier.padding(top = barHeight).padding(14.dp)) else HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize(),
                        key = { items[it].id },
                        pageSpacing = 12.dp
                    ) { page ->
                        val item = items[page]
                        val inView = item.id == current
                        // The dialog has its own view tree; playback must observe the original host's pause.
                        CompositionLocalProvider(LocalLifecycleOwner provides hostOwner, LocalChatMediaActive provides (active && inView)) {
                            key(accountSlot, item.source?.dialog_id, item.id) {
                                ViewerPage(item, accountSlot, active, inView, page == pagerState.settledPage, viewer, export, barHeight)
                            }
                        }
                    }
                    AnimatedVisibility(viewer.controls || !onPicture, enter = fadeIn(), exit = fadeOut()) {
                        ViewerBar(row, albumPlace(items, row), viewer, export, Modifier.onSizeChanged { barHeight = with(density) { it.height.toDp() } })
                    }
                    export.outcome?.let { ViewerNote(it, Modifier.align(Alignment.TopCenter).padding(top = barHeight)) { export.outcome = null } }
                }
            }
        }
    }
}

/** The page is the picture or the video, with everything else on top of it. Pictures sent as files have to be here for that. */
private val CachedMedia.fillsPage: Boolean
    get() = kind == MediaKind.Photo || kind == MediaKind.Video || isGif || (kind == MediaKind.Document && file != null && image == file) ||
        (isSticker && !isAnimatedSticker && !isVideoSticker && (file ?: image) != null)

/** A picture has the whole screen. The bars of the system are on top of it, and go away together with the controls. */
@Composable
private fun ViewerWindow(viewer: ViewerState, onPicture: Boolean) {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window ?: return
    LaunchedEffect(window) {
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.Transparent.toArgb()
        @Suppress("DEPRECATION")
        window.navigationBarColor = (if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) Color.Black else Color.Transparent).toArgb()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }
    val darkIcons = !onPicture && MaterialTheme.colorScheme.surface.luminance() > 0.5f
    val bars = viewer.controls || !onPicture
    // Where a swipe from the edge means "back", the thin bar at the bottom stays: without it the first swipe would only fetch the bars.
    // Buttons of the system or a cutout can be at a side as well, and nobody swipes there.
    val edges = WindowInsets.systemGestures.exclude(viewerInsets)
    val swipes = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && LocalDensity.current.let { density ->
        val direction = LocalLayoutDirection.current
        edges.getLeft(density, direction) > 0 || edges.getRight(density, direction) > 0
    }
    LaunchedEffect(window, darkIcons, bars, swipes) {
        val system = WindowCompat.getInsetsController(window, view)
        system.isAppearanceLightStatusBars = darkIcons
        system.isAppearanceLightNavigationBars = darkIcons
        system.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (bars || swipes) system.show(WindowInsetsCompat.Type.systemBars())
        if (!bars) system.hide(if (swipes) WindowInsetsCompat.Type.statusBars() else WindowInsetsCompat.Type.systemBars())
    }
    // The buttons of the system are white on a picture, and have to be seen on a white one too. Behind the thin bar the system puts nothing.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) LaunchedEffect(window, onPicture) { window.isNavigationBarContrastEnforced = onPicture }
    if (viewer.landscape) {
        val activity = AndroidUtilities.findActivity(LocalContext.current)
        DisposableEffect(activity) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            onDispose { activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
        }
    }
}

private val BAR_SHADE = Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.7f), 0.75f to Color.Black.copy(alpha = 0.55f), 1f to Color.Transparent)

/** A way out, and what can be done with the page. A file says what it is; a picture shows that itself. */
@Composable
private fun ViewerBar(row: CachedMessage?, place: String?, viewer: ViewerState, export: ViewerExport, modifier: Modifier) {
    val media = row?.media
    val onPicture = media?.fillsPage == true
    @Composable fun number() { if (place != null) Text(place, Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelLarge) }
    Row(
        modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = 1f - viewer.dismissal }
            .then(if (onPicture) Modifier.background(BAR_SHADE) else Modifier)
            .windowInsetsPadding(viewerInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
            .padding(start = 4.dp, top = 4.dp, end = 4.dp, bottom = if (onPicture) 20.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = viewer.close) { Icon(ExpressiveIcons.Close, contentDescription = "关闭查看器") }
        if (onPicture) {
            number()
            Spacer(Modifier.weight(1f))
        } else {
            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(media?.title.orEmpty(), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val detail = media?.detail.orEmpty()
                if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            number()
        }
        // The page of a file that nothing here can show has buttons of its own.
        if (row != null && (onPicture || media?.kind != MediaKind.Document)) {
            if (export.save != null && export.offers(row)) IconButton(enabled = export.saving == null, onClick = { export.save(row) }) {
                if (export.saving == null) Icon(ExpressiveIcons.Download, contentDescription = "保存到本地")
                else CircularProgressIndicator(Modifier.size(20.dp).semantics { contentDescription = "保存中…" }, color = LocalContentColor.current, strokeWidth = 2.dp)
            }
            ViewerMenu(row, viewer, export)
        }
    }
}

/** What is needed less often. Without anything to offer there is no menu. */
@Composable
private fun ViewerMenu(row: CachedMessage, viewer: ViewerState, export: ViewerExport) {
    val media = row.media ?: return
    val video = media.kind == MediaKind.Video
    val offer = viewer.offer
    val external = export.open != null && export.offers(row)
    if (!video && offer == null && !external) return
    val screen = LocalConfiguration.current
    // A tablet is large enough either way, and its system does not let an app turn it.
    val turns = video && screen.smallestScreenWidthDp < 600 && (viewer.landscape || (media.width > media.height && screen.screenHeightDp > screen.screenWidthDp))
    DisposableEffect(row.id) { onDispose { viewer.menuOpen = false } }
    Box {
        IconButton(onClick = { viewer.menuOpen = true }) { Icon(ExpressiveIcons.MoreVert, contentDescription = "更多") }
        DropdownMenu(expanded = viewer.menuOpen, onDismissRequest = { viewer.menuOpen = false }) {
            @Composable fun choice(label: String, run: () -> Unit) = DropdownMenuItem(text = { Text(label) }, onClick = { viewer.menuOpen = false; run() })
            if (video) {
                // Stays open: the speed wanted can be a few taps away.
                DropdownMenuItem(text = { Text("播放速度 ${formatPlaybackSpeed(viewer.speed)}") }, onClick = { viewer.speed = nextPlaybackSpeed(viewer.speed) })
                choice(if (viewer.muted) "取消静音" else "静音") { viewer.muted = !viewer.muted }
                if (turns) choice(if (viewer.landscape) "恢复竖屏" else "横屏观看") { viewer.landscape = !viewer.landscape }
            }
            if (offer != null) choice(offer.label, offer.run)
            if (external) choice("用其他应用打开") { export.open(row) }
            if (media.fillsPage && media.detail.isNotBlank()) {
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                Column(Modifier.widthIn(max = 280.dp).padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Text(media.title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(media.detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** How saving or opening a file went, for as long as it takes to read. */
@Composable
private fun ViewerNote(text: String, modifier: Modifier, onRead: () -> Unit) {
    ReadingTime(text, onRead)
    Surface(modifier.padding(horizontal = 16.dp), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
        Text(text, Modifier.padding(horizontal = 14.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ViewerPage(
    row: CachedMessage, accountSlot: Int, active: Boolean, inView: Boolean, settled: Boolean, viewer: ViewerState, export: ViewerExport, barHeight: Dp
) {
    val media = row.media ?: return
    if (!media.fillsPage) {
        val sides = viewerInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
        MediaPage(row, accountSlot, active && inView, inView, export, viewer.close, Modifier.fillMaxSize().padding(top = barHeight).windowInsetsPadding(sides).padding(horizontal = 14.dp, vertical = 10.dp))
        return
    }
    Box(Modifier.fillMaxSize()) {
        when {
            media.kind == MediaKind.Video -> ExpressiveExoVideo(accountSlot, row, active, viewer = viewer, inView = inView, settled = settled)
            media.isGif -> GifPage(row, accountSlot, active, viewer, inView)
            else -> PicturePage(row, accountSlot, viewer, inView)
        }
        // What is timed keeps counting also while the controls are hidden.
        if (row.secretMediaTtlSeconds > 0) Column(
            Modifier.fillMaxWidth().padding(top = barHeight).padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally
        ) { SecretMediaNotice(row, accountSlot, inView, viewer.close) }
    }
}

/** A page with a sticker, something to listen to, or a file. */
@Composable
private fun MediaPage(
    row: CachedMessage,
    accountSlot: Int,
    active: Boolean,
    inView: Boolean,
    export: ViewerExport,
    onClose: () -> Unit,
    modifier: Modifier
) {
    val media = checkNotNull(row.media)
    val file = media.file
    RoomyPage(
        least = if (file != null && media.isSticker) 200.dp else null,
        modifier = modifier,
        head = { if (row.secretMediaTtlSeconds > 0) SecretMediaNotice(row, accountSlot, inView, onClose) },
        media = {
            when {
                file != null && media.isAnimatedSticker -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    AnimatedLottieStickerView(file, active, sizePx = 420, fallbackImage = media.image, fallbackEmoji = media.stickerEmoji, modifier = Modifier.sizeIn(maxWidth = 280.dp, maxHeight = 280.dp).aspectRatio(1f))
                }
                file != null && media.isVideoSticker -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    AnimatedVideoFrameView(file, accountSlot, active, preserveNativeSize = true, fallbackImage = media.image, contentDescription = media.title, modifier = Modifier.sizeIn(maxWidth = 280.dp, maxHeight = 280.dp).aspectRatio(1f))
                }
                file != null && (media.kind == MediaKind.Voice || media.kind == MediaKind.Audio) -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    LocalPlayback(file, waveform = media.waveform, isVoice = media.kind == MediaKind.Voice)
                }
                else -> ViewerFile(row, accountSlot, media, export)
            }
        },
        caption = { row.caption?.let { Text(it, style = MaterialTheme.typography.bodyLarge) } }
    )
}

/**
 * A page from top to bottom. The [media] gets the height that the rest leaves free, but no less than [least]: then the page scrolls.
 * Of a long [caption] only the beginning is allowed for. Without [least], the media is as tall as it wants to be.
 */
@Composable
private fun RoomyPage(least: Dp?, modifier: Modifier, head: @Composable () -> Unit, media: @Composable () -> Unit, caption: @Composable () -> Unit) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val page = constraints.maxHeight
        Layout(contents = listOf(head, media, caption), modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { (above, middle, below), limits ->
            val free = limits.copy(minHeight = 0, maxHeight = Constraints.Infinity)
            val gap = 10.dp.roundToPx()
            val top = above.map { it.measure(free) }
            val bottom = below.map { it.measure(free) }
            val taken = top.sumOf { it.height + gap } + minOf(bottom.sumOf { it.height + gap }, 64.dp.roundToPx())
            val center = middle.map { it.measure(if (least == null) free else Constraints.fixed(limits.maxWidth, maxOf(page - taken, least.roundToPx()))) }
            val all = top + center + bottom
            layout(limits.maxWidth, maxOf(limits.minHeight, all.sumOf { it.height + gap } - gap)) {
                var y = 0
                all.forEach { it.place(0, y); y += it.height + gap }
            }
        }
    }
}

/** A file that nothing here can show: what it looks like, if that is known, and what can be done with it. */
@Composable
private fun ViewerFile(row: CachedMessage, accountSlot: Int, media: CachedMedia, export: ViewerExport) {
    val thumb = rememberPicture(media.image, media.imageStamp, 512).bitmap ?: rememberInlinePreview(media.preview)
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (thumb != null && media.secretTtlSeconds == 0) Image(
                thumb, contentDescription = media.title, modifier = Modifier.pictureBounds(pictureRatio(thumb.width, thumb.height) ?: 1f, 200.dp).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.Crop
            )
            if (media.file == null) {
                Text("文件未在本机缓存。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                ViewerFileDownload(row, accountSlot)
            } else {
                Text("此文件暂不支持内置预览。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (export.offers(row)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (export.open != null) FilledTonalButton(onClick = { export.open(row) }, shape = RoundedCornerShape(14.dp)) { Text("用系统应用打开") }
                    if (export.save != null) OutlinedButton(enabled = export.saving == null, onClick = { export.save(row) }, shape = RoundedCornerShape(14.dp)) {
                        Text(if (export.saving != null) "保存中…" else "保存到本地")
                    }
                }
            }
        }
    }
}

/** Loads the file of a page when asked to, and says how that is going. */
@Composable
internal fun ViewerFileDownload(row: CachedMessage, accountSlot: Int) {
    val name = remember(row.id) { downloadAttachment(row, accountSlot)?.let { FileLoader.getAttachFileName(it) } } ?: return
    var state by rememberTransferState(accountSlot, name) { TransferState(FileLoader.getInstance(accountSlot).isLoadingFile(name)) }
    if (state.error != null) Text("下载失败。", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    if (state.running) {
        val fraction = state.fraction
        if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else LinearProgressIndicator({ fraction }, Modifier.fillMaxWidth())
        Text("下载中" + fraction?.let { " ${(it * 100).toInt()}%" }.orEmpty(), style = MaterialTheme.typography.labelMedium)
    } else FilledTonalButton(onClick = { startViewerDownload(accountSlot, row); state = TransferState(true) }) { Text("在此下载") }
}

/** Decodes Telegram's 5-bit packed voice waveform bytes into normalized [0.15f..1f] bar heights. */
internal fun decodeTelegramWaveform(raw: ByteArray?, seed: Int, barCount: Int = 34): List<Float> {
    if (barCount <= 0) return emptyList()
    if (raw != null && raw.isNotEmpty()) {
        val totalSamples = (raw.size * 8) / 5
        if (totalSamples > 0) {
            val samples = FloatArray(totalSamples)
            for (i in 0 until totalSamples) {
                val bitPos = i * 5
                val byteIdx = bitPos / 8
                val bitOffset = bitPos % 8
                var value = (raw[byteIdx].toInt() and 0xFF) ushr bitOffset
                if (bitOffset > 3 && byteIdx + 1 < raw.size) {
                    value = value or ((raw[byteIdx + 1].toInt() and 0xFF) shl (8 - bitOffset))
                }
                samples[i] = ((value and 0x1F) / 31f).coerceIn(0.15f, 1f)
            }
            return List(barCount) { idx ->
                val start = (idx * totalSamples) / barCount
                val end = (((idx + 1) * totalSamples) / barCount).coerceAtLeast(start + 1).coerceAtMost(totalSamples)
                var maxVal = 0.15f
                for (k in start until end) if (samples[k] > maxVal) maxVal = samples[k]
                maxVal
            }
        }
    }
    var state = seed xor 0x5A3C961F
    return List(barCount) { i ->
        state = state * 1103515245 + 12345
        val rawAmp = ((state ushr 16) and 0x7FFF) / 32767f
        val envelope = 0.35f + 0.65f * kotlin.math.sin((i + 1) * Math.PI / (barCount + 1)).toFloat()
        (0.18f + rawAmp * 0.78f * envelope).coerceIn(0.18f, 1f)
    }
}

/** Calls [pause] when headphones are taken off while something is [playing]: it would go on through the speaker for everybody to hear. */
@Composable
internal fun HeadphonesOffEffect(playing: Boolean, pause: () -> Unit) {
    val context = LocalContext.current
    val latestPause by rememberUpdatedState(pause)
    DisposableEffect(context, playing) {
        val receiver = if (!playing) null else object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) latestPause()
            }
        }
        receiver?.let { context.registerReceiver(it, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)) }
        onDispose { receiver?.let(context::unregisterReceiver) }
    }
}

/** A player for sound from a file, shared by audio cards and the viewer. It never marks media as listened. */
@Composable
internal fun LocalPlayback(file: File, waveform: ByteArray? = null, isVoice: Boolean = false) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val audio = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val active by rememberUpdatedState(LocalChatMediaActive.current)
    var player by remember(file) { mutableStateOf<MediaPlayer?>(null) }
    var prepared by remember(file) { mutableStateOf(false) }
    var playing by remember(file) { mutableStateOf(false) }
    var preparing by remember(file) { mutableStateOf(false) }
    var error by remember(file) { mutableStateOf<String?>(null) }
    var progress by remember(file) { mutableIntStateOf(0) }
    var duration by remember(file) { mutableIntStateOf(0) }
    var speed by remember(file) { mutableFloatStateOf(1f) }
    val bars = remember(file, waveform) { decodeTelegramWaveform(waveform, file.name.hashCode()) }

    fun applySpeed(mp: MediaPlayer?, targetSpeed: Float) {
        if (mp != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val params = mp.playbackParams
                params.speed = targetSpeed
                mp.playbackParams = params
            }
        }
    }
    fun release() { player?.release(); player = null; prepared = false; preparing = false; playing = false }
    fun pause() {
        // A pending prepare callback must not start playback again after a rapid page or lifecycle switch.
        if (preparing) release() else if (prepared) runCatching { player?.pause() }
        playing = false
    }
    val focus = remember(file) { AudioManager.OnAudioFocusChangeListener { if (it < 0) pause() } }
    fun play() {
        if (!active || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter) { pause(); return }
        if (!file.isFile || file.length() == 0L) {
            release(); error = "本机文件已移除，恢复后重试"; audio.abandonAudioFocus(focus); return
        }
        if (audio.requestAudioFocus(focus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            error = "音频被占用，请重试"; return
        }
        runCatching {
            applySpeed(player, speed)
            player?.start()
        }.onSuccess { playing = true; error = null }
            .onFailure { release(); error = "无法播放，请重试"; audio.abandonAudioFocus(focus) }
    }
    DisposableEffect(file, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) { pause(); audio.abandonAudioFocus(focus) } }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); release(); audio.abandonAudioFocus(focus) }
    }
    LaunchedEffect(active) { if (!active) { pause(); audio.abandonAudioFocus(focus) } }
    HeadphonesOffEffect(playing) { pause(); audio.abandonAudioFocus(focus) }
    LaunchedEffect(playing) {
        while (playing) {
            delay(200)
            if (org.telegram.messenger.SharedConfig.appLocked || org.telegram.messenger.SharedConfig.isWaitingForPasscodeEnter) { pause(); audio.abandonAudioFocus(focus) }
            else if (!file.isFile) { release(); error = "本机文件已移除，恢复后重试"; audio.abandonAudioFocus(focus) }
            else progress = runCatching { player?.currentPosition ?: progress }.getOrDefault(progress)
        }
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    val fraction = if (duration > 0) (progress.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
    val activeColor = MaterialTheme.colorScheme.primary
    val inactiveColor = MaterialTheme.colorScheme.outlineVariant
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .semantics { contentDescription = if (isVoice) "语音波形进度" else "音频波形进度" }
                .pointerInput(prepared, duration) {
                    detectTapGestures { tap ->
                        if (prepared && duration > 0 && size.width > 0) {
                            val nextMs = ((tap.x / size.width).coerceIn(0f, 1f) * duration).toInt()
                            progress = nextMs
                            runCatching { player?.seekTo(nextMs) }
                        }
                    }
                }
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val count = bars.size
                if (count == 0) return@Canvas
                val step = size.width / count
                val barW = (step * 0.58f).coerceAtLeast(2.dp.toPx())
                val radius = CornerRadius(barW / 2f, barW / 2f)
                bars.forEachIndexed { idx, amp ->
                    val h = (size.height * amp).coerceAtLeast(4.dp.toPx())
                    val x = idx * step + (step - barW) / 2f
                    val y = (size.height - h) / 2f
                    val played = (idx.toFloat() / count.toFloat()) <= fraction && progress > 0
                    drawRoundRect(
                        color = if (played) activeColor else inactiveColor,
                        topLeft = Offset(x, y),
                        size = Size(barW, h),
                        cornerRadius = radius
                    )
                }
            }
        }
        if (prepared) {
            Text("${playbackTime(progress)} / ${playbackTime(duration)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(enabled = active && !preparing, shape = RoundedCornerShape(16.dp), onClick = {
            if (playing) { pause(); audio.abandonAudioFocus(focus) }
            else if (prepared) play()
            else {
                release(); error = null
                try {
                    check(file.isFile && file.length() > 0)
                    val created = MediaPlayer(); player = created; preparing = true
                    created.setAudioStreamType(AudioManager.STREAM_MUSIC)
                    created.setOnPreparedListener {
                        if (player === it) {
                            preparing = false; prepared = true; duration = it.duration.coerceAtLeast(1)
                            if (progress > 0) it.seekTo(progress.coerceAtMost(duration))
                            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) play()
                        }
                    }
                    created.setOnCompletionListener { playing = false; progress = 0; it.seekTo(0); audio.abandonAudioFocus(focus) }
                    created.setOnErrorListener { _, _, _ -> release(); error = "无法播放，文件可能损坏或格式不受支持"; audio.abandonAudioFocus(focus); true }
                    java.io.FileInputStream(file).use { created.setDataSource(it.fd) }; created.prepareAsync()
                } catch (_: Exception) { release(); error = "无法读取本机文件，恢复后重试"; audio.abandonAudioFocus(focus) }
            }
        }) {
            Icon(if (playing) ExpressiveIcons.Pause else ExpressiveIcons.Play, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (preparing) "准备播放…" else if (error != null) "重试播放" else if (playing) "暂停播放" else if (prepared) "继续播放" else "播放本机音频")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val speedLabel = when {
                speed >= 1.9f -> "2×"
                speed >= 1.4f -> "1.5×"
                else -> "1×"
            }
            OutlinedButton(
                onClick = {
                    val nextSpeed = when {
                        speed < 1.25f -> 1.5f
                        speed < 1.75f -> 2.0f
                        else -> 1.0f
                    }
                    speed = nextSpeed
                    if (playing) applySpeed(player, nextSpeed)
                },
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(speedLabel, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

private fun playbackTime(ms: Int): String = String.format(Locale.ROOT, "%d:%02d", ms / 60000, ms / 1000 % 60)

/** P1-8: whether opening this media must consume (destroy) it afterwards. */
internal fun shouldConsumeSecretMedia(ttlSeconds: Int, outgoing: Boolean, repeatViewOnceEnabled: Boolean): Boolean =
    ttlSeconds > 0 && !outgoing && !repeatViewOnceEnabled

/** Says that a file is timed or can be seen only once, and counts down while it is in view. */
@Composable
private fun SecretMediaNotice(row: CachedMessage, accountSlot: Int, inView: Boolean, onExpired: () -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
        Text(
            when {
                row.secretMediaTtlSeconds == Int.MAX_VALUE && SharedConfig.repeatViewOnceEnabled -> "阅后即焚媒体 · 已开启本地重复查看"
                row.secretMediaTtlSeconds == Int.MAX_VALUE -> "阅后即焚媒体（受防截屏保护）"
                else -> "限时媒体 · ${formatTtlDuration(row.secretMediaTtlSeconds)}"
            },
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer
        )
    }
    if (inView && row.media?.file != null) SecretMediaLifecycle(row, accountSlot, onExpired)
}

/** P1-8: view-once / timed media: visible countdown, then readMessageContents + local file deletion. */
@Composable
private fun SecretMediaLifecycle(row: CachedMessage, accountSlot: Int, onExpired: () -> Unit) {
    val ttl = row.secretMediaTtlSeconds
    val consume = remember(row.id) {
        shouldConsumeSecretMedia(ttl, row.source?.out == true || row.mine, SharedConfig.repeatViewOnceEnabled)
    }
    var remaining by remember(row.id) { mutableIntStateOf(if (ttl == Int.MAX_VALUE) 0 else ttl) }
    if (consume && ttl != Int.MAX_VALUE) {
        LaunchedEffect(row.id) {
            while (remaining > 0) {
                delay(1000)
                remaining--
            }
            onExpired()
        }
        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.errorContainer) {
            Text(
                "剩余 ${remaining}s 后自动销毁",
                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
        }
    } else if (consume) {
        Text("关闭查看器后此媒体将被销毁", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
    }
    val latestRow by rememberUpdatedState(row)
    DisposableEffect(row.id) {
        onDispose { if (consume) consumeSecretMedia(accountSlot, latestRow) }
    }
}

private fun consumeSecretMedia(slot: Int, row: CachedMessage) {
    val src = row.source ?: return
    runCatching {
        org.telegram.messenger.MessagesController.getInstance(slot)
            .markMessageContentAsRead(org.telegram.messenger.MessageObject(slot, src, false, false))
    }
    val file = row.media?.file ?: return
    org.telegram.messenger.Utilities.globalQueue.postRunnable { runCatching { file.delete() } }
}
