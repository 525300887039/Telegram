package org.telegram.ui.expressive

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.Vector
import java.io.File

/** Stands for a custom emoji in plain text, and until its document is known. */
internal const val CUSTOM_EMOJI_FALLBACK = "✨"

private const val PICTURE_PX = 72

/**
 * The documents behind custom emoji of one account: looked up once, in the local database and then on the server.
 * Main thread only.
 */
internal class CustomEmojiDocuments private constructor(private val account: DialogAccount) {
    private val documents = mutableStateMapOf<Long, TLRPC.Document>()
    private val requested = HashSet<Long>()
    private val batch = ArrayList<Long>()

    /** Where each picture was found, so that one scrolled back into view is there in the first frame. */
    val pictureFiles = HashMap<Long, File>()

    operator fun get(id: Long): TLRPC.Document? = documents[id]

    /** Ids requested in the same frame share one lookup. */
    fun request(id: Long) {
        if (!requested.add(id)) return
        batch.add(id)
        if (batch.size > 1) return
        AndroidUtilities.runOnUIThread {
            val ids = batch.toList()
            batch.clear()
            readDatabase(ids)
        }
    }

    private fun readDatabase(ids: List<Long>) {
        val storage = MessagesStorage.getInstance(account.slot)
        storage.storageQueue.postRunnable {
            val found = ArrayList<TLRPC.Document>()
            runCatching { storage.getAnimatedEmoji(ids.joinToString(","), found) }.onFailure { FileLog.e(it) }
            AndroidUtilities.runOnUIThread {
                found.forEach { documents[it.id] = it }
                (ids - found.map { it.id }.toSet()).chunked(100).forEach(::fetch)
            }
        }
    }

    private fun fetch(ids: List<Long>) {
        if (!account.isCurrent()) return
        val request = TLRPC.TL_messages_getCustomEmojiDocuments().apply { document_id.addAll(ids) }
        ConnectionsManager.getInstance(account.slot).sendRequest(request) { response, _ ->
            val found = (response as? Vector<*>)?.objects.orEmpty().filterIsInstance<TLRPC.TL_document>()
            AndroidUtilities.runOnUIThread {
                if (!account.isCurrent()) return@runOnUIThread
                if (response == null) requested.removeAll(ids.toSet()) // Asked again the next time one is shown.
                found.forEach { documents[it.id] = it }
                store(account.slot, found)
            }
        }
    }

    companion object {
        private val accounts = HashMap<String, CustomEmojiDocuments>()

        fun of(account: DialogAccount): CustomEmojiDocuments = accounts.getOrPut(account.key) { CustomEmojiDocuments(account) }

        /** For when the cache was cleared, and the pictures with it. */
        fun forgetPictures() = accounts.values.forEach { it.pictureFiles.clear() }

        fun store(slot: Int, found: List<TLRPC.Document>) {
            val storage = MessagesStorage.getInstance(slot)
            storage.storageQueue.postRunnable {
                runCatching {
                    val statement = storage.database.executeFast("REPLACE INTO animated_emoji VALUES(?, ?)")
                    try {
                        found.forEach {
                            statement.requery()
                            statement.bindLong(1, it.id)
                            statement.bindTlObject(2, it)
                            statement.step()
                        }
                    } finally { statement.dispose() }
                }.onFailure { FileLog.e(it) }
            }
        }
    }
}

/** What to draw for a custom emoji: its picture once that is on the device, until then the emoji it stands for. */
private class CustomEmojiLook(val alt: String, val picture: ImageBitmap? = null, val takesTextColor: Boolean = false)

@Composable
private fun rememberCustomEmojiLook(account: DialogAccount, id: Long): CustomEmojiLook {
    val documents = CustomEmojiDocuments.of(account)
    LaunchedEffect(documents, id) { documents.request(id) }
    val document = documents[id] ?: return CustomEmojiLook(CUSTOM_EMOJI_FALLBACK)
    val fileName = remember(document) { panelThumbSource(document)?.let { FileLoader.getAttachFileName(it) } }
    val arrivals = rememberNotificationRevision(account.slot, NotificationCenter.fileLoaded) { _, args -> args.firstOrNull() == fileName }
    val file = rememberPanelThumb(documents.pictureFiles[id], document, arrivals, { loadPanelThumb(account.slot, document) }) {
        resolveStickerThumbFile(account.slot, it)
    }
    val picture by produceState(ExpressiveBitmapCache.getCached(file?.absolutePath, PICTURE_PX), file) {
        if (file == null || value != null) return@produceState
        value = ExpressiveBitmapCache.getOrDecode(file, PICTURE_PX, decoder = ::decodePanelPreview)
        if (value != null) documents.pictureFiles[id] = file else documents.pictureFiles.remove(id)
    }
    return CustomEmojiLook(
        MessageObject.findAnimatedEmojiEmoticon(document, CUSTOM_EMOJI_FALLBACK).orEmpty().ifBlank { CUSTOM_EMOJI_FALLBACK },
        picture,
        MessageObject.isTextColorEmoji(document)
    )
}

/** Pictures that the app brings along, for emoji that the fonts of an older device lack. Main thread only. */
private object EmojiPictures {
    private val paint = Paint()
    private val inFonts = HashMap<String, Boolean>()
    private val drawn = HashMap<String, ImageBitmap>()

    fun needed(emoji: String): Boolean = !inFonts.getOrPut(emoji) { paint.hasGlyph(emoji) }

    /** Null until its picture is unpacked, after which emojiLoaded is posted. */
    fun get(emoji: String): ImageBitmap? = drawn[emoji] ?: (Emoji.getEmojiBigDrawable(emoji) as? Emoji.EmojiDrawable)?.let { source ->
        if (!source.isLoaded) { source.preload(); return null }
        val bitmap = Bitmap.createBitmap(PICTURE_PX, PICTURE_PX, Bitmap.Config.ARGB_8888)
        source.fullSize = false
        source.setBounds(0, 0, PICTURE_PX, PICTURE_PX)
        source.draw(Canvas(bitmap))
        bitmap.asImageBitmap().also { drawn[emoji] = it }
    }
}

@Composable
private fun rememberEmojiPicture(emoji: String): ImageBitmap? {
    if (!remember(emoji) { EmojiPictures.needed(emoji) }) return null
    var picture by remember(emoji) { mutableStateOf(EmojiPictures.get(emoji)) }
    if (picture == null) DisposableEffect(emoji) {
        val center = NotificationCenter.getGlobalInstance()
        val observer = NotificationCenter.NotificationCenterDelegate { _, _, _ -> picture = EmojiPictures.get(emoji) }
        center.addObserver(observer, NotificationCenter.emojiLoaded)
        onDispose { center.removeObserver(observer, NotificationCenter.emojiLoaded) }
    }
    return picture
}

/** Reactions on one line, each with its label, such as "👍 12  ❤ 3"; custom emoji are drawn in place. */
@Composable
internal fun ReactionText(
    account: DialogAccount,
    reactions: List<Pair<ReactionOption, String>>,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = LocalContentColor.current,
    fontWeight: FontWeight? = null
) {
    val looks = reactions.map { (reaction, _) ->
        key(reaction) {
            if (reaction.isCustom) rememberCustomEmojiLook(account, reaction.documentId)
            else CustomEmojiLook(reaction.label, rememberEmojiPicture(reaction.label))
        }
    }
    val pictures = HashMap<String, InlineTextContent>()
    val text = buildAnnotatedString {
        reactions.forEachIndexed { index, (reaction, label) ->
            if (index > 0) append("  ")
            val look = looks[index]
            if (look.picture != null) {
                val inlineId = reaction.toString()
                appendInlineContent(inlineId, look.alt)
                pictures[inlineId] = InlineTextContent(Placeholder(1.25.em, 1.25.em, PlaceholderVerticalAlign.TextCenter)) {
                    Image(look.picture, null, Modifier.fillMaxSize(), colorFilter = if (look.takesTextColor) ColorFilter.tint(color) else null)
                }
            } else append(look.alt)
            if (label.isNotEmpty()) append(" ${label}")
        }
    }
    Text(text, modifier, color, fontWeight = fontWeight, inlineContent = pictures, style = style)
}
