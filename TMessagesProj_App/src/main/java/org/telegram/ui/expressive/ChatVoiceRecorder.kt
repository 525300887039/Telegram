package org.telegram.ui.expressive

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

internal val LocalAudioPermissionRequester = staticCompositionLocalOf<(suspend () -> Boolean)?> { null }

internal fun hasRecordAudioPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

/**
 * P0-5: audio.c keeps the Opus encoder / Ogg stream in process-wide statics. Only one native session may
 * exist at a time: a new recording waits for the previous worker to finish cleanupRecorder(), stale sessions
 * never touch the encoder, and getWaveform() shares the same mutex.
 */
internal object ExpressiveOpusCoordinator {
    private val nativeLock = Any()
    private val sessionToken = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var lastWorker: Thread? = null
    private var focusRequest: Any? = null

    /** Returns false when the previous native session did not finish in time (caller must not start). */
    fun awaitPreviousSession(timeoutMs: Long = 3000L): Boolean {
        val previous = lastWorker ?: return true
        if (previous.isAlive) runCatching { previous.join(timeoutMs) }
        return !previous.isAlive
    }

    fun newSession(): Long = sessionToken.incrementAndGet()
    fun isCurrent(token: Long): Boolean = sessionToken.get() == token
    fun registerWorker(worker: Thread) { lastWorker = worker }

    fun <T> withNative(block: () -> T): T = synchronized(nativeLock) { block() }

    fun waveform(path: String): ByteArray? = withNative {
        runCatching { MediaController.getWaveform(path) }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun requestFocus(context: Context) {
        runCatching {
            val mc = MediaController.getInstance()
            mc.composerRecording = true
            // Without fading out, which would be heard at the beginning of the recording.
            mc.playingMessageObject?.let { if (!mc.isMessagePaused) mc.pauseMessage(it, false) }
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    ).build()
                am.requestAudioFocus(req)
                focusRequest = req
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                focusRequest = Unit
            }
        }
    }

    fun abandonFocus(context: Context) {
        runCatching { MediaController.getInstance().composerRecording = false }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return
        val req = focusRequest ?: return
        focusRequest = null
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && req is android.media.AudioFocusRequest) am.abandonAudioFocusRequest(req)
            else @Suppress("DEPRECATION") am.abandonAudioFocus(null)
        }
    }
}

/** P0-5: the Ogg EOS packet must always be written for a kept recording, even when the tail is empty. */
internal fun shouldWriteOpusTail(discarded: Boolean): Boolean = !discarded

internal interface VoiceRecorderEngine {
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
            ExpressiveOpusCoordinator.waveform(file.absolutePath)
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

/** Must be called off the main thread (JNI init + waiting for the previous session). */
@SuppressLint("MissingPermission")
private fun startNativeOpusEngine(output: File): VoiceRecorderEngine? {
    if (!ExpressiveOpusCoordinator.awaitPreviousSession()) return null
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
        val token = ExpressiveOpusCoordinator.newSession()
        if (ExpressiveOpusCoordinator.withNative { mc.startOpusRecord(output.absolutePath, sampleRate) } == 0) {
            audioRecord.release()
            return null
        }
        try {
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
                                if (ExpressiveOpusCoordinator.isCurrent(token)) {
                                    ExpressiveOpusCoordinator.withNative { mc.writeOpusFrame(frameBuffer, 1920) }
                                }
                                frameBuffer.clear()
                            }
                        }
                    }
                    if (shouldWriteOpusTail(deleteOnDiscard.get()) && ExpressiveOpusCoordinator.isCurrent(token)) {
                        // len/2 < frame_size marks the final packet: audio.c writes e_o_s=1 with the exact granulepos
                        // and flushes the Ogg page, even when tailLen == 0.
                        val tailLen = frameBuffer.position()
                        frameBuffer.rewind()
                        ExpressiveOpusCoordinator.withNative { mc.writeOpusFrame(frameBuffer, tailLen) }
                    }
                } catch (_: Throwable) {
                } finally {
                    if (ExpressiveOpusCoordinator.isCurrent(token)) {
                        runCatching { ExpressiveOpusCoordinator.withNative { mc.stopOpusRecord() } }
                    }
                    runCatching { audioRecord.release() }
                    if (deleteOnDiscard.get()) {
                        output.delete()
                    }
                }
            }, "expressive-opus-rec")
            ExpressiveOpusCoordinator.registerWorker(worker)
            worker.start()
            NativeOpusRecorderEngine(output, audioRecord, active, deleteOnDiscard, amplitudeRef, worker)
        } catch (t: Throwable) {
            if (ExpressiveOpusCoordinator.isCurrent(token)) {
                runCatching { ExpressiveOpusCoordinator.withNative { mc.stopOpusRecord() } }
            }
            runCatching { audioRecord.release() }
            output.delete()
            throw t
        }
    }.getOrNull()
}

/** A finished recording that is not part of a draft yet. */
internal class VoiceRecording(val file: File, val mime: String, val waveform: ByteArray?, val seconds: Int) {
    fun attachment() = DraftAttachment(
        path = file.absolutePath,
        name = "voice_${seconds}s.${if (mime == "audio/ogg") "ogg" else "m4a"}",
        mime = mime,
        kind = MediaKind.Voice,
        bytes = file.length(),
        waveform = waveform
    )
}

@Stable
internal class VoiceRecorderController(
    private val context: Context,
    private val key: ChatKey,
    private val store: ChatDraftStore?,
    private val startEngine: (File) -> VoiceRecorderEngine? = ::startNativeOpusEngine,
    private val hasAudioPermission: () -> Boolean = { hasRecordAudioPermission(context) },
    private val recordingDir: () -> File = { attachmentDirectory(context, key) },
    private val scope: CoroutineScope = submissionScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val startFallbackEngine: ((File) -> VoiceRecorderEngine?)? = null
) {
    var permissionRequester: (suspend () -> Boolean)? = null
    var enabled by mutableStateOf(true)
    /** Something else is attached to the draft. A recording would take its place. */
    var occupied by mutableStateOf(false)
    var voiceRestriction by mutableStateOf<String?>(null)
    /** Takes over a recording, to be sent right away if the second value is true. */
    var onVoiceReady: (DraftAttachment, Boolean) -> Unit = { _, _ -> }
    /** Whether letting go of the button sends as well, and does not only put the recording into the draft. */
    var sendOnRelease = true

    var recording by mutableStateOf(false)
        private set
    var stopping by mutableStateOf(false)
        private set
    var elapsedSeconds by mutableIntStateOf(0)
    var amplitudeLevel by mutableFloatStateOf(0.08f)
    var engine by mutableStateOf<VoiceRecorderEngine?>(null)
        private set
    /** Finished, and to be listened to before it becomes part of the draft. */
    var recorded by mutableStateOf<VoiceRecording?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    /** Something to know that is no failure. */
    var hint by mutableStateOf<String?>(null)
        private set
    private var starting = false
    private var requestingPermission = false
    /** The gesture was called off while the recorder was still starting. */
    private var dropped = false
    /** When the recorder began to listen. */
    private var startedAt = 0L
    /** P2-B2: hold-to-talk: release sends; slide up locks; slide left cancels. */
    var holdActive by mutableStateOf(false)
        private set
    var holdLocked by mutableStateOf(false)
        private set
    var lockProgress by mutableFloatStateOf(0f)
        private set
    var cancelProgress by mutableFloatStateOf(0f)
        private set
    var usedAacFallback by mutableStateOf(false)
        private set
    private var recordingBase: LocalChatDraft? = null
    var replace by mutableStateOf<LocalChatDraft?>(null)
        private set

    /** The chat is not on the screen any more. */
    private var left = false
    /** The app is in the background, where it must not record. */
    private var away = false

    val free: Boolean get() = !recording && !stopping && recorded == null

    /** The draft can take a recording. */
    val wanted: Boolean get() = enabled && !occupied && voiceRestriction == null

    /** The composer is on the screen. A recording that was not used when the chat was left is there again. */
    fun enter() {
        left = false
        if (free && engine == null && !starting) recorded = store?.keptRecording(key)
    }

    /** The chat is left, or the app was locked. What was recorded so far waits for the chat to be opened again. */
    fun leave() {
        left = true
        finishStop(keepFile = true)
    }

    fun pause() {
        away = true
        finishStop(keepFile = true)
    }

    fun resume() { away = false }

    fun closeNote() { error = null; hint = null }

    /** [attach]: it goes into the draft without being listened to first, and with [send] on to the chat. */
    fun finishStop(keepFile: Boolean, attach: Boolean = false, send: Boolean = false) {
        val current = engine ?: return
        val fallbackUsed = usedAacFallback || current.mime != "audio/ogg"
        engine = null
        recording = false
        holdActive = false
        holdLocked = false
        resetHoldDrag()
        ExpressiveOpusCoordinator.abandonFocus(context)
        if (!keepFile) {
            current.cancelQuick()
            elapsedSeconds = 0
            usedAacFallback = false
            return
        }
        stopping = true
        // Of no composition: the recording is finished and kept even if the chat is closed meanwhile.
        scope.launch {
            val waveform = withContext(ioDispatcher) { current.stop(keepFile = true) }
            stopping = false
            if (!current.file.isFile || current.file.length() <= 0L) {
                current.file.delete()
                usedAacFallback = false
                hint = VOICE_TOO_SHORT
                return@launch
            }
            usedAacFallback = fallbackUsed
            recorded = VoiceRecording(current.file, current.mime, waveform, elapsedSeconds)
            store?.keepRecording(key, recorded)
            if (left) finishedAway++
            if (attach && !left && !away && wanted) {
                val before = recordingBase
                if (before == null || runCatching { store?.read(key)?.sameContent(before) }.getOrNull() == true) attachRecorded(send)
                else error = "录音时输入框里的内容变了，录音没有发送，请看过后再发。"
            }
        }
    }

    fun attachRecorded(send: Boolean = false) {
        val voice = recorded ?: return
        if (!wanted) return
        runCatching {
            val current = store?.read(key)
            check(current == null || current.submission.isEmpty()) { "上一条还没有发完，录音已保留。" }
            if (current?.hasAttachments == true) replace = current else addVoice(voice, send)
        }.onFailure { error = failureText(it, "录音没有加入") }
    }

    fun confirmReplacement(confirmed: Boolean) {
        val before = replace ?: return
        replace = null
        if (!confirmed || !wanted) return
        runCatching {
            check(store?.read(key)?.sameContent(before) == true) { "草稿已变化，录音已保留。" }
            addVoice(checkNotNull(recorded), send = false)
        }.onFailure { error = failureText(it, "录音没有加入") }
    }

    private fun addVoice(voice: VoiceRecording, send: Boolean) {
        check(voice.file.isFile && voice.file.length() > 0L) { "录音文件已不可用，未替换附件。" }
        onVoiceReady(voice.attachment(), send)
        release()
    }

    fun discardRecorded() {
        val voice = recorded ?: return
        release()
        voice.file.delete()
    }

    fun retryOpusRecording() {
        discardRecorded()
        requestAndStartRecording()
    }

    private fun release() {
        recorded = null
        elapsedSeconds = 0
        usedAacFallback = false
        store?.keepRecording(key, null)
    }

    private fun startAacFallback(dir: File): VoiceRecorderEngine? {
        val m4aOutput = File(dir, "voice_${UUID.randomUUID()}.m4a")
        return try {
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
            AacFallbackRecorderEngine(m4aOutput, mr)
        } catch (failure: Exception) {
            m4aOutput.delete()
            error = ownWords(failure) ?: "没有开始录音，请检查麦克风是否正被占用，或有没有给这个应用录音的权限。"
            null
        }
    }

    private fun startRecording() {
        error = null
        if (left || starting) return
        val restr = voiceRestriction
        if (restr != null) {
            error = restr
            holdActive = false
            resetHoldDrag()
            return
        }
        recordingBase = runCatching { store?.read(key) }.getOrNull()
        starting = true
        dropped = false
        usedAacFallback = false
        scope.launch {
            val dir = recordingDir()
            val oggOutput = File(dir, "voice_${UUID.randomUUID()}.ogg")
            ExpressiveOpusCoordinator.requestFocus(context)
            var fallback = false
            val started = withContext(ioDispatcher) { if (dir.mkdirs() || dir.isDirectory) startEngine(oggOutput) else null }
                ?: run {
                    oggOutput.delete()
                    fallback = true
                    startFallbackEngine?.invoke(dir) ?: startAacFallback(dir)
                }
            starting = false
            if (started == null || left || away || dropped) {
                started?.cancelQuick()
                ExpressiveOpusCoordinator.abandonFocus(context)
                holdActive = false
                usedAacFallback = false
                resetHoldDrag()
                return@launch
            }
            usedAacFallback = fallback
            engine = started
            startedAt = SystemClock.elapsedRealtime()
            elapsedSeconds = 0
            recording = true
        }
    }

    private fun requestAudioPermission(startOnGrant: Boolean) {
        if (requestingPermission) return
        val requester = permissionRequester
        if (requester != null) {
            requestingPermission = true
            scope.launch {
                try {
                    val granted = runCatching { requester() }.getOrDefault(false)
                    if (granted) {
                        if (startOnGrant) startRecording()
                        else hint = VOICE_PERMISSION_READY_HINT
                    } else {
                        error = VOICE_PERMISSION_DENIED_ERROR
                    }
                } finally {
                    requestingPermission = false
                }
            }
        } else {
            error = VOICE_PERMISSION_DENIED_ERROR
        }
    }

    fun requestAndStartRecording() {
        closeNote()
        if (occupied) hint = "上一条还没有发完，稍后再录。"
        if (!enabled || occupied || starting || !free) return
        val restr = voiceRestriction
        if (restr != null) {
            error = restr
            return
        }
        if (hasAudioPermission()) startRecording()
        else requestAudioPermission(startOnGrant = true)
    }

    fun beginHold() {
        if (!enabled || occupied || starting || !free) return
        holdLocked = false
        resetHoldDrag()
        closeNote()
        val restr = voiceRestriction
        if (restr != null) {
            error = restr
            return
        }
        if (!hasAudioPermission()) {
            // Do not latch holdActive or auto-start recording after the system permission dialog.
            holdActive = false
            requestAudioPermission(startOnGrant = false)
            return
        }
        holdActive = true
        startRecording()
    }

    fun updateHoldDrag(lockProgress: Float, cancelProgress: Float) {
        if (!holdActive || holdLocked) {
            resetHoldDrag()
            return
        }
        this.lockProgress = lockProgress.coerceIn(0f, 1f)
        this.cancelProgress = cancelProgress.coerceIn(0f, 1f)
    }

    private fun resetHoldDrag() {
        lockProgress = 0f
        cancelProgress = 0f
    }

    fun lockHold() {
        if (!holdActive) return
        holdLocked = true
        resetHoldDrag()
    }

    fun cancelHold() {
        if (!holdActive) return
        holdActive = false
        holdLocked = false
        resetHoldDrag()
        stopWithout()
    }

    /** Stops without a trace, also a recorder that is still starting. */
    private fun stopWithout() {
        if (engine == null) dropped = true else finishStop(keepFile = false)
    }

    fun finishHold(elapsedMs: Long) {
        if (!holdActive) return
        holdActive = false
        resetHoldDrag()
        // After a tap the recording goes on without the finger.
        if (holdLocked || elapsedMs < 250L) return
        if (engine != null && SystemClock.elapsedRealtime() - startedAt >= SHORTEST_VOICE_MS) {
            finishStop(keepFile = true, attach = true, send = sendOnRelease)
        } else {
            hint = VOICE_TOO_SHORT
            stopWithout()
        }
    }

    companion object {
        /** Changes when a recording was finished after its chat was left. That chat may be open again by then. */
        var finishedAway by mutableIntStateOf(0)
            private set
    }
}

/** What ends sooner after the button is let go was only a slip of the finger. */
internal const val SHORTEST_VOICE_MS = 1_000L
internal const val VOICE_TOO_SHORT = "录音太短，没有发送。"
internal const val VOICE_PERMISSION_READY_HINT = "已开启麦克风权限，长按录制语音"
internal const val VOICE_PERMISSION_DENIED_ERROR = "未获得麦克风权限，请在系统设置中开启录音权限后重试。"
internal const val VOICE_AAC_FALLBACK_NOTE = "语音编码暂不可用，将以音频文件发送"

@Composable
internal fun rememberVoiceRecorderController(
    key: ChatKey,
    draft: LocalChatDraft,
    voiceRestriction: String?,
    store: ChatDraftStore,
    sendOnRelease: Boolean,
    onVoiceReady: (DraftAttachment, Boolean) -> Unit
): VoiceRecorderController {
    val context = LocalContext.current
    val controller = remember(key, store) { VoiceRecorderController(context.applicationContext, key, store) }
    controller.permissionRequester = LocalAudioPermissionRequester.current
    controller.enabled = draft.submission.isEmpty()
    // A finished recording may replace existing attachments only through the review dialog.
    controller.occupied = draft.submission.isNotEmpty()
    controller.voiceRestriction = voiceRestriction
    controller.sendOnRelease = sendOnRelease
    controller.onVoiceReady = onVoiceReady
    VoiceRecorderEffects(controller)
    return controller
}

@Composable
internal fun VoiceRecorderEffects(controller: VoiceRecorderController) {
    // A call needs the microphone, and its ringtone does not belong into the recording.
    val active = LocalChatMediaActive.current && LocalChatInView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(controller, active) { if (active) controller.resume() else controller.pause() }
    DisposableEffect(controller, lifecycle) {
        // Right away: there may be no further frame, and so no recomposition, once the screen is off.
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> controller.pause()
                Lifecycle.Event.ON_RESUME -> controller.resume()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            controller.leave()
        }
    }
    LaunchedEffect(controller, lifecycle, VoiceRecorderController.finishedAway) { controller.enter() }
    LaunchedEffect(controller, controller.recording) {
        if (controller.recording) {
            val startMs = System.currentTimeMillis()
            while (controller.recording) {
                controller.elapsedSeconds = ((System.currentTimeMillis() - startMs) / 1000L).toInt()
                controller.amplitudeLevel = controller.engine?.currentAmplitude() ?: 0.08f
                delay(150)
            }
        }
    }
}

@Composable
internal fun ChatVoiceRecorderBar(controller: VoiceRecorderController) {
    controller.replace?.let { original ->
        ConfirmAttachmentReplacement(original, onReplace = { controller.confirmReplacement(true) },
            onCancel = { controller.confirmReplacement(false) })
    }
    val recorded = controller.recorded
    if (controller.recording || controller.stopping) {
        VoiceRecordingActiveBar(controller)
    } else if (recorded != null) {
        VoiceRecordedPreviewBar(controller, recorded)
    }
    controller.error?.let { ChatNote(it, failed = true, onClose = controller::closeNote) }
    controller.hint?.let { ChatNote(it, failed = false, onClose = controller::closeNote) }
}

@Composable
private fun VoiceRecordingActiveBar(controller: VoiceRecorderController) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(ExpressiveIcons.Mic, contentDescription = "正在录音", modifier = Modifier.size(18.dp))
            Text(
                if (controller.stopping) "正在处理录音…" else formatVoiceSeconds(controller.elapsedSeconds),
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
                        .fillMaxWidth(controller.amplitudeLevel)
                        .clip(RoundedCornerShape(4.dp))
                        .background(MaterialTheme.colorScheme.tertiary)
                )
            }
            if (controller.holdActive && !controller.holdLocked) {
                VoiceHoldCancelCue(controller.cancelProgress)
            } else if (!controller.stopping) {
                TextButton(onClick = { controller.finishStop(keepFile = false) }) { Text(Ex.cancel) }
                TextButton(onClick = { controller.finishStop(keepFile = true) }) { Text("试听") }
                Button(
                    onClick = { controller.finishStop(keepFile = true, attach = true, send = true) },
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp)
                ) { Text("发送") }
            }
        }
    }
}

@Composable
private fun VoiceHoldCancelCue(cancelProgress: Float) {
    val progress = cancelProgress.coerceIn(0f, 1f)
    val shiftPx = with(LocalDensity.current) { 24.dp.toPx() }
    val textColor = lerp(
        MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f),
        MaterialTheme.colorScheme.error,
        progress
    )
    val containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = progress * 0.85f)
    Box(
        modifier = Modifier
            .graphicsLayer { translationX = -progress * shiftPx }
            .clip(RoundedCornerShape(12.dp))
            .background(containerColor)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text("← 左滑取消", style = MaterialTheme.typography.labelMedium, color = textColor)
    }
}

@Composable
private fun VoiceRecordedPreviewBar(controller: VoiceRecorderController, recorded: VoiceRecording) {
    val isFallback = controller.usedAacFallback || recorded.mime != "audio/ogg"
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            LocalPlayback(recorded.file, waveform = recorded.waveform, isVoice = true, seconds = recorded.seconds)
            if (controller.occupied) Text("上一条还没有发完，稍后再发这条录音。", style = MaterialTheme.typography.bodySmall)
            else if (isFallback) Text(VOICE_AAC_FALLBACK_NOTE, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                verticalArrangement = Arrangement.Center
            ) {
                TextButton(onClick = controller::discardRecorded) { Text("丢弃") }
                if (isFallback) {
                    TextButton(enabled = controller.wanted, onClick = controller::retryOpusRecording) { Text("重试语音录制") }
                }
                TextButton(enabled = controller.wanted, onClick = { controller.attachRecorded() }) { Text("先不发") }
                Button(enabled = controller.wanted, shape = RoundedCornerShape(16.dp), onClick = { controller.attachRecorded(send = true) }) { Text("发送") }
            }
        }
    }
}

private fun formatVoiceSeconds(seconds: Int): String = formatVideoTime(seconds * 1000L)

internal enum class RecordGesture { None, Lock, Cancel }

internal data class RecordDragProgress(
    val lockProgress: Float = 0f,
    val cancelProgress: Float = 0f
)

internal fun computeRecordDragProgress(
    dx: Float,
    dy: Float,
    lockThresholdPx: Float,
    cancelThresholdPx: Float
): RecordDragProgress {
    val up = (-dy).coerceAtLeast(0f)
    val left = (-dx).coerceAtLeast(0f)
    val lock = if (lockThresholdPx > 0f && up >= left) (up / lockThresholdPx).coerceIn(0f, 1f) else 0f
    val cancel = if (cancelThresholdPx > 0f && left > up) (left / cancelThresholdPx).coerceIn(0f, 1f) else 0f
    return RecordDragProgress(lockProgress = lock, cancelProgress = cancel)
}

/** P2-B2: drag from the press point → lock (up) / cancel (left); whichever threshold is crossed first. */
internal fun classifyRecordGesture(dx: Float, dy: Float, lockThresholdPx: Float, cancelThresholdPx: Float): RecordGesture = when {
    -dy >= lockThresholdPx && -dy >= -dx -> RecordGesture.Lock
    -dx >= cancelThresholdPx -> RecordGesture.Cancel
    else -> RecordGesture.None
}
