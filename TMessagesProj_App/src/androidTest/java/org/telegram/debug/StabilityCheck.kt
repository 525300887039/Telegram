package org.telegram.debug

import android.app.Activity
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.telegram.messenger.ExpressiveHostBridge
import org.telegram.tgnet.TLRPC
import org.telegram.ui.expressive.*
import java.io.File

/** Opt-in, one process. Alternate explicit disposal and a host recreation with playback still active. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun ReadOnlyDialogsCheck.checkStability(first: Activity) {
    var host = first
    val file = File.createTempFile("expressive-soak-", ".mp4", targetContext.cacheDir)
    val start = SystemClock.elapsedRealtime()
    fun players() = Thread.getAllStackTraces().keys.count { it.name.startsWith("ExoPlayer:Playback") && it.isAlive }
    fun descriptors() = checkNotNull(File("/proc/self/fd").listFiles())
    val canonicalPath = file.canonicalPath
    fun videoFds(fds: Array<File>) = fds.count { runCatching { it.canonicalPath }.getOrNull() == canonicalPath }
    fun sample(round: String) {
        val fds = descriptors()
        val openVideo = videoFds(fds)
        val memory = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        val elapsed = SystemClock.elapsedRealtime() - start
        sendStatus(0, Bundle().apply { putString("stream", "Soak: round=$round ms=$elapsed pssKiB=${memory.totalPss} " +
            "nativeKiB=${Debug.getNativeHeapAllocatedSize() / 1024} fds=${fds.size} players=${players()} videoFds=$openVideo\n") })
        check(memory.totalPss > 0 && players() == 0 && openVideo == 0) { "Invalid sample or unreleased video at round $round" }
    }
    try {
        context.assets.open("expressive-local-video.mp4").use { input -> file.outputStream().use { input.copyTo(it) } }
        file.inputStream().use { check(videoFds(descriptors()) == 1) { "Cannot observe open fixture descriptors" } }
        sample("0")
        for (round in 1..180) {
            val row = CachedMessage(round, "fixture", 1, false, true, source = TLRPC.TL_message(),
                media = CachedMedia(MediaKind.Video, "local", file = file))
            val view = runBlocking(Dispatchers.Main) {
                check(host.hasWindowFocus())
                checkNotNull(composeView(host.window.decorView)).also { view ->
                    view.setContent {
                        MaterialExpressiveTheme { Column(Modifier.fillMaxSize().systemBarsPadding()) {
                            ExpressiveExoVideo(round % 2, row, active = true, modifier = Modifier.width(380.dp))
                        } }
                    }
                }
            }
            await("ready $round") { has("播放视频") && players() == 1 }
            // tap() waits for UI idle, which a running playback timer may not reach until the clip ends.
            val play = nodes().first { it.text?.toString() == "播放视频" }
            val button = generateSequence(play) { it.parent }.first { it.isClickable }
            check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            await("playing $round") {
                val slider = nodes().firstOrNull { it.contentDescription?.toString() == "播放进度" }
                (slider?.rangeInfo?.current ?: 0f) > 0.1f && has("暂停播放")
            }
            if (round % 5 == 0) {
                runBlocking(Dispatchers.Main) { host.recreate() }
                await("new host $round") { runBlocking(Dispatchers.Main) {
                    ExpressiveHostBridge.getCurrentActivity()?.let { it !== host && it.hasWindowFocus() } == true
                } }
                host = checkNotNull(ExpressiveHostBridge.getCurrentActivity())
            } else {
                runBlocking(Dispatchers.Main) { view.setContent {} }
            }
            await("player released $round") { players() == 0 }
            if (round % 15 == 0) {
                settle()
                sample(round.toString())
            }
        }
        // Report post-GC retention separately from the natural playback samples.
        Runtime.getRuntime().gc()
        System.runFinalization()
        settle()
        sample("post-gc")
    } finally { file.delete() }
}
