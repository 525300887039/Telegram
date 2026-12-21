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
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import java.io.File

internal data class StickerChoice(
    val id: Long,
    val emoji: String,
    val title: String,
    val thumbFile: File? = null,
    val document: TLRPC.Document? = null
)

internal data class StickerPackChoice(
    val id: Long,
    val title: String,
    val stickers: List<StickerChoice>
)

internal data class GifChoice(
    val id: Long,
    val title: String,
    val durationSec: Int = 0,
    val thumbFile: File? = null,
    val document: TLRPC.Document? = null,
    val inlineQueryId: Long = 0L,
    val inlineResultId: String = ""
)

internal fun formatGifDuration(durationSec: Int): String =
    if (durationSec > 0) "GIF · ${durationSec}s" else "GIF"

internal fun filterLocalGifs(gifs: List<GifChoice>, query: String): List<GifChoice> {
    val needle = query.trim()
    if (needle.isEmpty()) return gifs
    return gifs.filter { it.title.contains(needle, ignoreCase = true) }
}

internal class StickerPanelProvider(
    val accountSlot: Int = -1,
    val canSendStickers: () -> Boolean = { false },
    val recentEmojis: () -> List<String> = { DEFAULT_RECENT_EMOJIS },
    val emojiPicked: (String) -> Unit = {},
    val stickers: () -> List<StickerChoice> = { emptyList() },
    val stickerPacks: () -> List<StickerPackChoice> = { emptyList() },
    /** Second argument: draft reply id (0 = none). */
    val sendSticker: suspend (StickerChoice, Int) -> Unit = { _, _ -> error("当前不支持发送贴纸。") },
    val canSendGifs: () -> Boolean = { false },
    val gifs: () -> List<GifChoice> = { emptyList() },
    val sendGif: suspend (GifChoice, Int) -> Unit = { _, _ -> error("当前不支持发送 GIF。") },
    val searchOnlineGifs: (suspend (String) -> List<GifChoice>)? = null,
    val prefetchThumb: (TLRPC.Document?) -> Unit = {},
    /** P1-7: recompute local thumbnail paths of an (online) GIF after fileLoaded. */
    val refreshGif: (GifChoice) -> GifChoice = { it }
)

internal enum class PanelPreviewKind { Image, Video, Lottie }

/** P1-7: never hand an .mp4 / .webm / .tgs to BitmapFactory; classify by magic bytes, then extension. */
internal fun classifyPanelPreview(fileName: String, header: ByteArray): PanelPreviewKind {
    if (header.size >= 2 && header[0] == 0x1f.toByte() && header[1] == 0x8b.toByte()) return PanelPreviewKind.Lottie
    if (header.size >= 4 && header[0] == 0x1A.toByte() && header[1] == 0x45.toByte() && header[2] == 0xDF.toByte() && header[3] == 0xA3.toByte()) {
        return PanelPreviewKind.Video
    }
    if (header.size >= 8 && String(header, 4, 4, Charsets.ISO_8859_1) == "ftyp") return PanelPreviewKind.Video
    val lower = fileName.lowercase()
    return when {
        lower.endsWith(".tgs") -> PanelPreviewKind.Lottie
        lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".mov") -> PanelPreviewKind.Video
        else -> PanelPreviewKind.Image
    }
}

internal fun decodePanelPreview(file: File, maxPx: Int): android.graphics.Bitmap? {
    if (!file.isFile || file.length() <= 0L) return null
    val header = runCatching { file.inputStream().use { s -> ByteArray(12).also { b -> s.read(b) } } }.getOrDefault(ByteArray(0))
    return when (classifyPanelPreview(file.name, header)) {
        PanelPreviewKind.Image -> decodeCachedImage(file, maxPx)
        PanelPreviewKind.Video -> {
            val reader = android.media.MediaMetadataRetriever()
            try {
                reader.setDataSource(file.absolutePath)
                val frame = reader.getFrameAtTime(0L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
                scalePanelBitmap(frame, maxPx)
            } catch (_: Exception) {
                null
            } finally {
                runCatching { reader.release() }
            }
        }
        PanelPreviewKind.Lottie -> {
            val size = maxPx.coerceIn(64, 256)
            val lottie = runCatching { RLottieNative.createFromFile(file.absolutePath, null, size, size, false, null, true, 0) }.getOrNull()
                ?: return null
            try {
                if (lottie.frameCount <= 0) return null
                val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
                if (lottie.getFrame(0, bmp, true) < 0) { bmp.recycle(); null } else bmp
            } finally {
                lottie.recycle()
            }
        }
    }
}

private fun scalePanelBitmap(src: android.graphics.Bitmap, maxPx: Int): android.graphics.Bitmap {
    val longest = maxOf(src.width, src.height)
    if (longest <= maxPx || longest <= 0) return src
    val ratio = maxPx.toFloat() / longest
    val scaled = android.graphics.Bitmap.createScaledBitmap(src, (src.width * ratio).toInt().coerceAtLeast(1), (src.height * ratio).toInt().coerceAtLeast(1), true)
    if (scaled !== src) src.recycle()
    return scaled
}

internal val DEFAULT_RECENT_EMOJIS = listOf(
    "👍", "❤️", "😂", "🔥", "🎉", "👏", "😊", "🙏", "😍", "🤔", "😭", "👌"
)

/**
 * The emoji that were picked last, the latest first. The core keeps them, in the order of a number: here that is the turn in which one was
 * picked, since a count would put whatever is new at the very end. Main thread only.
 */
internal object RecentEmoji {
    fun list(): List<String> {
        Emoji.loadRecentEmoji()
        return Emoji.recentEmoji.filter { it.isNotBlank() }.map(::inColour).distinct().ifEmpty { DEFAULT_RECENT_EMOJIS }
    }

    fun picked(emoji: String) {
        Emoji.loadRecentEmoji()
        val turns = Emoji.emojiUseHistory
        val turn = (turns.values.maxOrNull() ?: 0) + 1
        turns.keys.removeAll { inColour(it) == inColour(emoji) }
        turns[emoji] = turn
        Emoji.sortEmoji()
        turns.keys.retainAll(Emoji.recentEmoji.toSet())
        Emoji.saveRecentEmoji()
    }

    /** The core writes some, such as the heart, without the mark that tells them from a plain character. */
    private fun inColour(emoji: String): String = if ('\uFE0F' in emoji) emoji else Emoji.fixEmoji(emoji)
}

private val EMOJI_CATEGORIES: List<Pair<String, List<String>>> = listOf(
    "常用" to listOf("😀", "😁", "😂", "🤣", "😊", "😍", "😘", "🤔", "😎", "🥳", "😭", "😮", "👍", "👎", "👏", "🙏", "🔥", "❤️", "✨", "🎉", "💯", "✅", "⚡", "🌟"),
    "手势" to listOf("👋", "🤚", "🖐️", "✋", "👌", "✌️", "🤞", "🤟", "🤘", "🤙", "👈", "👉", "👆", "👇", "👍", "👎", "✊", "👊", "🤝", "🙏", "💪", "🫶"),
    "符号" to listOf("❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍", "💔", "❗", "❓", "⭐", "🔥", "💥", "💬", "📌", "📎", "🔔", "🎵", "🚀", "☕", "🍀")
)

/** What a preview of [doc] is loaded from: its best thumbnail, else a small document itself. */
internal fun panelThumbSource(doc: TLRPC.Document): TLObject? {
    val thumb = FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, 180, false, null, true)
    return when {
        thumb != null && thumb !is TLRPC.TL_photoStrippedSize && thumb !is TLRPC.TL_photoPathSize -> thumb
        doc.size in 1..(512L * 1024L) -> doc
        else -> null
    }
}

internal fun loadPanelThumb(slot: Int, doc: TLRPC.Document) {
    if (doc.id == 0L || !UserConfig.isValidAccount(slot) || !UserConfig.getInstance(slot).isClientActivated) return
    val source = panelThumbSource(doc) ?: return
    val loader = FileLoader.getInstance(slot)
    val fileName = FileLoader.getAttachFileName(source)
    if (fileName.isNullOrBlank() || loader.isLoadingFile(fileName)) return
    if (source is TLRPC.PhotoSize) {
        if (localAttachment(slot, source, FileLoader.MEDIA_DIR_CACHE) != null) return
        val location = ImageLocation.getForDocument(source, doc) ?: return
        loader.loadFile(location, fileRefParentForPanelDocument(slot, doc), null, FileLoader.PRIORITY_NORMAL, 1)
    } else if (localAttachment(slot, doc, FileLoader.MEDIA_DIR_DOCUMENT) == null) {
        loader.loadFile(doc, fileRefParentForPanelDocument(slot, doc), FileLoader.PRIORITY_NORMAL, 1)
    }
}

internal fun resolveStickerThumbFile(slot: Int, doc: TLRPC.Document): File? {
    val bestThumb = FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, 180, false, null, true)
    if (bestThumb != null && bestThumb !is TLRPC.TL_photoStrippedSize && bestThumb !is TLRPC.TL_photoPathSize) {
        localAttachment(slot, bestThumb, FileLoader.MEDIA_DIR_CACHE)?.let { return it }
    }
    doc.thumbs.orEmpty().firstNotNullOfOrNull { size ->
        if (size is TLRPC.TL_photoStrippedSize || size is TLRPC.TL_photoPathSize) null
        else localAttachment(slot, size, FileLoader.MEDIA_DIR_CACHE)
    }?.let { return it }
    // P1-7: .tgs / .webm stickers without a static PhotoSize decode their first frame (decodePanelPreview).
    return localAttachment(slot, doc, FileLoader.MEDIA_DIR_DOCUMENT)
}

private fun docToStickerChoice(slot: Int, doc: TLRPC.Document): StickerChoice {
    val alt = doc.attributes.filterIsInstance<TLRPC.TL_documentAttributeSticker>().firstOrNull()?.alt.orEmpty().ifBlank { "🎨" }
    return StickerChoice(
        id = doc.id,
        emoji = alt,
        title = FileLoader.getDocumentFileName(doc).ifBlank { "贴纸 $alt" },
        // thumbFile is resolved lazily per visible grid cell (on IO), not for every sticker of every pack.
        document = doc
    )
}

private fun resolveGifThumbFile(slot: Int, doc: TLRPC.Document): File? {
    val bestThumb = FileLoader.getClosestPhotoSizeWithSize(doc.thumbs, 240, false, null, true)
    return (if (bestThumb != null && bestThumb !is TLRPC.TL_photoStrippedSize && bestThumb !is TLRPC.TL_photoPathSize) {
        localAttachment(slot, bestThumb, FileLoader.MEDIA_DIR_CACHE)
    } else null) ?: doc.thumbs.orEmpty().firstNotNullOfOrNull { size ->
        if (size is TLRPC.TL_photoStrippedSize || size is TLRPC.TL_photoPathSize) null
        else localAttachment(slot, size, FileLoader.MEDIA_DIR_CACHE)
    } ?: localAttachment(slot, doc, FileLoader.MEDIA_DIR_DOCUMENT)
}

/** [resolveThumb] = false leaves thumbFile to the grid cell, which resolves it on IO when visible. */
private fun docToGifChoice(slot: Int, doc: TLRPC.Document, titleOverride: String = "", queryId: Long = 0L, resultId: String = "", resolveThumb: Boolean = true): GifChoice {
    val dur = doc.attributes.filterIsInstance<TLRPC.TL_documentAttributeVideo>().firstOrNull()?.duration?.toInt() ?: 0
    return GifChoice(
        id = doc.id,
        title = titleOverride.ifBlank { FileLoader.getDocumentFileName(doc) }.ifBlank { "GIF 动图" },
        durationSec = dur,
        thumbFile = if (resolveThumb) resolveGifThumbFile(slot, doc) else null,
        document = doc,
        inlineQueryId = queryId,
        inlineResultId = resultId
    )
}

/**
 * Local thumbnail of a visible panel cell: [known] if the choice already carries one, otherwise resolved
 * from [document] on IO and re-checked after downloads ([mediaRevision]). Asks [prefetch] once if missing.
 */
@Composable
internal fun rememberPanelThumb(
    known: File?,
    document: TLRPC.Document?,
    mediaRevision: Int,
    prefetch: (TLRPC.Document?) -> Unit,
    resolve: (TLRPC.Document) -> File?
): File? {
    val prefetched = remember { booleanArrayOf(false) }
    val thumb by produceState(known, known, mediaRevision) {
        if (value == null) {
            value = document?.let { doc -> withContext(Dispatchers.IO) { resolve(doc) } }
            if (value == null && !prefetched[0]) {
                prefetched[0] = true
                prefetch(document)
            }
        }
    }
    return thumb
}

/**
 * P0-2: picks a FileRefController-compatible parent for a sticker / custom emoji / GIF document so an expired
 * file_reference can be refreshed (sticker set, InputStickerSet, "gif" or "recent").
 */
internal fun fileRefParentForPanelDocument(slot: Int, doc: TLRPC.Document): Any {
    val inputSet = MessageObject.getInputStickerSet(doc)
    if (inputSet != null) {
        val loaded = runCatching {
            MediaDataController.getInstance(slot).let { md -> md.getStickerSetById(inputSet.id) ?: md.getStickerSet(inputSet, true) }
        }.getOrNull()
        return loaded ?: inputSet
    }
    return if (MessageObject.isGifDocument(doc) || MessageObject.isVideoDocument(doc)) "gif" else "recent"
}

/** Reply lookup may suspend. GIF thumbnail preparation can defer the native handoff once more. */
internal suspend fun <T> sendPanelDocument(
    kind: MediaKind, restriction: (MediaKind) -> String?,
    resolveReply: suspend () -> T, submit: suspend (T, () -> Boolean) -> Unit
) {
    val reply = resolveReply()
    currentCoroutineContext().ensureActive()
    restriction(kind)?.let { throw NotSubmitted(it) }
    submit(reply) { restriction(kind) == null }
}

/** Never announce submission on thumbnail scheduling. Revoke any callback still pending at timeout. */
internal suspend fun awaitPanelEnqueue(
    allowed: () -> Boolean,
    submit: (current: () -> Boolean, queued: (Boolean) -> Unit) -> Unit
) {
    val result = CompletableDeferred<Boolean>()
    try {
        submit({ result.isActive && allowed() }, { result.complete(it) })
        when (withTimeoutOrNull(30_000L) { result.await() }) {
            true -> Unit
            false -> throw NotSubmitted("未能加入发送队列，请核对账号、发言身份和权限。")
            null -> error("未能确认提交结果，请先核对聊天记录。")
        }
    } finally {
        result.cancel()
    }
}

internal fun nativeStickerPanelProvider(key: ChatKey, restriction: (MediaKind) -> String?): StickerPanelProvider {
    val controller = MessagesController.getInstance(key.account.slot)
    val mediaData = MediaDataController.getInstance(key.account.slot)

    fun resolveTopMsg(): MessageObject? = when {
        key.topicId == 0L -> null
        key.isCommentThread -> MessageObject(
            key.account.slot,
            buildCommentThreadRootPlaceholder(key.dialogId, key.topicId.toInt(), controller.getPeer(key.dialogId)),
            false, false
        )
        else -> controller.topicsController.findTopic(-key.dialogId, key.topicId)?.topicStartMessage?.let {
            MessageObject(key.account.slot, it, false, false).apply { isTopicMainMessage = true }
        }
    }

    suspend fun resolveReplyObject(replyId: Int): MessageObject? {
        if (replyId <= 0) return null
        val cached = try {
            loadCachedMessage(key, replyId)?.source
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
        val msg = cached ?: TLRPC.TL_message().apply {
            id = replyId
            peer_id = controller.getPeer(key.dialogId)
            dialog_id = key.dialogId
        }
        return MessageObject(key.account.slot, msg, false, false)
    }

    suspend fun sendDocument(doc: TLRPC.Document, replyId: Int, kind: MediaKind) {
        val sender = key.outgoingArguments().confirmedSenderId
        sendPanelDocument(kind, restriction, { resolveReplyObject(replyId) }) { reply, stillAllowed ->
            val top = resolveTopMsg()
            check(key.topicId == 0L || top != null) { "话题起始消息尚未缓存，请刷新话题列表后重试。" }
            awaitPanelEnqueue(stillAllowed) { current, queued ->
                val arguments = key.outgoingArguments {
                    runCatching { current() && key.outgoingArguments().confirmedSenderId == sender }.getOrDefault(false)
                }
                check(sender == arguments.confirmedSenderId) { "发言身份已变化，请重新核对。" }
                SendMessagesHelper.getInstance(key.account.slot).sendPanelDocument(
                    doc, key.dialogId, reply ?: top, top, arguments
                ) { queued(it) }
            }
        }
    }

    return StickerPanelProvider(
        accountSlot = key.account.slot,
        refreshGif = { choice ->
            val doc = choice.document
            if (doc == null || !key.account.isCurrent()) choice
            else docToGifChoice(key.account.slot, doc, choice.title, choice.inlineQueryId, choice.inlineResultId)
        },
        canSendStickers = {
            if (!permissionIdentityValid(key) || UserConfig.selectedAccount != key.account.slot) false
            else if (key.dialogId > 0) true
            else {
                val chat = controller.getChat(-key.dialogId)
                chat != null && ChatObject.canSendStickers(chat)
            }
        },
        recentEmojis = RecentEmoji::list,
        emojiPicked = RecentEmoji::picked,
        stickers = {
            if (!key.account.isCurrent()) emptyList()
            else {
                val docs = LinkedHashMap<Long, TLRPC.Document>()
                runCatching { mediaData.getRecentStickers(MediaDataController.TYPE_IMAGE) }
                    .getOrDefault(emptyList())
                    .forEach { doc -> docs[doc.id] = doc }
                runCatching { mediaData.getStickerSets(MediaDataController.TYPE_IMAGE) }
                    .getOrDefault(emptyList())
                    .forEach { set ->
                        set.documents.forEach { doc -> docs.putIfAbsent(doc.id, doc) }
                    }
                docs.values.map { doc -> docToStickerChoice(key.account.slot, doc) }
            }
        },
        stickerPacks = {
            if (!key.account.isCurrent()) emptyList()
            else buildList {
                val recentDocs = runCatching { mediaData.getRecentStickers(MediaDataController.TYPE_IMAGE) }
                    .getOrDefault(emptyList())
                if (recentDocs.isNotEmpty()) {
                    add(
                        StickerPackChoice(
                            id = -1L,
                            title = "最近",
                            stickers = recentDocs.map { docToStickerChoice(key.account.slot, it) }
                        )
                    )
                }
                runCatching { mediaData.getStickerSets(MediaDataController.TYPE_IMAGE) }
                    .getOrDefault(emptyList())
                    .forEach { set ->
                        val setMeta = set.set ?: return@forEach
                        val items = set.documents.map { docToStickerChoice(key.account.slot, it) }
                        if (items.isNotEmpty()) {
                            add(
                                StickerPackChoice(
                                    id = setMeta.id,
                                    title = setMeta.title.orEmpty().ifBlank { "贴纸包" },
                                    stickers = items
                                )
                            )
                        }
                    }
            }
        },
        sendSticker = { choice, replyId ->
            check(permissionIdentityValid(key)) { "账号或锁定状态已变化，请重新打开会话。" }
            check(UserConfig.selectedAccount == key.account.slot) { "请先在 Telegram 主界面切换到此账号，再发送贴纸。" }
            if (key.dialogId < 0) {
                val chat = controller.getChat(-key.dialogId)
                check(chat != null && ChatObject.canSendStickers(chat)) { "当前群组不允许发送贴纸。" }
            }
            val doc = choice.document ?: error("贴纸文件不可用。")
            sendDocument(doc, replyId, MediaKind.Sticker)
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
                runCatching { mediaData.getRecentGifs() }
                    .getOrDefault(emptyList())
                    .map { doc -> docToGifChoice(key.account.slot, doc, resolveThumb = false) }
            }
        },
        sendGif = { choice, replyId ->
            check(permissionIdentityValid(key)) { "账号或锁定状态已变化，请重新打开会话。" }
            check(UserConfig.selectedAccount == key.account.slot) { "请先在 Telegram 主界面切换到此账号，再发送 GIF。" }
            if (key.dialogId < 0) {
                val chat = controller.getChat(-key.dialogId)
                check(chat != null && ChatObject.canSendStickers(chat)) { "当前群组不允许发送 GIF。" }
            }
            if (choice.inlineQueryId != 0L && choice.inlineResultId.isNotBlank()) {
                check(!isSecretDialog(key.dialogId)) { "私密聊天不支持在线 GIF。" }
                val req = TLRPC.TL_messages_sendInlineBotResult().apply {
                    peer = controller.getInputPeer(key.dialogId) ?: error("会话地址尚未加载。")
                    random_id = Utilities.random.nextLong()
                    query_id = choice.inlineQueryId
                    id = choice.inlineResultId
                    // P1-7: honour draft reply + topic; General topic (1) gets no reply_to.
                    buildAssistReplyTo(replyId, key.topicId, key.isCommentThread)?.let {
                        flags = flags or 1
                        reply_to = it
                    }
                    key.outgoingIdentity()?.let {
                        flags = flags or 8192
                        send_as = it
                    }
                }
                currentCoroutineContext().ensureActive()
                restriction(MediaKind.Gif)?.let { throw NotSubmitted(it) }
                val updates = sendTimedExpressiveRpc(key.account.slot, req, "GIF 发送结果尚未确认，请先核对聊天记录。")
                    as? TLRPC.Updates ?: error("GIF 发送结果尚未确认，请先核对聊天记录。")
                if (key.account.isCurrent()) controller.processUpdates(updates, false)
            } else {
                val doc = choice.document ?: error("GIF 文件不可用。")
                sendDocument(doc, replyId, MediaKind.Gif)
            }
        },
        searchOnlineGifs = if (isSecretDialog(key.dialogId)) null else { queryText ->
            val trimmed = queryText.trim()
            if (trimmed.isEmpty() || !permissionIdentityValid(key) || UserConfig.selectedAccount != key.account.slot) {
                emptyList()
            } else {
                var botUser = controller.getUser("gif")
                if (botUser == null) {
                    val resolved = sendExpressiveRpc(
                        key.account.slot,
                        TLRPC.TL_contacts_resolveUsername().apply { username = "gif" }
                    ) as? TLRPC.TL_contacts_resolvedPeer
                    if (resolved != null) {
                        controller.putUsers(resolved.users, false)
                        controller.putChats(resolved.chats, false)
                        botUser = resolved.users.firstOrNull()
                    }
                }
                if (botUser == null) emptyList()
                else {
                    val res = sendExpressiveRpc(
                        key.account.slot,
                        TLRPC.TL_messages_getInlineBotResults().apply {
                            bot = controller.getInputUser(botUser)
                            peer = controller.getInputPeer(key.dialogId) ?: TLRPC.TL_inputPeerEmpty()
                            query = trimmed
                            offset = ""
                        }
                    ) as? TLRPC.messages_BotResults
                    val qid = res?.query_id ?: 0L
                    res?.results.orEmpty().mapNotNull { item ->
                        val doc = (item as? TLRPC.TL_botInlineMediaResult)?.document ?: item.document ?: return@mapNotNull null
                        docToGifChoice(key.account.slot, doc, item.title.orEmpty(), qid, item.id.orEmpty())
                    }
                }
            }
        },
        prefetchThumb = { doc -> doc?.let { loadPanelThumb(key.account.slot, it) } }
    )
}

@Composable
internal fun ChatEmojiStickerPanel(
    provider: StickerPanelProvider,
    onInsertEmoji: (String) -> Unit,
    onStickerSent: (String) -> Unit,
    onClose: () -> Unit,
    confirmBeforeSend: Boolean = false,
    confirmationTarget: (() -> String)? = null,
    replyToId: Int = 0
) {
    var tab by remember { mutableIntStateOf(0) } // 0 = Emoji, 1 = Stickers, 2 = GIF
    var categoryIndex by remember { mutableIntStateOf(0) }
    var selectedPackId by remember { mutableStateOf<Long?>(null) }
    var gifSearchQuery by remember { mutableStateOf("") }
    var onlineGifs by remember { mutableStateOf<List<GifChoice>>(emptyList()) }
    var onlineGifLoading by remember { mutableStateOf(false) }
    var onlineGifError by remember { mutableStateOf<String?>(null) }
    var previewSticker by remember { mutableStateOf<StickerChoice?>(null) }
    var previewGif by remember { mutableStateOf<GifChoice?>(null) }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var mediaRevision by remember { mutableIntStateOf(0) }
    // Confirmed sends outlive panel dismissal, just like a confirmed composer submission.
    val scope = submissionScope

    val slot = provider.accountSlot
    val pulse = remember(slot) { Channel<Unit>(Channel.CONFLATED) }
    LaunchedEffect(pulse) {
        for (ignored in pulse) {
            delay(100)
            mediaRevision++
        }
    }
    DisposableEffect(slot) {
        if (slot >= 0 && UserConfig.isValidAccount(slot)) {
            val nc = NotificationCenter.getInstance(slot)
            val events = intArrayOf(
                NotificationCenter.stickersDidLoad,
                NotificationCenter.recentDocumentsDidLoad,
                NotificationCenter.fileLoaded,
                NotificationCenter.fileLoadFailed
            )
            val obs = NotificationCenter.NotificationCenterDelegate { _, _, _ -> pulse.trySend(Unit) }
            events.forEach { nc.addObserver(obs, it) }
            onDispose { events.forEach { nc.removeObserver(obs, it) } }
        } else {
            onDispose {}
        }
    }

    LaunchedEffect(tab, slot) {
        if (slot >= 0 && UserConfig.isValidAccount(slot)) {
            val mdc = MediaDataController.getInstance(slot)
            if (tab == 1) {
                runCatching { mdc.checkStickers(MediaDataController.TYPE_IMAGE) }
                runCatching { mdc.loadRecents(MediaDataController.TYPE_IMAGE, false, true, false) }
            } else if (tab == 2) {
                runCatching { mdc.loadRecents(MediaDataController.TYPE_IMAGE, true, true, false) }
            }
        }
    }

    LaunchedEffect(tab, gifSearchQuery, provider.searchOnlineGifs) {
        val searchFn = provider.searchOnlineGifs
        val trimmed = gifSearchQuery.trim()
        if (tab != 2 || trimmed.isEmpty() || searchFn == null) {
            onlineGifs = emptyList()
            onlineGifLoading = false
            onlineGifError = null
            return@LaunchedEffect
        }
        delay(350)
        onlineGifLoading = true
        onlineGifError = null
        try {
            onlineGifs = searchFn(trimmed)
        } catch (c: CancellationException) {
            throw c
        } catch (err: Exception) {
            onlineGifs = emptyList()
            onlineGifError = "在线检索失败，已显示本地匹配"
        } finally {
            onlineGifLoading = false
        }
    }

    LaunchedEffect(mediaRevision) {
        if (mediaRevision > 0 && onlineGifs.isNotEmpty()) {
            onlineGifs = withContext(Dispatchers.IO) { onlineGifs.map(provider.refreshGif) }
        }
    }

    // Read when their page is opened, not while it is on the screen: there, an emoji that is about to be tapped again stays in its place.
    val recent = remember(provider, tab, categoryIndex) { if (tab == 0 && categoryIndex == 0) provider.recentEmojis() else emptyList() }
    val packs = remember(provider, tab, mediaRevision) {
        if (tab == 1) provider.stickerPacks() else emptyList()
    }
    val stickers = remember(provider, tab, mediaRevision, packs, selectedPackId) {
        if (tab != 1) emptyList()
        else if (packs.isNotEmpty()) {
            val targetPack = packs.firstOrNull { it.id == selectedPackId } ?: packs.first()
            targetPack.stickers
        } else {
            provider.stickers()
        }
    }
    val activePackId = packs.firstOrNull { it.id == selectedPackId }?.id ?: packs.firstOrNull()?.id
    val canStickers = remember(provider, tab, mediaRevision) { provider.canSendStickers() }
    val localGifs = remember(provider, tab, mediaRevision) { if (tab == 2) provider.gifs() else emptyList() }
    val filteredLocalGifs = remember(localGifs, gifSearchQuery) { filterLocalGifs(localGifs, gifSearchQuery) }
    val displayGifs = remember(filteredLocalGifs, onlineGifs, gifSearchQuery) {
        if (gifSearchQuery.trim().isEmpty()) localGifs
        else (onlineGifs + filteredLocalGifs).distinctBy { it.id to it.inlineResultId }
    }
    val canGifs = remember(provider, tab, mediaRevision) { provider.canSendGifs() }

    fun handleStickerTap(chosen: StickerChoice) {
        if (confirmBeforeSend) {
            previewSticker = chosen
        } else if (!sending) {
            sending = true
            error = null
            scope.launch {
                try {
                    provider.sendSticker(chosen, replyToId)
                    onStickerSent("已提交贴纸 ${chosen.emoji}")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "贴纸发送失败，请重试。"
                } finally {
                    sending = false
                }
            }
        }
    }

    fun handleGifTap(chosen: GifChoice) {
        if (confirmBeforeSend) {
            previewGif = chosen
        } else if (!sending) {
            sending = true
            error = null
            scope.launch {
                try {
                    provider.sendGif(chosen, replyToId)
                    onStickerSent("已提交 GIF 动图，请在聊天记录中核对。")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "GIF 发送失败，请重试。"
                } finally {
                    sending = false
                }
            }
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth().height(310.dp)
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
                                .clickable { onInsertEmoji(emoji); provider.emojiPicked(emoji) },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(emoji, style = MaterialTheme.typography.titleLarge)
                        }
                    }
                }
            } else if (tab == 1) {
                if (packs.size > 1) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        packs.forEach { pack ->
                            FilterChip(
                                selected = pack.id == activePackId,
                                onClick = { selectedPackId = pack.id },
                                label = { Text("${pack.title} · ${pack.stickers.size}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                shape = RoundedCornerShape(12.dp)
                            )
                        }
                    }
                }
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
                            val thumbFile = rememberPanelThumb(sticker.thumbFile, sticker.document, mediaRevision, provider.prefetchThumb) {
                                resolveStickerThumbFile(slot, it)
                            }
                            val bitmap by produceState<android.graphics.Bitmap?>(null, thumbFile) {
                                value = thumbFile?.let { file ->
                                    runCatching { ExpressiveBitmapCache.getOrDecode(file, 160, decoder = ::decodePanelPreview)?.asAndroidBitmap() }.getOrNull()
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.size(64.dp).clickable(enabled = !sending) { handleStickerTap(sticker) }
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
                if (canGifs) {
                    OutlinedTextField(
                        value = gifSearchQuery,
                        onValueChange = { gifSearchQuery = it.take(64) },
                        placeholder = { Text(if (provider.searchOnlineGifs == null) "搜索本机动图…" else "搜索动图（@gif）…") },
                        singleLine = true,
                        shape = RoundedCornerShape(18.dp),
                        trailingIcon = if (gifSearchQuery.isNotEmpty()) ({
                            IconButton(onClick = { gifSearchQuery = "" }) {
                                Icon(ExpressiveIcons.Close, contentDescription = "清除 GIF 搜索", modifier = Modifier.size(16.dp))
                            }
                        }) else null,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (!canGifs) {
                    Text(
                        "当前会话不支持或无权限发送 GIF。",
                        Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (onlineGifLoading && displayGifs.isEmpty()) {
                    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text("正在搜索 @gif 动图…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else if (displayGifs.isEmpty()) {
                    Text(
                        onlineGifError ?: if (gifSearchQuery.isBlank() && provider.searchOnlineGifs != null) "本机尚无最近 GIF，输入关键词可搜索在线动图。" else "没有找到匹配的 GIF。",
                        Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    onlineGifError?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 96.dp),
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(displayGifs, key = { "${it.id}:${it.inlineResultId}" }) { gif ->
                            val thumbFile = rememberPanelThumb(gif.thumbFile, gif.document, mediaRevision, provider.prefetchThumb) {
                                resolveGifThumbFile(slot, it)
                            }
                            val bitmap by produceState<android.graphics.Bitmap?>(null, thumbFile) {
                                value = thumbFile?.let { file ->
                                    runCatching { ExpressiveBitmapCache.getOrDecode(file, 220, decoder = ::decodePanelPreview)?.asAndroidBitmap() }.getOrNull()
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.height(84.dp).fillMaxWidth().clickable(enabled = !sending) { handleGifTap(gif) }
                            ) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    if (bitmap != null) {
                                        Image(
                                            bitmap!!.asImageBitmap(),
                                            contentDescription = gif.title,
                                            modifier = Modifier.fillMaxSize(),
                                            contentScale = ContentScale.Crop
                                        )
                                    } else {
                                        Text(
                                            gif.title,
                                            modifier = Modifier.padding(horizontal = 6.dp),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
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
        val destination = remember(chosen) { confirmationTarget?.invoke() }
        AlertDialog(
            onDismissRequest = { if (!sending) previewSticker = null },
            shape = RoundedCornerShape(26.dp),
            title = { Text("发送贴纸 ${chosen.emoji}") },
            text = {
                Column {
                    destination?.let { Text(it) }
                    Text("确认发送贴纸「${chosen.title}」到当前会话？", maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            },
            confirmButton = {
                Button(
                    enabled = !sending,
                    onClick = {
                        sending = true; error = null
                        scope.launch {
                            try {
                                check(destination == confirmationTarget?.invoke()) { "发言身份已变化，请重新核对。" }
                                provider.sendSticker(chosen, replyToId)
                                sending = false
                                previewSticker = null
                                onStickerSent("已提交贴纸 ${chosen.emoji}")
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
                TextButton(enabled = !sending, onClick = { previewSticker = null }) { Text(Ex.cancel) }
            }
        )
    }

    previewGif?.let { chosen ->
        val destination = remember(chosen) { confirmationTarget?.invoke() }
        AlertDialog(
            onDismissRequest = { if (!sending) previewGif = null },
            shape = RoundedCornerShape(26.dp),
            title = { Text("发送 GIF 动图") },
            text = {
                Column {
                    destination?.let { Text(it) }
                    Text("确认发送「${chosen.title}」到当前会话？", maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            },
            confirmButton = {
                Button(
                    enabled = !sending,
                    onClick = {
                        sending = true; error = null
                        scope.launch {
                            try {
                                check(destination == confirmationTarget?.invoke()) { "发言身份已变化，请重新核对。" }
                                provider.sendGif(chosen, replyToId)
                                sending = false
                                previewGif = null
                                onStickerSent("已提交 GIF 动图，请在聊天记录中核对。")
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
                TextButton(enabled = !sending, onClick = { previewGif = null }) { Text(Ex.cancel) }
            }
        )
    }
}
