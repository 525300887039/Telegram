package org.telegram.ui.expressive

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import java.io.File
import java.net.URI
import java.util.Locale

internal sealed interface MessageEntityClick {
    data class Url(val url: String) : MessageEntityClick
    data class Username(val username: String) : MessageEntityClick
    data class Hashtag(val tag: String) : MessageEntityClick
    data class BotCommand(val command: String) : MessageEntityClick
    data class Email(val address: String) : MessageEntityClick
    data class Phone(val number: String) : MessageEntityClick
    data class MentionUser(val userId: Long) : MessageEntityClick
    data class CopyCode(val code: String) : MessageEntityClick
}

private val ALLOWED_LINK_SCHEMES = setOf("http", "https", "tg", "tonsite")

/**
 * P1-5: normalises a URL entity — adds https:// to bare links, accepts tg://, percent-encodes spaces and
 * non-ASCII characters (Chinese paths) — and returns null for anything that is not a safe link.
 */
internal fun normalizeEntityUrl(raw: String): String? {
    var url = raw.trim()
    if (url.isEmpty()) return null
    val schemeEnd = url.indexOf("://")
    val hasScheme = schemeEnd > 0 && url.substring(0, schemeEnd).all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }
    if (!hasScheme && !url.startsWith("tg:", ignoreCase = true)) url = "https://${url}"
    val encoded = buildString {
        for (ch in url) {
            when {
                ch == ' ' -> append("%20")
                ch.code > 127 -> ch.toString().toByteArray(Charsets.UTF_8).forEach { b -> append('%').append(String.format(Locale.ROOT, "%02X", b.toInt() and 0xFF)) }
                else -> append(ch)
            }
        }
    }
    val uri = runCatching { URI(encoded) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
    if (scheme !in ALLOWED_LINK_SCHEMES) return null
    if ((scheme == "http" || scheme == "https") && uri.host.isNullOrBlank()) return null
    return encoded
}

@Immutable
internal data class CachedPollOption(
    val text: String,
    val optionBytes: ByteArray,
    val voters: Int,
    val chosen: Boolean,
    val correct: Boolean
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CachedPollOption) return false
        return text == other.text &&
            optionBytes.contentEquals(other.optionBytes) &&
            voters == other.voters &&
            chosen == other.chosen &&
            correct == other.correct
    }

    override fun hashCode(): Int {
        var result = text.hashCode()
        result = 31 * result + optionBytes.contentHashCode()
        result = 31 * result + voters
        result = 31 * result + chosen.hashCode()
        result = 31 * result + correct.hashCode()
        return result
    }
}

@Immutable
internal data class CachedPoll(
    val question: String,
    val isQuiz: Boolean,
    val closed: Boolean,
    val multipleChoice: Boolean,
    val revotingDisabled: Boolean,
    val totalVoters: Int,
    val options: List<CachedPollOption>,
    val solution: String = ""
) {
    val hasVoted: Boolean get() = options.any { it.chosen }
}

/** P1-6: pure poll interaction state machine (unit-tested). */
internal data class PollInteraction(
    /** Options can be tapped / toggled. */
    val canSelect: Boolean,
    /** Multiple-choice: options toggle locally and a "submit" button sends them together. */
    val needsSubmit: Boolean,
    /** "撤回投票" button visible (sends empty options). */
    val canRetract: Boolean,
    /** Percentages, correct answers and solution are visible. */
    val showResults: Boolean
)

internal fun pollInteraction(poll: CachedPoll, canAct: Boolean): PollInteraction {
    val voted = poll.hasVoted
    val showResults = voted || poll.closed
    val canSelect = canAct && !poll.closed && !voted
    val canRetract = canAct && !poll.closed && voted && !poll.isQuiz && !poll.revotingDisabled
    return PollInteraction(
        canSelect = canSelect,
        needsSubmit = canSelect && poll.multipleChoice && !poll.isQuiz,
        canRetract = canRetract,
        showResults = showResults
    )
}

/** Validates the option set about to be sent; empty = retract. Returns an error message or null. */
internal fun validatePollVote(poll: CachedPoll, selected: List<ByteArray>): String? {
    if (poll.closed) return ExChat.thisPollIsClosed
    if (selected.isEmpty()) {
        return when {
            !poll.hasVoted -> ExChat.youHavenTVotedYet
            poll.isQuiz -> ExChat.quizVotesCannotBeRetracted
            poll.revotingDisabled -> ExChat.thisPollDoesnTAllowChanging
            else -> null
        }
    }
    if (poll.hasVoted && (poll.isQuiz || poll.revotingDisabled)) return ExChat.youHaveAlreadyVoted
    if (selected.size > 1 && (!poll.multipleChoice || poll.isQuiz)) return ExChat.thisPollAllowsOnlyOneChoice
    return null
}

/** How a reaction looks that was paid for with Stars. */
internal const val PAID_REACTION = "⭐"

@Immutable
internal data class MessageReactionChip(
    /** Empty for a custom emoji. */
    val emoji: String,
    val count: Int,
    val chosen: Boolean = false,
    val customDocumentId: Long = 0L,
    /** With Stars: counted on its own, and not one of the own reactions that can be changed. */
    val paid: Boolean = false
) {
    val reaction: ReactionOption get() = ReactionOption(emoji, customDocumentId)
}
@Immutable
internal data class CachedMessage(val id: Int, val text: String, val date: Int, val mine: Boolean, val replyable: Boolean,
    val senderId: Long = 0, val sender: String = "", val source: TLRPC.Message? = null,
    val replyPreview: String = "", val forwarded: String = "", val edited: Boolean = false,
    val service: Boolean = false, val media: CachedMedia? = null, val olderGap: Boolean = false, val sendState: Int = 0,
    val reactions: List<MessageReactionChip> = emptyList(),
    val replyToMsgId: Int = 0,
    /** The chat of the message that this one replies to, where Telegram names it. */
    val replyToDialogId: Long = 0L,
    /** This device does not have the message that this one replies to. */
    val replyMissing: Boolean = false,
    /** Whose message this one replies to, where that is known. */
    val replySenderId: Long = 0L,
    val replySender: String = "",
    /** Only its number is left. */
    val gone: Boolean = false,
    val antiDeleted: Boolean = false,
    val hasComments: Boolean = false,
    val commentsCount: Int = 0,
    val commentsChannelId: Long = 0L,
    /** How often a message of a channel was seen. */
    val views: Int = 0,
    val autoDeleteSeconds: Int = 0,
    val secretMediaTtlSeconds: Int = 0,
    val hasTextSpoiler: Boolean = false,
    val hasMediaSpoiler: Boolean = false,
    val inlineKeyboard: List<List<InlineKeyboardButtonItem>> = emptyList(),
    /** Outbox read state. An unread row does not establish delivery to a recipient device. */
    val unread: Boolean = false,
    /** The formatting of [text] when that was put together from the blocks of a rich message. */
    val richEntities: List<TLRPC.MessageEntity>? = null) {
    /** There is something to read besides the media. */
    val hasText: Boolean get() = media == null || richEntities != null || !source?.message.isNullOrBlank()
    val entities: List<TLRPC.MessageEntity> get() = if (service) emptyList() else richEntities ?: source?.entities.orEmpty()
}

/** P1-1: an outgoing message is read when its read_state bit 1 is set or it is at/below read_outbox_max_id. */
internal fun isOutgoingMessageRead(id: Int, readState: Int, outboxMaxId: Int, encrypted: Boolean = false): Boolean =
    if (encrypted) id < 0 && (readState and 1) != 0
    else id > 0 && ((readState and 1) != 0 || (outboxMaxId > 0 && id <= outboxMaxId))

internal enum class OutgoingStatus(val label: String) {
    Pending(ExChat.pendingCheck2), Sending(ExDialogs.sending), Editing(ExChat.editing2), Failed(ExDialogs.failed), Sent(ExDialogs.sent), Read(ExSettings.read)
}

internal fun CachedMessage.outgoingStatus(secret: Boolean): OutgoingStatus = when (sendState) {
    MessageObject.MESSAGE_SEND_STATE_SENDING -> OutgoingStatus.Sending
    MessageObject.MESSAGE_SEND_STATE_SEND_ERROR -> OutgoingStatus.Failed
    MessageObject.MESSAGE_SEND_STATE_EDITING -> OutgoingStatus.Editing
    MessageObject.MESSAGE_SEND_STATE_SENT -> when {
        id == 0 || (id < 0) != secret -> OutgoingStatus.Pending
        unread -> OutgoingStatus.Sent
        else -> OutgoingStatus.Read
    }
    else -> OutgoingStatus.Pending
}

/** The caption carrier can be the only successful member of a partially failed album. */
internal fun outgoingLabel(rows: List<CachedMessage>, secret: Boolean, waitingForNetwork: Boolean): String {
    val states = rows.map { it.outgoingStatus(secret) }
    if (states.size == 1) {
        return if (waitingForNetwork && states.first() == OutgoingStatus.Sending) ExChat.waitingForNetwork2 else states.first().label
    }
    val parts = listOfNotNull(
        states.count { it == OutgoingStatus.Failed }.takeIf { it > 0 }?.let { ExChat.failed(it) },
        states.count { it == OutgoingStatus.Pending }.takeIf { it > 0 }?.let { ExChat.pendingCheck(it) },
        states.count { it == OutgoingStatus.Sending }.takeIf { it > 0 }?.let { if (waitingForNetwork) ExChat.waitingForNetwork(it) else ExChat.sending(it) },
        states.count { it == OutgoingStatus.Editing }.takeIf { it > 0 }?.let { ExChat.editing(it) }
    )
    return when {
        parts.isNotEmpty() -> parts.joinToString(" · ")
        states.isEmpty() -> OutgoingStatus.Pending.label
        OutgoingStatus.Sent in states -> OutgoingStatus.Sent.label
        else -> OutgoingStatus.Read.label
    }
}

@Immutable
internal data class CachedMedia(val kind: MediaKind, val title: String, val detail: String = "", val file: File? = null, val image: File? = null,
    val imageStamp: Long = image?.lastModified() ?: 0, val waveform: ByteArray? = null,
    val spoiler: Boolean = false,
    val secretTtlSeconds: Int = 0,
    val poll: CachedPoll? = null,
    val extraLines: List<String> = emptyList(),
    val isSticker: Boolean = false,
    val isAnimatedSticker: Boolean = false,
    val isVideoSticker: Boolean = false,
    val isGif: Boolean = false,
    val stickerEmoji: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val isRound: Boolean = false,
    val durationSeconds: Int = 0,
    /** The tiny picture that came inside the message: there before anything is loaded. */
    val preview: ByteArray? = null,
    /** A file that is a picture, also while it is not here yet. */
    val pictureFile: Boolean = false,
    /** Link previews: the name of the site, and the picture if the page has one. */
    val site: String = "",
    val link: LinkPicture? = null) {
    /** Shown as the picture itself instead of a card with an icon. */
    val isPicture: Boolean get() = when (kind) {
        MediaKind.Photo, MediaKind.Video -> !isRound
        MediaKind.Document -> pictureFile || (image != null && image == file)
        else -> false
    }

    /** Its place in the chat is the picture's, so the progress of the file is shown there too. */
    val transferOnPicture: Boolean get() = secretTtlSeconds == 0 && (isPicture || isGif)
}

internal fun extractReactions(message: TLRPC.Message): List<MessageReactionChip> =
    message.reactions?.results.orEmpty().mapNotNull { rc ->
        if (rc.count <= 0) return@mapNotNull null
        if (rc.reaction is TLRPC.TL_reactionPaid) return@mapNotNull MessageReactionChip(PAID_REACTION, rc.count, rc.chosen, paid = true)
        ReactionOption.fromTl(rc.reaction)?.let { MessageReactionChip(it.emoji, rc.count, rc.chosen, customDocumentId = it.documentId) }
    }

internal fun ignoredRestrictionReasonsForAccount(account: Int): Set<String> {
    if (account < 0 || ApplicationLoader.applicationContext == null) return emptySet()
    return runCatching {
        MessagesController.getInstance(account).ignoreRestrictionReasons?.toSet() ?: emptySet()
    }.getOrDefault(emptySet())
}

internal fun resolveEffectiveRestrictionReason(
    reasons: List<TLRPC.RestrictionReason>?,
    ignoredReasons: Set<String> = emptySet(),
    enforcePlayStoreAndroid: Boolean = false
): String? {
    if (reasons.isNullOrEmpty()) return null
    val ignored = if (ignoredReasons.isEmpty()) emptySet()
    else ignoredReasons.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }
    for (entry in reasons) {
        val reasonKey = entry.reason?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (reasonKey == "sensitive" || (reasonKey.isNotEmpty() && reasonKey in ignored)) continue
        val platform = entry.platform?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val applies = platform == "all" ||
            platform == "android-all" ||
            (platform == "android" && enforcePlayStoreAndroid)
        if (applies) {
            return entry.text?.trim()?.takeIf { it.isNotEmpty() } ?: ExChat.thisMessageIsRestricted
        }
    }
    return null
}

internal fun formatTtlDuration(seconds: Int): String = when {
    seconds <= 0 -> ""
    seconds % 86400 == 0 -> ExChat.d(seconds / 86400)
    seconds >= 86400 -> ExChat.d(seconds / 86400)
    seconds % 3600 == 0 -> ExGroup.hr(seconds / 3600)
    seconds >= 3600 -> ExChat.hM(seconds / 3600, (seconds % 3600) / 60)
    seconds % 60 == 0 -> ExGroup.min(seconds / 60)
    seconds >= 60 -> ExChat.mS(seconds / 60, seconds % 60)
    else -> ExGroup.s(seconds)
}

internal fun isExpiredSecretMedia(media: TLRPC.MessageMedia?): Boolean {
    if (media == null || media.ttl_seconds <= 0) return false
    return when (media) {
        is TLRPC.TL_messageMediaPhoto -> media.photo == null || media.photo is TLRPC.TL_photoEmpty
        is TLRPC.TL_messageMediaDocument -> media.document == null || media.document is TLRPC.TL_documentEmpty
        else -> false
    }
}

private fun isValidEntityRange(text: String, offset: Int, length: Int): Boolean {
    val end = offset.toLong() + length.toLong()
    if (offset < 0 || length <= 0 || end > text.length || end <= offset) return false
    val stop = end.toInt()
    return !((offset > 0 && text[offset].isLowSurrogate() && text[offset - 1].isHighSurrogate()) ||
        (stop < text.length && text[stop].isLowSurrogate() && text[stop - 1].isHighSurrogate()))
}

internal fun maskSpoilerText(text: String, entities: List<TLRPC.MessageEntity>?): String {
    if (text.isEmpty() || entities.isNullOrEmpty()) return text
    val spans = entities.filterIsInstance<TLRPC.TL_messageEntitySpoiler>()
        .filter { isValidEntityRange(text, it.offset, it.length) }
        .sortedBy { it.offset }
    if (spans.isEmpty()) return text
    val out = StringBuilder(text.length)
    var cursor = 0
    for (span in spans) {
        if (span.offset < cursor) continue
        if (span.offset > cursor) out.append(text, cursor, span.offset)
        out.append("•••")
        cursor = span.offset + span.length
    }
    if (cursor < text.length) out.append(text, cursor, text.length)
    return out.toString()
}

internal data class DocumentMediaMetadata(
    val kind: MediaKind,
    val isSticker: Boolean,
    val isAnimatedSticker: Boolean,
    val isVideoSticker: Boolean,
    val isGif: Boolean,
    val isVoice: Boolean,
    val isVideo: Boolean,
    val isRound: Boolean = false,
    val stickerEmoji: String,
    val durationSeconds: Int,
    val width: Int,
    val height: Int,
    val rawFileName: String
)

internal fun inspectDocumentMedia(document: TLRPC.Document): DocumentMediaMetadata {
    val attrs = document.attributes.orEmpty()
    val mime = document.mime_type.orEmpty().lowercase(Locale.ROOT)
    val stickerAttr = attrs.filterIsInstance<TLRPC.TL_documentAttributeSticker>().firstOrNull()
    val animatedAttr = attrs.any { it is TLRPC.TL_documentAttributeAnimated }
    val audioAttr = attrs.filterIsInstance<TLRPC.TL_documentAttributeAudio>().firstOrNull()
    val videoAttr = attrs.filterIsInstance<TLRPC.TL_documentAttributeVideo>().firstOrNull()
    val imageAttr = attrs.filterIsInstance<TLRPC.TL_documentAttributeImageSize>().firstOrNull()
    val fileAttr = attrs.filterIsInstance<TLRPC.TL_documentAttributeFilename>().firstOrNull()

    val isSticker = stickerAttr != null || mime == "application/x-tgsticker"
    val isAnimatedSticker = isSticker && mime == "application/x-tgsticker"
    val isVideoSticker = isSticker && mime == "video/webm"
    val isGif = !isSticker && animatedAttr && (mime.startsWith("video/") || mime == "image/gif" || mime.isEmpty())
    val isVoice = !isSticker && !isGif && audioAttr?.voice == true
    val isVideo = !isSticker && !isGif && videoAttr != null
    val kind = when {
        isSticker -> MediaKind.Sticker
        isGif -> MediaKind.Gif
        isVoice -> MediaKind.Voice
        isVideo -> MediaKind.Video
        audioAttr != null -> MediaKind.Audio
        else -> MediaKind.Document
    }
    val duration = when {
        audioAttr != null -> audioAttr.duration.toInt()
        videoAttr != null -> videoAttr.duration.toInt()
        else -> 0
    }.coerceAtLeast(0)
    val width = videoAttr?.w ?: imageAttr?.w ?: 0
    val height = videoAttr?.h ?: imageAttr?.h ?: 0
    return DocumentMediaMetadata(
        kind = kind,
        isSticker = isSticker,
        isAnimatedSticker = isAnimatedSticker,
        isVideoSticker = isVideoSticker,
        isGif = isGif,
        isVoice = isVoice,
        isVideo = isVideo,
        isRound = isVideo && videoAttr?.round_message == true,
        stickerEmoji = stickerAttr?.alt.orEmpty(),
        durationSeconds = duration,
        width = width,
        height = height,
        rawFileName = fileAttr?.file_name.orEmpty()
    )
}

internal fun describeMediaFallback(media: TLRPC.MessageMedia?): String {
    if (media == null || media is TLRPC.TL_messageMediaEmpty) return ""
    val ttlSec = media.ttl_seconds
    return when (media) {
        is TLRPC.TL_messageMediaPhoto -> when {
            isExpiredSecretMedia(media) -> ExChat.timedPhotoExpired
            ttlSec == Int.MAX_VALUE -> ExChat.selfDestructingPhoto
            ttlSec > 0 -> ExChat.timedPhoto(formatTtlDuration(ttlSec))
            else -> ExChat.photo
        }
        is TLRPC.TL_messageMediaDocument -> if (isExpiredSecretMedia(media)) {
            ExChat.timedMediaExpired
        } else {
            val doc = media.document
            val meta = doc?.let(::inspectDocumentMedia)
            val base = when {
                meta?.isSticker == true -> if (meta.stickerEmoji.isNotBlank()) ExMedia.sticker2(meta.stickerEmoji) else ExMedia.sticker
                meta?.isGif == true -> ExChat.gif
                meta?.isVoice == true -> ExMedia.voiceMessage
                meta?.isVideo == true -> ExChat.video
                else -> runCatching { FileLoader.getDocumentFileName(doc) }.getOrNull().orEmpty()
                    .ifBlank { meta?.rawFileName.orEmpty() }
                    .ifBlank { ExChat.file }
            }
            when {
                ttlSec == Int.MAX_VALUE -> ExChat.selfDestructing(base)
                ttlSec > 0 -> ExChat.timed(base, formatTtlDuration(ttlSec))
                else -> base
            }
        }
        is TLRPC.TL_messageMediaContact -> {
            val fullName = listOfNotNull(media.first_name?.takeIf { it.isNotBlank() }, media.last_name?.takeIf { it.isNotBlank() }).joinToString(" ")
            if (fullName.isNotBlank()) ExChat.contact(fullName) else Ex.tabContacts
        }
        is TLRPC.TL_messageMediaGeoLive -> media.title?.takeIf { it.isNotBlank() } ?: ExChat.liveLocation
        is TLRPC.TL_messageMediaGeo, is TLRPC.TL_messageMediaVenue -> media.title?.takeIf { it.isNotBlank() } ?: ExChat.location
        is TLRPC.TL_messageMediaWebPage -> media.webpage?.let { wp ->
            wp.title?.takeIf { it.isNotBlank() } ?: wp.site_name?.takeIf { it.isNotBlank() }
        } ?: ExChat.webLink
        is TLRPC.TL_messageMediaPoll -> {
            val kindLabel = if (media.poll?.quiz == true) ExChat.quiz else ExChat.poll
            val q = media.poll?.question?.text.orEmpty().ifBlank { ExChat.untitled }
            "${kindLabel}：${q}"
        }
        is TLRPC.TL_messageMediaDice -> {
            val emoji = media.emoticon?.takeIf { it.isNotBlank() } ?: "🎲"
            if (media.value > 0) ExChat.rolled(emoji, media.value) else ExChat.animatedEmoji(emoji)
        }
        is TLRPC.TL_messageMediaStory -> ExChat.story
        is TLRPC.TL_messageMediaGiveaway -> ExChat.giveawayPrizes(media.quantity)
        is TLRPC.TL_messageMediaGiveawayResults -> ExChat.giveawayResultsWinners(media.winners_count)
        is TLRPC.TL_messageMediaPaidMedia -> ExChat.paidMediaStars(media.stars_amount)
        is TLRPC.TL_messageMediaGame -> ExChat.game(media.game?.title.orEmpty().ifBlank { ExChat.untitled })
        is TLRPC.TL_messageMediaInvoice -> ExChat.invoice(media.title.orEmpty().ifBlank { ExChat.paymentDetails })
        is TLRPC.TL_messageMediaToDo -> ExChat.checklist(media.todo?.title?.text.orEmpty().ifBlank { ExChat.untitled })
        else -> ExChat.mediaMessage
    }
}

internal fun formatServiceActionFallback(action: TLRPC.MessageAction?): String = when (action) {
    is TLRPC.TL_messageActionTopicCreate -> ExChat.createdTopic(action.title.orEmpty().ifBlank { ExChat.newTopic })
    is TLRPC.TL_messageActionTopicEdit -> listOfNotNull(
        if (action.flags and 1 != 0) ExChat.renamedTopicTo(action.title) else null,
        if (action.flags and 2 != 0) ExChat.topicIconUpdated else null,
        if (action.flags and 4 != 0) if (action.closed) ExChat.topicClosed else ExChat.topicReopened else null,
        if (action.flags and 8 != 0) if (action.hidden) ExChat.topicHidden else ExChat.topicShown else null
    ).joinToString(" · ").ifBlank { ExChat.topicUpdated }
    is TLRPC.TL_messageActionBoostApply -> ExChat.boostedGroupTimes(action.boosts)
    is TLRPC.TL_messageActionGiveawayLaunch -> ExChat.startedAGiveaway
    is TLRPC.TL_messageActionGiveawayResults -> ExChat.giveawayResultsAnnouncedWinners(action.winners_count)
    is TLRPC.TL_messageActionGiftPremium -> if (action.months > 0) ExChat.giftedMonthsOfTelegramPremium(action.months) else ExChat.giftedTelegramPremium
    is TLRPC.TL_messageActionGiftCode -> ExChat.giftedTelegramPremium
    is TLRPC.TL_messageActionGiftStars -> ExChat.giftedStars(action.stars)
    is TLRPC.TL_messageActionPrizeStars -> ExChat.receivedStarsReward(action.stars)
    is TLRPC.TL_messageActionStarGift, is TLRPC.TL_messageActionStarGiftUnique -> ExChat.giftedAStarsGift
    is TLRPC.TL_messageActionGiftTon -> ExChat.giftedATonGift
    is TLRPC.TL_messageActionSetChatWallPaper, is TLRPC.TL_messageActionSetSameChatWallPaper -> ExChat.changedChatBackground
    is TLRPC.TL_messageActionSetChatTheme -> ExChat.changedChatTheme
    is TLRPC.TL_messageActionTTLChange -> if (action.ttl > 0) ExChat.autoDeleteEnabled(formatTtlDuration(action.ttl)) else ExChat.autoDeleteDisabled
    is TLRPC.TL_messageActionSetMessagesTTL -> if (action.period > 0) ExChat.autoDeleteEnabled(formatTtlDuration(action.period)) else ExChat.autoDeleteDisabled
    is TLRPC.TL_messageActionSuggestProfilePhoto -> ExChat.suggestedANewPhoto
    is TLRPC.TL_messageActionSuggestBirthday -> ExChat.suggestedABirthday
    is TLRPC.TL_messageActionGeoProximityReached -> ExChat.proximityAlertWithinM(action.distance)
    is TLRPC.TL_messageActionGameScore -> ExChat.gameScore(action.score)
    is TLRPC.TL_messageActionPaymentSent, is TLRPC.TL_messageActionPaymentSentMe -> ExChat.paymentCompleted(action.currency?.takeIf { it.isNotBlank() }?.let { "（${it}）" }.orEmpty())
    is TLRPC.TL_messageActionPaymentRefunded, is TLRPC.TL_messageActionSuggestedPostRefund -> ExChat.refunded2(action.currency?.takeIf { it.isNotBlank() }?.let { "（${it}）" }.orEmpty())
    is TLRPC.TL_messageActionSuggestedPostSuccess -> ExChat.sponsoredPostIsActive
    is TLRPC.TL_messageActionBotAllowed -> ExChat.authorizedBotAccess
    is TLRPC.TL_messageActionWebViewDataSent, is TLRPC.TL_messageActionWebViewDataSentMe -> ExChat.sentDataToMiniApp
    is TLRPC.TL_messageActionRequestedPeer -> ExChat.sharedSelectedChat
    is TLRPC.TL_messageActionNewCreatorPending, is TLRPC.TL_messageActionChangeCreator -> ExChat.ownerPermissionsChanged
    is TLRPC.TL_messageActionManagedBotCreated -> ExChat.createdManagedBot
    is TLRPC.TL_messageActionChatJoinedViaCommunity -> ExChat.joinedGroupViaCommunity
    is TLRPC.TL_messageActionLoginUnknownLocation -> ExChat.newDeviceLoginAlert
    else -> ExChat.systemNotification
}

internal fun cachedMessage(
    message: TLRPC.Message,
    id: Int,
    date: Int,
    mine: Boolean,
    ttl: Int,
    ignoredRestrictionReasons: Set<String> = emptySet()
): CachedMessage {
    val restrictionText = resolveEffectiveRestrictionReason(message.restriction_reason, ignoredRestrictionReasons)
    val hidden = when {
        restrictionText != null -> restrictionText
        message is TLRPC.TL_messageEmpty -> ExChat.messageUnavailable
        else -> null
    }
    val service = message is TLRPC.TL_messageService
    if (hidden != null) return CachedMessage(id, hidden, date, mine, false, service = service, sendState = message.send_state, gone = message is TLRPC.TL_messageEmpty)
    val secretTtl = (message.media?.ttl_seconds ?: 0).coerceAtLeast(0)
    val autoDelete = maxOf(ttl, message.ttl_period).coerceAtLeast(0)
    val rich = if (message.message.isNullOrBlank()) message.rich_message?.let(::RichMessageText)?.takeIf { it.text.isNotBlank() } else null
    val hasTextSpoiler = (rich?.entities ?: message.entities.orEmpty()).any { it is TLRPC.TL_messageEntitySpoiler }
    val hasMediaSpoiler = message.media?.spoiler == true
    val fallback = describeMediaFallback(message.media).ifBlank { if (service) ExChat.serviceMessage else Ex.tabChats }
    val bodyText = rich?.text ?: message.message.orEmpty().ifBlank { if (service) formatServiceActionFallback(message.action) else fallback }
    val replies = if (!service) message.replies else null
    val hasComments = replies != null && replies.comments && replies.channel_id != 0L
    return CachedMessage(
        id = id,
        text = bodyText,
        date = date,
        mine = mine,
        replyable = !service,
        senderId = DialogObject.getPeerDialogId(message.from_id),
        source = message,
        edited = message.edit_date > 0 && !message.edit_hide,
        service = service,
        sendState = message.send_state,
        reactions = if (!service) extractReactions(message) else emptyList(),
        replyToMsgId = message.reply_to?.reply_to_msg_id ?: 0,
        replyToDialogId = DialogObject.getPeerDialogId(message.reply_to?.reply_to_peer_id),
        hasComments = hasComments,
        commentsCount = if (hasComments) replies!!.replies else 0,
        commentsChannelId = if (hasComments) -replies!!.channel_id else 0L,
        views = if (!service && (message.flags and TLRPC.MESSAGE_FLAG_HAS_VIEWS) != 0) message.views else 0,
        autoDeleteSeconds = autoDelete,
        secretMediaTtlSeconds = secretTtl,
        hasTextSpoiler = hasTextSpoiler,
        hasMediaSpoiler = hasMediaSpoiler,
        inlineKeyboard = if (!service) extractInlineKeyboard(message.reply_markup) else emptyList(),
        richEntities = rich?.entities
    )
}

/** What a service message says. [prepared] saves putting the text together again where the app has it already. */
internal fun serviceMessageText(account: Int, source: TLRPC.Message, prepared: MessageObject? = null): String = runCatching {
    // Only pure service formatting branches: topic emoji / billing branches can start other subsystems.
    when (val action = source.action) {
        is TLRPC.TL_messageActionChatCreate, is TLRPC.TL_messageActionChatAddUser,
        is TLRPC.TL_messageActionChatDeleteUser, is TLRPC.TL_messageActionChatEditTitle,
        is TLRPC.TL_messageActionChatEditPhoto, is TLRPC.TL_messageActionChatDeletePhoto,
        is TLRPC.TL_messageActionChatJoinedByLink, is TLRPC.TL_messageActionChatJoinedByRequest,
        is TLRPC.TL_messageActionChannelCreate, is TLRPC.TL_messageActionChatMigrateTo,
        is TLRPC.TL_messageActionChannelMigrateFrom, is TLRPC.TL_messageActionPinMessage,
        is TLRPC.TL_messageActionHistoryClear, is TLRPC.TL_messageActionSetMessagesTTL,
        is TLRPC.TL_messageActionPhoneCall, is TLRPC.TL_messageActionConferenceCall, is TLRPC.TL_messageActionGroupCall,
        is TLRPC.TL_messageActionGroupCallScheduled, is TLRPC.TL_messageActionInviteToGroupCall,
        is TLRPC.TL_messageActionContactSignUp, is TLRPC.TL_messageActionUserJoined, is TLRPC.TL_messageActionUserUpdatedPhoto,
        is TLRPC.TL_messageActionScreenshotTaken, is TLRPC.TL_messageEncryptedAction,
        is TLRPC.TL_messageActionTodoCompletions, is TLRPC.TL_messageActionTodoAppendTasks,
        is TLRPC.TL_messageActionPollAppendAnswer, is TLRPC.TL_messageActionPollDeleteAnswer,
        is TLRPC.TL_messageActionNoForwardsToggle, is TLRPC.TL_messageActionNoForwardsRequest,
        is TLRPC.TL_messageActionPaidMessagesPrice, is TLRPC.TL_messageActionPaidMessagesRefunded,
        is TLRPC.TL_messageActionCustomAction -> (prepared ?: MessageObject(account, source, false, false)).messageText.toString()
        else -> formatServiceActionFallback(action)
    }
}.getOrDefault("").ifBlank { formatServiceActionFallback(source.action) }

internal fun enrichCachedMessage(row: CachedMessage, account: Int): CachedMessage {
    val controller = MessagesController.getInstance(account)
    fun title(id: Long): String = DialogObject.getDialogTitle(if (id > 0) controller.getUser(id) else controller.getChat(-id))
    fun name(id: Long): String = title(id).ifBlank { if (id > 0) ExGroup.user(id) else if (id < 0) ExCommon.chat(-id) else ExChat.nameNotLoaded }
    val source = row.source
    val forwarded = source?.fwd_from?.let { header ->
        header.from_name?.takeIf { it.isNotBlank() } ?: name(DialogObject.getPeerDialogId(header.from_id))
    }.orEmpty()
    val text = if (row.service && source != null) serviceMessageText(account, source) else row.text
    // What is from another chat always says who it is from.
    val elsewhere = row.replyToDialogId != 0L && row.replyToDialogId != source?.dialog_id
    val from = source?.reply_to?.reply_from
    val replySender = if (row.replyPreview.isEmpty()) "" else from?.from_name?.takeIf { it.isNotBlank() }
        ?: listOf(DialogObject.getPeerDialogId(from?.from_id), row.replySenderId, if (elsewhere) row.replyToDialogId else 0L)
            // A channel does not have to say that it quotes itself.
            .filter { it != 0L && !(source?.post == true && it == source.dialog_id) }
            .firstNotNullOfOrNull { id -> (if (id == UserConfig.getInstance(account).clientUserId) ExChat.me else title(id)).ifBlank { null } }
        ?: if (elsewhere) ExChat.otherChats else ""
    return row.copy(text = text, sender = if (row.mine) ExChat.me else name(row.senderId), forwarded = forwarded, replySender = replySender)
}

/** Resolve the selected account's path database explicitly: getPathToAttach uses selectedAccount internally. */
internal fun localAttachment(account: Int, attachment: TLObject, type: Int): File? {
    val (id, dc) = when (attachment) {
        is TLRPC.Document -> attachment.id to attachment.dc_id
        is TLRPC.PhotoSize -> attachment.location?.let { it.volume_id to (it.dc_id + (it.local_id shl 16)) } ?: return null
        else -> return null
    }
    val loader = FileLoader.getInstance(account)
    val mapped = loader.fileDatabase.getPath(id, dc, type, true)?.let(::File)
    val standard = File(FileLoader.getDirectory(type), FileLoader.getAttachFileName(attachment))
    val cache = loader.getPathToAttach(attachment, true)
    return listOfNotNull(mapped, standard, cache).firstOrNull { it.isFile && it.length() > 0 }
}

/** What the system can read as a picture. Others, such as SVG, are files like any other. */
private val PICTURE_TYPES = setOfNotNull(
    "image/jpeg", "image/jpg", "image/png", "image/webp", "image/gif", "image/bmp",
    "image/heic".takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.P }, "image/heif".takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.P }
)

internal fun cachedMedia(message: TLRPC.Message, account: Int): CachedMedia? {
    val media = message.media ?: return null
    if (isExpiredSecretMedia(media)) {
        return CachedMedia(
            kind = MediaKind.Expired,
            title = ExChat.timedMediaExpired,
            detail = ExChat.thisSelfDestructingOrTimedMedia,
            secretTtlSeconds = media.ttl_seconds.coerceAtLeast(0)
        )
    }
    /** The largest copy that is here. */
    fun local(sizes: List<TLRPC.PhotoSize>): Pair<TLRPC.PhotoSize, File>? = sizes
        .filter { it !is TLRPC.TL_photoStrippedSize && it !is TLRPC.TL_photoPathSize }
        .sortedByDescending { maxOf(it.w, it.h) }
        .firstNotNullOfOrNull { size -> localAttachment(account, size, FileLoader.MEDIA_DIR_IMAGE)?.let { size to it } }
    fun attached(): File? = message.attachPath?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile && it.length() > 0 }
    val secretTtl = media.ttl_seconds.coerceAtLeast(0)
    return when (media) {
        is TLRPC.TL_messageMediaPhoto -> {
            val sizes = media.photo?.sizes.orEmpty()
            val bestSize = sizes.maxByOrNull { maxOf(it.w, it.h) }
            val local = local(sizes)
            val wanted = selectDownloadPhotoSize(sizes)
            // A smaller copy, which another page has loaded, stands in for the photo but does not replace it.
            val file = local?.takeIf { (size, _) -> wanted == null || maxOf(size.w, size.h) >= maxOf(wanted.w, wanted.h) }?.second ?: attached()
            val title = when {
                secretTtl == Int.MAX_VALUE -> ExChat.selfDestructingPhoto
                secretTtl > 0 -> ExChat.timedPhoto(formatTtlDuration(secretTtl))
                message.grouped_id != 0L -> ExChat.albumPhoto
                else -> ExChat.photo
            }
            CachedMedia(
                kind = MediaKind.Photo,
                title = title,
                file = file,
                image = file ?: local?.second,
                spoiler = media.spoiler,
                secretTtlSeconds = secretTtl,
                width = bestSize?.w ?: 0,
                height = bestSize?.h ?: 0,
                preview = inlinePreview(sizes)
            )
        }
        is TLRPC.TL_messageMediaDocument -> {
            val document = media.document ?: return CachedMedia(MediaKind.Document, ExChat.fileInfoIsUnavailable)
            val meta = inspectDocumentMedia(document)
            val audio = document.attributes.firstOrNull { it is TLRPC.TL_documentAttributeAudio } as? TLRPC.TL_documentAttributeAudio
            val fileDir = when {
                meta.isVoice -> FileLoader.MEDIA_DIR_AUDIO
                meta.isVideo -> FileLoader.MEDIA_DIR_VIDEO
                else -> FileLoader.MEDIA_DIR_DOCUMENT
            }
            val file = localAttachment(account, document, fileDir) ?: attached()
            val docName = FileLoader.getDocumentFileName(document).ifBlank { meta.rawFileName }
            val title = when {
                meta.isSticker -> if (meta.stickerEmoji.isNotBlank()) ExMedia.sticker2(meta.stickerEmoji) else ExMedia.sticker
                meta.isGif -> ExChat.gif
                meta.isRound -> ExMedia.videoMessage
                else -> docName.ifBlank { meta.kind.label }
            }
            val detail = when {
                meta.isSticker -> listOfNotNull(AndroidUtilities.formatFileSize(document.size)).joinToString(" · ")
                meta.isGif -> listOfNotNull(AndroidUtilities.formatFileSize(document.size), "GIF").joinToString(" · ")
                else -> listOfNotNull(
                    if (meta.durationSeconds > 0) formatClock(meta.durationSeconds) else null,
                    if (meta.isVoice) null else AndroidUtilities.formatFileSize(document.size)
                ).joinToString(" · ")
            }
            val thumbs = document.thumbs.orEmpty()
            val thumbFile = local(thumbs)?.second
            val pictureFile = meta.kind == MediaKind.Document && document.mime_type?.lowercase(Locale.ROOT) in PICTURE_TYPES
            val previewImage = when {
                meta.isSticker -> if (!meta.isAnimatedSticker && !meta.isVideoSticker) (file ?: thumbFile) else thumbFile
                pictureFile -> file ?: thumbFile
                else -> thumbFile
            }
            // Files that do not tell their size have the shape of their thumbnail.
            val shape = if (meta.width > 0 && meta.height > 0) null else thumbs.maxByOrNull { maxOf(it.w, it.h) }
            CachedMedia(
                kind = meta.kind,
                title = title,
                detail = detail,
                file = file,
                image = previewImage,
                waveform = audio?.waveform,
                spoiler = media.spoiler,
                secretTtlSeconds = secretTtl,
                isSticker = meta.isSticker,
                isAnimatedSticker = meta.isAnimatedSticker,
                isVideoSticker = meta.isVideoSticker,
                isGif = meta.isGif,
                stickerEmoji = meta.stickerEmoji,
                width = shape?.w ?: meta.width,
                height = shape?.h ?: meta.height,
                isRound = meta.isRound,
                durationSeconds = meta.durationSeconds,
                preview = inlinePreview(thumbs),
                pictureFile = pictureFile
            )
        }
        is TLRPC.TL_messageMediaContact -> sharedContact(media)!!.let { CachedMedia(MediaKind.Contact, it.name.ifBlank { Ex.tabContacts }, it.phone) }
        is TLRPC.TL_messageMediaGeoLive ->
            CachedMedia(MediaKind.Location, media.title?.takeIf { it.isNotBlank() } ?: ExChat.liveLocation, media.address?.takeIf { it.isNotBlank() } ?: media.geo?.let { "${it.lat}, ${it._long}" }.orEmpty())
        is TLRPC.TL_messageMediaGeo, is TLRPC.TL_messageMediaVenue ->
            CachedMedia(MediaKind.Location, media.title?.takeIf { it.isNotBlank() } ?: ExChat.location, media.address?.takeIf { it.isNotBlank() } ?: media.geo?.let { "${it.lat}, ${it._long}" }.orEmpty())
        is TLRPC.TL_messageMediaWebPage -> media.webpage?.let { linkPreview(media, it, account) }
        is TLRPC.TL_messageMediaPoll -> {
            val poll = media.poll ?: return null
            val res = media.results
            val voterList = res?.results.orEmpty()
            val options = poll.answers.orEmpty().map { ans ->
                val stat = voterList.firstOrNull { it.option != null && ans.option != null && it.option.contentEquals(ans.option) }
                CachedPollOption(
                    text = ans.text?.text.orEmpty(),
                    optionBytes = ans.option ?: ByteArray(0),
                    voters = stat?.voters ?: 0,
                    chosen = stat?.chosen == true,
                    correct = stat?.correct == true
                )
            }
            val model = CachedPoll(
                question = poll.question?.text.orEmpty().ifBlank { ExChat.poll },
                isQuiz = poll.quiz,
                closed = poll.closed,
                multipleChoice = poll.multiple_choice,
                revotingDisabled = poll.revoting_disabled,
                totalVoters = res?.total_voters ?: options.sumOf { it.voters },
                options = options,
                solution = res?.solution.orEmpty()
            )
            CachedMedia(
                kind = MediaKind.Poll,
                title = model.question,
                detail = listOfNotNull(
                    if (model.isQuiz) ExChat.quiz else ExChat.poll,
                    if (model.closed) ExChat.closed else null,
                    ExChat.votes(model.totalVoters)
                ).joinToString(" · "),
                poll = model
            )
        }
        is TLRPC.TL_messageMediaDice -> {
            val emoji = media.emoticon?.takeIf { it.isNotBlank() } ?: "🎲"
            CachedMedia(MediaKind.Dice, if (media.value > 0) ExChat.rolled(emoji, media.value) else ExChat.animatedEmoji(emoji))
        }
        is TLRPC.TL_messageMediaStory -> CachedMedia(
            kind = MediaKind.Story,
            title = ExChat.story,
            detail = if (media.via_mention) ExChat.mentionedThisChat else ""
        )
        is TLRPC.TL_messageMediaGiveaway -> CachedMedia(
            kind = MediaKind.Giveaway,
            title = ExChat.giveawayPrizes(media.quantity),
            detail = listOfNotNull(
                if (media.months > 0) ExChat.monthsPremium(media.months) else null,
                if (media.stars > 0) "${media.stars} Stars" else null
            ).joinToString(" · "),
            extraLines = listOfNotNull(media.prize_description?.takeIf { it.isNotBlank() })
        )
        is TLRPC.TL_messageMediaGiveawayResults -> CachedMedia(
            kind = MediaKind.GiveawayResults,
            title = ExChat.giveawayDrawWinners(media.winners_count),
            detail = listOfNotNull(
                if (media.unclaimed_count > 0) ExChat.unclaimed(media.unclaimed_count) else null,
                if (media.refunded) ExChat.refunded else null
            ).joinToString(" · "),
            extraLines = listOfNotNull(media.prize_description?.takeIf { it.isNotBlank() })
        )
        is TLRPC.TL_messageMediaPaidMedia -> CachedMedia(
            kind = MediaKind.PaidMedia,
            title = ExChat.paidMediaStars(media.stars_amount),
            detail = ExChat.containsMediaItems(media.extended_media.orEmpty().size)
        )
        is TLRPC.TL_messageMediaGame -> CachedMedia(
            kind = MediaKind.Game,
            title = media.game?.title.orEmpty().ifBlank { ExMedia.game },
            detail = media.game?.description.orEmpty()
        )
        is TLRPC.TL_messageMediaInvoice -> CachedMedia(
            kind = MediaKind.Invoice,
            title = media.title.orEmpty().ifBlank { ExChat.invoiceDetails },
            detail = listOfNotNull(
                media.currency?.takeIf { it.isNotBlank() },
                media.description?.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
        )
        is TLRPC.TL_messageMediaToDo -> {
            val doneIds = media.completions.orEmpty().mapTo(HashSet()) { it.id }
            val lines = media.todo?.list.orEmpty().map { item ->
                val mark = if (item.id in doneIds) "☑" else "☐"
                "${mark} ${item.title?.text.orEmpty()}"
            }
            CachedMedia(
                kind = MediaKind.Todo,
                title = media.todo?.title?.text.orEmpty().ifBlank { ExMedia.checklist },
                detail = ExChat.completedItems(doneIds.size, lines.size),
                extraLines = lines
            )
        }
        else -> null
    }
}

/** Telegram entity offsets are UTF-16, just like Kotlin/Compose; malformed ranges remain plain text. */
internal fun cachedRichText(
    text: String,
    entities: List<TLRPC.MessageEntity>,
    accent: Color,
    onEntityClick: ((MessageEntityClick) -> Unit)? = null,
    revealSpoilers: Boolean = false,
    /** A tap on what is covered up. */
    onReveal: (() -> Unit)? = null
): AnnotatedString = buildAnnotatedString {
    append(text)
    for (entity in entities) {
        if (!isValidEntityRange(text, entity.offset, entity.length)) continue
        val start = entity.offset
        val stop = start + entity.length
        val style = when (entity) {
            is TLRPC.TL_messageEntityBold -> SpanStyle(fontWeight = FontWeight.Bold)
            is TLRPC.TL_messageEntityItalic -> SpanStyle(fontStyle = FontStyle.Italic)
            is TLRPC.TL_messageEntityUnderline -> SpanStyle(textDecoration = TextDecoration.Underline)
            is TLRPC.TL_messageEntityStrike -> SpanStyle(textDecoration = TextDecoration.LineThrough)
            is TLRPC.TL_messageEntityCode, is TLRPC.TL_messageEntityPre -> SpanStyle(fontFamily = FontFamily.Monospace, background = accent.copy(alpha = .10f))
            is TLRPC.TL_messageEntityBlockquote -> SpanStyle(fontStyle = FontStyle.Italic, background = accent.copy(alpha = .08f))
            is TLRPC.TL_messageEntitySpoiler -> if (revealSpoilers) {
                SpanStyle(background = accent.copy(alpha = .12f))
            } else {
                SpanStyle(color = Color.Transparent, background = accent.copy(alpha = .28f))
            }
            is TLRPC.TL_messageEntityUrl, is TLRPC.TL_messageEntityTextUrl -> SpanStyle(color = accent, textDecoration = TextDecoration.Underline)
            is TLRPC.TL_messageEntityMention, is TLRPC.TL_messageEntityMentionName, is TLRPC.TL_messageEntityHashtag,
            is TLRPC.TL_messageEntityBotCommand, is TLRPC.TL_messageEntityEmail, is TLRPC.TL_messageEntityPhone -> SpanStyle(color = accent)
            else -> null
        }
        if (style != null) addStyle(style, start, stop)
        when (entity) {
            is TLRPC.TL_messageEntityUrl, is TLRPC.TL_messageEntityTextUrl -> {
                val raw = if (entity is TLRPC.TL_messageEntityTextUrl) entity.url.orEmpty() else text.substring(start, stop)
                val url = normalizeEntityUrl(raw)
                if (url != null) {
                    if (onEntityClick != null) {
                        addLink(LinkAnnotation.Clickable("url:${url}") { onEntityClick(MessageEntityClick.Url(url)) }, start, stop)
                    } else if (!url.startsWith("tg:", ignoreCase = true)) {
                        addLink(LinkAnnotation.Url(url), start, stop)
                    }
                }
            }
            is TLRPC.TL_messageEntityEmail -> if (onEntityClick != null) {
                val address = text.substring(start, stop).trim()
                if (address.isNotEmpty()) addLink(LinkAnnotation.Clickable("email:${address}") { onEntityClick(MessageEntityClick.Email(address)) }, start, stop)
            }
            is TLRPC.TL_messageEntityPhone -> if (onEntityClick != null) {
                val number = text.substring(start, stop).trim()
                if (number.isNotEmpty()) addLink(LinkAnnotation.Clickable("phone:${number}") { onEntityClick(MessageEntityClick.Phone(number)) }, start, stop)
            }
            is TLRPC.TL_messageEntityMentionName -> if (onEntityClick != null && entity.user_id > 0L) {
                addLink(LinkAnnotation.Clickable("mentionname:${entity.user_id}") { onEntityClick(MessageEntityClick.MentionUser(entity.user_id)) }, start, stop)
            }
            is TLRPC.TL_inputMessageEntityMentionName -> if (onEntityClick != null) {
                val uid = (entity.user_id as? TLRPC.TL_inputUser)?.user_id ?: 0L
                if (uid > 0L) addLink(LinkAnnotation.Clickable("mentionname:${uid}") { onEntityClick(MessageEntityClick.MentionUser(uid)) }, start, stop)
            }
            is TLRPC.TL_messageEntityCode, is TLRPC.TL_messageEntityPre -> if (onEntityClick != null) {
                val code = text.substring(start, stop)
                if (code.isNotBlank()) addLink(LinkAnnotation.Clickable("code:${start}") { onEntityClick(MessageEntityClick.CopyCode(code)) }, start, stop)
            }
            is TLRPC.TL_messageEntityMention -> if (onEntityClick != null) {
                val username = text.substring(start, stop).removePrefix("@").trim()
                if (username.isNotEmpty()) {
                    addLink(LinkAnnotation.Clickable("mention:${username}") { onEntityClick(MessageEntityClick.Username(username)) }, start, stop)
                }
            }
            is TLRPC.TL_messageEntityHashtag -> if (onEntityClick != null) {
                val tag = text.substring(start, stop).trim()
                if (tag.isNotEmpty()) {
                    addLink(LinkAnnotation.Clickable("hashtag:${tag}") { onEntityClick(MessageEntityClick.Hashtag(tag)) }, start, stop)
                }
            }
            is TLRPC.TL_messageEntityBotCommand -> if (onEntityClick != null) {
                val cmd = text.substring(start, stop).trim()
                if (cmd.isNotEmpty()) {
                    addLink(LinkAnnotation.Clickable("command:${cmd}") { onEntityClick(MessageEntityClick.BotCommand(cmd)) }, start, stop)
                }
            }
        }
    }
    // Last, so that they are on top of the links that they cover.
    if (onReveal != null) entities.filter { it is TLRPC.TL_messageEntitySpoiler && isValidEntityRange(text, it.offset, it.length) }.forEach {
        addLink(LinkAnnotation.Clickable("spoiler:${it.offset}") { onReveal() }, it.offset, it.offset + it.length)
    }
}
