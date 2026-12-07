package org.telegram.ui.expressive

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.UUID

internal val LocalAudioPermissionRequester = staticCompositionLocalOf<(suspend () -> Boolean)?> { null }

internal fun hasRecordAudioPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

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
    var elapsedSeconds by remember(key) { mutableIntStateOf(0) }
    var amplitudeLevel by remember(key) { mutableFloatStateOf(0f) }
    var recordedFile by remember(key) { mutableStateOf<File?>(null) }
    var recorder by remember(key) { mutableStateOf<MediaRecorder?>(null) }
    var error by remember(key) { mutableStateOf<String?>(null) }

    fun stopAndRelease(keepFile: Boolean) {
        val currentRecorder = recorder
        recorder = null
        recording = false
        if (currentRecorder != null) {
            runCatching { currentRecorder.stop() }
            runCatching { currentRecorder.reset() }
            runCatching { currentRecorder.release() }
        }
        val file = recordedFile
        if (!keepFile) {
            file?.delete()
            recordedFile = null
            elapsedSeconds = 0
        } else if (file != null && (!file.isFile || file.length() <= 0L)) {
            file.delete()
            recordedFile = null
            error = "录音时长过短，请重试。"
        }
    }

    // Automatically stop safely when backgrounded
    LaunchedEffect(mediaActive) {
        if (!mediaActive && recording) {
            stopAndRelease(keepFile = true)
        }
    }
    DisposableEffect(key) {
        onDispose {
            stopAndRelease(keepFile = false)
        }
    }

    LaunchedEffect(recording) {
        if (recording) {
            val startMs = System.currentTimeMillis()
            while (recording) {
                elapsedSeconds = ((System.currentTimeMillis() - startMs) / 1000L).toInt()
                val amp = runCatching { recorder?.maxAmplitude ?: 0 }.getOrDefault(0)
                amplitudeLevel = (amp / 32767f).coerceIn(0.08f, 1f)
                delay(200)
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
        val output = File(dir, "voice_${UUID.randomUUID()}.m4a")
        try {
            @Suppress("DEPRECATION")
            val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioEncodingBitRate(64_000)
            mr.setAudioSamplingRate(44_100)
            mr.setOutputFile(output.absolutePath)
            mr.prepare()
            mr.start()
            recordedFile = output
            recorder = mr
            elapsedSeconds = 0
            recording = true
        } catch (failure: Exception) {
            output.delete()
            error = "无法启动录音：${failure.message ?: "请检查麦克风占用或系统权限"}"
        }
    }

    fun requestAndStartRecording() {
        error = null
        if (!enabled) return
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
        if (triggerRecordNonce > 0 && !recording && recordedFile == null) {
            requestAndStartRecording()
        }
    }

    if (recording) {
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
                    String.format(Locale.ROOT, "录音中 %d:%02d", elapsedSeconds / 60, elapsedSeconds % 60),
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
                TextButton(onClick = { stopAndRelease(keepFile = false) }) { Text("取消") }
                FilledTonalButton(
                    onClick = { stopAndRelease(keepFile = true) },
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) { Text("停止试听") }
            }
        }
    } else if (recordedFile != null) {
        val file = recordedFile!!
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    String.format(Locale.ROOT, "语音试听 · %d:%02d", elapsedSeconds / 60, elapsedSeconds % 60),
                    style = MaterialTheme.typography.titleSmall
                )
                LocalPlayback(file)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { file.delete(); recordedFile = null; elapsedSeconds = 0 }) { Text("丢弃") }
                    Spacer(Modifier.width(6.dp))
                    Button(
                        enabled = enabled && voiceRestriction == null,
                        shape = RoundedCornerShape(14.dp),
                        onClick = {
                            val attachment = DraftAttachment(
                                path = file.absolutePath,
                                name = "voice_${elapsedSeconds}s.m4a",
                                mime = "audio/mp4",
                                kind = "语音",
                                bytes = file.length()
                            )
                            recordedFile = null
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
