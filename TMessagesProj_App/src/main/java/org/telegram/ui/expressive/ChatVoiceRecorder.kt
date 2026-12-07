package org.telegram.ui.expressive

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.MediaController
import org.telegram.messenger.NativeLoader
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

internal val LocalAudioPermissionRequester = staticCompositionLocalOf<(suspend () -> Boolean)?> { null }

internal fun hasRecordAudioPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

private sealed interface VoiceRecorderEngine {
    val file: File
    val mime: String
    fun currentAmplitude(): Float
    fun stop(keepFile: Boolean): ByteArray?
    fun cancelQuick()
}

private class NativeOpusRecorderEngine(
    override val file: File,
    private val audioRecord: AudioRecord,
    private val active: AtomicBoolean,
    private val deleteOnDiscard: AtomicBoolean,
    private val amplitudeRef: AtomicReference<Float>,
    private val worker: Thread
) : VoiceRecorderEngine {
    override val mime: String = "audio/ogg"

    override fun currentAmplitude(): Float = amplitudeRef.get()

    override fun stop(keepFile: Boolean): ByteArray? {
        if (!keepFile) deleteOnDiscard.set(true)
        active.set(false)
        runCatching { audioRecord.stop() }
        runCatching { worker.join(2500L) }
        return if (keepFile && file.isFile && file.length() > 0L) {
            runCatching { MediaController.getWaveform(file.absolutePath) }.getOrNull()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
    }

    override fun cancelQuick() {
        deleteOnDiscard.set(true)
        active.set(false)
        runCatching { audioRecord.stop() }
    }
}

private class AacFallbackRecorderEngine(
    override val file: File,
    private val mediaRecorder: MediaRecorder
) : VoiceRecorderEngine {
    override val mime: String = "audio/mp4"

    override fun currentAmplitude(): Float {
        val amp = runCatching { mediaRecorder.maxAmplitude }.getOrDefault(0)
        return (amp / 32767f).coerceIn(0.08f, 1f)
    }

    override fun stop(keepFile: Boolean): ByteArray? {
        runCatching { mediaRecorder.stop() }
        runCatching { mediaRecorder.reset() }
        runCatching { mediaRecorder.release() }
        if (!keepFile) file.delete()
        return null
    }

    override fun cancelQuick() {
        runCatching { mediaRecorder.stop() }
        runCatching { mediaRecorder.reset() }
        runCatching { mediaRecorder.release() }
        file.delete()
    }
}

@SuppressLint("MissingPermission")
private fun startNativeOpusEngine(output: File): VoiceRecorderEngine? {
    return runCatching {
        NativeLoader.initNativeLibs(ApplicationLoader.applicationContext)
        val sampleRate = 48_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null
        val bufferBytes = maxOf(minBuf, 1920 * 4)
        val audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferBytes
        )
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            return null
        }
        val mc = MediaController.getInstance()
        if (mc.startOpusRecord(output.absolutePath, sampleRate) == 0) {
            audioRecord.release()
            return null
        }
        val active = AtomicBoolean(true)
        val deleteOnDiscard = AtomicBoolean(false)
        val amplitudeRef = AtomicReference(0.08f)
        val frameBuffer = ByteBuffer.allocateDirect(1920).order(ByteOrder.LITTLE_ENDIAN)
        val readBuffer = ByteArray(1920)
        audioRecord.startRecording()
        val worker = Thread({
            try {
                while (active.get()) {
                    val read = audioRecord.read(readBuffer, 0, readBuffer.size)
                    if (read <= 0) continue
                    var sumSq = 0.0
                    val sampleCount = read / 2
                    for (i in 0 until sampleCount) {
                        val lo = readBuffer[i * 2].toInt() and 0xFF
                        val hi = readBuffer[i * 2 + 1].toInt()
                        val sample = ((hi shl 8) or lo).toShort().toDouble()
                        sumSq += sample * sample
                    }
                    if (sampleCount > 0) {
                        val rms = sqrt(sumSq / sampleCount).toFloat()
                        amplitudeRef.set((rms / 12000f).coerceIn(0.08f, 1f))
                    }
                    var pos = 0
                    while (pos < read) {
                        val space = frameBuffer.remaining()
                        val copyLen = minOf(space, read - pos)
                        frameBuffer.put(readBuffer, pos, copyLen)
                        pos += copyLen
                        if (!frameBuffer.hasRemaining()) {
                            frameBuffer.rewind()
                            mc.writeOpusFrame(frameBuffer, 1920)
                            frameBuffer.clear()
                        }
                    }
                }
                if (!deleteOnDiscard.get() && frameBuffer.position() > 0) {
                    val tailLen = frameBuffer.position()
                    frameBuffer.rewind()
                    mc.writeOpusFrame(frameBuffer, tailLen)
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { mc.stopOpusRecord() }
                runCatching { audioRecord.release() }
                if (deleteOnDiscard.get()) {
                    output.delete()
                }
            }
        }, "expressive-opus-rec")
        worker.start()
        NativeOpusRecorderEngine(output, audioRecord, active, deleteOnDiscard, amplitudeRef, worker)
    }.getOrNull()
}

@Composable
internal fun ChatVoiceRecorderBar(
    key: ChatKey,
    enabled: Boolean,
    voiceRestriction: String?,
    onVoiceReady: (DraftAttachment) -> Unit,
    showIdleButton: Boolean = true,
    triggerRecordNonce: Int = 0
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val permissionRequester = LocalAudioPermissionRequester.current
    val mediaActive = LocalChatMediaActive.current

    var recording by remember(key) { mutableStateOf(false) }
    var stopping by remember(key) { mutableStateOf(false) }
    var elapsedSeconds by remember(key) { mutableIntStateOf(0) }
    var amplitudeLevel by remember(key) { mutableFloatStateOf(0.08f) }
    var recordedFile by remember(key) { mutableStateOf<File?>(null) }
    var recordedMime by remember(key) { mutableStateOf("audio/ogg") }
    var recordedWaveform by remember(key) { mutableStateOf<ByteArray?>(null) }
    var engine by remember(key) { mutableStateOf<VoiceRecorderEngine?>(null) }
    var error by remember(key) { mutableStateOf<String?>(null) }

    fun finishStop(keepFile: Boolean) {
        val currentEngine = engine ?: return
        engine = null
        recording = false
        if (!keepFile) {
            currentEngine.cancelQuick()
            recordedFile?.delete()
            recordedFile = null
            recordedWaveform = null
            elapsedSeconds = 0
            return
        }
        stopping = true
        scope.launch {
            val wf = withContext(Dispatchers.IO) { currentEngine.stop(keepFile = true) }
            val file = currentEngine.file
            stopping = false
            if (!file.isFile || file.length() <= 0L) {
                file.delete()
                recordedFile = null
                recordedWaveform = null
                error = "录音时长过短，请重试。"
            } else {
                recordedFile = file
                recordedMime = currentEngine.mime
                recordedWaveform = wf
            }
        }
    }

    LaunchedEffect(mediaActive) {
        if (!mediaActive && recording) {
            finishStop(keepFile = true)
        }
    }
    DisposableEffect(key) {
        onDispose {
            engine?.cancelQuick()
            engine = null
            recordedFile?.delete()
            recordedFile = null
            recordedWaveform = null
        }
    }

    LaunchedEffect(recording) {
        if (recording) {
            val startMs = System.currentTimeMillis()
            while (recording) {
                elapsedSeconds = ((System.currentTimeMillis() - startMs) / 1000L).toInt()
                amplitudeLevel = engine?.currentAmplitude() ?: 0.08f
                delay(150)
            }
        }
    }

    fun startRecording() {
        error = null
        if (voiceRestriction != null) {
            error = voiceRestriction
            return
        }
        val dir = attachmentDirectory(context, key).apply { check(mkdirs() || isDirectory) }
        val oggOutput = File(dir, "voice_${UUID.randomUUID()}.ogg")
        val opus = startNativeOpusEngine(oggOutput)
        if (opus != null) {
            recordedFile = oggOutput
            recordedMime = opus.mime
            recordedWaveform = null
            engine = opus
            elapsedSeconds = 0
            recording = true
            return
        }
        oggOutput.delete()

        val m4aOutput = File(dir, "voice_${UUID.randomUUID()}.m4a")
        try {
            @Suppress("DEPRECATION")
            val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioEncodingBitRate(64_000)
            mr.setAudioSamplingRate(44_100)
            mr.setOutputFile(m4aOutput.absolutePath)
            mr.prepare()
            mr.start()
            recordedFile = m4aOutput
            recordedMime = "audio/mp4"
            recordedWaveform = null
            engine = AacFallbackRecorderEngine(m4aOutput, mr)
            elapsedSeconds = 0
            recording = true
        } catch (failure: Exception) {
            m4aOutput.delete()
            error = "无法启动录音：${failure.message ?: "请检查麦克风占用或系统权限"}"
        }
    }

    fun requestAndStartRecording() {
        error = null
        if (!enabled || stopping) return
        if (voiceRestriction != null) {
            error = voiceRestriction
            return
        }
        if (hasRecordAudioPermission(context)) {
            startRecording()
        } else if (permissionRequester != null) {
            scope.launch {
                val granted = runCatching { permissionRequester() }.getOrDefault(false)
                if (granted) startRecording()
                else error = "未获得麦克风权限，请在系统设置中开启录音权限后重试。"
            }
        } else {
            error = "未获得麦克风权限，请在系统设置中开启录音权限后重试。"
        }
    }

    LaunchedEffect(triggerRecordNonce) {
        if (triggerRecordNonce > 0 && !recording && !stopping && recordedFile == null) {
            requestAndStartRecording()
        }
    }

    if (recording || stopping) {
        Surface(
            color = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(ExpressiveIcons.Mic, contentDescription = "正在录音", modifier = Modifier.size(18.dp))
                Text(
                    if (stopping) "正在封装语音…" else String.format(Locale.ROOT, "录音中 %d:%02d", elapsedSeconds / 60, elapsedSeconds % 60),
                    style = MaterialTheme.typography.labelLarge
                )
                Box(
                    Modifier
                        .weight(1f)
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.2f))
                ) {
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(amplitudeLevel)
                            .clip(RoundedCornerShape(4.dp))
                            .background(MaterialTheme.colorScheme.tertiary)
                    )
                }
                TextButton(enabled = !stopping, onClick = { finishStop(keepFile = false) }) { Text("取消") }
                FilledTonalButton(
                    enabled = !stopping,
                    onClick = { finishStop(keepFile = true) },
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) { Text("停止试听") }
            }
        }
    } else if (recordedFile != null) {
        val file = recordedFile!!
        val ext = if (recordedMime == "audio/ogg") "ogg" else "m4a"
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    String.format(Locale.ROOT, "语音试听 · %d:%02d", elapsedSeconds / 60, elapsedSeconds % 60) +
                        if (recordedMime == "audio/ogg") " · Opus" else "",
                    style = MaterialTheme.typography.titleSmall
                )
                LocalPlayback(file, waveform = recordedWaveform, isVoice = true)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = {
                        file.delete()
                        recordedFile = null
                        recordedWaveform = null
                        elapsedSeconds = 0
                    }) { Text("丢弃") }
                    Spacer(Modifier.width(6.dp))
                    Button(
                        enabled = enabled && voiceRestriction == null,
                        shape = RoundedCornerShape(14.dp),
                        onClick = {
                            val attachment = DraftAttachment(
                                path = file.absolutePath,
                                name = "voice_${elapsedSeconds}s.$ext",
                                mime = recordedMime,
                                kind = "语音",
                                bytes = file.length(),
                                waveform = recordedWaveform
                            )
                            recordedFile = null
                            recordedWaveform = null
                            elapsedSeconds = 0
                            onVoiceReady(attachment)
                        }
                    ) { Text("加入语音草稿") }
                }
            }
        }
    } else if (showIdleButton) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilledTonalButton(
                enabled = enabled && voiceRestriction == null,
                shape = RoundedCornerShape(16.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.heightIn(min = 36.dp),
                onClick = ::requestAndStartRecording
            ) {
                Icon(ExpressiveIcons.Mic, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("录制语音", style = MaterialTheme.typography.labelMedium)
            }
            if (voiceRestriction != null) {
                Text(voiceRestriction, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    error?.let {
        Text(it, Modifier.padding(horizontal = 16.dp, vertical = 2.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}
