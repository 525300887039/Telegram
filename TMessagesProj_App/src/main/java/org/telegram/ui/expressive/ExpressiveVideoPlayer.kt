package org.telegram.ui.expressive

import android.content.Context
import android.content.pm.ActivityInfo
import android.net.Uri
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.AudioAttributes
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.common.VideoSize
import kotlinx.coroutines.delay
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FileStreamLoadOperation
import org.telegram.messenger.ImageLocation
import org.telegram.messenger.MediaController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.SharedConfig
import androidx.compose.ui.window.SecureFlagPolicy
import org.telegram.messenger.secretmedia.ExtendedDefaultDataSourceFactory
import org.telegram.tgnet.TLRPC
import java.util.Locale

/** P2-B3: local file first; otherwise a tg:// stream URI when "stream media" is on. */
internal fun resolveVideoPlaybackUri(slot: Int, row: CachedMessage, streamEnabled: Boolean): Uri? {
    row.media?.file?.takeIf { it.isFile && it.length() > 0 }?.let { return Uri.fromFile(it) }
    if (!streamEnabled) return null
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

    fun release() {
        released = true
        FileLoader.getInstance(slot).cancelLoadFile(document)
    }

    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
        if (released) FileLoader.getInstance(slot).cancelLoadFile(document)
    }
    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) = Unit
}

@Composable
internal fun ExpressiveExoVideo(
    slot: Int,
    row: CachedMessage,
    active: Boolean,
    modifier: Modifier = Modifier,
    forceSecure: Boolean = false
) {
    val context = LocalContext.current
    val dialog = row.source?.dialog_id
    val document = row.source?.media?.document?.id
    val opened = remember(slot, dialog, row.id, document) { arrayOfNulls<Uri>(1) }
    val uri = remember(slot, dialog, row.id, document, row.media?.file, SharedConfig.streamMedia) {
        keepPlaybackSource(opened[0], { it.scheme != "file" || java.io.File(it.path.orEmpty()).isFile }) {
            resolveVideoPlaybackUri(slot, row, SharedConfig.streamMedia)
        }.also { opened[0] = it }
    }
    if (uri == null) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (SharedConfig.streamMedia) "视频尚未下载。" else "视频尚未下载（边下边播已关闭）。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ViewerFileDownload(row, slot)
                }
            }
        }
        return
    }
    // Null for a download that was asked for before: it goes on without the player.
    val stream = remember(slot, dialog, row.id, document, uri) {
        row.source?.media?.document?.takeIf { uri.scheme == "tg" && !FileLoader.getInstance(slot).isLoadingFile(FileLoader.getAttachFileName(it)) }
            ?.let { StreamEnd(slot, it) }
    }
    val player = remember(slot, dialog, row.id, document, uri) {
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        ExoPlayer.Builder(context)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
            .apply {
                val factory = ExtendedDefaultDataSourceFactory(context, "Mozilla/5.0", stream)
                setMediaSource(ProgressiveMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri(uri)))
                prepare()
            }
    }
    var isPlaying by remember(player) { mutableStateOf(false) }
    var canPause by remember(player) { mutableStateOf(false) }
    var ratio by remember(player) { mutableFloatStateOf(if (row.media?.width ?: 0 > 0 && row.media?.height ?: 0 > 0) row.media!!.width.toFloat() / row.media.height else 16f / 9f) }
    var positionMs by remember(player) { mutableLongStateOf(0L) }
    var durationMs by remember(player) { mutableLongStateOf(0L) }
    var buffering by remember(player) { mutableStateOf(false) }
    var dragging by remember(player) { mutableStateOf<Float?>(null) }
    var muted by remember(player) { mutableStateOf(false) }
    var speed by remember(player) { mutableFloatStateOf(1f) }
    var fullscreen by remember(player) { mutableStateOf(false) }
    var landscape by remember(player) { mutableStateOf(false) }
    var started by remember(player) { mutableStateOf(false) }
    var error by remember(player) { mutableStateOf<String?>(null) }
    val localFile: java.io.File? = remember(uri) { uri.takeIf { it.scheme == "file" }?.path?.let { java.io.File(it) } }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, player) {
        // Never keep playing (audibly) once the screen is no longer in the foreground.
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) player.pause() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    fun pauseGlobalAudioIfPlaying() {
        val mc = MediaController.getInstance()
        val playingObj = mc.playingMessageObject
        if (playingObj != null && !mc.isMessagePaused) {
            mc.pauseMessage(playingObj)
        }
    }
    fun togglePlay() {
        if (!active || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter) {
            player.pause()
            return
        }
        when {
            error != null || (localFile != null && !localFile.isFile) -> {
                if (localFile != null && !localFile.isFile) { player.pause(); error = "本机文件已移除，恢复后重试"; return }
                // Retry: re-read the source from scratch.
                error = null
                pauseGlobalAudioIfPlaying()
                // Resume where it broke off, unless that is (nearly) the end: then start over.
                val resume = player.currentPosition.takeIf { durationMs <= 0 || it < durationMs - 1000 } ?: 0L
                player.stop(); player.prepare(); player.seekTo(resume); player.play(); started = true
            }
            canPauseVideo(player.playWhenReady, player.playbackState) -> player.pause()
            else -> {
                pauseGlobalAudioIfPlaying()
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play(); started = true
            }
        }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                canPause = canPauseVideo(playWhenReady, player.playbackState)
            }
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) pauseGlobalAudioIfPlaying()
            }
            override fun onPlayerError(e: androidx.media3.common.PlaybackException) {
                error = if (localFile != null && !localFile.isFile) "本机文件已移除，恢复后重试" else "播放失败，可重试"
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
            if (landscape) AndroidUtilities.findActivity(context)?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    LaunchedEffect(player, active) { if (!active) player.pause() }
    LaunchedEffect(player, isPlaying) {
        while (true) {
            positionMs = player.currentPosition
            if (player.duration > 0) durationMs = player.duration
            if (!isPlaying) break
            delay(300)
        }
    }

    @Composable
    fun VideoSurface(m: Modifier) {
        key(player) {
            AndroidView(
                factory = { ctx -> TextureView(ctx).also { player.setVideoTextureView(it) } },
                // The screen stays on while the video plays or buffers, and may time out again once it stops.
                update = { it.keepScreenOn = canPause },
                onRelease = { player.clearVideoTextureView(it) },
                modifier = m
            )
        }
    }

    fun exitFullscreen() {
        fullscreen = false
        if (landscape) {
            landscape = false
            AndroidUtilities.findActivity(context)?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    @Composable
    fun Controls(contentColor: Color) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Slider(
                value = dragging ?: if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f,
                onValueChange = { dragging = it },
                // Seek once when the drag ends instead of on every frame.
                onValueChangeFinished = {
                    dragging?.let { if (durationMs > 0) { player.seekTo((it * durationMs).toLong()); positionMs = player.currentPosition } }
                    dragging = null
                },
                modifier = Modifier.semantics { contentDescription = "播放进度" }
            )
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(enabled = active, onClick = { togglePlay() }) {
                    Text(
                        when {
                            error != null -> "重试播放"
                            canPause -> "暂停播放"
                            started -> "继续播放"
                            else -> "播放视频"
                        },
                        color = contentColor
                    )
                }
                Text("${formatVideoTime(positionMs)} / ${formatVideoTime(durationMs)}", color = contentColor, style = MaterialTheme.typography.labelMedium)
                if (buffering) Text("缓冲中…", color = contentColor, style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = {
                    speed = nextPlaybackSpeed(speed)
                    player.playbackParameters = PlaybackParameters(speed)
                }) { Text(formatPlaybackSpeed(speed), color = contentColor) }
                TextButton(onClick = { muted = !muted; player.volume = if (muted) 0f else 1f }) {
                    Text(if (muted) "取消静音" else "静音", color = contentColor)
                }
                TextButton(onClick = { if (fullscreen) exitFullscreen() else fullscreen = true }) { Text(if (fullscreen) "退出全屏" else "全屏", color = contentColor) }
            }
        }
    }

    if (fullscreen) {
        Dialog(
            onDismissRequest = ::exitFullscreen,
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                securePolicy = if (forceSecure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit
            )
        ) {
            BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
                val boxRatio = if (maxHeight > 0.dp) maxWidth / maxHeight else 16f / 9f
                val videoModifier = if (ratio > boxRatio) {
                    Modifier.align(Alignment.Center).fillMaxWidth().aspectRatio(ratio)
                } else {
                    Modifier.align(Alignment.Center).fillMaxHeight().aspectRatio(ratio)
                }
                VideoSurface(videoModifier)
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.55f)).padding(8.dp)) {
                    Controls(Color.White)
                    TextButton(onClick = {
                        landscape = !landscape
                        AndroidUtilities.findActivity(context)?.requestedOrientation =
                            if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    }) { Text(if (landscape) "竖屏" else "横屏", color = Color.White) }
                }
            }
        }
    } else {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(Modifier.aspectRatio(ratio).clip(RoundedCornerShape(16.dp)).background(Color.Black)) { VideoSurface(Modifier.fillMaxSize()) }
            }
            Controls(MaterialTheme.colorScheme.onSurface)
        }
    }
}
