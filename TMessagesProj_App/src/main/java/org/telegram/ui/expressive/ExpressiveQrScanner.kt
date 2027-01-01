package org.telegram.ui.expressive

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/** P2-B1: tg://login?token=… (or https://t.me/login?token=…) → raw token bytes. */
internal fun parseLoginTokenFromQr(text: String): ByteArray? {
    val trimmed = text.trim()
    val lower = trimmed.lowercase()
    if (!lower.startsWith("tg://login") && !lower.startsWith("tg:login")) return null
    val query = trimmed.substringAfter('?', "")
    val token = query.split('&').firstOrNull { it.startsWith("token=") }?.substringAfter("token=") ?: return null
    return decodeBase64Url(java.net.URLDecoder.decode(token, "UTF-8"))?.takeIf { it.isNotEmpty() }
}

private val QR_HINTS = mapOf(
    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
    DecodeHintType.TRY_HARDER to true
)

internal fun decodeQr(source: LuminanceSource): String? {
    val reader = QRCodeReader()
    for (candidate in listOf(source, source.invert())) {
        val text = runCatching { reader.decode(BinaryBitmap(HybridBinarizer(candidate)), QR_HINTS).text }.getOrNull()
        reader.reset()
        if (!text.isNullOrBlank()) return text
    }
    return null
}

internal fun decodeQrFromBitmap(bitmap: Bitmap): String? {
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    return decodeQr(RGBLuminanceSource(bitmap.width, bitmap.height, pixels))
}

private fun decodeQrFromUri(context: Context, uri: Uri): String? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2
    val bmp = context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
    } ?: return null
    return try { decodeQrFromBitmap(bmp) } finally { bmp.recycle() }
}

/** Camera2 preview + ImageReader(YUV) analyser; decodes at most every 250ms on its own thread. */
private class QrCameraController(
    private val context: Context,
    private val onDecoded: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    private val thread = HandlerThread("expressive-qr").apply { start() }
    private val handler = Handler(thread.looper)
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private val delivered = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private var lastDecodeAt = 0L
    var previewSize: Size = Size(1280, 720)
        private set
    var sensorOrientation = 90
        private set

    private fun pickCamera(manager: CameraManager): Pair<String, Size>? {
        val candidates = manager.cameraIdList.mapNotNull { id ->
            val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return@mapNotNull null
            val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: -1
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return@mapNotNull null
            val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
            val best = sizes.filter { it.width <= 1920 && it.height <= 1080 }
                .minByOrNull { kotlin.math.abs(it.width * it.height - 1280 * 720) } ?: sizes.firstOrNull()
                ?: return@mapNotNull null
            val priority = when (facing) {
                CameraCharacteristics.LENS_FACING_BACK -> 0
                CameraCharacteristics.LENS_FACING_FRONT -> 1
                else -> 2
            }
            Triple(priority, id, best)
        }.sortedBy { it.first }
        return candidates.firstOrNull()?.let { it.second to it.third }
    }

    private fun closeCameraResourcesLocked() {
        runCatching { session?.close() }; session = null
        runCatching { camera?.close() }; camera = null
        runCatching { reader?.close() }; reader = null
        runCatching { previewSurface?.release() }; previewSurface = null
    }

    @android.annotation.SuppressLint("MissingPermission")
    fun start(texture: SurfaceTexture) {
        if (released.get()) return
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val (id, size) = runCatching { pickCamera(manager) }.getOrNull() ?: run { onError(ExCommon.noAvailableCameraFound); return }
        previewSize = size
        sensorOrientation = runCatching { manager.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) }.getOrNull() ?: 90
        delivered.set(false)
        val imageReader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
        texture.setDefaultBufferSize(size.width, size.height)
        val surface = Surface(texture)
        handler.post {
            if (released.get()) {
                runCatching { imageReader.close() }
                runCatching { surface.release() }
                return@post
            }
            closeCameraResourcesLocked()
            reader = imageReader
            previewSurface = surface
            imageReader.setOnImageAvailableListener({ r ->
                val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    val now = SystemClock.elapsedRealtime()
                    if (delivered.get() || now - lastDecodeAt < 250) return@setOnImageAvailableListener
                    lastDecodeAt = now
                    val plane = image.planes[0]
                    val w = image.width
                    val h = image.height
                    val rowStride = plane.rowStride
                    val buffer = plane.buffer
                    val luma = ByteArray(w * h)
                    for (row in 0 until h) {
                        buffer.position(row * rowStride)
                        buffer.get(luma, row * w, w)
                    }
                    val text = decodeQr(PlanarYUVLuminanceSource(luma, w, h, 0, 0, w, h, false))
                    if (text != null && delivered.compareAndSet(false, true)) onDecoded(text)
                } catch (_: Exception) {
                } finally {
                    image.close()
                }
            }, handler)
            runCatching {
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (released.get() || previewSurface !== surface) { device.close(); return }
                        camera = device
                        @Suppress("DEPRECATION")
                        device.createCaptureSession(listOf(surface, imageReader.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (released.get() || camera !== device) return
                                session = s
                                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(surface)
                                    addTarget(imageReader.surface)
                                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                }
                                runCatching { s.setRepeatingRequest(req.build(), null, handler) }
                            }

                            override fun onConfigureFailed(s: CameraCaptureSession) = onError(ExCommon.failedToConfigureCameraPreview)
                        }, handler)
                    }

                    override fun onDisconnected(device: CameraDevice) { device.close(); if (camera === device) camera = null }
                    override fun onError(device: CameraDevice, error: Int) { device.close(); if (camera === device) camera = null; onError(ExCommon.failedToOpenCamera(error)) }
                }, handler)
            }.onFailure { onError(failureText(it, ExCommon.cameraDidnTOpen)) }
        }
    }

    fun stopPreview() {
        if (released.get()) return
        handler.post { closeCameraResourcesLocked() }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        handler.post {
            closeCameraResourcesLocked()
            thread.quitSafely()
        }
    }
}

/**
 * The camera turns its picture upright for a device that is held the way it was made. This turns it on with the screen, and lets it
 * fill the view without stretching it.
 */
private fun TextureView.turnPicture(picture: Size, sensorOrientation: Int, rotation: Int) {
    if (width == 0 || height == 0) return
    val across = sensorOrientation % 180 == 0
    val pictureWidth = (if (across) picture.width else picture.height).toFloat()
    val pictureHeight = (if (across) picture.height else picture.width).toFloat()
    val sideways = rotation % 2 != 0
    val scale = maxOf(width / (if (sideways) pictureHeight else pictureWidth), height / (if (sideways) pictureWidth else pictureHeight))
    setTransform(Matrix().apply {
        setScale(pictureWidth / width, pictureHeight / height)
        postTranslate(-pictureWidth / 2, -pictureHeight / 2)
        postRotate(-90f * rotation)
        postScale(scale, scale)
        postTranslate(width / 2f, height / 2f)
    })
}

/** P2-B1: full-screen scanner; also decodes a QR picked from the gallery. */
@Composable
internal fun QrScannerDialog(onResult: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val requestPermissions = LocalPermissionsRequester.current
    val pickImage = LocalImageUriPicker.current
    val scope = rememberCoroutineScope()
    var permission by remember { mutableStateOf<Boolean?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val latestResult by rememberUpdatedState(onResult)
    val wide = LocalConfiguration.current.run { screenWidthDp > screenHeightDp }
    LaunchedEffect(Unit) {
        permission = requestPermissions?.invoke(arrayOf(Manifest.permission.CAMERA)) ?: false
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(
                Modifier.fillMaxSize().systemBarsPadding().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(ExCommon.scanLoginQrCode, style = MaterialTheme.typography.titleLarge)
                Text(
                    ExCommon.openTelegramDesktopOrWebTelegram,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Box(
                    // No higher than what is left, so that the buttons below stay in view.
                    Modifier.weight(1f, fill = false)
                        .then(if (wide) Modifier.aspectRatio(1f, matchHeightConstraintsFirst = true) else Modifier.aspectRatio(3f / 4f)).clip(RoundedCornerShape(24.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    when (permission) {
                        null -> CircularProgressIndicator()
                        false -> Text(ExCommon.cameraPermissionDeniedYouCanChoose, Modifier.padding(16.dp))
                        true -> {
                            val controller = remember {
                                QrCameraController(
                                    context,
                                    onDecoded = { text -> android.os.Handler(android.os.Looper.getMainLooper()).post { latestResult(text) } },
                                    onError = { msg -> android.os.Handler(android.os.Looper.getMainLooper()).post { error = msg } }
                                )
                            }
                            DisposableEffect(controller) { onDispose { controller.release() } }
                            val qrLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
                            var textureRef by remember { mutableStateOf<TextureView?>(null) }
                            DisposableEffect(qrLifecycle, controller) {
                                val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
                                    when (event) {
                                        androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> controller.stopPreview()
                                        androidx.lifecycle.Lifecycle.Event.ON_RESUME -> {
                                            textureRef?.takeIf { it.isAvailable }?.surfaceTexture?.let { controller.start(it) }
                                        }
                                        else -> Unit
                                    }
                                }
                                qrLifecycle.addObserver(obs)
                                onDispose { qrLifecycle.removeObserver(obs) }
                            }
                            AndroidView(
                                factory = { ctx ->
                                    TextureView(ctx).apply {
                                        textureRef = this
                                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                            private fun turn() = turnPicture(controller.previewSize, controller.sensorOrientation, display?.rotation ?: 0)
                                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { controller.start(st); turn() }
                                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = turn()

                                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { controller.stopPreview(); return true }
                                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (pickImage != null) {
                        FilledTonalButton(onClick = {
                            scope.launch {
                                val uri = runCatching { pickImage() }.getOrNull() ?: return@launch
                                val text = withContext(Dispatchers.Default) { runCatching { decodeQrFromUri(context, uri) }.getOrNull() }
                                if (text != null) latestResult(text) else error = ExCommon.noQrCodeFoundInThe
                            }
                        }) { Text(ExCommon.chooseFromGallery) }
                    }
                    OutlinedButton(onClick = onDismiss) { Text(Ex.cancel) }
                }
            }
        }
    }
}
