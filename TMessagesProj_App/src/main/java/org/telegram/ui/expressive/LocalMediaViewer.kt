package org.telegram.ui.expressive

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

internal val LocalChatMediaActive = staticCompositionLocalOf { true }

internal fun viewerItems(messages: List<CachedMessage>, selected: Int): List<CachedMessage> {
    val row = messages.firstOrNull { it.id == selected } ?: return emptyList()
    val group = row.source?.grouped_id ?: 0
    return (if (group == 0L) listOf(row) else messages.filter { it.source?.grouped_id == group })
        .filter { it.media?.kind in listOf("图片", "视频", "语音", "音频", "文件") }
        .sortedWith(compareBy<CachedMessage> { it.date }.thenBy { it.id })
}

@Composable internal fun LocalMediaViewer(messages: List<CachedMessage>, selected: Int, protectedChat: Boolean = false, onClose: () -> Unit) {
    val items = viewerItems(messages, selected)
    val active = LocalChatMediaActive.current
    LaunchedEffect(active) { if (!active) onClose() }
    var current by rememberSaveable(selected) { mutableIntStateOf(selected) }
    val index = items.indexOfFirst { it.id == current }
    val row = items.getOrNull(index)
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = if (protectedChat || items.any { it.source?.noforwards == true }) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("本机媒体", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        FilledTonalButton(onClick = onClose, shape = RoundedCornerShape(16.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                            Icon(ExpressiveIcons.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("关闭查看器")
                        }
                    }
                }
                if (row == null) Text("消息已移除，请返回聊天。") else key(row.id) {
                    val media = checkNotNull(row.media)
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(media.title, style = MaterialTheme.typography.titleMedium)
                        val image = if (media.kind == "图片") media.file else if (media.kind == "文件") media.image else null
                        if (image != null) ZoomableLocalImage(image)
                        else if (media.kind in listOf("视频", "语音", "音频") && media.file != null)
                            LocalPlayback(media.file, video = media.kind == "视频")
                        else if (media.file == null) Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
                            Text("文件未在本机缓存，请返回聊天下载后重试。", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        else Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
                            Text("此文件暂不支持内置预览。", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (media.detail.isNotBlank()) Text(media.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (!row.source?.message.isNullOrBlank()) Text(row.text, style = MaterialTheme.typography.bodyLarge)
                    }
                    if (items.size > 1) Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = { current = items[index - 1].id }, enabled = index > 0) { Text("上一项") }
                            Text("${index + 1} / ${items.size}", style = MaterialTheme.typography.labelLarge)
                            TextButton(onClick = { current = items[index + 1].id }, enabled = index < items.lastIndex) { Text("下一项") }
                        }
                    }
                    if ((row.source?.grouped_id ?: 0) != 0L) Text("相册仅包含已加载的缓存消息", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable private fun ZoomableLocalImage(file: File) {
    var attempt by remember { mutableIntStateOf(0) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val result by produceState<Result<android.graphics.Bitmap?>?>(null, file, attempt) {
        value = null
        value = withContext(Dispatchers.IO) { runCatching { decodeCachedImage(file, 2048) } }
    }
    val bitmap = result?.getOrNull()
    if (bitmap != null) {
        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLowest, modifier = Modifier.fillMaxWidth()) {
            Box(Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 460.dp).aspectRatio(1f).clip(RoundedCornerShape(20.dp)).clipToBounds()
                .pointerInput(Unit) { detectTransformGestures { _, pan, zoom, _ ->
                    scale = (scale * zoom).coerceIn(1f, 5f)
                    val x = size.width * (scale - 1) / 2f
                    val y = size.height * (scale - 1) / 2f
                    offset = Offset((offset.x + pan.x).coerceIn(-x, x), (offset.y + pan.y).coerceIn(-y, y))
                } }, contentAlignment = Alignment.Center) {
                Image(bitmap.asImageBitmap(), "全屏本机图片", Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y
                }, contentScale = ContentScale.Fit)
            }
        }
        Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Row(Modifier.padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { scale = (scale + 1).coerceAtMost(5f) }) { Text("放大") }
                TextButton(onClick = { scale = 1f; offset = Offset.Zero }) { Text("适合屏幕") }
                Text("${scale.toInt()}×", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 8.dp))
            }
        }
    } else if (result == null) Text("正在读取图片…")
    else {
        Text("图片文件已移除或损坏。恢复本机文件后可重试。")
        TextButton(onClick = { attempt++ }) { Text("重新读取图片") }
    }
}

/** A file-only player shared by audio cards and the viewer. It never marks media as listened. */
@Composable internal fun LocalPlayback(file: File, video: Boolean = false) {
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
    var holder by remember(file) { mutableStateOf<SurfaceHolder?>(null) }
    var ratio by remember(file) { mutableFloatStateOf(16f / 9f) }
    fun pause() { if (prepared) runCatching { player?.pause() }; playing = false }
    fun release() { player?.release(); player = null; prepared = false; preparing = false; playing = false }
    val focus = remember(file) { AudioManager.OnAudioFocusChangeListener { if (it < 0) pause() } }
    fun play() {
        if (!active || org.telegram.messenger.SharedConfig.appLocked || org.telegram.messenger.SharedConfig.isWaitingForPasscodeEnter) { pause(); return }
        if (!file.isFile || file.length() == 0L) {
            release(); error = "本机文件已移除，恢复后重试"; audio.abandonAudioFocus(focus); return
        }
        if (audio.requestAudioFocus(focus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            error = "音频被占用，请重试"; return
        }
        runCatching { player?.start() }.onSuccess { playing = true; error = null }
            .onFailure { release(); error = "无法播放，请重试"; audio.abandonAudioFocus(focus) }
    }
    DisposableEffect(file, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) { pause(); audio.abandonAudioFocus(focus) } }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); release(); audio.abandonAudioFocus(focus) }
    }
    LaunchedEffect(active) { if (!active) { pause(); audio.abandonAudioFocus(focus) } }
    LaunchedEffect(playing) {
        while (playing) {
            delay(250)
            if (org.telegram.messenger.SharedConfig.appLocked || org.telegram.messenger.SharedConfig.isWaitingForPasscodeEnter) { pause(); audio.abandonAudioFocus(focus) }
            else if (!file.isFile) { release(); error = "本机文件已移除，恢复后重试"; audio.abandonAudioFocus(focus) }
            else progress = runCatching { player?.currentPosition ?: progress }.getOrDefault(progress)
        }
    }
    if (video) AndroidView(factory = { SurfaceView(it).apply {
        this.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(surface: SurfaceHolder) { holder = surface; player?.setDisplay(surface) }
            override fun surfaceChanged(surface: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(surface: SurfaceHolder) { pause(); player?.setDisplay(null); holder = null; audio.abandonAudioFocus(focus) }
        })
    } }, modifier = Modifier.fillMaxWidth().aspectRatio(ratio).semantics { contentDescription = "本机视频画面" })
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (prepared) {
        Slider(progress.toFloat().coerceIn(0f, duration.coerceAtLeast(1).toFloat()), { progress = it.toInt(); player?.seekTo(progress) },
            valueRange = 0f..duration.coerceAtLeast(1).toFloat(), modifier = Modifier.semantics { contentDescription = "播放进度" })
        Text("${playbackTime(progress)} / ${playbackTime(duration)}", style = MaterialTheme.typography.labelSmall)
    }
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
}

private fun playbackTime(ms: Int): String = String.format(Locale.ROOT, "%d:%02d", ms / 60000, ms / 1000 % 60)
