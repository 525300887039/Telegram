package org.telegram.ui.expressive

import android.content.ContextWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ChatVoiceRecorderTest {

    private class FakeVoiceEngine(
        override val file: File,
        override val mime: String,
        private val waveform: ByteArray? = null
    ) : VoiceRecorderEngine {
        var cancelled = false
        var stopped = false

        override fun currentAmplitude(): Float = 0.5f

        override fun stop(keepFile: Boolean): ByteArray? {
            stopped = true
            if (keepFile) {
                file.parentFile?.mkdirs()
                file.writeBytes(byteArrayOf(1, 2, 3, 4))
            } else {
                file.delete()
            }
            return if (keepFile) waveform else null
        }

        override fun cancelQuick() {
            cancelled = true
            file.delete()
        }
    }

    private fun testKey() = ChatKey(DialogAccount(0, 1L, 1), dialogId = 42L)

    @Test
    fun computeRecordDragProgress_normalizesAndFollowsDominantAxis() {
        val halfUp = computeRecordDragProgress(dx = -10f, dy = -36f, lockThresholdPx = 72f, cancelThresholdPx = 96f)
        assertEquals(0.5f, halfUp.lockProgress, 0.001f)
        assertEquals(0f, halfUp.cancelProgress, 0.001f)

        val fullUp = computeRecordDragProgress(dx = -20f, dy = -120f, lockThresholdPx = 72f, cancelThresholdPx = 96f)
        assertEquals(1f, fullUp.lockProgress, 0.001f)
        assertEquals(0f, fullUp.cancelProgress, 0.001f)

        val halfLeft = computeRecordDragProgress(dx = -48f, dy = -10f, lockThresholdPx = 72f, cancelThresholdPx = 96f)
        assertEquals(0f, halfLeft.lockProgress, 0.001f)
        assertEquals(0.5f, halfLeft.cancelProgress, 0.001f)

        val fullLeft = computeRecordDragProgress(dx = -150f, dy = -20f, lockThresholdPx = 72f, cancelThresholdPx = 96f)
        assertEquals(0f, fullLeft.lockProgress, 0.001f)
        assertEquals(1f, fullLeft.cancelProgress, 0.001f)
    }

    @Test
    fun computeRecordDragProgress_handlesZeroAndPositiveOffsets() {
        val idle = computeRecordDragProgress(dx = 0f, dy = 0f, lockThresholdPx = 72f, cancelThresholdPx = 96f)
        assertEquals(0f, idle.lockProgress, 0.001f)
        assertEquals(0f, idle.cancelProgress, 0.001f)

        val downRight = computeRecordDragProgress(dx = 30f, dy = 40f, lockThresholdPx = 72f, cancelThresholdPx = 96f)
        assertEquals(0f, downRight.lockProgress, 0.001f)
        assertEquals(0f, downRight.cancelProgress, 0.001f)

        val zeroThresholds = computeRecordDragProgress(dx = -50f, dy = -50f, lockThresholdPx = 0f, cancelThresholdPx = 0f)
        assertEquals(0f, zeroThresholds.lockProgress, 0.001f)
        assertEquals(0f, zeroThresholds.cancelProgress, 0.001f)
    }

    @Test
    fun updateHoldDrag_publishesAndResetsOnLockAndCancel() {
        val dir = Files.createTempDirectory("voice_drag_test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = VoiceRecorderController(
                context = ContextWrapper(null),
                key = testKey(),
                store = null,
                startEngine = { file -> FakeVoiceEngine(file, "audio/ogg", byteArrayOf(1, 2)) },
                hasAudioPermission = { true },
                recordingDir = { dir },
                scope = scope,
                ioDispatcher = Dispatchers.Unconfined
            )

            // Ignored when not holding.
            controller.updateHoldDrag(0.6f, 0f)
            assertEquals(0f, controller.lockProgress, 0.001f)

            controller.beginHold()
            assertTrue(controller.holdActive)
            assertTrue(controller.recording)

            controller.updateHoldDrag(0.75f, 0f)
            assertEquals(0.75f, controller.lockProgress, 0.001f)
            assertEquals(0f, controller.cancelProgress, 0.001f)

            controller.lockHold()
            assertTrue(controller.holdLocked)
            assertEquals(0f, controller.lockProgress, 0.001f)
            assertEquals(0f, controller.cancelProgress, 0.001f)

            controller.finishStop(keepFile = false)
            assertFalse(controller.recording)

            // Second hold -> slide left -> cancel resets progress.
            controller.beginHold()
            controller.updateHoldDrag(0f, 0.8f)
            assertEquals(0.8f, controller.cancelProgress, 0.001f)

            controller.cancelHold()
            assertFalse(controller.holdActive)
            assertFalse(controller.recording)
            assertEquals(0f, controller.lockProgress, 0.001f)
            assertEquals(0f, controller.cancelProgress, 0.001f)
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun beginHold_withoutPermission_showsReadyHintWithoutAutoStartingRecording() {
        val dir = Files.createTempDirectory("voice_perm_test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var granted = false
            var engineStarts = 0
            val controller = VoiceRecorderController(
                context = ContextWrapper(null),
                key = testKey(),
                store = null,
                startEngine = { file ->
                    engineStarts++
                    FakeVoiceEngine(file, "audio/ogg", byteArrayOf(1, 2))
                },
                hasAudioPermission = { granted },
                recordingDir = { dir },
                scope = scope,
                ioDispatcher = Dispatchers.Unconfined
            )
            controller.permissionRequester = {
                granted = true
                true
            }

            controller.beginHold()

            assertFalse(controller.holdActive)
            assertFalse(controller.recording)
            assertEquals(0, engineStarts)
            assertEquals(VOICE_PERMISSION_READY_HINT, controller.hint)
            assertNull(controller.error)

            // A new gesture after approval starts recording intentionally.
            controller.beginHold()
            assertTrue(controller.holdActive)
            assertTrue(controller.recording)
            assertEquals(1, engineStarts)
            assertNull(controller.hint)
            controller.cancelHold()
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun beginHold_withoutPermissionDenied_setsErrorAndDoesNotRecord() {
        val dir = Files.createTempDirectory("voice_perm_denied_test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var engineStarts = 0
            val controller = VoiceRecorderController(
                context = ContextWrapper(null),
                key = testKey(),
                store = null,
                startEngine = { file ->
                    engineStarts++
                    FakeVoiceEngine(file, "audio/ogg")
                },
                hasAudioPermission = { false },
                recordingDir = { dir },
                scope = scope,
                ioDispatcher = Dispatchers.Unconfined
            )
            controller.permissionRequester = { false }

            controller.beginHold()

            assertFalse(controller.holdActive)
            assertFalse(controller.recording)
            assertEquals(0, engineStarts)
            assertNull(controller.hint)
            assertEquals(VOICE_PERMISSION_DENIED_ERROR, controller.error)
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun aacFallback_tracksFallbackAndRetryDiscardsAndRetriesOpus() {
        val dir = Files.createTempDirectory("voice_fallback_test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var opusAttempts = 0
            var failOpus = true
            var fallbackFile: File? = null
            val controller = VoiceRecorderController(
                context = ContextWrapper(null),
                key = testKey(),
                store = null,
                startEngine = { file ->
                    opusAttempts++
                    if (failOpus) null else FakeVoiceEngine(file, "audio/ogg", byteArrayOf(3, 4))
                },
                hasAudioPermission = { true },
                recordingDir = { dir },
                scope = scope,
                ioDispatcher = Dispatchers.Unconfined,
                startFallbackEngine = { d ->
                    val out = File(d, "voice_fallback.m4a")
                    fallbackFile = out
                    FakeVoiceEngine(out, "audio/mp4", waveform = null)
                }
            )

            controller.requestAndStartRecording()
            assertTrue(controller.recording)
            assertTrue(controller.usedAacFallback)
            assertEquals(1, opusAttempts)

            controller.finishStop(keepFile = true)
            assertFalse(controller.recording)
            assertTrue(controller.usedAacFallback)
            val preview = controller.recorded
            assertNotNull(preview)
            assertEquals("audio/mp4", preview!!.mime)
            assertTrue(checkNotNull(fallbackFile).isFile)

            // Retry Opus: discards fallback file and retries Opus engine.
            failOpus = false
            controller.retryOpusRecording()
            assertFalse(checkNotNull(fallbackFile).exists())
            assertNull(controller.recorded)
            assertTrue(controller.recording)
            assertFalse(controller.usedAacFallback)
            assertEquals(2, opusAttempts)

            controller.finishStop(keepFile = false)
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
