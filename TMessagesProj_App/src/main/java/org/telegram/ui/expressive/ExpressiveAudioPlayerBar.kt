package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.telegram.messenger.DialogObject
import org.telegram.messenger.MediaController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import java.util.Locale

/** P2-B2: snapshot of MediaController's global player (voice / music keep playing across screens). */
internal data class GlobalAudioState(
    val accountSlot: Int = -1,
    val dialogId: Long = 0L,
    val messageId: Int = 0,
    val title: String = "",
    val isVoice: Boolean = false,
    val playing: Boolean = false,
    val progress: Float = 0f,
    val positionSec: Int = 0,
    val durationSec: Int = 0,
    val speed: Float = 1f,
    /** There is other music to go on with. */
    val hasNext: Boolean = false
) {
    val active: Boolean get() = messageId != 0
}

internal val PLAYBACK_SPEEDS = listOf(1f, 1.5f, 2f)

/** Next speed in the 1x → 1.5x → 2x cycle (unknown values restart at 1x). */
internal fun nextPlaybackSpeed(current: Float): Float {
    val idx = PLAYBACK_SPEEDS.indexOfFirst { kotlin.math.abs(it - current) < 0.01f }
    return if (idx < 0) PLAYBACK_SPEEDS[0] else PLAYBACK_SPEEDS[(idx + 1) % PLAYBACK_SPEEDS.size]
}

internal fun formatPlaybackSpeed(speed: Float): String =
    if (speed % 1f == 0f) "${speed.toInt()}x" else String.format(Locale.ROOT, "%.1fx", speed)

private val PLAYER_EVENTS = intArrayOf(
    NotificationCenter.messagePlayingDidStart,
    NotificationCenter.messagePlayingPlayStateChanged,
    NotificationCenter.messagePlayingProgressDidChanged,
    NotificationCenter.messagePlayingDidReset,
    NotificationCenter.messagePlayingSpeedChanged
)

private fun readGlobalAudioState(): GlobalAudioState {
    val mc = MediaController.getInstance()
    val obj = mc.playingMessageObject ?: return GlobalAudioState()
    val voice = obj.isVoice || obj.isRoundVideo
    val title = when {
        obj.isMusic -> listOf(obj.musicTitle, obj.musicAuthor).filter { !it.isNullOrBlank() }.joinToString(" · ").ifBlank { ExMedia.audio }
        else -> {
            val c = MessagesController.getInstance(obj.currentAccount)
            val from = obj.fromChatId.let { id -> if (id > 0) c.getUser(id) else c.getChat(-id) }
            ExMedia.voice + DialogObject.getDialogTitle(from).ifBlank { ExMedia.unknownSender }
        }
    }
    return GlobalAudioState(
        accountSlot = obj.currentAccount,
        dialogId = obj.dialogId,
        messageId = obj.id,
        title = title,
        isVoice = voice,
        playing = !mc.isMessagePaused,
        progress = obj.audioProgress.coerceIn(0f, 1f),
        positionSec = obj.audioProgressSec,
        durationSec = obj.duration.toInt(),
        speed = mc.getPlaybackSpeed(!voice),
        hasNext = obj.isMusic && mc.playlist.size > 1
    )
}

/**
 * One observer set shared by the bar, the root and every voice bubble (main thread only): progress fires every
 * ~17 ms while playing, so per-composable observers would multiply that work by the number of visible bubbles.
 */
private object GlobalAudioStateHolder {
    val state = mutableStateOf(GlobalAudioState())
    private var users = 0
    private val observer = NotificationCenter.NotificationCenterDelegate { _, _, _ -> state.value = readGlobalAudioState() }

    fun acquire() {
        if (users++ == 0) {
            for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) PLAYER_EVENTS.forEach { NotificationCenter.getInstance(a).addObserver(observer, it) }
            NotificationCenter.getGlobalInstance().addObserver(observer, NotificationCenter.messagePlayingSpeedChanged)
        }
        state.value = readGlobalAudioState()
    }

    fun release() {
        if (--users == 0) {
            for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) PLAYER_EVENTS.forEach { NotificationCenter.getInstance(a).removeObserver(observer, it) }
            NotificationCenter.getGlobalInstance().removeObserver(observer, NotificationCenter.messagePlayingSpeedChanged)
        }
    }
}

@Composable
internal fun rememberGlobalAudioState(): State<GlobalAudioState> {
    DisposableEffect(Unit) {
        GlobalAudioStateHolder.acquire()
        onDispose { GlobalAudioStateHolder.release() }
    }
    return GlobalAudioStateHolder.state
}

/** What else there is to hear in the chat that a message is played from. */
internal class AudioQueue(val topicId: Long) {
    var messages: List<CachedMessage> = emptyList()
}

internal val LocalAudioQueue = staticCompositionLocalOf<AudioQueue?> { null }

/** The messages of a chat. Nothing moves in them while [active] is false. */
@Composable
internal fun ChatMediaScope(target: ChatKey, messages: List<CachedMessage>, active: Boolean, content: @Composable () -> Unit) {
    val queue = remember(target) { AudioQueue(if (target.isCommentThread) 0L else target.topicId) }
    SideEffect { queue.messages = messages }
    CompositionLocalProvider(LocalChatMediaActive provides (LocalChatMediaActive.current && active), LocalAudioQueue provides queue, content = content)
}

/** The voice messages that come after the message [id]. [messages] begin with the newest. Those that can be heard only once have to be opened. */
internal fun voicesAfter(id: Int, messages: List<CachedMessage>): List<CachedMessage> =
    messages.subList(0, messages.indexOfFirst { it.id == id }.coerceAtLeast(0)).asReversed()
        .filter { it.source != null && !it.unsent && it.media?.kind == MediaKind.Voice && it.media.secretTtlSeconds == 0 }

/** Plays [start], and after it the voice messages that follow, or the other music of the chat. */
internal fun playWithQueue(slot: Int, start: MessageObject, queue: AudioQueue?) {
    val mc = MediaController.getInstance()
    val messages = queue?.messages.orEmpty()
    fun objects(rows: List<CachedMessage>) = rows.filter { it.id != start.id }
        .mapTo(arrayListOf(start)) { MessageObject(slot, it.source, false, false).apply { mediaExists = it.media?.file != null } }
    if (start.isVoice) {
        mc.setVoiceMessagesPlaylist(if (mc.playMessage(start)) objects(voicesAfter(start.id, messages)) else null, false)
    } else {
        // It looks up the rest of the music, which is not loaded here, by itself.
        mc.setPlaylist(objects(messages.filter { it.source != null && it.media?.kind == MediaKind.Audio }), start, 0L, true, null, queue?.topicId ?: 0L)
    }
}

/** P2-B2: plays a voice / audio bubble through MediaController (notification controls, proximity, queue). */
@Composable
internal fun NativeMessageAudioPlayer(accountSlot: Int, source: TLRPC.Message, media: CachedMedia, words: WordsLayout? = null) {
    val globalState = rememberGlobalAudioState()
    val queue = LocalAudioQueue.current
    val isVoice = media.kind == MediaKind.Voice
    // A reload brings a new source that knows the message was played; the old one would report it once more.
    val messageObject = remember(accountSlot, source) { MessageObject(accountSlot, source, false, false) }
    // Bubbles that are not playing see a constant idle state and skip the per-tick progress updates.
    val global by remember(globalState, messageObject) {
        derivedStateOf {
            val g = globalState.value
            if (g.active && g.accountSlot == accountSlot && g.messageId == source.id && g.dialogId == messageObject.dialogId) g
            else GlobalAudioState()
        }
    }
    val isThis = global.active
    var dragProgress by remember(source.id) { mutableStateOf<Float?>(null) }
    val mc = MediaController.getInstance()
    val total = formatClock(if (isThis) global.durationSec else messageObject.duration.toInt())
    val bars = remember(media.waveform, source.id) { if (isVoice) decodeTelegramWaveform(media.waveform, source.id) else emptyList() }
    PlayerRow(
        label = if (isThis && global.playing) ExMedia.pause else ExMedia.play,
        playing = isThis && global.playing,
        onToggle = {
            if (isThis && global.playing) mc.pauseMessage(mc.playingMessageObject)
            else if (isThis) mc.playMessage(mc.playingMessageObject)
            else playWithQueue(accountSlot, messageObject, queue)
        },
        title = if (isVoice) null else media.title,
        time = if (isThis) "${formatClock(global.positionSec)} / ${total}" else total,
        modifier = Modifier.widthIn(max = 280.dp),
        speed = if (isThis) formatPlaybackSpeed(global.speed) else null,
        onSpeed = { mc.setPlaybackSpeed(!isVoice, nextPlaybackSpeed(global.speed)) },
        words = words,
        progress = when {
            isVoice -> ({ Waveform(bars, if (isThis) global.progress else 0f, seeks = isThis, onSeek = { mc.seekToProgress(mc.playingMessageObject, it) }) })
            isThis -> ({
                Slider(
                    value = dragProgress ?: global.progress,
                    onValueChange = { dragProgress = it },
                    onValueChangeFinished = {
                        dragProgress?.let { mc.seekToProgress(mc.playingMessageObject, it) }
                        dragProgress = null
                    }
                )
            })
            else -> null
        }
    )
}

/** A line above the open page, for what goes on whichever page that is. The first one takes the room of the status bar with [modifier]. */
@Composable
internal fun OngoingBar(color: Color, openLabel: String, onOpen: () -> Unit, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) =
    Surface(color = color, contentColor = contentColorFor(color), modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.clickable(onClickLabel = openLabel, onClick = onOpen).then(modifier).padding(horizontal = 4.dp).heightIn(min = 48.dp),
            Arrangement.spacedBy(6.dp), Alignment.CenterVertically, content
        )
    }

/** Shown while a voice message or music plays. */
@Composable
internal fun ExpressiveAudioPlayerBar(modifier: Modifier = Modifier, onOpenMessage: (Int, Long, Int) -> Unit) {
    val state by rememberGlobalAudioState()
    if (!state.active) return
    val mc = MediaController.getInstance()
    Column {
        OngoingBar(MaterialTheme.colorScheme.secondaryContainer, ExMedia.jumpToMessage, { onOpenMessage(state.accountSlot, state.dialogId, state.messageId) }, modifier) {
            BarButton(if (state.playing) ExpressiveIcons.Pause else ExpressiveIcons.Play, if (state.playing) ExMedia.pause else ExMedia.play) {
                mc.playingMessageObject?.let { if (state.playing) mc.pauseMessage(it) else mc.playMessage(it) }
            }
            Text(state.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
            if (state.hasNext) BarButton(ExpressiveIcons.SkipNext, ExMedia.nextTrack) { mc.playNextMessage() }
            TextButton(onClick = { mc.setPlaybackSpeed(!state.isVoice, nextPlaybackSpeed(state.speed)) }) { Text(formatPlaybackSpeed(state.speed), color = LocalContentColor.current) }
            BarButton(ExpressiveIcons.Close, ExMedia.stopPlayback) { mc.cleanupPlayer(true, true) }
        }
        LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth().height(2.dp))
    }
}
