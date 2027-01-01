package org.telegram.ui.expressive

import android.content.Context
import android.net.Uri
import android.view.TextureView
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import kotlinx.coroutines.delay
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FileStreamLoadOperation
import org.telegram.messenger.ImageLocation
import org.telegram.messenger.MediaController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.SharedConfig
import org.telegram.messenger.secretmedia.ExtendedDefaultDataSourceFactory
import org.telegram.tgnet.TLRPC
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/** P2-B3: local file first; otherwise a tg:// stream URI when "stream media" is on. */
internal fun resolveVideoPlaybackUri(slot: Int, row: CachedMessage, streamEnabled: Boolean): Uri? {
    row.media?.file?.takeIf { it.isFile && it.length() > 0 }?.let { return Uri.fromFile(it) }
    if (!streamEnabled || (row.media?.secretTtlSeconds ?: 0) > 0) return null // A timed one is loaded first, and gone once it was seen.
    val source = row.source ?: return null
    val doc = (source.media as? TLRPC.TL_messageMediaDocument)?.document ?: return null
    if (source.id <= 0) return null // What comes from a secret chat can only be read as a whole.
    return runCatching { FileStreamLoadOperation.prepareUri(slot, doc, MessageObject(slot, source, false, false)) }.getOrNull()
}

/** P2-B3: lets the viewer download a not-yet-cached item in place. */
internal fun startViewerDownload(slot: Int, row: CachedMessage) {
    val source = row.source ?: return
    val loader = FileLoader.getInstance(slot)
    val parent = resolveFileRefParent(slot, source)
    val cacheType = if (isTtlSecretMedia(source.media)) 1 else 0
    when (val media = source.media) {
        is TLRPC.TL_messageMediaDocument -> loader.loadFile(media.document, parent, FileLoader.PRIORITY_HIGH, cacheType)
        is TLRPC.TL_messageMediaPhoto -> (downloadAttachment(row, slot) as? TLRPC.PhotoSize)?.let { size ->
            loader.loadFile(ImageLocation.getForPhoto(size, media.photo), parent, "jpg", FileLoader.PRIORITY_HIGH, cacheType)
        }
    }
}

internal fun formatVideoTime(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return if (total >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", total / 3600, total / 60 % 60, total % 60)
    else String.format(Locale.ROOT, "%d:%02d", total / 60, total % 60)
}

internal fun canPauseVideo(playWhenReady: Boolean, state: Int): Boolean =
    playWhenReady && (state == Player.STATE_BUFFERING || state == Player.STATE_READY)

internal const val VIDEO_SEEK_STEP_MS = 10_000L

internal fun describeVideoPlaybackError(errorCode: Int, isStream: Boolean, fileMissing: Boolean = false): String = when {
    fileMissing || errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "文件已移除，恢复后重试"
    errorCode == PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> "无法读取视频文件，请检查权限"
    errorCode == PlaybackException.ERROR_CODE_TIMEOUT ||
        errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
        errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
        errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
        errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
        errorCode == PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED ||
        errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
        errorCode in 2000..2999 ->
        if (isStream) "流媒体加载失败，网络不稳定" else "视频读取失败，网络或存储异常"
    errorCode in 3000..5999 -> "暂不支持此视频格式或编码"
    isStream -> "流媒体播放失败，可重试或下载到本地"
    else -> "播放失败，可重试"
}

internal fun shouldKeepPlaybackSource(scheme: String?, fileExists: Boolean, localFallback: Boolean): Boolean =
    if (scheme == "file") fileExists else !localFallback

internal fun computeSeekTargetMs(positionMs: Long, durationMs: Long, deltaMs: Long): Long {
    val target = (positionMs + deltaMs).coerceAtLeast(0L)
    return if (durationMs > 0L) target.coerceAtMost(durationMs) else target
}

internal fun doubleTapSeekDeltaMs(tapX: Float, widthPx: Int, stepMs: Long = VIDEO_SEEK_STEP_MS): Long? {
    if (widthPx <= 0) return null
    return if (tapX < widthPx / 2f) -stepMs else stepMs
}

internal fun canRotateVideo(
    smallestScreenWidthDp: Int,
    screenWidthDp: Int,
    screenHeightDp: Int,
    videoWidth: Int,
    videoHeight: Int,
    landscape: Boolean
): Boolean = smallestScreenWidthDp < 600 && (landscape || (videoWidth > videoHeight && screenHeightDp > screenWidthDp))

/**
 * A video keeps the source it opened with for as long as that can be read. Moving from the stream to the finished
 * download would build a new player, which starts over at 0:00; the stream reads the finished file by itself.
 */
internal fun <T : Any> keepPlaybackSource(opened: T?, stillReadable: (T) -> Boolean, resolve: () -> T?): T? =
    opened?.takeIf(stillReadable) ?: resolve()

/**
 * A stream goes on to load the whole file, like a download, and has to be told when its player is gone. It closes a moment
 * later than that and asks for more until then, so it is told once more at its end.
 */
private class StreamEnd(private val slot: Int, private val document: TLRPC.Document) : TransferListener {
    @Volatile private var released = false
    @Volatile private var detached = false

    fun detach() {
        detached = true
    }

    fun release() {
        released = true
        if (!detached) FileLoader.getInstance(slot).cancelLoadFile(document)
    }

    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        if (released && !detached) FileLoader.getInstance(slot).cancelLoadFile(document)
    }
    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) = Unit
}

/** How long the controls stay on top of a video that plays. */
private const val CONTROLS_TIME_MS = 3_000L

private const val VIDEO_LABEL = "视频画面"

/**
 * A video on a page of its own. It plays as soon as the page is in view, which is what it was opened for. It stops when the app is left, and
 * then waits to be asked. The controls are on top of it and go away while it plays.
 */
@Composable
internal fun ExpressiveExoVideo(
    slot: Int,
    row: CachedMessage,
    /** The app is in front, and nothing covers the page. */
    active: Boolean,
    modifier: Modifier = Modifier,
    viewer: ViewerState = remember { ViewerState() },
    /** It is the page in view. */
    inView: Boolean = true,
    /** The page has stopped moving. */
    settled: Boolean = true
) {
    val dialog = row.source?.dialog_id
    val document = row.source?.media?.document?.id
    var localFallback by remember(slot, dialog, row.id, document) { mutableStateOf(false) }
    val opened = remember(slot, dialog, row.id, document) { arrayOfNulls<Uri>(1) }
    val uri = remember(slot, dialog, row.id, document, row.media?.file, SharedConfig.streamMedia, localFallback) {
        keepPlaybackSource(opened[0], { shouldKeepPlaybackSource(it.scheme, it.path?.let(::File)?.isFile == true, localFallback) }) {
            resolveVideoPlaybackUri(slot, row, SharedConfig.streamMedia && !localFallback)
        }.also { opened[0] = it }
    }
    /** It has started by itself. That happens once until the page is left, and not again when the app is restored. */
    val begun = rememberSaveable(slot, dialog, row.id) { mutableStateOf(false) }
    // A page that only passes by needs no player.
    val seen = remember(slot, dialog, row.id, document) { booleanArrayOf(false) }
    if (inView) seen[0] = true
    Box(modifier.fillMaxSize()) {
        if (uri != null && seen[0]) key(slot, dialog, row.id, document, uri) {
            val canDownloadLocal = uri.scheme == "tg" && downloadAttachment(row, slot) != null
            VideoPlayer(
                slot, row, uri, active, viewer, inView, settled, begun,
                onDownloadLocal = if (canDownloadLocal) {
                    {
                        begun.value = false
                        startViewerDownload(slot, row)
                        localFallback = true
                    }
                } else null
            )
        } else {
            ViewerStage(viewer, VIDEO_LABEL, width = row.media?.width ?: 0, height = row.media?.height ?: 0) { row.media?.let { MediaPoster(it, Modifier.fillMaxSize()) } }
            if (uri == null) PageDownload(
                row, slot,
                if (localFallback) "正在下载到本地" else if (SharedConfig.streamMedia) "视频尚未下载" else "视频尚未下载（边下边播已关闭）",
                start = localFallback, Modifier.align(Alignment.Center)
            )
            ViewerFooter(viewer, row.caption)
        }
    }
}

private fun pauseOtherAudio() {
    val audio = MediaController.getInstance()
    val message = audio.playingMessageObject
    if (message != null && !audio.isMessagePaused) audio.pauseMessage(message)
}

@Composable
private fun VideoPlayer(
    slot: Int,
    row: CachedMessage,
    uri: Uri,
    active: Boolean,
    viewer: ViewerState,
    inView: Boolean,
    settled: Boolean,
    begun: MutableState<Boolean>,
    onDownloadLocal: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val media = row.media
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val playable = active && inView
    val latestPlayable by rememberUpdatedState(playable)
    val file = remember { uri.takeIf { it.scheme == "file" }?.path?.let(::File) }
    // Null for a download that was asked for before: it goes on without the player.
    val stream = remember {
        row.source?.media?.document?.takeIf { uri.scheme == "tg" && !FileLoader.getInstance(slot).isLoadingFile(FileLoader.getAttachFileName(it)) }
            ?.let { StreamEnd(slot, it) }
    }
    val player = remember {
        val sound = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build()
        ExoPlayer.Builder(context).setAudioAttributes(sound, true).setHandleAudioBecomingNoisy(true).build().apply {
            val factory = ExtendedDefaultDataSourceFactory(context, "Mozilla/5.0", stream)
            setMediaSource(ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(uri)))
            prepare()
        }
    }
    var playing by remember { mutableStateOf(false) }
    var canPause by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(false) }
    var rendered by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var ratio by remember { mutableFloatStateOf(if (media != null && media.width > 0 && media.height > 0) (media.width.toFloat() / media.height).coerceIn(0.3f, 3f) else 16f / 9f) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf((media?.durationSeconds ?: 0) * 1000L) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    var controlPulse by remember { mutableIntStateOf(0) }
    val downloadSizeBytes = remember(row.id) { (downloadAttachment(row, slot) as? TLRPC.Document)?.size ?: 0L }

    fun seekBy(deltaMs: Long) {
        if (!latestPlayable || error != null) return
        val target = computeSeekTargetMs(player.currentPosition, durationMs, deltaMs)
        player.seekTo(target)
        positionMs = target
        controlPulse++
    }

    fun togglePlay() {
        when {
            !latestPlayable || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter -> player.pause()
            file != null && !file.isFile -> { player.pause(); error = "文件已移除，恢复后重试" }
            error != null -> {
                // Read it again from scratch, and go on where it broke off, unless that is (nearly) the end: then start over.
                error = null
                pauseOtherAudio()
                val resume = player.currentPosition.takeIf { durationMs <= 0 || it < durationMs - 1000 } ?: 0L
                player.stop(); player.prepare(); player.seekTo(resume); player.play(); started = true
            }
            canPauseVideo(player.playWhenReady, player.playbackState) -> player.pause()
            else -> {
                pauseOtherAudio()
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play(); started = true
            }
        }
    }
    DisposableEffect(lifecycle) {
        // Never keep playing (audibly) once the screen is no longer in the foreground.
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) player.pause() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                canPause = canPauseVideo(playWhenReady, player.playbackState)
                // Whatever stopped it, going on is one tap away.
                if (!playWhenReady && latestPlayable) viewer.controls = true
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
                if (isPlaying) pauseOtherAudio()
            }
            override fun onPlayerError(failure: PlaybackException) {
                error = describeVideoPlaybackError(
                    errorCode = failure.errorCode,
                    isStream = uri.scheme == "tg",
                    fileMissing = file != null && !file.isFile
                )
                if (latestPlayable) viewer.controls = true
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                positionMs = player.currentPosition
            }
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_ENDED) player.pause()
                canPause = canPauseVideo(player.playWhenReady, state)
                if (player.duration > 0) durationMs = player.duration
            }
            override fun onRenderedFirstFrame() { rendered = true }
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val rotated = videoSize.unappliedRotationDegrees % 180 != 0
                    val w = videoSize.width * videoSize.pixelWidthHeightRatio
                    ratio = (if (rotated) videoSize.height / w else w / videoSize.height).coerceIn(0.3f, 3f)
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
            stream?.release()
        }
    }
    LaunchedEffect(playable) { if (!playable) player.pause() }
    LaunchedEffect(viewer.muted) { player.volume = if (viewer.muted) 0f else 1f }
    LaunchedEffect(viewer.speed) { player.playbackParameters = PlaybackParameters(viewer.speed) }
    LaunchedEffect(inView, settled) {
        if (!inView) begun.value = false
        else if (settled && !player.playWhenReady) {
            if (!begun.value) { begun.value = true; togglePlay() }
            // It has to be asked: the app is not in front, or was restored, or the file is another one.
            if (!player.playWhenReady) viewer.controls = true
        }
    }
    LaunchedEffect(playing) {
        while (true) {
            positionMs = player.currentPosition
            if (player.duration > 0) durationMs = player.duration
            if (!playing) break
            delay(300)
        }
    }
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(playing, playable, viewer.controls, viewer.menuOpen, dragging != null, controlPulse) {
        if (!playing || !playable || !viewer.controls || viewer.menuOpen || dragging != null) return@LaunchedEffect
        delay(accessibility?.calculateRecommendedTimeoutMillis(CONTROLS_TIME_MS, containsIcons = true, containsText = true, containsControls = true) ?: CONTROLS_TIME_MS)
        // Who has the screen read out goes through the controls one by one.
        if ((context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager)?.isTouchExplorationEnabled != true) viewer.controls = false
    }

    val screen = LocalConfiguration.current
    val turns = canRotateVideo(
        smallestScreenWidthDp = screen.smallestScreenWidthDp,
        screenWidthDp = screen.screenWidthDp,
        screenHeightDp = screen.screenHeightDp,
        videoWidth = (ratio * 1000).roundToInt(),
        videoHeight = 1000,
        landscape = viewer.landscape
    )

    Box(Modifier.fillMaxSize()) {
        ViewerStage(
            viewer, VIDEO_LABEL, width = (ratio * 1000).roundToInt(), height = 1000,
            state = if (canPause) "正在播放" else "已停止",
            onDoubleTap = { offset, size -> doubleTapSeekDeltaMs(offset.x, size.width)?.let(::seekBy) }
        ) {
            Box(Modifier.aspectRatio(ratio)) {
                AndroidView(
                    // A frame that is not there in time leaves the page black. An opaque view would cut a hole through it, down to the chat.
                    factory = { TextureView(it).apply { isOpaque = false }.also(player::setVideoTextureView) },
                    // The screen stays on while the video plays or buffers, and may time out again once it stops.
                    update = { it.keepScreenOn = canPause },
                    onRelease = { player.clearVideoTextureView(it) },
                    modifier = Modifier.matchParentSize()
                )
                if (!rendered && media != null) MediaPoster(media, Modifier.matchParentSize())
            }
        }
        VideoButton(
            viewer = viewer,
            waiting = canPause && buffering,
            playing = canPause,
            enabled = playable,
            error = error,
            label = if (error != null) "重试播放" else if (canPause) "暂停播放" else if (started) "继续播放" else "播放视频",
            onClick = ::togglePlay,
            onSeekBack = { seekBy(-VIDEO_SEEK_STEP_MS) },
            onSeekForward = { seekBy(VIDEO_SEEK_STEP_MS) },
            downloadSizeBytes = downloadSizeBytes,
            onDownloadLocal = onDownloadLocal?.let { action -> { stream?.detach(); action() } }
        )
        ViewerFooter(viewer, row.caption) {
            VideoProgress(
                positionMs, durationMs, dragging, onDrag = { dragging = it },
                // Seek once when the drag ends instead of on every frame.
                onRelease = {
                    dragging?.let { if (durationMs > 0) { player.seekTo((it * durationMs).toLong()); positionMs = player.currentPosition } }
                    dragging = null
                }
            )
            VideoQuickControls(
                viewer = viewer,
                showRotate = turns,
                onInteract = { controlPulse++ }
            )
        }
    }
}

/** In the middle of a video: what it is waiting for, or what is wrong, and the button that starts and stops it. */
@Composable
private fun BoxScope.VideoButton(
    viewer: ViewerState,
    waiting: Boolean,
    playing: Boolean,
    enabled: Boolean,
    error: String?,
    label: String,
    onClick: () -> Unit,
    onSeekBack: () -> Unit,
    onSeekForward: () -> Unit,
    downloadSizeBytes: Long,
    onDownloadLocal: (() -> Unit)?
) {
    val buttonColors = IconButtonDefaults.filledIconButtonColors(
        containerColor = Color.Black.copy(alpha = 0.55f),
        contentColor = Color.White,
        disabledContainerColor = Color.Black.copy(alpha = 0.4f),
        disabledContentColor = Color.White.copy(alpha = 0.5f)
    )
    Column(
        Modifier.align(Alignment.Center).padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (waiting) CircularProgressIndicator(Modifier.size(76.dp), color = Color.White, strokeWidth = 3.dp)
            androidx.compose.animation.AnimatedVisibility(viewer.controls, enter = fadeIn(), exit = fadeOut()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    FilledIconButton(
                        onClick = onSeekBack,
                        modifier = Modifier.size(48.dp),
                        enabled = enabled && error == null,
                        shape = CircleShape,
                        colors = buttonColors
                    ) { Icon(ExpressiveIcons.Replay10, contentDescription = "快退 10 秒", modifier = Modifier.size(24.dp)) }
                    FilledIconButton(
                        onClick = onClick,
                        modifier = Modifier.size(64.dp),
                        enabled = enabled,
                        shape = CircleShape,
                        colors = buttonColors
                    ) { Icon(if (playing) ExpressiveIcons.Pause else ExpressiveIcons.Play, contentDescription = label, modifier = Modifier.size(32.dp)) }
                    FilledIconButton(
                        onClick = onSeekForward,
                        modifier = Modifier.size(48.dp),
                        enabled = enabled && error == null,
                        shape = CircleShape,
                        colors = buttonColors
                    ) { Icon(ExpressiveIcons.Forward10, contentDescription = "快进 10 秒", modifier = Modifier.size(24.dp)) }
                }
            }
        }
        if (error != null) {
            VideoErrorCard(
                message = error,
                downloadSizeBytes = downloadSizeBytes,
                onDownloadLocal = onDownloadLocal,
                onRetry = onClick
            )
        }
    }
}

@Composable
private fun VideoErrorCard(
    message: String,
    downloadSizeBytes: Long,
    onDownloadLocal: (() -> Unit)?,
    onRetry: () -> Unit
) {
    Surface(
        modifier = Modifier.widthIn(max = 332.dp).fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.85f),
        contentColor = Color.White,
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.15f))
    ) {
        Column(
            Modifier.padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    ExpressiveIcons.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White,
                    textAlign = TextAlign.Center
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onDownloadLocal != null) {
                    val downloadLabel = "下载到本地" + if (downloadSizeBytes > 0L) " · ${AndroidUtilities.formatFileSize(downloadSizeBytes)}" else ""
                    Button(
                        onClick = onDownloadLocal,
                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(downloadLabel, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                OutlinedButton(
                    onClick = onRetry,
                    modifier = Modifier.heightIn(min = 40.dp),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.3f)),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.4f),
                        contentColor = Color.White
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Text("重试播放", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun VideoQuickControls(
    viewer: ViewerState,
    showRotate: Boolean,
    onInteract: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        IconButton(onClick = { viewer.muted = !viewer.muted; onInteract() }) {
            Icon(
                if (viewer.muted) ExpressiveIcons.Mute else ExpressiveIcons.Unmute,
                contentDescription = if (viewer.muted) "取消静音" else "静音",
                modifier = Modifier.size(22.dp)
            )
        }
        val speedText = formatPlaybackSpeed(viewer.speed)
        Surface(
            onClick = { viewer.speed = nextPlaybackSpeed(viewer.speed); onInteract() },
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.8f),
            contentColor = Color.White,
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.15f)),
            modifier = Modifier.defaultMinSize(minHeight = 36.dp).semantics { contentDescription = "播放速度 $speedText" }
        ) {
            Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                Text(
                    speedText,
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
                )
            }
        }
        if (showRotate) {
            IconButton(onClick = { viewer.landscape = !viewer.landscape; onInteract() }) {
                Icon(
                    ExpressiveIcons.ScreenRotation,
                    contentDescription = if (viewer.landscape) "恢复竖屏" else "横屏观看",
                    modifier = Modifier.size(22.dp)
                )
            }
        } else {
            Spacer(Modifier.size(48.dp))
        }
    }
}

/** Where the video is, or would be if the finger let go now. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VideoProgress(positionMs: Long, durationMs: Long, dragging: Float?, onDrag: (Float) -> Unit, onRelease: () -> Unit) {
    val time = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
    val colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color.White.copy(alpha = 0.35f))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(formatVideoTime(dragging?.let { (it * durationMs).toLong() } ?: positionMs), style = time)
        Slider(
            value = dragging ?: if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f,
            onValueChange = onDrag,
            onValueChangeFinished = onRelease,
            modifier = Modifier.weight(1f).semantics { contentDescription = "播放进度" },
            colors = colors,
            thumb = { Box(Modifier.size(16.dp).background(Color.White, CircleShape)) },
            track = { SliderDefaults.Track(it, Modifier.height(4.dp), colors = colors, drawStopIndicator = null, thumbTrackGapSize = 0.dp) }
        )
        Text(formatVideoTime(durationMs), style = time)
    }
}
