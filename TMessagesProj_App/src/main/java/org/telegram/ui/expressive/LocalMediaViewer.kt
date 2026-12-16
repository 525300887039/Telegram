package org.telegram.ui.expressive

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.FileLoader
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.SharedConfig
import org.telegram.tgnet.TLRPC
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal val LocalChatMediaActive = staticCompositionLocalOf { true }

/** False while a full-screen call covers the chat, which goes on underneath but cannot be read there. */
internal val LocalChatInView = compositionLocalOf { true }

private val VIEWER_KINDS = setOf(MediaKind.Photo, MediaKind.Video, MediaKind.Voice, MediaKind.Audio, MediaKind.Document, MediaKind.Gif, MediaKind.Sticker)
private val GALLERY_KINDS = setOf(MediaKind.Photo, MediaKind.Video, MediaKind.Gif)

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
    LaunchedEffect(active) { if (!active) onClose() }
    val scope = rememberCoroutineScope()
    var current by rememberSaveable(selected) { mutableIntStateOf(selected) }
    val pagerState = rememberPagerState(initialPage = items.indexOfFirst { it.id == selected }.coerceAtLeast(0)) { items.size }
    LaunchedEffect(pagerState, items) {
        snapshotFlow { pagerState.currentPage }.collect { p -> items.getOrNull(p)?.let { current = it.id } }
    }
    var dismissFraction by remember { mutableFloatStateOf(0f) }
    var exportFeedback by remember(current) { mutableStateOf<String?>(null) }
    var saving by remember(current) { mutableStateOf(false) }
    val index = items.indexOfFirst { it.id == current }
    val row = items.getOrNull(index)
    val latestOnShown by rememberUpdatedState(onShown)
    LaunchedEffect(row?.id) { row?.let { latestOnShown(it) } }
    val forceSecure = !SharedConfig.disableFlagSecureEnabled &&
        (protectedChat || items.any { it.source?.noforwards == true || it.secretMediaTtlSeconds > 0 })
    var fileLoadGen by remember(accountSlot) { mutableIntStateOf(0) }
    DisposableEffect(accountSlot) {
        val center = NotificationCenter.getInstance(accountSlot)
        val obs = NotificationCenter.NotificationCenterDelegate { _, _, _ -> fileLoadGen++ }
        center.addObserver(obs, NotificationCenter.fileLoaded)
        center.addObserver(obs, NotificationCenter.fileLoadFailed)
        onDispose {
            center.removeObserver(obs, NotificationCenter.fileLoaded)
            center.removeObserver(obs, NotificationCenter.fileLoadFailed)
        }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = if (forceSecure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit)) {
        Surface(
            Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.surface.copy(alpha = (1f - dismissFraction * 0.55f).coerceIn(0.45f, 1f))
        ) {
            Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("本机媒体", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        val rowExportable = row != null && row.media?.file != null && canExport(row)
                        if (rowExportable && onOpenExternal != null) {
                            TextButton(
                                onClick = {
                                    val target = row ?: return@TextButton
                                    scope.launch { runCatching { onOpenExternal(target) }.onFailure { exportFeedback = it.message ?: "无法使用系统应用打开" } }
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) { Text("外部打开") }
                        }
                        if (rowExportable && onSaveToLocal != null) {
                            TextButton(
                                enabled = !saving,
                                onClick = {
                                    val target = row ?: return@TextButton
                                    saving = true
                                    scope.launch {
                                        val res = onSaveToLocal(target)
                                        saving = false
                                        exportFeedback = res.getOrElse { it.message ?: "保存失败" }
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) { Text(if (saving) "保存中…" else "保存") }
                        }
                        FilledTonalButton(onClick = onClose, shape = RoundedCornerShape(16.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                            Icon(ExpressiveIcons.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("关闭查看器")
                        }
                    }
                }
                exportFeedback?.let { msg ->
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                        Text(msg, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
                if (row == null) Text("消息已移除，请返回聊天。") else HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    key = { items[it].id },
                    pageSpacing = 12.dp
                ) { page ->
                val row = items[page]
                val isCurrentPage = page == pagerState.currentPage
                // The dialog has its own view tree; playback must observe the original host's pause.
                CompositionLocalProvider(LocalLifecycleOwner provides hostOwner, LocalChatMediaActive provides (active && isCurrentPage)) {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                key(accountSlot, row.source?.dialog_id, row.id) {
                    val active = active && isCurrentPage
                    val media = checkNotNull(row.media)
                    val rowExportable = media.file != null && canExport(row)
                    if (row.secretMediaTtlSeconds > 0 && isCurrentPage && row.media?.file != null) SecretMediaLifecycle(row, accountSlot, onExpired = onClose)
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (row.secretMediaTtlSeconds > 0) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                val notice = when {
                                    row.secretMediaTtlSeconds == Int.MAX_VALUE && SharedConfig.repeatViewOnceEnabled ->
                                        "阅后即焚媒体 · 已开启本地重复查看"
                                    row.secretMediaTtlSeconds == Int.MAX_VALUE ->
                                        "阅后即焚媒体（受防截屏保护）"
                                    else -> "限时媒体 · ${formatTtlDuration(row.secretMediaTtlSeconds)}"
                                }
                                Text(
                                    notice,
                                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        }
                        Text(media.title, style = MaterialTheme.typography.titleMedium)
                        val image = when {
                            media.kind == MediaKind.Photo -> media.file
                            media.kind == MediaKind.Document -> media.image
                            media.isSticker && !media.isAnimatedSticker && !media.isVideoSticker -> media.file ?: media.image
                            else -> null
                        }
                        if (media.isSticker && media.file != null && (media.isAnimatedSticker || media.isVideoSticker)) {
                            Box(
                                Modifier.fillMaxWidth().heightIn(min = 240.dp, max = 360.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                if (media.isAnimatedSticker) {
                                    AnimatedLottieStickerView(
                                        file = media.file,
                                        active = active,
                                        sizePx = 420,
                                        fallbackImage = media.image,
                                        fallbackEmoji = media.stickerEmoji,
                                        modifier = Modifier.size(280.dp)
                                    )
                                } else {
                                    AnimatedVideoFrameView(
                                        file = media.file,
                                        account = accountSlot,
                                        active = active,
                                        preserveNativeSize = true,
                                        fallbackImage = media.image,
                                        contentDescription = media.title,
                                        modifier = Modifier.size(280.dp)
                                    )
                                }
                            }
                        } else if (media.isGif && media.file != null) {
                            var gifPaused by remember(row.id) { mutableStateOf(false) }
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Surface(
                                    shape = RoundedCornerShape(18.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                    onClick = { gifPaused = !gifPaused },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    val ratio = if (media.width > 0 && media.height > 0) {
                                        (media.width.toFloat() / media.height.toFloat()).coerceIn(0.45f, 2.5f)
                                    } else 1.4f
                                    AnimatedVideoFrameView(
                                        file = media.file,
                                        account = accountSlot,
                                        active = active && !gifPaused,
                                        preserveNativeSize = false,
                                        maxSidePx = 1280,
                                        fallbackImage = media.image,
                                        contentDescription = media.title,
                                        modifier = Modifier.viewerMediaBounds(ratio)
                                    )
                                }
                                Text(
                                    if (gifPaused) "GIF 已暂停 · 点击画面恢复循环" else "GIF 循环播放中 · 点击画面暂停",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else if (image != null) {
                            val origState by produceState<Pair<File?, Boolean>>(null to false, row.id, image, fileLoadGen) {
                                value = if (media.kind != MediaKind.Photo || row.id <= 0 || media.secretTtlSeconds > 0) {
                                    null to false
                                } else {
                                    withContext(Dispatchers.IO) {
                                        val photo = (row.source?.media as? TLRPC.TL_messageMediaPhoto)?.photo
                                        val origSize = largestOriginalPhotoSize(photo)
                                        val origFile = origSize?.let { sz ->
                                            runCatching { FileLoader.getInstance(accountSlot).getPathToAttach(sz, true) }
                                                .getOrNull()
                                                ?.takeIf { f -> f.isFile && f.length() > 0L }
                                        }
                                        origFile to (origSize != null && origFile == null)
                                    }
                                }
                            }
                            val displayImage = origState.first ?: image
                            val canLoadOriginal = origState.second
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                ZoomableLocalImage(
                                    file = displayImage,
                                    onDismiss = onClose,
                                    onDismissFractionChange = { dismissFraction = it }
                                )
                                if (canLoadOriginal) {
                                    val origSize = remember(row.id) {
                                        largestOriginalPhotoSize((row.source?.media as? TLRPC.TL_messageMediaPhoto)?.photo)
                                    }
                                    val origName = remember(origSize) { origSize?.let { FileLoader.getAttachFileName(it) }.orEmpty() }
                                    val origLoading = origName.isNotEmpty() && runCatching { FileLoader.getInstance(accountSlot).isLoadingFile(origName) }.getOrDefault(false)
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                        FilledTonalButton(
                                            enabled = !origLoading,
                                            onClick = {
                                                startOriginalPhotoDownload(accountSlot, row)
                                                fileLoadGen++
                                            },
                                            shape = RoundedCornerShape(14.dp),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                        ) { Text(if (origLoading) "正在加载原图…" else "加载原图") }
                                    }
                                }
                            }
                        } else if (media.kind == MediaKind.Video && row.source != null && row.id > 0 && media.secretTtlSeconds == 0)
                            ExpressiveExoVideo(accountSlot, row, active = active, forceSecure = forceSecure)
                        else if (media.kind in listOf(MediaKind.Video, MediaKind.Voice, MediaKind.Audio) && media.file != null)
                            LocalPlayback(
                                file = media.file,
                                video = media.kind == MediaKind.Video,
                                waveform = media.waveform,
                                isVoice = media.kind == MediaKind.Voice
                            )
                        else if (media.file == null) Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("文件未在本机缓存。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (row.id > 0) FilledTonalButton(onClick = { startViewerDownload(accountSlot, row) }) { Text("在此下载") }
                            }
                        }
                        else Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("此文件暂不支持内置预览。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (rowExportable && (onOpenExternal != null || onSaveToLocal != null)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (onOpenExternal != null) {
                                            FilledTonalButton(onClick = {
                                                scope.launch { runCatching { onOpenExternal(row) }.onFailure { exportFeedback = it.message ?: "无法使用系统应用打开" } }
                                            }, shape = RoundedCornerShape(14.dp)) {
                                                Text("用系统应用打开")
                                            }
                                        }
                                        if (onSaveToLocal != null) {
                                            OutlinedButton(
                                                enabled = !saving,
                                                onClick = {
                                                    saving = true
                                                    scope.launch {
                                                        val res = onSaveToLocal(row)
                                                        saving = false
                                                        exportFeedback = res.getOrElse { it.message ?: "保存失败" }
                                                    }
                                                },
                                                shape = RoundedCornerShape(14.dp)
                                            ) { Text(if (saving) "保存中…" else "保存到本地") }
                                        }
                                    }
                                }
                            }
                        }
                        if (media.detail.isNotBlank()) Text(media.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (!row.source?.message.isNullOrBlank()) Text(row.text, style = MaterialTheme.typography.bodyLarge)
                    }
                    if (items.size > 1) Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = { scope.launch { pagerState.animateScrollToPage(page - 1) } }, enabled = page > 0) { Text("上一项") }
                            Text("${page + 1} / ${items.size}", style = MaterialTheme.typography.labelLarge)
                            TextButton(onClick = { scope.launch { pagerState.animateScrollToPage(page + 1) } }, enabled = page < items.lastIndex) { Text("下一项") }
                        }
                    }
                    if (items.size > 1) Text("左右滑动浏览已加载的媒体", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                }
                }
                }
            }
        }
    }
}

@Composable
private fun ZoomableLocalImage(
    file: File,
    onDismiss: () -> Unit,
    onDismissFractionChange: (Float) -> Unit
) {
    var attempt by remember { mutableIntStateOf(0) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var dismissOffsetY by remember { mutableFloatStateOf(0f) }
    val dismissThresholdPx = with(LocalDensity.current) { 140.dp.toPx() }
    val result by produceState<Result<android.graphics.Bitmap?>?>(null, file, attempt) {
        value = null
        value = withContext(Dispatchers.IO) { runCatching { decodeCachedImage(file, 2048) } }
    }
    val bitmap = result?.getOrNull()
    DisposableEffect(Unit) { onDispose { onDismissFractionChange(0f) } }
    if (bitmap != null) {
        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLowest, modifier = Modifier.fillMaxWidth()) {
            Box(
                Modifier
                    .viewerMediaBounds((bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1)).coerceIn(0.4f, 2.5f))
                    .clip(RoundedCornerShape(20.dp))
                    .clipToBounds()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.05f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                }
                            }
                        )
                    }
                    .pointerInput(dismissThresholdPx) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            var draggingToDismiss = false
                            do {
                                val event = awaitPointerEvent()
                                val pressedCount = event.changes.count { it.pressed }
                                if (pressedCount == 0) break
                                val zoomChange = event.calculateZoom()
                                val panChange = event.calculatePan()
                                if (pressedCount > 1 || scale > 1.02f) {
                                    draggingToDismiss = false
                                    dismissOffsetY = 0f
                                    onDismissFractionChange(0f)
                                    val nextScale = (scale * zoomChange).coerceIn(1f, 5f)
                                    scale = nextScale
                                    val maxX = size.width * (nextScale - 1f) / 2f
                                    val maxY = size.height * (nextScale - 1f) / 2f
                                    offset = Offset(
                                        (offset.x + panChange.x).coerceIn(-maxX, maxX),
                                        (offset.y + panChange.y).coerceIn(-maxY, maxY)
                                    )
                                    event.changes.forEach { if (it.pressed) it.consume() }
                                } else if (panChange.y > 0f || draggingToDismiss) {
                                    if (!draggingToDismiss && panChange.y > abs(panChange.x) * 1.2f && panChange.y > 4f) {
                                        draggingToDismiss = true
                                    }
                                    if (draggingToDismiss) {
                                        dismissOffsetY = (dismissOffsetY + panChange.y).coerceAtLeast(0f)
                                        onDismissFractionChange((dismissOffsetY / (dismissThresholdPx * 1.6f)).coerceIn(0f, 1f))
                                        event.changes.forEach { if (it.pressed) it.consume() }
                                    }
                                }
                            } while (event.changes.any { it.pressed })
                            if (draggingToDismiss) {
                                if (dismissOffsetY >= dismissThresholdPx) {
                                    onDismissFractionChange(0f)
                                    onDismiss()
                                } else {
                                    dismissOffsetY = 0f
                                    onDismissFractionChange(0f)
                                }
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                val dragScale = (1f - (dismissOffsetY / (dismissThresholdPx * 4f)).coerceIn(0f, 0.18f))
                Image(bitmap.asImageBitmap(), "全屏本机图片", Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale * dragScale
                    scaleY = scale * dragScale
                    translationX = offset.x
                    translationY = offset.y + dismissOffsetY
                }, contentScale = ContentScale.Fit)
            }
        }
        Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Row(Modifier.padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { scale = (scale + 1f).coerceAtMost(5f) }) { Text("放大") }
                TextButton(onClick = { scale = 1f; offset = Offset.Zero }) { Text("适合屏幕") }
                Text("${scale.roundToInt()}×", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 8.dp))
                Text("双击/双指缩放 · 下滑关闭", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(end = 6.dp))
            }
        }
    } else if (result == null) Text("正在读取图片…")
    else {
        Text("图片文件已移除或损坏。恢复本机文件后可重试。")
        TextButton(onClick = { attempt++ }) { Text("重新读取图片") }
    }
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

/** A file-only player shared by audio cards and the viewer. It never marks media as listened. */
@Composable
internal fun LocalPlayback(
    file: File,
    video: Boolean = false,
    waveform: ByteArray? = null,
    isVoice: Boolean = false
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
    LaunchedEffect(playing) {
        while (playing) {
            delay(200)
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
    } }, update = { it.keepScreenOn = playing }, modifier = Modifier.viewerMediaBounds(ratio).semantics { contentDescription = "本机视频画面" })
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

/**
 * Full width in portrait, but never taller than half the screen (max 460dp), so that in landscape
 * the zoom / playback controls stay on screen. Width shrinks to keep the aspect ratio; centered.
 */
@Composable
internal fun Modifier.viewerMediaBounds(ratio: Float): Modifier {
    val cap = min(460.dp, (LocalConfiguration.current.screenHeightDp / 2).dp).coerceAtLeast(200.dp)
    return fillMaxWidth().wrapContentWidth(Alignment.CenterHorizontally).heightIn(max = cap).aspectRatio(ratio)
}

private fun playbackTime(ms: Int): String = String.format(Locale.ROOT, "%d:%02d", ms / 60000, ms / 1000 % 60)

/** P1-8: whether opening this media must consume (destroy) it afterwards. */
internal fun shouldConsumeSecretMedia(ttlSeconds: Int, outgoing: Boolean, repeatViewOnceEnabled: Boolean): Boolean =
    ttlSeconds > 0 && !outgoing && !repeatViewOnceEnabled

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
