package org.telegram.ui.expressive

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.telegram.messenger.AnimatedFileNative
import org.telegram.messenger.RLottieNative
import org.telegram.messenger.SharedConfig
import java.io.File
import java.util.concurrent.TimeUnit

internal fun computeScaledFrameDimensions(
    srcWidth: Int,
    srcHeight: Int,
    preserveNativeSize: Boolean,
    maxSidePx: Int
): Pair<Int, Int>? {
    if (srcWidth <= 0 || srcHeight <= 0 || srcWidth > 4096 || srcHeight > 4096) return null
    if (preserveNativeSize) {
        return srcWidth to srcHeight
    }
    val maxDim = maxOf(srcWidth, srcHeight)
    val scale = if (maxDim > maxSidePx) maxSidePx.toFloat() / maxDim.toFloat() else 1f
    val w = ((srcWidth * scale).toInt() and 0x7FFFFFFE).coerceAtLeast(2)
    val h = ((srcHeight * scale).toInt() and 0x7FFFFFFE).coerceAtLeast(2)
    return w to h
}

internal object ExpressiveAnimationDecoders {
    const val MAX_CONCURRENT = 3
    val permits = Semaphore(MAX_CONCURRENT)
}

/**
 * P2-A3: scale for a bitmap laid out with ContentScale.Fit in a box and then rotated by [rotation].
 * 0°/180° need no correction; for 90°/270° the rotated content must fit the box with swapped sides.
 */
internal fun rotatedFitScale(bitmapW: Int, bitmapH: Int, rotation: Float, boxW: Float, boxH: Float): Float {
    val quarter = ((rotation.toInt() % 360) + 360) % 360
    if (quarter != 90 && quarter != 270) return 1f
    if (bitmapW <= 0 || bitmapH <= 0 || boxW <= 0f || boxH <= 0f || !boxW.isFinite() || !boxH.isFinite()) return 1f
    val fit = minOf(boxW / bitmapW, boxH / bitmapH)
    val fittedW = bitmapW * fit
    val fittedH = bitmapH * fit
    return minOf(boxW / fittedH, boxH / fittedW)
}

@Composable
internal fun StaticBitmapImage(
    file: File?,
    contentDescription: String,
    maxPx: Int = 512,
    contentScale: ContentScale = ContentScale.Fit,
    modifier: Modifier = Modifier
) {
    val cached = remember(file, maxPx) { ExpressiveBitmapCache.getCached(file?.absolutePath, maxPx) }
    val imageBitmap by produceState(cached, file, maxPx) {
        value = if (file == null) null
        else kotlinx.coroutines.withContext(Dispatchers.IO) { ExpressiveBitmapCache.get(file, maxPx) }
            ?: ExpressiveBitmapCache.getOrDecode(file, maxPx)
    }
    if (imageBitmap != null) {
        Image(
            bitmap = imageBitmap!!,
            contentDescription = contentDescription,
            contentScale = contentScale,
            modifier = modifier
        )
    }
}

@Composable
internal fun AnimatedLottieStickerView(
    file: File,
    active: Boolean,
    sizePx: Int = 256,
    fallbackImage: File? = null,
    fallbackEmoji: String = "",
    modifier: Modifier = Modifier
) {
    val hostActive = LocalChatMediaActive.current
    val stamp = remember(file) { file.lastModified() }
    var frameBitmap by remember(file, stamp) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(file, stamp) { mutableStateOf(false) }
    val stoppedAt = remember(file, stamp) { longArrayOf(0L) }

    DisposableEffect(file, stamp) {
        onDispose { frameBitmap = null }
    }

    LaunchedEffect(file, stamp, active, hostActive) {
        val animate = active && hostActive && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter
        if (!animate && frameBitmap != null) return@LaunchedEffect // A pause keeps the picture it stopped at.
        failed = false
        if (!file.isFile || file.length() <= 0L) {
            failed = true
            return@LaunchedEffect
        }
        // P2-A3: at most 3 native animation decoders run at once; others keep their static fallback.
        ExpressiveAnimationDecoders.permits.withPermit {
        withContext(Dispatchers.Default) {
            val lottie = runCatching {
                RLottieNative.createFromFile(file.absolutePath, null, sizePx, sizePx, false, null, true, 0)
            }.getOrNull()
            if (lottie == null || lottie.frameCount <= 0) {
                lottie?.recycle()
                withContext(Dispatchers.Main) { failed = true }
                return@withContext
            }
            try {
                val clock = LottieClock(lottie.fps, lottie.frameCount)
                val still = !animate || lottie.frameCount == 1
                // One picture is on screen and the one before may still be drawn there, so the next needs a third bitmap.
                // None of them is ever recycled by hand (P2-A3): the GC takes them once nothing draws them anymore.
                val ring = Array(if (still) 1 else 3) { Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888) }
                var picture = stoppedAt[0]
                var turn = 0
                lottie.getFrame(clock.frame(picture), ring[0], true)
                withContext(Dispatchers.Main) { frameBitmap = ring[0].asImageBitmap() }
                val started = SystemClock.uptimeMillis() - clock.dueMs(picture)
                while (!still && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter) {
                    ensureActive()
                    picture = clock.after(picture, SystemClock.uptimeMillis() - started)
                    turn = (turn + 1) % ring.size
                    val drawn = lottie.getFrame(clock.frame(picture), ring[turn], true) >= 0
                    delay(started + clock.dueMs(picture) - SystemClock.uptimeMillis())
                    if (drawn) withContext(Dispatchers.Main) {
                        frameBitmap = ring[turn].asImageBitmap()
                        stoppedAt[0] = picture
                    }
                }
            } finally {
                lottie.recycle()
            }
        }
        }
    }

    val current = frameBitmap
    if (current != null) {
        Image(
            bitmap = current,
            contentDescription = if (fallbackEmoji.isNotBlank()) "动态贴纸 $fallbackEmoji" else "动态贴纸",
            contentScale = ContentScale.Fit,
            modifier = modifier
        )
    } else if (fallbackImage != null) {
        StaticBitmapImage(fallbackImage, "贴纸预览", modifier = modifier)
    } else {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(
                fallbackEmoji.ifBlank { if (failed) "贴纸" else "…" },
                style = MaterialTheme.typography.headlineSmall
            )
        }
    }
}

/**
 * Decodes a looping video and hands over each picture when it is due, until the caller is cancelled. With [animate] off, or
 * for a video of a single picture, there is only one. False when the file cannot be played.
 */
internal suspend fun playVideoFile(
    file: File,
    account: Int,
    preserveNativeSize: Boolean,
    maxSidePx: Int,
    animate: Boolean = true,
    fromMs: Long = 0L,
    show: suspend (picture: Bitmap, rotation: Float, time: Long) -> Unit
): Boolean = withContext(Dispatchers.Default) {
    if (!file.isFile || file.length() <= 0L) return@withContext false
    val params = IntArray(AnimatedFileNative.PARAM_NUM_COUNT)
    val decoder = runCatching {
        AnimatedFileNative.createDecoderFrom(file.absolutePath, params, account, 0L, null, false)
    }.getOrNull() ?: return@withContext false
    try {
        val (width, height) = computeScaledFrameDimensions(decoder.width, decoder.height, preserveNativeSize, maxSidePx)
            ?: return@withContext false
        val rotation = decoder.rotation.toFloat()
        // P2-A3: never recycled by hand, the screen may still draw the last ones; the GC takes them after that.
        val buffers = arrayOfNulls<Bitmap>(VIDEO_BUFFERS)
        var shown = false
        if (fromMs > 0L) decoder.seekToMs(fromMs, true)
        playVideoFrames(
            frameMs = 1000L / (decoder.fps.takeIf { it in 1..240 } ?: 20),
            durationMs = decoder.getDuration(TimeUnit.MILLISECONDS).toLong(),
            now = SystemClock::uptimeMillis,
            wait = { delay(it) },
            decode = { buffer ->
                val ended = shown && (!animate || decoder.isStaticVideoDetected || SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter)
                val bitmap = buffers[buffer] ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { buffers[buffer] = it }
                when {
                    ended -> null
                    // One broken frame does not stop the rest.
                    (1..3).any { decoder.getVideoFrame(bitmap, false, 0f, 0f, true) != 0 } -> decoder.getProgress(TimeUnit.MILLISECONDS).toLong()
                    else -> null
                }
            },
            show = { buffer, time ->
                show(checkNotNull(buffers[buffer]), rotation, time)
                shown = true
            }
        )
        shown
    } finally {
        decoder.recycle()
    }
}

@Composable
internal fun AnimatedVideoFrameView(
    file: File,
    account: Int,
    active: Boolean,
    preserveNativeSize: Boolean,
    maxSidePx: Int = 640, // Drawing it smaller than it is takes longer, not shorter.
    fallbackImage: File? = null,
    contentDescription: String = "动图",
    modifier: Modifier = Modifier
) {
    val hostActive = LocalChatMediaActive.current
    val stamp = remember(file) { file.lastModified() }
    var frameBitmap by remember(file, stamp) { mutableStateOf<ImageBitmap?>(null) }
    var frameRotation by remember(file, stamp) { mutableFloatStateOf(0f) }
    var failed by remember(file, stamp) { mutableStateOf(false) }
    val stoppedAt = remember(file, stamp) { longArrayOf(0L) }

    DisposableEffect(file, stamp) {
        onDispose { frameBitmap = null }
    }

    LaunchedEffect(file, stamp, active, hostActive) {
        val animate = active && hostActive && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter
        if (!animate && frameBitmap != null) return@LaunchedEffect // A pause keeps the picture it stopped at.
        failed = false
        ExpressiveAnimationDecoders.permits.withPermit {
            failed = !playVideoFile(file, account, preserveNativeSize, maxSidePx, animate, stoppedAt[0]) { picture, rotation, time ->
                withContext(Dispatchers.Main) {
                    frameRotation = rotation
                    frameBitmap = picture.asImageBitmap()
                    stoppedAt[0] = time
                }
            }
        }
    }

    val current = frameBitmap
    if (current != null) {
        // P2-A3: a 90°/270° rotated frame is scaled so the rotated content still fits the slot.
        BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
            val boxW = constraints.maxWidth.toFloat()
            val boxH = constraints.maxHeight.toFloat()
            val fit = rotatedFitScale(current.width, current.height, frameRotation, boxW, boxH)
            Image(
                bitmap = current,
                contentDescription = contentDescription,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    rotationZ = frameRotation
                    scaleX = fit
                    scaleY = fit
                }
            )
        }
    } else if (fallbackImage != null) {
        StaticBitmapImage(fallbackImage, contentDescription, modifier = modifier)
    } else {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(
                if (failed) "无法加载动图" else "正在加载动图…",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
internal fun StickerBubbleView(
    media: CachedMedia,
    accountSlot: Int,
    onOpen: (() -> Unit)? = null
) {
    val active = LocalChatMediaActive.current
    val stickerModifier = Modifier
        .sizeIn(minWidth = 112.dp, minHeight = 112.dp, maxWidth = 176.dp, maxHeight = 176.dp)
        .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier)
    Box(modifier = stickerModifier, contentAlignment = Alignment.Center) {
        val file = media.file
        when {
            file != null && media.isAnimatedSticker -> AnimatedLottieStickerView(
                file = file,
                active = active,
                sizePx = 280,
                fallbackImage = media.image,
                fallbackEmoji = media.stickerEmoji,
                modifier = Modifier.fillMaxSize()
            )
            file != null && media.isVideoSticker -> AnimatedVideoFrameView(
                file = file,
                account = accountSlot,
                active = active,
                preserveNativeSize = true,
                fallbackImage = media.image,
                contentDescription = media.title,
                modifier = Modifier.fillMaxSize()
            )
            (media.image ?: file) != null -> StaticBitmapImage(
                file = media.image ?: file,
                contentDescription = media.title,
                maxPx = 512,
                modifier = Modifier.fillMaxSize()
            )
            else -> Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Column(
                    Modifier.padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(media.stickerEmoji.ifBlank { "🎭" }, style = MaterialTheme.typography.headlineMedium)
                    Text("贴纸缓存中", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun GifBubbleView(
    media: CachedMedia,
    accountSlot: Int,
    onOpen: (() -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    transfer: (@Composable () -> Unit)? = null
) {
    val active = LocalChatMediaActive.current
    val preview = rememberInlinePreview(media.preview)
    Box(
        modifier = Modifier
            .pictureBounds(pictureRatio(media.width, media.height) ?: 1.4f)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(if (onOpen != null) Modifier.combinedClickable(onLongClick = onLongPress, onClick = onOpen) else Modifier)
    ) {
        val file = media.file
        if (preview != null) Image(preview, contentDescription = media.title.takeIf { file == null && media.image == null }, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        when {
            file != null -> AnimatedVideoFrameView(
                file = file,
                account = accountSlot,
                active = active,
                preserveNativeSize = false,
                fallbackImage = media.image,
                contentDescription = media.title,
                modifier = Modifier.fillMaxSize()
            )
            media.image != null -> StaticBitmapImage(
                file = media.image,
                contentDescription = media.title,
                maxPx = 512,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
        if (transfer != null) Box(Modifier.align(Alignment.Center).padding(8.dp)) { transfer() }
        Surface(
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.align(Alignment.TopStart).padding(6.dp)
        ) {
            Text(
                "GIF",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FramelessStickerBubbleContainer(
    message: CachedMessage,
    accountSlot: Int,
    mine: Boolean,
    timeLabel: String,
    selected: Boolean,
    onOpenViewer: (() -> Unit)?,
    onLongPress: () -> Unit,
    onClickAction: (() -> Unit)?
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(18.dp))
            .then(
                if (selected) Modifier.background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f))
                else Modifier
            )
            .combinedClickable(
                onClick = { onClickAction?.invoke() ?: onOpenViewer?.invoke() },
                onLongClick = onLongPress
            )
            .padding(4.dp)
    ) {
        val media = message.media ?: return@Box
        StickerBubbleView(media, accountSlot, onOpen = null)
        Surface(
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.align(if (mine) Alignment.BottomEnd else Alignment.BottomStart).padding(2.dp)
        ) {
            Text(
                timeLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
    }
}
