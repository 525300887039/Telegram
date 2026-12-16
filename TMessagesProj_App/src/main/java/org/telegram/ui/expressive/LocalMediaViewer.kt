package org.telegram.ui.expressive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.telegram.messenger.FileLoader
import org.telegram.messenger.NotificationCenter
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
    var dismissFraction by remember { mutableFloatStateOf(0f) }
    var controls by rememberSaveable { mutableStateOf(true) }
    var barHeight by remember { mutableStateOf(72.dp) }
    val loaded = rememberNotificationRevision(accountSlot, NotificationCenter.fileLoaded)
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = if (forceSecure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit)) {
        val density = LocalDensity.current
        Surface(
            Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.surface.copy(alpha = (1f - dismissFraction * 0.55f).coerceIn(0.45f, 1f))
        ) {
            Box(Modifier.fillMaxSize().systemBarsPadding()) {
                if (items.isEmpty()) Text("消息已移除，请返回聊天。", Modifier.padding(top = barHeight).padding(14.dp)) else HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    key = { items[it].id },
                    pageSpacing = 12.dp
                ) { page ->
                    val item = items[page]
                    val inView = page == pagerState.currentPage
                    val pages: @Composable () -> Unit = {
                        if (items.size > 1) ViewerPages(page, items.size) { scope.launch { pagerState.animateScrollToPage(it) } }
                    }
                    // The dialog has its own view tree; playback must observe the original host's pause.
                    CompositionLocalProvider(LocalLifecycleOwner provides hostOwner, LocalChatMediaActive provides (active && inView)) {
                        key(accountSlot, item.source?.dialog_id, item.id) {
                            if (item.media?.fillsPage == true) Box(Modifier.fillMaxSize()) {
                                PicturePage(
                                    row = item, accountSlot = accountSlot, current = inView, controls = controls, loaded = loaded,
                                    onToggleControls = { controls = !controls }, onDismiss = onClose, onDismissFractionChange = { dismissFraction = it }, pages = pages
                                )
                                // What is timed keeps counting also while the controls are hidden.
                                if (item.secretMediaTtlSeconds > 0) Column(Modifier.padding(top = barHeight).padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SecretMediaNotice(item, accountSlot, inView, onClose)
                                }
                            } else Column(Modifier.fillMaxSize().padding(start = 14.dp, top = barHeight, end = 14.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                MediaPage(item, accountSlot, active && inView, inView, forceSecure, export, onClose, Modifier.weight(1f))
                                pages()
                            }
                        }
                    }
                }
                if (controls || row?.media?.fillsPage != true) Column(
                    Modifier.align(Alignment.TopCenter).onSizeChanged { barHeight = with(density) { it.height.toDp() } }.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ViewerBar(row, export, onClose)
                    export.outcome?.let { text ->
                        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                            Text(text, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                        }
                    }
                }
            }
        }
    }
}

/** The page is the picture, with everything else on top of it. Pictures sent as files have to be here for that. */
private val CachedMedia.fillsPage: Boolean
    get() = kind == MediaKind.Photo || (kind == MediaKind.Document && file != null && image == file) ||
        (isSticker && !isAnimatedSticker && !isVideoSticker && (file ?: image) != null)

@Composable
private fun ViewerBar(row: CachedMessage?, export: ViewerExport, onClose: () -> Unit) {
    val narrow = LocalConfiguration.current.screenWidthDp < 480
    OnPicture {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Column(Modifier.weight(1f)) {
                Text(row?.media?.title.orEmpty(), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val detail = row?.media?.detail.orEmpty()
                if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (row != null && export.offers(row)) {
                if (export.open != null) TextButton(onClick = { export.open(row) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) { Text("外部打开") }
                if (export.save != null) TextButton(enabled = export.saving == null, onClick = { export.save(row) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
                    Text(if (export.saving != null) "保存中…" else "保存")
                }
            }
            if (narrow) IconButton(onClick = onClose) { Icon(ExpressiveIcons.Close, contentDescription = "关闭查看器", modifier = Modifier.size(20.dp)) }
            else FilledTonalButton(onClick = onClose, shape = RoundedCornerShape(16.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                Icon(ExpressiveIcons.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("关闭查看器")
            }
        }
    }
}

@Composable
private fun ViewerPages(page: Int, count: Int, onGo: (Int) -> Unit) = OnPicture {
    Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { onGo(page - 1) }, enabled = page > 0) { Text("上一项") }
        Text("${page + 1} / $count", style = MaterialTheme.typography.labelLarge)
        TextButton(onClick = { onGo(page + 1) }, enabled = page < count - 1) { Text("下一项") }
    }
}

/** A page with a video, a sticker, something to listen to, or a file. */
@Composable
private fun MediaPage(
    row: CachedMessage,
    accountSlot: Int,
    active: Boolean,
    inView: Boolean,
    forceSecure: Boolean,
    export: ViewerExport,
    onClose: () -> Unit,
    modifier: Modifier
) {
    val media = checkNotNull(row.media)
    val file = media.file
    val messageVideo = media.kind == MediaKind.Video && row.source != null && media.secretTtlSeconds == 0
    var paused by remember { mutableStateOf(false) }
    RoomyPage(
        // A video has its controls below it.
        least = when {
            messageVideo || (media.kind == MediaKind.Video && file != null) -> 300.dp
            file != null && (media.isGif || media.isSticker) -> 200.dp
            else -> null
        },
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
                file != null && media.isGif -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val ratio = if (media.width > 0 && media.height > 0) media.width.toFloat() / media.height else 1.4f
                    AnimatedVideoFrameView(
                        file, accountSlot, active && !paused, preserveNativeSize = false, maxSidePx = 1280, fallbackImage = media.image, contentDescription = media.title,
                        modifier = Modifier.aspectRatio(ratio.coerceIn(0.3f, 4f)).clip(RoundedCornerShape(18.dp)).clickable { paused = !paused }
                    )
                }
                messageVideo -> ExpressiveExoVideo(accountSlot, row, active, Modifier.fillMaxSize(), forceSecure)
                file != null && media.kind == MediaKind.Video -> LocalPlayback(file, video = true, modifier = Modifier.fillMaxSize())
                file != null && (media.kind == MediaKind.Voice || media.kind == MediaKind.Audio) -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    LocalPlayback(file, waveform = media.waveform, isVoice = media.kind == MediaKind.Voice)
                }
                else -> ViewerFile(row, accountSlot, media, export)
            }
        },
        caption = {
            if (file != null && media.isGif) Text(
                if (paused) "GIF 已暂停 · 点击画面恢复循环" else "GIF 循环播放中 · 点击画面暂停",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!row.source?.message.isNullOrBlank()) Text(row.text, style = MaterialTheme.typography.bodyLarge)
        }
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

/** A file-only player shared by audio cards and the viewer. It never marks media as listened. */
@Composable
internal fun LocalPlayback(
    file: File,
    video: Boolean = false,
    waveform: ByteArray? = null,
    isVoice: Boolean = false,
    /** Of a video: it takes the height that its controls leave free. */
    modifier: Modifier = Modifier
) {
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
    var holder by remember(file) { mutableStateOf<SurfaceHolder?>(null) }
    var ratio by remember(file) { mutableFloatStateOf(16f / 9f) }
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
    @Composable fun Controls() {
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (!video) {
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
    } else if (prepared) {
        Slider(progress.toFloat().coerceIn(0f, duration.coerceAtLeast(1).toFloat()), { progress = it.toInt(); player?.seekTo(progress) },
            valueRange = 0f..duration.coerceAtLeast(1).toFloat(), modifier = Modifier.semantics { contentDescription = "播放进度" })
        Text("${playbackTime(progress)} / ${playbackTime(duration)}", style = MaterialTheme.typography.labelSmall)
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(enabled = active && !preparing && (!video || holder != null), shape = RoundedCornerShape(16.dp), onClick = {
            if (playing) { pause(); audio.abandonAudioFocus(focus) }
            else if (prepared) play()
            else {
                release(); error = null
                try {
                    check(file.isFile && file.length() > 0)
                    val created = MediaPlayer(); player = created; preparing = true
                    created.setAudioStreamType(AudioManager.STREAM_MUSIC)
                    if (video) created.setDisplay(holder)
                    created.setOnVideoSizeChangedListener { _, w, h -> if (w > 0 && h > 0) ratio = (w.toFloat() / h).coerceIn(.3f, 4f) }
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
            Text(if (preparing) "准备播放…" else if (error != null) "重试播放" else if (playing) "暂停播放" else if (prepared) "继续播放" else if (video) "播放本机视频" else "播放本机音频")
        }
        if (!video && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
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
    if (!video) Controls() else Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            AndroidView(factory = { SurfaceView(it).apply {
                this.holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(surface: SurfaceHolder) { holder = surface; player?.setDisplay(surface) }
                    override fun surfaceChanged(surface: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
                    override fun surfaceDestroyed(surface: SurfaceHolder) { pause(); player?.setDisplay(null); holder = null; audio.abandonAudioFocus(focus) }
                })
            } }, update = { it.keepScreenOn = playing }, modifier = Modifier.aspectRatio(ratio).semantics { contentDescription = "本机视频画面" })
        }
        Controls()
    }
}

private fun playbackTime(ms: Int): String = String.format(Locale.ROOT, "%d:%02d", ms / 60000, ms / 1000 % 60)

/** P1-8: whether opening this media must consume (destroy) it afterwards. */
internal fun shouldConsumeSecretMedia(ttlSeconds: Int, outgoing: Boolean, repeatViewOnceEnabled: Boolean): Boolean =
    ttlSeconds > 0 && !outgoing && !repeatViewOnceEnabled

/** Says that a file is timed or can be seen only once, and counts down while it is in view. */
@Composable
private fun SecretMediaNotice(row: CachedMessage, accountSlot: Int, inView: Boolean, onExpired: () -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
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
