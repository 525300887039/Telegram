package org.telegram.ui.expressive

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.telegram.messenger.MessageObject
import kotlin.math.ceil

// A message takes the room that it needs: its bubble ends where its content ends, and when it was sent stands beside its last words.

/** What a bubble is drawn with: its ground, the text on it, and the colours of the app as far as they can be told from that ground. */
@Immutable
internal class BubbleColors(val paper: Color, val ink: Color, val scheme: ColorScheme)

/** How far two colours stand out from each other: 1 is not at all, and text can be read from about 4.5. */
internal fun contrast(a: Color, b: Color): Float {
    val one = a.luminance() + 0.05f
    val other = b.luminance() + 0.05f
    return maxOf(one, other) / minOf(one, other)
}

internal const val READABLE = 4.5f

/** What stands beside the words of a message is fainter than they are, but no less than can be read on every bubble. */
internal const val SIDE_INK = 0.8f

/** The accent of the app is made for its pages, and so is its red. On [paper] they come closer to the colour of the text, until they can be read. */
internal fun bubbleColors(scheme: ColorScheme, paper: Color): BubbleColors {
    // One of the last two can be read on any colour.
    val inks = listOf(scheme.onPrimaryContainer, scheme.onSurface, scheme.surface, Color.White, Color.Black)
    val ink = inks.firstOrNull { contrast(it, paper) >= READABLE } ?: inks.maxBy { contrast(it, paper) }
    fun readable(colour: Color) = (0..4).map { lerp(colour, ink, it / 4f) }.firstOrNull { contrast(it, paper) >= READABLE } ?: ink
    val accent = readable(scheme.primary)
    // What is chosen has the colour of the bubble itself elsewhere. Here it has to differ from it.
    return BubbleColors(paper, ink, scheme.copy(
        primary = accent, onPrimary = paper, primaryContainer = accent, onPrimaryContainer = paper, error = readable(scheme.error)
    ))
}

@Composable
internal fun rememberOwnBubbleColors(): BubbleColors {
    val scheme = MaterialTheme.colorScheme
    val paper = ownBubbleColor(scheme.primaryContainer)
    return remember(scheme, paper) { bubbleColors(scheme, paper) }
}

/** Draws [content] with the colours that go with its bubble; without [colors] it is an ordinary one. */
@Composable
internal fun OnPaper(colors: BubbleColors?, content: @Composable () -> Unit) =
    if (colors == null) content() else MaterialTheme(colors.scheme, content = content)

/** How a part of a message takes part in the width of the bubble. */
internal enum class BubblePart {
    /** A picture: what stands with it is no wider than it is. */
    Lead,
    /** Goes from one side to the other, wherever the other parts put them. */
    Fill,
    /** The text that the message ends with. */
    Words,
    /** When it was sent: on the last line of [Words] if there is room, otherwise on a line of its own. */
    Tail
}

/** The text of a message, or the last line of what it brings along, as it was laid out last. */
internal class WordsLayout {
    var result: TextLayoutResult? = null
    /** What stands before the text in its line. */
    var before = 0

    /** How much of the last line is taken, or null if that line runs against the direction of the page. */
    fun lastLine(direction: LayoutDirection): Int? {
        val text = result ?: return null
        val line = text.lineCount - 1
        val forward = text.getParagraphDirection(text.getLineStart(line)) == ResolvedTextDirection.Ltr
        if (forward != (direction == LayoutDirection.Ltr)) return null
        return before + ceil(if (forward) text.getLineRight(line) else text.size.width - text.getLineLeft(line)).toInt()
    }
}

/** The parts of a message below each other. The bubble is as wide as the widest of them, and only a picture touches its sides. */
@Composable
internal fun BubbleLayout(words: WordsLayout, modifier: Modifier = Modifier, content: @Composable () -> Unit) = Layout(content, modifier) { parts, constraints ->
    val gap = 4.dp.roundToPx()
    val side = 8.dp.roundToPx()
    val edge = 3.dp.roundToPx()
    val roles = parts.map { it.layoutId as? BubblePart }
    val placed = arrayOfNulls<Placeable>(parts.size)
    val lead = roles.indexOf(BubblePart.Lead)
    if (lead >= 0) placed[lead] = parts[lead].measure(Constraints(maxWidth = constraints.maxWidth))
    val room = ((placed.getOrNull(lead)?.width ?: constraints.maxWidth) - 2 * side).coerceAtLeast(0)
    var inner = if (lead >= 0) room else (constraints.minWidth - 2 * side).coerceIn(0, room)
    parts.forEachIndexed { index, part ->
        if (index == lead || roles[index] == BubblePart.Fill) return@forEachIndexed
        val one = part.measure(Constraints(maxWidth = room))
        placed[index] = one
        inner = maxOf(inner, one.width)
    }
    val tail = placed.getOrNull(roles.indexOf(BubblePart.Tail))
    val together = if (tail == null || BubblePart.Words !in roles) null else words.lastLine(layoutDirection)?.let { it + side + tail.width }?.takeIf { it <= room }
    if (together != null) inner = maxOf(inner, together)
    parts.forEachIndexed { index, part -> if (roles[index] == BubblePart.Fill) inner = maxOf(inner, part.maxIntrinsicWidth(Constraints.Infinity).coerceAtMost(room)) }
    parts.forEachIndexed { index, part -> if (roles[index] == BubblePart.Fill) placed[index] = part.measure(Constraints.fixedWidth(inner)) }

    val tops = IntArray(parts.size)
    var bottom = 0
    var previous = -1
    parts.indices.forEach { index ->
        if (roles[index] == BubblePart.Tail) return@forEach
        tops[index] = bottom + if (previous >= 0) gap else if (index == lead) 0 else edge
        bottom = tops[index] + placed[index]!!.height
        previous = index
    }
    if (tail != null && together == null) bottom += (if (previous == lead) gap else 0) + tail.height
    val tailTop = bottom - (tail?.height ?: 0)
    if (previous != lead || tail != null) bottom += edge
    val width = maxOf(placed.getOrNull(lead)?.width ?: 0, inner + 2 * side)
    layout(width, bottom) {
        placed.forEachIndexed { index, part ->
            when {
                part == null -> Unit
                index == lead -> part.placeRelative(0, tops[index])
                roles[index] == BubblePart.Tail -> part.placeRelative(width - side - part.width, tailTop)
                else -> part.placeRelative(side, tops[index])
            }
        }
    }
}

internal var onMessageBodyComposed: ((Int) -> Unit)? = null

/** All that a message or an album says. [stats] tells when that was: beside the last words, or on the picture if that is all there is. */
@Composable
internal fun MessageBody(
    item: ChatDisplayItem,
    /** Whose message it is, where that is not clear from the message above or from the name of the chat. */
    sender: String,
    onSender: (() -> Unit)?,
    onOrigin: (() -> Unit)?,
    onReplied: (() -> Unit)?,
    onHold: (() -> Unit)?,
    onMedia: (Int) -> Unit,
    onEntity: ((MessageEntityClick) -> Unit)?,
    onVote: ((List<ByteArray>) -> Unit)?,
    accountSlot: Int,
    audioEnabled: Boolean,
    transfer: (@Composable (CachedMessage) -> Unit)?,
    /** Reactions and what else can be tapped below the message. They share a line with [stats]. */
    chips: (@Composable () -> Unit)?,
    stats: @Composable () -> Unit
) {
    val message = item.lead
    onMessageBodyComposed?.invoke(message.id)
    val album = item as? ChatDisplayItem.Album
    val media = message.media.takeIf { album == null }
    val text = if (album == null) message.hasText else !message.source?.message.isNullOrBlank()
    // A link preview stands below the text and other media above it, unless the sender turned that around.
    val textFirst = (media?.kind == MediaKind.WebPage) != (message.source?.invert_media == true)
    val textLast = text && (!textFirst || media == null && album == null)
    val picture = album != null || media?.drawnAsPicture == true
    val statsOnPicture = picture && !textLast && chips == null
    val words = remember(message.id, media) { WordsLayout() }
    BubbleLayout(words) {
        TouchBesideWords {
            if (sender.isNotEmpty()) PeerName(sender, onSender, onHold)
            if (message.forwarded.isNotBlank()) PeerName("转发自 ${message.forwarded}", onOrigin, onHold)
            if (message.replyPreview.isNotBlank()) {
                val quote = !message.source?.reply_to?.quote_text.isNullOrBlank()
                ReplyBar(message.replySender, message.replyPreview, if (quote) 3 else 1, onReplied, onHold, Modifier.layoutId(BubblePart.Fill))
            }
            if (text && !textLast) MessageText(message, onEntity, onHold)
        }
        when {
            picture -> Box(Modifier.layoutId(BubblePart.Lead)) {
                if (album != null) CachedAlbumGrid(album.items, onMedia, onHold, transfer)
                else CachedMediaContent(media!!, { onMedia(message.id) }, accountSlot = accountSlot, onLongPress = onHold,
                    transfer = transfer?.let { { it(message) } }, room = PictureRoom.above(if (text) message.text.length else 0))
                if (statsOnPicture) Surface(
                    Modifier.align(Alignment.BottomEnd).padding(6.dp), shape = RoundedCornerShape(10.dp),
                    color = Color.Black.copy(alpha = 0.55f), contentColor = Color.White
                ) { Box(Modifier.padding(horizontal = 6.dp, vertical = 1.dp)) { stats() } }
            }
            media?.kind == MediaKind.WebPage -> {
                val url = (message.source?.media as? org.telegram.tgnet.TLRPC.TL_messageMediaWebPage)?.webpage?.url?.let(::normalizeEntityUrl)
                LinkPreviewCard(media, if (url != null && onEntity != null) ({ onEntity(MessageEntityClick.Url(url)) }) else null, onHold, Modifier.layoutId(BubblePart.Fill))
            }
            media != null -> Box(if (media.poll != null) Modifier.layoutId(BubblePart.Fill).heldAsMessage(onHold) else if (textLast) Modifier else Modifier.layoutId(BubblePart.Words)) {
                CachedMediaContent(media, { onMedia(message.id) }, audioEnabled, onVote, accountSlot, message.source, onHold, transfer?.let { { it(message) } },
                    words = words.takeIf { !textLast })
            }
        }
        TouchBesideWords {
            if (textLast) MessageText(message, onEntity, onHold, Modifier.layoutId(BubblePart.Words), words)
            if (chips != null) Row(
                Modifier.layoutId(BubblePart.Fill).heldAsMessage(onHold), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.SpaceBetween
            ) {
                FlowRow(Modifier.weight(1f, fill = false), Arrangement.spacedBy(6.dp), Arrangement.spacedBy(4.dp)) { chips() }
                Box(Modifier.padding(start = 8.dp)) { stats() }
            } else if (!statsOnPicture) Box(Modifier.layoutId(BubblePart.Tail)) { stats() }
        }
    }
}

/** The text of a message. What the sender covered up in it shows at a tap. */
@Composable
internal fun MessageText(
    message: CachedMessage, onEntity: ((MessageEntityClick) -> Unit)?, onHold: (() -> Unit)?, modifier: Modifier = Modifier, words: WordsLayout? = null
) {
    val accent = MaterialTheme.colorScheme.primary
    var revealed by remember(message.id) { mutableStateOf(false) }
    val covered = message.hasTextSpoiler && !revealed
    val currentOnEntity by rememberUpdatedState(onEntity)
    val hasEntityHandler = onEntity != null
    val text = remember(message.text, message.entities, accent, hasEntityHandler, covered) {
        val handler: ((MessageEntityClick) -> Unit)? = if (hasEntityHandler) {
            { click -> currentOnEntity?.invoke(click) }
        } else null
        cachedRichText(message.text, message.entities, accent, handler, onReveal = if (covered) ({ revealed = true }) else null)
    }
    Text(
        text, if (text.hasLinkAnnotations(0, text.length)) modifier.heldAsMessage(onHold) else modifier,
        style = MaterialTheme.typography.bodyLarge, onTextLayout = { words?.result = it }
    )
}

/** What a message answers, in one line. A tap leads there. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ReplyBar(sender: String, text: String, lines: Int, onOpen: (() -> Unit)?, onHold: (() -> Unit)?, modifier: Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    Row(
        modifier.widthIn(max = 280.dp).clip(RoundedCornerShape(6.dp)).background(accent.copy(alpha = 0.1f))
            .drawBehind { drawRect(accent, Offset(if (layoutDirection == LayoutDirection.Ltr) 0f else size.width - 3.dp.toPx(), 0f), Size(3.dp.toPx(), size.height)) }
            .then(if (onOpen == null) Modifier else Modifier.combinedClickable(onClickLabel = "跳转到原消息", onLongClick = onHold, onClick = onOpen))
            .padding(start = 9.dp, end = 8.dp, top = 3.dp, bottom = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (sender.isNotEmpty()) Text(
            sender, Modifier.widthIn(max = 96.dp), color = accent, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        Text(text, style = MaterialTheme.typography.bodySmall, maxLines = lines, overflow = TextOverflow.Ellipsis)
    }
}

/** When a message was sent, how often it was seen, and whether it arrived. */
@Composable
internal fun MessageStats(message: CachedMessage, members: List<CachedMessage>, account: DialogAccount, secret: Boolean) {
    val ink = LocalContentColor.current.copy(alpha = SIDE_INK)
    val style = MaterialTheme.typography.labelSmall
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        if (message.views > 0) {
            Icon(ExpressiveIcons.Eye, contentDescription = "浏览", modifier = Modifier.size(13.dp), tint = ink)
            Text(shortCount(message.views), Modifier.padding(end = 3.dp), style = style, color = ink, maxLines = 1)
        }
        Text(
            listOfNotNull(
                "已防撤回".takeIf { message.antiDeleted },
                // In other chats it is the same for every message, and the chat says so when it is set.
                "自动删除 ${formatTtlDuration(message.autoDeleteSeconds)}".takeIf { secret && message.autoDeleteSeconds > 0 },
                "已编辑".takeIf { message.edited },
                formatMessageTime(message.date)
            ).joinToString(" "),
            style = style, color = ink, maxLines = 1
        )
        if (!message.mine) return@Row
        val waiting = members.any { it.sendState == MessageObject.MESSAGE_SEND_STATE_SENDING } && rememberWaitingForNetwork(account.slot)
        val state = outgoingLabel(members, secret, waiting)
        when (state) {
            OutgoingStatus.Read.label -> Icon(ExpressiveIcons.DoneAll, contentDescription = state, modifier = Modifier.size(15.dp), tint = ink)
            OutgoingStatus.Sent.label -> Icon(ExpressiveIcons.Check, contentDescription = state, modifier = Modifier.size(13.dp), tint = ink)
            else -> {
                val failed = members.any { it.sendState == MessageObject.MESSAGE_SEND_STATE_SEND_ERROR }
                Text(state, style = style, color = if (failed) MaterialTheme.colorScheme.error else ink, fontWeight = if (failed) FontWeight.SemiBold else null, maxLines = 1)
            }
        }
    }
}

/** The reactions to a message, the way to its comments and, if it did not go out, a further try. Null if there is nothing of that. */
internal fun messageChips(
    message: CachedMessage,
    members: List<CachedMessage>,
    account: DialogAccount,
    reactions: List<MessageReactionChip>,
    onReact: ((ReactionOption) -> Unit)?,
    onComments: (() -> Unit)?,
    retryEnabled: Boolean,
    onRetry: ((CachedMessage) -> Unit)?
): (@Composable () -> Unit)? {
    val failed = if (onRetry == null) emptyList() else members.filter { it.isOutgoingSubmission(MessageObject.MESSAGE_SEND_STATE_SEND_ERROR) }
    if (reactions.isEmpty() && onComments == null && failed.isEmpty()) return null
    return {
        ReactionChips(account, reactions, onReact)
        if (onComments != null) MessageChip(
            if (message.commentsCount > 0) "${shortCount(message.commentsCount)} 条评论" else "评论", ExpressiveIcons.Comment, onClick = onComments
        )
        failed.forEach { member ->
            val label = if (members.size > 1) "重试第 ${members.indexOf(member) + 1} 项" else "重试"
            MessageChip(label, ExpressiveIcons.Refresh, warning = true, enabled = retryEnabled) { onRetry?.invoke(member) }
        }
    }
}

@Composable
private fun MessageChip(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, warning: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.clip(RoundedCornerShape(12.dp)).background(if (warning) colors.errorContainer else colors.secondaryContainer)
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        val ink = if (warning) colors.onErrorContainer else colors.onSecondaryContainer
        Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp), tint = ink)
        Text(text, style = MaterialTheme.typography.labelSmall, color = ink, maxLines = 1)
    }
}

/** What happened in the chat. Where people came and went one after the other, the last of them stands for all until a tap. */
@Composable
internal fun ServiceNote(item: ChatDisplayItem, marked: Boolean, maxWidth: Dp) {
    val notes = item.messages
    var open by remember(item.key) { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Surface(
            Modifier.widthIn(max = maxWidth).clip(shape)
                .then(if (notes.size > 1) Modifier.clickable(onClickLabel = if (open) "收起" else "全部显示") { open = !open } else Modifier),
            shape = shape, color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f), contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            border = if (marked) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null
        ) {
            Text(
                if (open) notes.joinToString("\n") { it.text } else notes.last().text + if (notes.size > 1) " · 另有 ${notes.size - 1} 条" else "",
                Modifier.padding(horizontal = 10.dp, vertical = 3.dp), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center
            )
        }
    }
}
