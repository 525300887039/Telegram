package org.telegram.ui.expressive

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.telegram.tgnet.TLRPC
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs

@Immutable
internal sealed interface ChatDisplayItem {
    val key: Any
    val lead: CachedMessage
    val allIds: List<Int>
    val messages: List<CachedMessage>
    val oldestGap: Boolean

    fun containsMessage(id: Int?): Boolean = id != null && messages.any { it.id == id }

    @Immutable
    data class Single(val message: CachedMessage) : ChatDisplayItem {
        override val key: Any get() = message.id
        override val lead: CachedMessage get() = message
        override val allIds: List<Int> get() = listOf(message.id)
        override val messages: List<CachedMessage> get() = listOf(message)
        override val oldestGap: Boolean get() = message.olderGap
    }

    @Immutable
    data class Album(
        val groupId: Long,
        override val lead: CachedMessage,
        val items: List<CachedMessage>
    ) : ChatDisplayItem {
        override val key: Any get() = lead.id
        override val allIds: List<Int> get() = items.map { it.id }
        override val messages: List<CachedMessage> get() = items
        override val oldestGap: Boolean get() = items.any { it.olderGap }
    }

    /** People who came and went one after the other, the oldest first. Its key is that one, which stays when others follow. */
    @Immutable
    data class Notices(val items: List<CachedMessage>) : ChatDisplayItem {
        override val key: Any get() = items.first().id
        override val lead: CachedMessage get() = items.last()
        override val allIds: List<Int> get() = items.map { it.id }
        override val messages: List<CachedMessage> get() = items
        override val oldestGap: Boolean get() = items.first().olderGap
    }
}

/** Says only that somebody came or went. */
private val CachedMessage.comingOrGoing: Boolean
    get() = service && when (source?.action) {
        is TLRPC.TL_messageActionChatAddUser, is TLRPC.TL_messageActionChatDeleteUser, is TLRPC.TL_messageActionChatJoinedByLink,
        is TLRPC.TL_messageActionChatJoinedByRequest, is TLRPC.TL_messageActionChatJoinedViaCommunity -> true
        else -> false
    }

/** The message that carries the reactions of a row. For an album that is its first one, as in the official apps. */
internal fun List<CachedMessage>.reactionHost(): CachedMessage = firstOrNull { it.reactions.isNotEmpty() } ?: first()

/**
 * Merges consecutive photo/video messages sharing a non-zero Telegram `grouped_id` into
 * a single mosaic Album card while preserving newest-first ordering for `reverseLayout = true`.
 * People who come and go on one day share a row too, and a message of which only the number is left has none.
 */
internal fun buildChatDisplayItems(messages: List<CachedMessage>): List<ChatDisplayItem> {
    if (messages.isEmpty()) return emptyList()
    fun albumMedia(row: CachedMessage) = !row.service && when (row.media?.kind) {
        MediaKind.Photo, MediaKind.Video -> true
        else -> false
    }
    val out = ArrayList<ChatDisplayItem>(messages.size)
    var i = 0
    while (i < messages.size) {
        val current = messages[i]
        if (current.gone) { i++; continue }
        if (current.comingOrGoing) {
            var end = i + 1
            while (end < messages.size && messages[end].comingOrGoing && !messages[end - 1].olderGap &&
                chatDayBucket(messages[end].date) == chatDayBucket(current.date)) end++
            if (end - i > 1) {
                out.add(ChatDisplayItem.Notices(messages.subList(i, end).reversed()))
                i = end
                continue
            }
        }
        val gid = current.source?.grouped_id ?: 0L
        if (gid != 0L && albumMedia(current)) {
            val run = ArrayList<CachedMessage>(4)
            run.add(current)
            var j = i + 1
            while (j < messages.size) {
                val next = messages[j]
                val nextGid = next.source?.grouped_id ?: 0L
                if (nextGid == gid && next.mine == current.mine && albumMedia(next)) {
                    run.add(next)
                    j++
                } else break
            }
            if (run.size >= 2) {
                val chronological = run.sortedWith(compareBy<CachedMessage> { it.date }.thenBy { it.id })
                val captionCarrier = chronological.firstOrNull { !it.source?.message.isNullOrBlank() }
                    ?: run.first()
                out.add(ChatDisplayItem.Album(gid, captionCarrier, chronological))
                i = j
                continue
            }
        }
        out.add(ChatDisplayItem.Single(current))
        i++
    }
    return out
}

internal fun chatDayBucket(epochSec: Int): Int {
    if (epochSec <= 0) return 0
    val cal = Calendar.getInstance()
    cal.timeInMillis = epochSec * 1000L
    return cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR)
}

internal fun formatChatDatePill(epochSec: Int): String {
    if (epochSec <= 0) return ""
    val now = Calendar.getInstance()
    val msg = Calendar.getInstance().apply { timeInMillis = epochSec * 1000L }
    val nowYear = now.get(Calendar.YEAR)
    val msgYear = msg.get(Calendar.YEAR)
    val nowDay = now.get(Calendar.DAY_OF_YEAR)
    val msgDay = msg.get(Calendar.DAY_OF_YEAR)
    if (nowYear == msgYear && nowDay == msgDay) return ExChat.today
    val yesterday = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
    if (yesterday.get(Calendar.YEAR) == msgYear && yesterday.get(Calendar.DAY_OF_YEAR) == msgDay) return Ex.yesterday
    val month = msg.get(Calendar.MONTH) + 1
    val day = msg.get(Calendar.DAY_OF_MONTH)
    return if (nowYear == msgYear) {
        String.format(Locale.ROOT, ExChat.str2, month, day)
    } else {
        String.format(Locale.ROOT, ExChat.str, msgYear, month, day)
    }
}

internal fun sameBubbleGroup(a: CachedMessage?, b: CachedMessage?): Boolean {
    if (a == null || b == null) return false
    if (a.service || b.service) return false
    if (a.mine != b.mine) return false
    val sameSender = if (a.senderId != 0L && b.senderId != 0L) a.senderId == b.senderId else a.sender == b.sender
    if (!sameSender) return false
    if (chatDayBucket(a.date) != chatDayBucket(b.date)) return false
    return abs(a.date - b.date) <= 300
}

internal fun groupedBubbleShape(
    mine: Boolean,
    service: Boolean,
    groupedWithAbove: Boolean,
    groupedWithBelow: Boolean
): RoundedCornerShape = when {
    service -> RoundedCornerShape(16.dp)
    mine -> RoundedCornerShape(
        topStart = 22.dp,
        topEnd = if (groupedWithAbove) 6.dp else 22.dp,
        bottomStart = 22.dp,
        bottomEnd = if (groupedWithBelow) 6.dp else 8.dp
    )
    else -> RoundedCornerShape(
        topStart = if (groupedWithAbove) 6.dp else 22.dp,
        topEnd = 22.dp,
        bottomStart = if (groupedWithBelow) 6.dp else 8.dp,
        bottomEnd = 22.dp
    )
}

@Composable
internal fun ChatDateDivider(label: String) {
    if (label.isEmpty()) return
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f)
        ) {
            Text(
                text = label,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
internal fun FloatingDatePill(
    visible: Boolean,
    label: String,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible && label.isNotEmpty(),
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.94f),
            shadowElevation = 3.dp
        ) {
            Text(
                text = label,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
internal fun CachedAlbumGrid(
    items: List<CachedMessage>,
    onOpenItem: (Int) -> Unit,
    onHold: (() -> Unit)? = null,
    /** How the file of an item is coming along, shown on its tile. */
    transfer: (@Composable (CachedMessage) -> Unit)? = null
) {
    val gap = 4.dp
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)),
        verticalArrangement = Arrangement.spacedBy(gap)
    ) {
        when (items.size) {
            2 -> {
                Row(Modifier.fillMaxWidth().height(168.dp), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    AlbumMediaTile(items[0], Modifier.weight(1f).fillMaxHeight(), onOpenItem, onHold, transfer)
                    AlbumMediaTile(items[1], Modifier.weight(1f).fillMaxHeight(), onOpenItem, onHold, transfer)
                }
            }
            3 -> {
                Row(Modifier.fillMaxWidth().height(224.dp), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    AlbumMediaTile(items[0], Modifier.weight(1.25f).fillMaxHeight(), onOpenItem, onHold, transfer)
                    Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(gap)) {
                        AlbumMediaTile(items[1], Modifier.weight(1f).fillMaxWidth(), onOpenItem, onHold, transfer)
                        AlbumMediaTile(items[2], Modifier.weight(1f).fillMaxWidth(), onOpenItem, onHold, transfer)
                    }
                }
            }
            4 -> {
                Row(Modifier.fillMaxWidth().height(132.dp), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    AlbumMediaTile(items[0], Modifier.weight(1f).fillMaxHeight(), onOpenItem, onHold, transfer)
                    AlbumMediaTile(items[1], Modifier.weight(1f).fillMaxHeight(), onOpenItem, onHold, transfer)
                }
                Row(Modifier.fillMaxWidth().height(132.dp), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    AlbumMediaTile(items[2], Modifier.weight(1f).fillMaxHeight(), onOpenItem, onHold, transfer)
                    AlbumMediaTile(items[3], Modifier.weight(1f).fillMaxHeight(), onOpenItem, onHold, transfer)
                }
            }
            else -> {
                val cols = if (items.size <= 6) 2 else 3
                val rowHeight = if (cols == 2) 124.dp else 104.dp
                items.chunked(cols).forEach { rowItems ->
                    Row(Modifier.fillMaxWidth().height(rowHeight), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        rowItems.forEach { tile ->
                            AlbumMediaTile(tile, Modifier.weight(1f).fillMaxHeight(), onOpenItem, onHold, transfer)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AlbumMediaTile(
    message: CachedMessage,
    modifier: Modifier,
    onOpenItem: (Int) -> Unit,
    onHold: (() -> Unit)?,
    transfer: (@Composable (CachedMessage) -> Unit)?
) {
    val media = message.media
    val maskedTile = media?.spoiler == true || message.secretMediaTtlSeconds > 0
    val picture = rememberPicture(media?.image.takeIf { !maskedTile }, media?.imageStamp ?: 0L, 800)
    val preview = rememberInlinePreview(media?.preview.takeIf { !maskedTile })
    val bitmap = picture.bitmap ?: preview
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            // The pictures cover the bubble, so they also pass its long press on.
            .combinedClickable(onClickLabel = ExChat.openAlbumMedia, onLongClick = onHold) { onOpenItem(message.id) },
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = media?.title ?: ExChat.albumPhoto,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(8.dp)
            ) {
                Icon(
                    imageVector = if (media?.kind == MediaKind.Video) ExpressiveIcons.Video else ExpressiveIcons.Image,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
                if (maskedTile) Text(
                    text = if (message.secretMediaTtlSeconds > 0) ExChat.selfDestructingTapToView else ExChat.spoilerTapToView,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (transfer != null) Box(Modifier.align(Alignment.TopStart).padding(6.dp)) { transfer(message) }
        if (media?.kind == MediaKind.Video) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.62f),
                modifier = Modifier.align(Alignment.BottomStart).padding(6.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(
                        ExpressiveIcons.Play,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(12.dp)
                    )
                    Text(
                        text = media.detail.substringBefore(" · ").ifBlank { ExChat.video },
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        maxLines = 1
                    )
                }
            }
        }
    }
}