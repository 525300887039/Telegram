package org.telegram.ui.expressive

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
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
    val sendSticker: suspend (StickerChoice, Int) -> Unit = { _, _ -> error(ExMedia.sendingStickersIsnTSupportedHere) },
    val canSendGifs: () -> Boolean = { false },
    val gifs: () -> List<GifChoice> = { emptyList() },
    val sendGif: suspend (GifChoice, Int) -> Unit = { _, _ -> error(ExMedia.sendingGifsIsnTSupportedHere) },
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
    fun inColour(emoji: String): String = if (emoji.any { it.code == 0xFE0F }) emoji else Emoji.fixEmoji(emoji)
}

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
        title = FileLoader.getDocumentFileName(doc).ifBlank { ExMedia.sticker2(alt) },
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
        title = titleOverride.ifBlank { FileLoader.getDocumentFileName(doc) }.ifBlank { ExChat.gif },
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
            false -> throw NotSubmitted(ExMedia.couldnTQueueForSendingCheck)
            null -> error(ExMedia.couldnTConfirmSubmissionPleaseCheck)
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
            check(key.topicId == 0L || top != null) { ExMedia.topicStarterMessageIsnTCached }
            awaitPanelEnqueue(stillAllowed) { current, queued ->
                val arguments = key.outgoingArguments {
                    runCatching { current() && key.outgoingArguments().confirmedSenderId == sender }.getOrDefault(false)
                }
                check(sender == arguments.confirmedSenderId) { ExMedia.sendAsIdentityChangedPleaseCheck }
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
            if (!key.account.isActive()) false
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
                            title = ExMedia.recent,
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
                                    title = setMeta.title.orEmpty().ifBlank { ExMedia.stickerPack },
                                    stickers = items
                                )
                            )
                        }
                    }
            }
        },
        sendSticker = { choice, replyId ->
            check(permissionIdentityValid(key)) { ExChat.accountOrLockStateChangedPlease }
            check(UserConfig.selectedAccount == key.account.slot) { ExMedia.switchToThisAccountInTelegram2 }
            if (key.dialogId < 0) {
                val chat = controller.getChat(-key.dialogId)
                check(chat != null && ChatObject.canSendStickers(chat)) { ExMedia.thisGroupDoesnTAllowSending2 }
            }
            val doc = choice.document ?: error(ExMedia.stickerFileIsUnavailable)
            sendDocument(doc, replyId, MediaKind.Sticker)
        },
        canSendGifs = {
            if (!key.account.isActive()) false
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
            check(permissionIdentityValid(key)) { ExChat.accountOrLockStateChangedPlease }
            check(UserConfig.selectedAccount == key.account.slot) { ExMedia.switchToThisAccountInTelegram }
            if (key.dialogId < 0) {
                val chat = controller.getChat(-key.dialogId)
                check(chat != null && ChatObject.canSendStickers(chat)) { ExMedia.thisGroupDoesnTAllowSending }
            }
            if (choice.inlineQueryId != 0L && choice.inlineResultId.isNotBlank()) {
                check(!isSecretDialog(key.dialogId)) { ExMedia.secretChatsDonTSupportOnline }
                val req = TLRPC.TL_messages_sendInlineBotResult().apply {
                    peer = controller.getInputPeer(key.dialogId) ?: error(ExChat.chatPeerIsNotLoadedYet)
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
                val updates = sendTimedExpressiveRpc(key.account.slot, req, ExMedia.gifSendStatusIsUnconfirmedPlease)
                    as? TLRPC.Updates ?: error(ExMedia.gifSendStatusIsUnconfirmedPlease)
                if (key.account.isCurrent()) controller.processUpdates(updates, false)
            } else {
                val doc = choice.document ?: error(ExMedia.gifFileIsUnavailable)
                sendDocument(doc, replyId, MediaKind.Gif)
            }
        },
        searchOnlineGifs = if (isSecretDialog(key.dialogId)) null else { queryText ->
            val trimmed = queryText.trim()
            if (trimmed.isEmpty() || !key.account.isActive()) {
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

private enum class PanelPage(val label: String) { Emoji(ExMedia.emoji), Stickers(ExMedia.sticker), Gifs("GIF") }

/** What a tap in the panel sends. */
private class PanelSending(val name: String, val failure: String, val send: suspend () -> Unit)

/** Emoji, stickers and GIFs. A single row leads to each of them, and on to every kind and every pack. */
@Composable
internal fun ChatEmojiStickerPanel(
    provider: StickerPanelProvider,
    onInsertEmoji: (String) -> Unit,
    onDelete: () -> Unit,
    onSent: () -> Unit,
    confirmBeforeSend: Boolean = false,
    confirmationTarget: (() -> String)? = null,
    replyToId: Int = 0
) {
    var page by remember { mutableStateOf(PanelPage.Emoji) }
    var asked by remember { mutableStateOf<PanelSending?>(null) }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val revision = rememberPanelRevision(provider.accountSlot, page)
    fun send(item: PanelSending, destination: String?) {
        if (sending) return
        sending = true
        error = null
        // Outlives the panel, just like a submission of the composer.
        submissionScope.launch {
            try {
                check(destination == confirmationTarget?.invoke()) { ExMedia.sendAsIdentityChangedPleaseCheck }
                item.send()
                onSent()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failureText(failure, item.failure)
            } finally {
                sending = false
                asked = null
            }
        }
    }
    fun tapped(item: PanelSending) { if (confirmBeforeSend) asked = item else send(item, confirmationTarget?.invoke()) }

    val insert by rememberUpdatedState(onInsertEmoji)
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    var recent by remember(provider) { mutableStateOf(provider.recentEmojis()) }
    val catalog by produceState(EmojiCatalog.sections) { value = EmojiCatalog.load() }
    val kinds = remember(recent, catalog) { listOf(EmojiSection(ExMedia.recent, "", recent)) + catalog }
    val starts = remember(kinds) { kinds.runningFold(0) { at, kind -> at + 1 + kind.emoji.size } }
    val shown by remember(starts) { derivedStateOf { starts.indexOfLast { it <= grid.firstVisibleItemIndex }.coerceIn(0, kinds.lastIndex) } }
    // An emoji that is about to be tapped again stays in its place: the list of the last ones only changes while it is out of sight.
    var picks by remember { mutableIntStateOf(0) }
    LaunchedEffect(page, shown == 0, picks) { if (page != PanelPage.Emoji || shown != 0) recent = provider.recentEmojis() }

    var packId by remember { mutableStateOf<Long?>(null) }
    val packs = remember(provider, page, revision) { if (page == PanelPage.Stickers) provider.stickerPacks() else emptyList() }
    val pack = packs.firstOrNull { it.id == packId } ?: packs.firstOrNull()
    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().panelHeight(typing = page == PanelPage.Gifs && searching)
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), Arrangement.spacedBy(2.dp), Alignment.CenterVertically) {
                PanelPage.entries.forEach { PanelTab(page == it, { page = it; error = null }) { Text(it.label, style = MaterialTheme.typography.labelLarge) } }
                VerticalDivider(Modifier.padding(horizontal = 4.dp).height(20.dp))
                Box(Modifier.weight(1f)) {
                    when (page) {
                        PanelPage.Emoji -> KindRow(kinds, shown) { scope.launch { grid.scrollToItem(starts[it]) } }
                        PanelPage.Stickers -> if (packs.size > 1) LazyRow {
                            items(packs, key = { it.id }) { set ->
                                PanelTab(set.id == pack?.id, { packId = set.id }) {
                                    Text(set.title, Modifier.widthIn(max = 140.dp), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                        PanelPage.Gifs -> SearchField(
                            query, { query = it.take(64) }, Modifier.padding(vertical = 4.dp).onFocusChanged { searching = it.hasFocus }, hint = ExMedia.searchGifs
                        )
                    }
                }
                if (page == PanelPage.Emoji) DeleteKey(onDelete)
            }
            error?.let { ChatNote(it, failed = true) { error = null } }
            when (page) {
                PanelPage.Emoji -> EmojiGrid(kinds, grid) { insert(it); provider.emojiPicked(it); picks++ }
                PanelPage.Stickers -> StickerPage(provider, pack, revision, enabled = !sending) { sticker ->
                    tapped(PanelSending(ExMedia.sticker2(sticker.emoji), ExMedia.stickerNotSent) { provider.sendSticker(sticker, replyToId) })
                }
                PanelPage.Gifs -> GifPage(provider, query, revision, enabled = !sending) { gif ->
                    tapped(PanelSending(ExMedia.gif, ExMedia.gifNotSent) { provider.sendGif(gif, replyToId) })
                }
            }
        }
    }
    asked?.let { item ->
        val destination = remember(item) { confirmationTarget?.invoke() }
        AskDialog(
            ExMedia.send(item.name), Ex.send, onAction = { send(item, destination) }, onDismiss = { if (!sending) asked = null }, enabled = !sending,
            content = destination?.let { { Text(it) } }
        )
    }
}

/** Goes up when a sticker, a GIF or a picture of one was loaded. Has the core load the lists of [page]. */
@Composable
private fun rememberPanelRevision(slot: Int, page: PanelPage): Int {
    var revision by remember(slot) { mutableIntStateOf(0) }
    val known = slot >= 0 && UserConfig.isValidAccount(slot)
    val pulse = remember(slot) { Channel<Unit>(Channel.CONFLATED) }
    LaunchedEffect(pulse) {
        for (ignored in pulse) {
            delay(100)
            revision++
        }
    }
    if (known) DisposableEffect(slot) {
        val center = NotificationCenter.getInstance(slot)
        val events = intArrayOf(
            NotificationCenter.stickersDidLoad, NotificationCenter.recentDocumentsDidLoad, NotificationCenter.fileLoaded, NotificationCenter.fileLoadFailed
        )
        val observer = NotificationCenter.NotificationCenterDelegate { _, _, _ -> pulse.trySend(Unit) }
        events.forEach { center.addObserver(observer, it) }
        onDispose { events.forEach { center.removeObserver(observer, it) } }
    }
    LaunchedEffect(page, slot) {
        if (!known || page == PanelPage.Emoji) return@LaunchedEffect
        val media = MediaDataController.getInstance(slot)
        if (page == PanelPage.Stickers) runCatching { media.checkStickers(MediaDataController.TYPE_IMAGE) }
        runCatching { media.loadRecents(MediaDataController.TYPE_IMAGE, page == PanelPage.Gifs, true, false) }
    }
    return revision
}

/** One of the places that the row above the panel leads to. */
@Composable
private fun PanelTab(chosen: Boolean, onChoose: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) = Box(
    modifier.padding(vertical = 4.dp).clip(RoundedCornerShape(12.dp))
        .background(if (chosen) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
        .selectable(chosen, role = Role.Tab, onClick = onChoose).defaultMinSize(minWidth = 38.dp, minHeight = 40.dp).padding(horizontal = 8.dp),
    Alignment.Center
) { content() }

@Composable
private fun KindRow(kinds: List<EmojiSection>, chosen: Int, onChoose: (Int) -> Unit) {
    val row = rememberLazyListState()
    LaunchedEffect(chosen) { row.animateScrollToItem((chosen - 1).coerceAtLeast(0)) }
    LazyRow(state = row) {
        itemsIndexed(kinds, key = { _, kind -> kind.name }) { index, kind ->
            PanelTab(index == chosen, { onChoose(index) }, Modifier.semantics { contentDescription = kind.name }) {
                if (kind.sign.isEmpty()) Icon(ExpressiveIcons.Clock, contentDescription = null, Modifier.size(20.dp))
                else Text(kind.sign, style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

/** Takes away one character, and goes on for as long as it is held down. */
@Composable
private fun DeleteKey(onDelete: () -> Unit) {
    val delete by rememberUpdatedState(onDelete)
    val scope = rememberCoroutineScope()
    Box(
        Modifier.size(44.dp).semantics {
            contentDescription = ExMedia.backspace
            role = Role.Button
            onClick { delete(); true }
        }.pointerInput(Unit) {
            detectTapGestures(onPress = {
                delete()
                val held = scope.launch { delay(400); while (true) { delete(); delay(60) } }
                tryAwaitRelease()
                held.cancel()
            })
        },
        Alignment.Center
    ) { Icon(BackspaceIcon, contentDescription = null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
}

@Composable
private fun EmojiGrid(kinds: List<EmojiSection>, grid: LazyGridState, onPick: (String) -> Unit) {
    // The cells do not grow with the letters of the system.
    val size = with(LocalDensity.current) { 27.dp.toSp() }
    LazyVerticalGrid(GridCells.Adaptive(44.dp), Modifier.fillMaxSize(), grid, PaddingValues(horizontal = 6.dp)) {
        kinds.forEach { kind ->
            item(key = kind.name, span = { GridItemSpan(maxLineSpan) }, contentType = "name") {
                Text(
                    kind.name, Modifier.padding(start = 10.dp, top = 6.dp, bottom = 2.dp),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            items(kind.emoji, key = { "${kind.name} ${it}" }, contentType = { "emoji" }) { emoji ->
                Box(Modifier.height(44.dp).clip(RoundedCornerShape(12.dp)).clickable { onPick(emoji) }, Alignment.Center) { Text(emoji, fontSize = size) }
            }
        }
    }
}

/** The picture of a sticker or a GIF, as far as it was loaded. */
@Composable
private fun rememberPanelPicture(file: File?, size: Int): ImageBitmap? = produceState<ImageBitmap?>(null, file) {
    value = file?.let { runCatching { ExpressiveBitmapCache.getOrDecode(it, size, decoder = ::decodePanelPreview) }.getOrNull() }
}.value

@Composable
private fun StickerPage(provider: StickerPanelProvider, pack: StickerPackChoice?, revision: Int, enabled: Boolean, onPick: (StickerChoice) -> Unit) {
    val allowed = remember(provider, revision) { provider.canSendStickers() }
    val stickers = remember(provider, revision, pack) { pack?.stickers ?: provider.stickers() }
    if (!allowed) PageNote(ExMedia.thisChatDoesnTAllowStickers)
    else if (stickers.isEmpty()) PageNote(ExMedia.noStickersYet)
    else LazyVerticalGrid(
        GridCells.Adaptive(64.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        items(stickers, key = { it.id }) { sticker ->
            val file = rememberPanelThumb(sticker.thumbFile, sticker.document, revision, provider.prefetchThumb) { resolveStickerThumbFile(provider.accountSlot, it) }
            val picture = rememberPanelPicture(file, 160)
            Box(Modifier.size(64.dp).clip(RoundedCornerShape(14.dp)).clickable(enabled = enabled) { onPick(sticker) }, Alignment.Center) {
                if (picture != null) Image(picture, contentDescription = sticker.title, Modifier.size(56.dp), contentScale = ContentScale.Fit)
                else Text(sticker.emoji, style = MaterialTheme.typography.headlineSmall)
            }
        }
    }
}

/** The GIFs that were used last, or what was found for [query], first of all by the server. */
@Composable
private fun GifPage(provider: StickerPanelProvider, query: String, revision: Int, enabled: Boolean, onPick: (GifChoice) -> Unit) {
    var online by remember { mutableStateOf<List<GifChoice>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    val words = query.trim()
    LaunchedEffect(words, provider.searchOnlineGifs, attempt) {
        failed = false
        val search = provider.searchOnlineGifs
        if (words.isEmpty() || search == null) {
            online = emptyList()
            return@LaunchedEffect
        }
        delay(350)
        loading = true
        try {
            online = search(words)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            online = emptyList()
            failed = true
        } finally {
            loading = false
        }
    }
    LaunchedEffect(revision) {
        if (revision > 0 && online.isNotEmpty()) online = withContext(Dispatchers.IO) { online.map(provider.refreshGif) }
    }
    val allowed = remember(provider, revision) { provider.canSendGifs() }
    val used = remember(provider, revision) { provider.gifs() }
    val gifs = remember(used, online, words) {
        if (words.isEmpty()) used else (online + filterLocalGifs(used, words)).distinctBy { it.id to it.inlineResultId }
    }
    when {
        !allowed -> PageNote(ExMedia.thisChatDoesnTAllowGifs)
        gifs.isNotEmpty() -> LazyVerticalGrid(
            GridCells.Adaptive(96.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(gifs, key = { "${it.id}:${it.inlineResultId}" }) { gif -> GifTile(provider, gif, revision, enabled) { onPick(gif) } }
        }
        loading -> PageLoading()
        failed -> PageNote(ExMedia.noResultsCheckYourConnection, onRetry = { attempt++ })
        else -> PageNote(if (words.isEmpty() && provider.searchOnlineGifs != null) ExMedia.enterKeywordsToSearchGifs else ExMedia.noGifsFound)
    }
}

@Composable
private fun GifTile(provider: StickerPanelProvider, gif: GifChoice, revision: Int, enabled: Boolean, onPick: () -> Unit) {
    val file = rememberPanelThumb(gif.thumbFile, gif.document, revision, provider.prefetchThumb) { resolveGifThumbFile(provider.accountSlot, it) }
    val picture = rememberPanelPicture(file, 220)
    Box(
        Modifier.height(84.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerLow)
            .clickable(enabled = enabled, onClick = onPick),
        Alignment.Center
    ) {
        if (picture != null) Image(picture, contentDescription = gif.title, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(
            gif.title, Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis
        )
        Text(
            formatGifDuration(gif.durationSec),
            Modifier.align(Alignment.BottomStart).padding(6.dp).background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.88f), RoundedCornerShape(8.dp))
                .padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall
        )
    }
}
