package org.telegram.ui.expressive

import android.graphics.Bitmap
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.telegram.messenger.AnimatedFileNative
import org.telegram.messenger.RLottieNative
import org.telegram.messenger.SharedConfig
import java.io.File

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
    // P2-A2: one stat per file instance instead of two on every recomposition.
    val (stamp, len) = remember(file) { (file?.lastModified() ?: 0L) to (file?.length() ?: 0L) }
    val cached = remember(file, stamp, len, maxPx) { ExpressiveBitmapCache.get(file, maxPx) }
    val imageBitmap by produceState(cached, file, stamp, len, maxPx) {
        value = if (file == null) null
        else ExpressiveBitmapCache.get(file, maxPx) ?: ExpressiveBitmapCache.getOrDecode(file, maxPx)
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

    DisposableEffect(file, stamp) {
        onDispose { frameBitmap = null }
    }

    LaunchedEffect(file, stamp, active, hostActive) {
        failed = false
        if (!file.isFile || file.length() <= 0L) {
            failed = true
            return@LaunchedEffect
        }
        val shouldAnimate = active && hostActive && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter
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
            val ring = Array(3) { Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888) }
            var lastRingImage: ImageBitmap? = null
            try {
                val frameCount = lottie.frameCount.coerceAtLeast(1)
                val fps = lottie.fps.coerceIn(15, 30)
                val stepMs = (1000L / fps).coerceAtLeast(33L)
                var ringIdx = 0
                var frame = 0
                lottie.getFrame(0, ring[0], true)
                if (!shouldAnimate || frameCount == 1) {
                    val still = ring[0].copy(Bitmap.Config.ARGB_8888, false).asImageBitmap()
                    withContext(Dispatchers.Main) { frameBitmap = still }
                    return@withContext
                }
                lastRingImage = ring[0].asImageBitmap()
                withContext(Dispatchers.Main) { frameBitmap = lastRingImage }
                while (isActive && hostActive && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter) {
                    delay(stepMs)
                    frame = (frame + 1) % frameCount
                    ringIdx = (ringIdx + 1) % ring.size
                    val rendered = lottie.getFrame(frame, ring[ringIdx], true)
                    if (rendered >= 0) {
                        val img = ring[ringIdx].asImageBitmap()
                        lastRingImage = img
                        withContext(Dispatchers.Main) { frameBitmap = img }
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    if (frameBitmap === lastRingImage) {
                        frameBitmap = null
                    }
                }
                lottie.recycle()
                // P2-A3: never recycle() ring bitmaps here — RenderThread may still draw the last frame.
                // They are released by GC once the composition no longer references them.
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

@Composable
internal fun AnimatedVideoFrameView(
    file: File,
    account: Int,
    active: Boolean,
    preserveNativeSize: Boolean,
    maxSidePx: Int = 360,
    fallbackImage: File? = null,
    contentDescription: String = "动图",
    modifier: Modifier = Modifier
) {
    val hostActive = LocalChatMediaActive.current
    val stamp = remember(file) { file.lastModified() }
    var frameBitmap by remember(file, stamp) { mutableStateOf<ImageBitmap?>(null) }
    var frameRotation by remember(file, stamp) { mutableFloatStateOf(0f) }
    var failed by remember(file, stamp) { mutableStateOf(false) }

    DisposableEffect(file, stamp) {
        onDispose { frameBitmap = null }
    }

    LaunchedEffect(file, stamp, active, hostActive) {
        failed = false
        if (!file.isFile || file.length() <= 0L) {
            failed = true
            return@LaunchedEffect
        }
        val shouldAnimate = active && hostActive && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter
        ExpressiveAnimationDecoders.permits.withPermit {
        withContext(Dispatchers.Default) {
            val params = IntArray(AnimatedFileNative.PARAM_NUM_COUNT)
            val decoder = runCatching {
                AnimatedFileNative.createDecoderFrom(file.absolutePath, params, account, 0L, null, false)
            }.getOrNull()
            if (decoder == null) {
                withContext(Dispatchers.Main) { failed = true }
                return@withContext
            }
            val dims = computeScaledFrameDimensions(decoder.width, decoder.height, preserveNativeSize, maxSidePx)
            if (dims == null) {
                decoder.recycle()
                withContext(Dispatchers.Main) { failed = true }
                return@withContext
            }
            val (bmpW, bmpH) = dims
            val rotation = decoder.rotation.toFloat()
            val ring = Array(3) { Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888) }
            var lastRingImage: ImageBitmap? = null
            try {
                val fps = decoder.fps.takeIf { it > 0 }?.coerceIn(12, 24) ?: 20
                val stepMs = (1000L / fps).coerceAtLeast(42L)
                var ringIdx = 0
                val okFirst = decoder.getVideoFrame(ring[0], false, 0f, 0f, true)
                if (okFirst == 0) {
                    withContext(Dispatchers.Main) { failed = true }
                    return@withContext
                }
                if (!shouldAnimate) {
                    val still = ring[0].copy(Bitmap.Config.ARGB_8888, false).asImageBitmap()
                    withContext(Dispatchers.Main) {
                        frameRotation = rotation
                        frameBitmap = still
                    }
                    return@withContext
                }
                lastRingImage = ring[0].asImageBitmap()
                withContext(Dispatchers.Main) {
                    frameRotation = rotation
                    frameBitmap = lastRingImage
                }
                while (isActive && hostActive && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter) {
                    delay(stepMs)
                    ringIdx = (ringIdx + 1) % ring.size
                    val ok = decoder.getVideoFrame(ring[ringIdx], false, 0f, 0f, true)
                    if (ok != 0) {
                        val img = ring[ringIdx].asImageBitmap()
                        lastRingImage = img
                        withContext(Dispatchers.Main) { frameBitmap = img }
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    if (frameBitmap === lastRingImage) {
                        frameBitmap = null
                    }
                }
                decoder.recycle()
                // P2-A3: ring bitmaps are left to GC (see AnimatedLottieStickerView).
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
    onOpen: (() -> Unit)? = null
) {
    val active = LocalChatMediaActive.current
    val ratio = if (media.width > 0 && media.height > 0) {
        (media.width.toFloat() / media.height.toFloat()).coerceIn(0.6f, 2.0f)
    } else 1.4f
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(ratio)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier)
    ) {
        val file = media.file
        when {
            file != null -> AnimatedVideoFrameView(
                file = file,
                account = accountSlot,
                active = active,
                preserveNativeSize = false,
                maxSidePx = 360,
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
            else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("GIF 缓存中…", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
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
