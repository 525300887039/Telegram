package org.telegram.ui.expressive

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import java.util.Locale

// What a message brings besides its text. It is shown as what it is, and a tap on it opens or plays it.

/** Where the text of a line starts that has a round button or an icon in front of it. */
private val MEDIA_LINE_START = 52.dp

/** Tells that the text which is laid out stands [start] into its line. */
@Composable
private fun WordsLayout?.after(start: Dp): (TextLayoutResult) -> Unit {
    val before = with(LocalDensity.current) { start.roundToPx() }
    return { this?.result = it; this?.before = before }
}

/** Drawn as a picture that fills the bubble, and not as a line with an icon. */
internal val CachedMedia.drawnAsPicture: Boolean
    get() = secretTtlSeconds == 0 && kind != MediaKind.Expired && !isSticker && (isPicture || isGif || isRound)

@Composable
internal fun CachedMediaContent(
    media: CachedMedia,
    onOpen: (() -> Unit)? = null,
    audioEnabled: Boolean = true,
    onVotePoll: ((List<ByteArray>) -> Unit)? = null,
    accountSlot: Int = 0,
    sourceForPlayback: TLRPC.Message? = null,
    onLongPress: (() -> Unit)? = null,
    /** How the file is coming along, and the button for it. */
    transfer: (@Composable () -> Unit)? = null,
    room: PictureRoom = PictureRoom.Alone,
    /** Learns where the last line ends, so that something can stand beside it. */
    words: WordsLayout? = null
) {
    var revealed by remember(media.file, media.image, media.title) { mutableStateOf(false) }
    when {
        media.secretTtlSeconds > 0 && media.kind != MediaKind.Expired ->
            MediaRow(media, if (media.file == null) "请先下载" else "点按查看", onOpen.takeIf { media.file != null }, onLongPress, transfer, words)
        media.spoiler && !revealed && (media.drawnAsPicture || media.isSticker) -> SpoilerCover(media, room) { revealed = true }
        media.isSticker -> StickerBubbleView(media, accountSlot, onOpen)
        media.isRound -> RoundVideoBubble(media, onOpen, onLongPress, transfer)
        media.isGif -> GifBubbleView(media, accountSlot, onOpen, onLongPress, transfer, room)
        media.isPicture -> MessagePicture(media, onOpen, onLongPress, transfer = transfer, room = room)
        media.poll != null -> PollContent(media, media.poll, onVotePoll)
        audioEnabled && media.file != null && (media.kind == MediaKind.Voice || media.kind == MediaKind.Audio) -> {
            val activated = runCatching { UserConfig.getInstance(accountSlot).isClientActivated }.getOrDefault(false)
            // Messages from the server play through MediaController, so that they go on when the chat is left.
            if (shouldUseNativeAudioPlayer(sourceForPlayback, hasLocalFile = true, activated)) NativeMessageAudioPlayer(accountSlot, sourceForPlayback!!, media, words)
            else LocalPlayback(media.file, media.waveform, media.kind == MediaKind.Voice, Modifier.widthIn(max = 280.dp), media.title.takeIf { media.kind == MediaKind.Audio }, media.durationSeconds, words)
        }
        else -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val opens = media.kind in listOf(MediaKind.Document, MediaKind.Voice, MediaKind.Audio, MediaKind.Location, MediaKind.Contact)
            MediaRow(media, media.detail, onOpen.takeIf { opens }, onLongPress, transfer, words.takeIf { media.extraLines.isEmpty() })
            media.extraLines.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/** Plays via MediaController only for real activated-account server documents; synthetic/local fixtures use LocalPlayback. */
internal fun shouldUseNativeAudioPlayer(
    source: TLRPC.Message?,
    hasLocalFile: Boolean,
    accountActivated: Boolean
): Boolean = accountActivated &&
    hasLocalFile &&
    source != null &&
    source.id > 0 &&
    (source.media?.document?.id ?: 0L) > 0L

/** A file, a place, a contact or anything else that has a name. A tap opens it, or gets it first. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaRow(
    media: CachedMedia, detail: String, onOpen: (() -> Unit)?, onLongPress: (() -> Unit)?, transfer: (@Composable () -> Unit)?, words: WordsLayout?
) {
    val covered = media.secretTtlSeconds > 0 || media.spoiler || media.kind != MediaKind.Document && media.kind != MediaKind.Audio
    val cover = if (covered) null else rememberPicture(media.image, media.imageStamp, 256).bitmap ?: rememberInlinePreview(media.preview)
    val icon = when (media.kind) {
        MediaKind.Photo -> ExpressiveIcons.Image
        MediaKind.Video -> ExpressiveIcons.Video
        MediaKind.Location -> ExpressiveIcons.Place
        MediaKind.Contact -> ExpressiveIcons.Contacts
        MediaKind.Voice -> ExpressiveIcons.Mic
        MediaKind.Document, MediaKind.Audio -> ExpressiveIcons.File
        else -> null
    }
    val tap = remember { TransferTap() }
    val run = tap.start ?: onOpen
    Row(
        Modifier.clip(RoundedCornerShape(10.dp))
            .then(if (run == null) Modifier else Modifier.combinedClickable(onClickLabel = if (tap.start != null) "下载" else "打开", onLongClick = onLongPress, onClick = run)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (icon != null) Box(contentAlignment = Alignment.Center) {
            if (cover != null) Image(cover, null, Modifier.size(42.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
            else Box(Modifier.size(42.dp).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f), CircleShape), contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(20.dp), MaterialTheme.colorScheme.primary)
            }
            if (transfer != null) CompositionLocalProvider(LocalTransferTap provides tap, transfer)
        }
        Column {
            Text(media.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) Text(
                detail, style = MaterialTheme.typography.bodySmall, color = LocalContentColor.current.copy(alpha = SIDE_INK), maxLines = 2, overflow = TextOverflow.Ellipsis,
                onTextLayout = words.after(if (icon == null) 0.dp else MEDIA_LINE_START)
            )
        }
    }
}

/** Takes the place of a picture that its sender covered up. */
@Composable
private fun SpoilerCover(media: CachedMedia, room: PictureRoom, onReveal: () -> Unit) {
    Box(
        Modifier.pictureBounds(pictureRatio(media.width, media.height) ?: (4f / 3f), room = room).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.secondaryContainer).clickable(onClick = onReveal),
        contentAlignment = Alignment.Center
    ) {
        Text("剧透内容 · 点按显示", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

/** P1-8: round video message — circular preview with duration badge. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoundVideoBubble(media: CachedMedia, onOpen: (() -> Unit)?, onLongPress: (() -> Unit)?, transfer: (@Composable () -> Unit)?) {
    val cover = media.image ?: media.file
    val preview = rememberInlinePreview(media.preview)
    val decoded by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, cover, media.imageStamp) {
        value = cover?.let { f -> runCatching { ExpressiveBitmapCache.getOrDecode(f, 360, decoder = ::decodePanelPreview) }.getOrNull() }
    }
    Box(
        Modifier.size(200.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .then(if (onOpen != null) Modifier.combinedClickable(onLongClick = onLongPress, onClick = onOpen) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        (decoded ?: preview)?.let { Image(it, contentDescription = "圆形视频", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        if (transfer == null || media.file != null) PlayMark() else transfer()
        PictureNote(formatClock(media.durationSeconds), Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp))
    }
}

internal fun formatClock(seconds: Int): String = String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)

/** A question with its answers. They fill the bubble, however short they are. */
@Composable
private fun PollContent(media: CachedMedia, poll: CachedPoll, onVotePoll: ((List<ByteArray>) -> Unit)?) {
    val interaction = pollInteraction(poll, onVotePoll != null)
    var pendingChoices by remember(poll) { mutableStateOf<Set<Int>>(emptySet()) }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.widthIn(min = 240.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Column {
            Text(media.title, style = MaterialTheme.typography.titleSmall)
            Text(media.detail, style = MaterialTheme.typography.bodySmall, color = LocalContentColor.current.copy(alpha = SIDE_INK))
        }
        poll.options.forEachIndexed { index, opt ->
            val pct = if (poll.totalVoters > 0) ((opt.voters * 100f) / poll.totalVoters).toInt() else 0
            val pending = index in pendingChoices
            val quizWrong = poll.isQuiz && interaction.showResults && opt.chosen && !opt.correct
            val quizRight = poll.isQuiz && interaction.showResults && opt.correct
            val (ground, ink) = when {
                quizWrong -> colors.errorContainer to colors.onErrorContainer
                quizRight -> colors.tertiaryContainer to colors.onTertiaryContainer
                opt.chosen || pending -> colors.primaryContainer to colors.onPrimaryContainer
                else -> colors.surfaceContainerHigh to colors.onSurface
            }
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(ground).then(
                    if (interaction.canSelect && opt.optionBytes.isNotEmpty()) Modifier.clickable {
                        if (interaction.needsSubmit) pendingChoices = if (pending) pendingChoices - index else pendingChoices + index
                        else onVotePoll?.invoke(listOf(opt.optionBytes))
                    } else Modifier
                ).padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val prefix = when {
                    quizRight -> "✔ "
                    quizWrong -> "✗ "
                    opt.chosen -> "✓ "
                    interaction.needsSubmit -> if (pending) "☑ " else "☐ "
                    else -> ""
                }
                Text(prefix + opt.text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = ink)
                if (interaction.showResults && poll.totalVoters > 0) Text(
                    "$pct% (${opt.voters})", Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelSmall, color = ink
                )
            }
        }
        if (interaction.needsSubmit || interaction.canRetract) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (interaction.needsSubmit) FilledTonalButton(
                enabled = pendingChoices.isNotEmpty(),
                onClick = {
                    val chosen = pendingChoices.sorted().mapNotNull { poll.options.getOrNull(it)?.optionBytes }
                    pendingChoices = emptySet()
                    onVotePoll?.invoke(chosen)
                }
            ) { Text(if (pendingChoices.isEmpty()) "选择选项" else "提交投票（${pendingChoices.size}）") }
            if (interaction.canRetract) TouchBesideWords {
                Text(
                    "撤回投票", Modifier.clip(RoundedCornerShape(8.dp)).clickable { onVotePoll?.invoke(emptyList()) }.padding(horizontal = 8.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelLarge, color = colors.primary
                )
            }
        }
        if (interaction.showResults && poll.solution.isNotBlank()) {
            Text("解析：${poll.solution}", style = MaterialTheme.typography.bodySmall, color = colors.primary)
        }
    }
}

/** Something that plays, in one row: the button, how far it is, and the time. */
@Composable
internal fun PlayerRow(
    /** What the button does. */
    label: String,
    playing: Boolean,
    onToggle: () -> Unit,
    title: String?,
    time: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    speed: String? = null,
    onSpeed: () -> Unit = {},
    words: WordsLayout? = null,
    progress: (@Composable () -> Unit)?
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        FilledIconButton(onToggle, enabled = enabled) {
            Icon(if (playing) ExpressiveIcons.Pause else ExpressiveIcons.Play, contentDescription = label, modifier = Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            progress?.invoke()
            Text(time, style = MaterialTheme.typography.labelSmall, color = LocalContentColor.current.copy(alpha = SIDE_INK), onTextLayout = words.after(MEDIA_LINE_START))
        }
        if (speed != null) Box(
            modifier = Modifier
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clip(RoundedCornerShape(10.dp))
                .semantics { contentDescription = "播放速度 $speed" }
                .clickable(role = Role.Button, onClickLabel = "播放速度", onClick = onSpeed),
            contentAlignment = Alignment.Center
        ) {
            Text(
                speed,
                Modifier.padding(horizontal = 8.dp, vertical = 6.dp).clearAndSetSemantics {},
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

/** The shape of a sound, filled as far as it was played. A tap goes to that place once it [seeks]. */
@Composable
internal fun Waveform(bars: List<Float>, fraction: Float, seeks: Boolean, onSeek: (Float) -> Unit, modifier: Modifier = Modifier) {
    val played = MaterialTheme.colorScheme.primary
    val rest = LocalContentColor.current.copy(alpha = 0.3f)
    val latestSeek by rememberUpdatedState(onSeek)
    Canvas(
        modifier.fillMaxWidth().height(26.dp)
            .semantics {
                contentDescription = "语音波形进度"
                progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
                if (seeks) setProgress { latestSeek(it.coerceIn(0f, 1f)); true }
            }
            .pointerInput(seeks) { if (seeks) detectTapGestures { if (size.width > 0) latestSeek((it.x / size.width).coerceIn(0f, 1f)) } }
    ) {
        if (bars.isEmpty()) return@Canvas
        val step = size.width / bars.size
        val width = (step * 0.58f).coerceAtLeast(2.dp.toPx())
        bars.forEachIndexed { index, loudness ->
            val height = (size.height * loudness).coerceAtLeast(3.dp.toPx())
            drawRoundRect(
                if (fraction > 0f && index.toFloat() / bars.size <= fraction) played else rest,
                Offset(index * step + (step - width) / 2f, (size.height - height) / 2f), Size(width, height), CornerRadius(width / 2f)
            )
        }
    }
}

/** A few words on a corner of a picture. */
@Composable
internal fun PictureNote(text: String, modifier: Modifier = Modifier) {
    Surface(modifier, shape = RoundedCornerShape(10.dp), color = Color.Black.copy(alpha = 0.55f), contentColor = Color.White) {
        Text(text, Modifier.padding(horizontal = 6.dp, vertical = 1.dp), style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}
