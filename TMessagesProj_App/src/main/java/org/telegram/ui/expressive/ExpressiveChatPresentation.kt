package org.telegram.ui.expressive

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
}

/** The message that carries the reactions of a row. For an album that is its first one, as in the official apps. */
internal fun List<CachedMessage>.reactionHost(): CachedMessage = firstOrNull { it.reactions.isNotEmpty() } ?: first()

/**
 * Merges consecutive photo/video messages sharing a non-zero Telegram `grouped_id` into
 * a single mosaic Album card while preserving newest-first ordering for `reverseLayout = true`.
 */
internal fun buildChatDisplayItems(messages: List<CachedMessage>): List<ChatDisplayItem> {
    if (messages.isEmpty()) return emptyList()
    val out = ArrayList<ChatDisplayItem>(messages.size)
    var i = 0
    while (i < messages.size) {
        val current = messages[i]
        val gid = current.source?.grouped_id ?: 0L
        val albumMedia = current.media?.kind in listOf(MediaKind.Photo, MediaKind.Video) && !current.service
        if (gid != 0L && albumMedia) {
            val run = ArrayList<CachedMessage>(4)
            run.add(current)
            var j = i + 1
            while (j < messages.size) {
                val next = messages[j]
                val nextGid = next.source?.grouped_id ?: 0L
                val nextAlbumMedia = next.media?.kind in listOf(MediaKind.Photo, MediaKind.Video) && !next.service
                if (nextGid == gid && nextAlbumMedia && next.mine == current.mine) {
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
    if (nowYear == msgYear && nowDay == msgDay) return "今天"
    val yesterday = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
    if (yesterday.get(Calendar.YEAR) == msgYear && yesterday.get(Calendar.DAY_OF_YEAR) == msgDay) return "昨天"
    val month = msg.get(Calendar.MONTH) + 1
    val day = msg.get(Calendar.DAY_OF_MONTH)
    return if (nowYear == msgYear) {
        String.format(Locale.ROOT, "%d月%d日", month, day)
    } else {
        String.format(Locale.ROOT, "%d年%d月%d日", msgYear, month, day)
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
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f)
        ) {
            Text(
                text = label,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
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
    onOpenItem: (Int) -> Unit
) {
    val gap = 4.dp
    Column(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)),
        verticalArrangement = Arrangement.spacedBy(gap)
    ) {
        when (items.size) {
            2 -> {
                Row(Modifier.fillMaxWidth().height(168.dp), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    AlbumMediaTile(items[0], Modifier.weight(1f).fillMaxHeight(), onOpenItem)
                    AlbumMediaTile(items[1], Modifier.weight(1f).fillMaxHeight(), onOpenItem)
                }
            }
            3 -> {
                Row(Modifier.fillMaxWidth().height(224.dp), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    AlbumMediaTile(items[0], Modifier.weight(1.25f).fillMaxHeight(), onOpenItem)
                    Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(gap)) {
                        AlbumMediaTile(items[1], Modifier.weight(1f).fillMaxWidth(), onOpenItem)
                        AlbumMediaTile(items[2], Modifier.weight(1f).fillMaxWidth(), onOpenItem)
                    }
                }
            }
            4 -> {
                Row(Modifier.fillMaxWidth().height(132.dp), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    AlbumMediaTile(items[0], Modifier.weight(1f).fillMaxHeight(), onOpenItem)
                    AlbumMediaTile(items[1], Modifier.weight(1f).fillMaxHeight(), onOpenItem)
                }
                Row(Modifier.fillMaxWidth().height(132.dp), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    AlbumMediaTile(items[2], Modifier.weight(1f).fillMaxHeight(), onOpenItem)
                    AlbumMediaTile(items[3], Modifier.weight(1f).fillMaxHeight(), onOpenItem)
                }
            }
            else -> {
                val cols = if (items.size <= 6) 2 else 3
                val rowHeight = if (cols == 2) 124.dp else 104.dp
                items.chunked(cols).forEach { rowItems ->
                    Row(Modifier.fillMaxWidth().height(rowHeight), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        rowItems.forEach { tile ->
                            AlbumMediaTile(tile, Modifier.weight(1f).fillMaxHeight(), onOpenItem)
                        }
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            val cachedCount = items.count { it.media?.file != null }
            Text(
                text = "相册 · ${items.size} 项（已缓存 $cachedCount 项）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            TextButton(
                onClick = { onOpenItem(items.first().id) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
            ) {
                Text("浏览相册", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun AlbumMediaTile(
    message: CachedMessage,
    modifier: Modifier,
    onOpenItem: (Int) -> Unit
) {
    val media = message.media
    val maskedTile = media?.spoiler == true || message.secretMediaTtlSeconds > 0
    val imageFile = if (maskedTile) null else media?.image
    val bitmap by produceState<ImageBitmap?>(
        initialValue = imageFile?.let { ExpressiveBitmapCache.getCached(it.absolutePath, 512) },
        key1 = imageFile,
        key2 = media?.imageStamp
    ) {
        if (imageFile == null) {
            value = null
            return@produceState
        }
        val cached = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            ExpressiveBitmapCache.get(imageFile, 512)
        }
        if (cached != null) {
            value = cached
            return@produceState
        }
        value = runCatching { ExpressiveBitmapCache.getOrDecode(imageFile, 512) }.getOrNull()
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(onClickLabel = "打开相册媒体") { onOpenItem(message.id) },
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap!!,
                contentDescription = media?.title ?: "相册图片",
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
                Text(
                    text = when {
                        message.secretMediaTtlSeconds > 0 -> "阅后即焚 · 点击查看"
                        media?.spoiler == true -> "剧透媒体 · 点击查看"
                        media?.file == null -> "未缓存"
                        else -> "加载中…"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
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
                        tint = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.size(12.dp)
                    )
                    Text(
                        text = media.detail.substringBefore(" · ").ifBlank { "视频" },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.surface,
                        maxLines = 1
                    )
                }
            }
        }
    }
}
