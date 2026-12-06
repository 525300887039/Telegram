package org.telegram.ui.expressive

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import java.io.File

internal data class StickerChoice(
    val id: Long,
    val emoji: String,
    val title: String,
    val thumbFile: File? = null,
    val document: TLRPC.Document? = null
)

internal data class GifChoice(
    val id: Long,
    val title: String,
    val durationSec: Int = 0,
    val thumbFile: File? = null,
    val document: TLRPC.Document? = null
)

internal fun formatGifDuration(durationSec: Int): String =
    if (durationSec > 0) "GIF · ${durationSec}s" else "GIF"

internal class StickerPanelProvider(
    val canSendStickers: () -> Boolean = { false },
    val recentEmojis: () -> List<String> = { DEFAULT_RECENT_EMOJIS },
    val stickers: () -> List<StickerChoice> = { emptyList() },
    val sendSticker: suspend (StickerChoice) -> Unit = { error("当前不支持发送贴纸。") },
    val canSendGifs: () -> Boolean = { false },
    val gifs: () -> List<GifChoice> = { emptyList() },
    val sendGif: suspend (GifChoice) -> Unit = { error("当前不支持发送 GIF。") }
)

internal val DEFAULT_RECENT_EMOJIS = listOf(
    "👍", "❤️", "😂", "🔥", "🎉", "👏", "😊", "🙏", "😍", "🤔", "😭", "👌"
)

private val EMOJI_CATEGORIES: List<Pair<String, List<String>>> = listOf(
    "常用" to listOf("😀", "😁", "😂", "🤣", "😊", "😍", "😘", "🤔", "😎", "🥳", "😭", "😮", "👍", "👎", "👏", "🙏", "🔥", "❤️", "✨", "🎉", "💯", "✅", "⚡", "🌟"),
    "手势" to listOf("👋", "🤚", "🖐️", "✋", "👌", "✌️", "🤞", "🤟", "🤘", "🤙", "👈", "👉", "👆", "👇", "👍", "👎", "✊", "👊", "🤝", "🙏", "💪", "🫶"),
    "符号" to listOf("❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍", "💔", "❗", "❓", "⭐", "🔥", "💥", "💬", "📌", "📎", "🔔", "🎵", "🚀", "☕", "🍀")
)

internal fun nativeStickerPanelProvider(key: ChatKey): StickerPanelProvider {
    val controller = MessagesController.getInstance(key.account.slot)
    val mediaData = MediaDataController.getInstance(key.account.slot)
    return StickerPanelProvider(
        canSendStickers = {
            if (!permissionIdentityValid(key) || UserConfig.selectedAccount != key.account.slot) false
            else if (key.dialogId > 0) true
            else {
                val chat = controller.getChat(-key.dialogId)
                chat != null && ChatObject.canSendStickers(chat)
            }
        },
        recentEmojis = {
            val loaded = runCatching { Emoji.recentEmoji.filter { it.isNotBlank() }.take(18) }.getOrDefault(emptyList())
            if (loaded.isNotEmpty()) loaded else DEFAULT_RECENT_EMOJIS
        },
        stickers = {
            if (!key.account.isCurrent()) emptyList()
            else {
                val docs = LinkedHashMap<Long, TLRPC.Document>()
                runCatching { mediaData.getRecentStickers(MediaDataController.TYPE_IMAGE) }
                    .getOrDefault(emptyList())
                    .forEach { doc -> docs[doc.id] = doc }
                runCatching { mediaData.getStickerSets(MediaDataController.TYPE_IMAGE) }
                    .getOrDefault(emptyList())
                    .take(5)
                    .forEach { set ->
                        set.documents.take(8).forEach { doc -> docs.putIfAbsent(doc.id, doc) }
                    }
                docs.values.take(36).map { doc ->
                    val alt = doc.attributes.filterIsInstance<TLRPC.TL_documentAttributeSticker>().firstOrNull()?.alt.orEmpty().ifBlank { "🎨" }
                    val thumb = doc.thumbs.orEmpty().firstNotNullOfOrNull { size ->
                        localAttachment(key.account.slot, size, FileLoader.MEDIA_DIR_CACHE)
                    } ?: localAttachment(key.account.slot, doc, FileLoader.MEDIA_DIR_DOCUMENT)
                    StickerChoice(
                        id = doc.id,
                        emoji = alt,
                        title = FileLoader.getDocumentFileName(doc).ifBlank { "贴纸 $alt" },
                        thumbFile = thumb,
                        document = doc
                    )
                }
            }
        },
        sendSticker = { choice ->
            check(permissionIdentityValid(key)) { "账号或锁定状态已变化，请重新打开会话。" }
            check(UserConfig.selectedAccount == key.account.slot) { "请先在 Telegram 主界面切换到此账号，再发送贴纸。" }
            if (key.dialogId < 0) {
                val chat = controller.getChat(-key.dialogId)
                check(chat != null && ChatObject.canSendStickers(chat)) { "当前群组不允许发送贴纸。" }
            }
            val doc = choice.document ?: error("贴纸文件不可用。")
            val top = if (key.topicId != 0L) {
                controller.topicsController.findTopic(-key.dialogId, key.topicId)?.topicStartMessage?.let {
                    MessageObject(key.account.slot, it, false, false).apply { isTopicMainMessage = true }
                }
            } else null
            SendMessagesHelper.getInstance(key.account.slot).sendSticker(
                doc, null, key.dialogId, top, top, null, null, null, true, 0, 0, true, null, null, 0L, 0L, null
            )
        },
        canSendGifs = {
            if (!permissionIdentityValid(key) || UserConfig.selectedAccount != key.account.slot) false
            else if (key.dialogId > 0) true
            else {
                val chat = controller.getChat(-key.dialogId)
                chat != null && ChatObject.canSendStickers(chat)
            }
        },
        gifs = {
            if (!key.account.isCurrent()) emptyList()
            else {
                runCatching { mediaData.loadRecents(MediaDataController.TYPE_IMAGE, true, true, false) }
                runCatching { mediaData.getRecentGifs() }
                    .getOrDefault(emptyList())
                    .take(36)
                    .map { doc ->
                        val dur = doc.attributes.filterIsInstance<TLRPC.TL_documentAttributeVideo>().firstOrNull()?.duration?.toInt() ?: 0
                        val thumb = doc.thumbs.orEmpty().firstNotNullOfOrNull { size ->
                            localAttachment(key.account.slot, size, FileLoader.MEDIA_DIR_CACHE)
                        } ?: localAttachment(key.account.slot, doc, FileLoader.MEDIA_DIR_DOCUMENT)
                        GifChoice(
                            id = doc.id,
                            title = FileLoader.getDocumentFileName(doc).ifBlank { "GIF 动图" },
                            durationSec = dur,
                            thumbFile = thumb,
                            document = doc
                        )
                    }
            }
        },
        sendGif = { choice ->
            check(permissionIdentityValid(key)) { "账号或锁定状态已变化，请重新打开会话。" }
            check(UserConfig.selectedAccount == key.account.slot) { "请先在 Telegram 主界面切换到此账号，再发送 GIF。" }
            if (key.dialogId < 0) {
                val chat = controller.getChat(-key.dialogId)
                check(chat != null && ChatObject.canSendStickers(chat)) { "当前群组不允许发送 GIF。" }
            }
            val doc = choice.document ?: error("GIF 文件不可用。")
            val top = if (key.topicId != 0L) {
                controller.topicsController.findTopic(-key.dialogId, key.topicId)?.topicStartMessage?.let {
                    MessageObject(key.account.slot, it, false, false).apply { isTopicMainMessage = true }
                }
            } else null
            SendMessagesHelper.getInstance(key.account.slot).sendSticker(
                doc, null, key.dialogId, top, top, null, null, null, true, 0, 0, true, null, null, 0L, 0L, null
            )
        }
    )
}

@Composable
internal fun ChatEmojiStickerPanel(
    provider: StickerPanelProvider,
    onInsertEmoji: (String) -> Unit,
    onStickerSent: (String) -> Unit,
    onClose: () -> Unit
) {
    var tab by remember { mutableIntStateOf(0) } // 0 = Emoji, 1 = Stickers, 2 = GIF
    var categoryIndex by remember { mutableIntStateOf(0) }
    var previewSticker by remember { mutableStateOf<StickerChoice?>(null) }
    var previewGif by remember { mutableStateOf<GifChoice?>(null) }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val recent = remember(provider) { provider.recentEmojis() }
    val stickers = remember(provider, tab) { if (tab == 1) provider.stickers() else emptyList() }
    val canStickers = remember(provider, tab) { provider.canSendStickers() }
    val gifs = remember(provider, tab) { if (tab == 2) provider.gifs() else emptyList() }
    val canGifs = remember(provider, tab) { provider.canSendGifs() }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth().height(280.dp)
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = tab == 0,
                        onClick = { tab = 0; error = null },
                        label = { Text("Emoji") },
                        shape = RoundedCornerShape(14.dp)
                    )
                    FilterChip(
                        selected = tab == 1,
                        onClick = { tab = 1; error = null },
                        label = { Text("贴纸") },
                        shape = RoundedCornerShape(14.dp)
                    )
                    FilterChip(
                        selected = tab == 2,
                        onClick = { tab = 2; error = null },
                        label = { Text("GIF") },
                        shape = RoundedCornerShape(14.dp)
                    )
                }
                IconButton(onClick = onClose) {
                    Icon(ExpressiveIcons.Close, contentDescription = "收起表情面板", modifier = Modifier.size(18.dp))
                }
            }
            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (tab == 0) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = categoryIndex == 0,
                        onClick = { categoryIndex = 0 },
                        label = { Text("最近") },
                        shape = RoundedCornerShape(12.dp)
                    )
                    EMOJI_CATEGORIES.forEachIndexed { idx, (label, _) ->
                        FilterChip(
                            selected = categoryIndex == idx + 1,
                            onClick = { categoryIndex = idx + 1 },
                            label = { Text(label) },
                            shape = RoundedCornerShape(12.dp)
                        )
                    }
                }
                val itemsList = if (categoryIndex == 0) recent else EMOJI_CATEGORIES[categoryIndex - 1].second
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 44.dp),
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(itemsList) { emoji ->
                        Box(
                            Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onInsertEmoji(emoji) },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(emoji, style = MaterialTheme.typography.titleLarge)
                        }
                    }
                }
            } else if (tab == 1) {
                if (!canStickers) {
                    Text(
                        "当前会话不支持或无权限发送贴纸。",
                        Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (stickers.isEmpty()) {
                    Text(
                        "本机尚无已缓存贴纸，正在后台同步或请稍后重试。",
                        Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 64.dp),
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(stickers, key = { it.id }) { sticker ->
                            val bitmap by produceState<android.graphics.Bitmap?>(null, sticker.thumbFile) {
                                value = sticker.thumbFile?.let { file ->
                                    withContext(Dispatchers.IO) { runCatching { decodeCachedImage(file, 160) }.getOrNull() }
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.size(64.dp).clickable { previewSticker = sticker }
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    if (bitmap != null) {
                                        Image(
                                            bitmap!!.asImageBitmap(),
                                            contentDescription = sticker.title,
                                            modifier = Modifier.size(54.dp),
                                            contentScale = ContentScale.Fit
                                        )
                                    } else {
                                        Text(sticker.emoji, style = MaterialTheme.typography.headlineSmall)
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                if (!canGifs) {
                    Text(
                        "当前会话不支持或无权限发送 GIF。",
                        Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (gifs.isEmpty()) {
                    Text(
                        "本机尚无最近 GIF，正在同步或请稍后重试。",
                        Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 96.dp),
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(gifs, key = { it.id }) { gif ->
                            val bitmap by produceState<android.graphics.Bitmap?>(null, gif.thumbFile) {
                                value = gif.thumbFile?.let { file ->
                                    withContext(Dispatchers.IO) { runCatching { decodeCachedImage(file, 220) }.getOrNull() }
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.height(84.dp).fillMaxWidth().clickable { previewGif = gif }
                            ) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    if (bitmap != null) {
                                        Image(
                                            bitmap!!.asImageBitmap(),
                                            contentDescription = gif.title,
                                            modifier = Modifier.fillMaxSize(),
                                            contentScale = ContentScale.Crop
                                        )
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.88f),
                                        modifier = Modifier.align(Alignment.BottomStart).padding(6.dp)
                                    ) {
                                        Text(
                                            formatGifDuration(gif.durationSec),
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    previewSticker?.let { chosen ->
        AlertDialog(
            onDismissRequest = { if (!sending) previewSticker = null },
            shape = RoundedCornerShape(26.dp),
            title = { Text("发送贴纸 ${chosen.emoji}") },
            text = {
                Text(
                    "确认发送贴纸「${chosen.title}」到当前会话？",
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            },
            confirmButton = {
                Button(
                    enabled = !sending,
                    onClick = {
                        sending = true; error = null
                        scope.launch {
                            try {
                                provider.sendSticker(chosen)
                                sending = false
                                previewSticker = null
                                onStickerSent("已发送贴纸 ${chosen.emoji}")
                            } catch (cancelled: CancellationException) {
                                sending = false; throw cancelled
                            } catch (failure: Exception) {
                                sending = false
                                previewSticker = null
                                error = failure.message ?: "贴纸发送失败，请重试。"
                            }
                        }
                    }
                ) { Text(if (sending) "发送中…" else "确认发送") }
            },
            dismissButton = {
                TextButton(enabled = !sending, onClick = { previewSticker = null }) { Text("取消") }
            }
        )
    }

    previewGif?.let { chosen ->
        AlertDialog(
            onDismissRequest = { if (!sending) previewGif = null },
            shape = RoundedCornerShape(26.dp),
            title = { Text("发送 GIF 动图") },
            text = {
                Text(
                    "确认发送「${chosen.title}」到当前会话？",
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            },
            confirmButton = {
                Button(
                    enabled = !sending,
                    onClick = {
                        sending = true; error = null
                        scope.launch {
                            try {
                                provider.sendGif(chosen)
                                sending = false
                                previewGif = null
                                onStickerSent("已发送 GIF 动图")
                            } catch (cancelled: CancellationException) {
                                sending = false; throw cancelled
                            } catch (failure: Exception) {
                                sending = false
                                previewGif = null
                                error = failure.message ?: "GIF 发送失败，请重试。"
                            }
                        }
                    }
                ) { Text(if (sending) "发送中…" else "确认发送") }
            },
            dismissButton = {
                TextButton(enabled = !sending, onClick = { previewGif = null }) { Text("取消") }
            }
        )
    }
}
