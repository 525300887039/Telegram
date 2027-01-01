package org.telegram.ui.expressive

import androidx.compose.runtime.Immutable
import org.telegram.messenger.ChatObject
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import java.io.File

internal const val ARCHIVE_FOLDER_ID = -1
/** Every chat, the archived ones among them. No folder to choose, but what a search goes through. */
internal const val EVERY_FOLDER_ID = -2

@Immutable
internal data class DialogFolder(
    val id: Int,
    val title: String,
    val unreadCount: Int = 0,
    val isArchive: Boolean = false,
    /** P1-11: folder locked after Premium expiry (filter.locked). */
    val locked: Boolean = false
)

/** Folder chip text. The number is the count of chats with unread messages, so say so ("全部 · 95 未读"). */
internal fun folderChipLabel(folder: DialogFolder): String =
    (if (folder.locked) "🔒 " else "") +
        if (folder.unreadCount > 0) ExDialogs.unread(folder.title, folder.unreadCount) else folder.title

internal fun formatDialogPreview(
    message: TLRPC.Message,
    ignoredRestrictionReasons: Set<String> = emptySet()
): String {
    val safe = cachedMessage(message, message.id, message.date, message.out, message.ttl_period, ignoredRestrictionReasons)
    val raw = if (safe.hasTextSpoiler) maskSpoilerText(safe.text, safe.entities) else safe.text
    return raw.replace('\n', ' ').trim()
}

/**
 * The draft that a chat shows in place of its last message, as in the official app: not once something newer waits to be
 * read, not where one cannot write, and not for a forum, where every topic has a draft of its own.
 */
internal fun shownDraft(draft: TLRPC.DraftMessage?, lastDate: Int, unread: Int, chat: TLRPC.Chat?): TLRPC.DraftMessage? = when {
    draft == null || draft.message.isNullOrBlank() || unread > 0 && lastDate > draft.date -> null
    chat == null -> draft
    chat.left || chat.kicked || chat.forum -> null
    ChatObject.isChannelAndNotMegaGroup(chat) && !chat.creator && chat.admin_rights?.post_messages != true -> null
    else -> draft
}

internal data class DialogAccount(val slot: Int, val userId: Long, val loginTime: Int = 0) {
    val key: String get() = "${slot}:${userId}:${loginTime}"
    fun isCurrent(): Boolean = UserConfig.getInstance(slot).let { it.clientUserId == userId && it.loginTime == loginTime }

    companion object {
        /** Whoever is signed in on [slot] now. */
        fun of(slot: Int): DialogAccount = UserConfig.getInstance(slot).let { DialogAccount(slot, it.clientUserId, it.loginTime) }
    }
}

@Immutable
internal data class DialogRow(
    val id: Long,
    val name: String,
    val count: Int,
    val marked: Boolean,
    val preview: String = "",
    val time: String = "",
    val pinned: Boolean = false,
    val muted: Boolean = false,
    val kind: PeerKind = PeerKind.User,
    val avatarFile: File? = null,
    val archived: Boolean = false,
    /** P2-B7 list indicators. */
    val draft: String = "",
    val typing: String = "",
    val mentions: Int = 0,
    val unreadReactions: Int = 0,
    val senderPrefix: String = "",
    val outState: DialogOutState = DialogOutState.None,
    val online: Boolean = false,
    val badgeUnit: DialogBadgeUnit = DialogBadgeUnit.Items
) {
    /** Kept for readers of the old row model, where forum meant that the numbers count topics. */
    val forum: Boolean get() = badgeUnit == DialogBadgeUnit.Topics
    val pendingForum: Boolean get() = badgeUnit == DialogBadgeUnit.UnknownTopics
    val unreadBadgeDescription: String get() = when (badgeUnit) {
        DialogBadgeUnit.Items -> ExDialogs.unread2(count)
        DialogBadgeUnit.Topics -> ExDialogs.unreadTopics(count)
        DialogBadgeUnit.UnknownTopics -> ExDialogs.unreadMessagesTopicsNotFullyLoaded
    }
    val mentionBadgeDescription: String get() = when (badgeUnit) {
        DialogBadgeUnit.Items -> ExDialogs.mentions(mentions)
        DialogBadgeUnit.Topics -> ExDialogs.topicsMentionYou(mentions)
        DialogBadgeUnit.UnknownTopics -> ExDialogs.mentionsYouTopicsNotFullyLoaded
    }
    val reactionBadgeDescription: String get() = when (badgeUnit) {
        DialogBadgeUnit.Items -> ExDialogs.unreadReactions(unreadReactions)
        DialogBadgeUnit.Topics -> ExDialogs.topicsHaveNewReactions(unreadReactions)
        DialogBadgeUnit.UnknownTopics -> ExDialogs.newReactionsTopicsNotFullyLoaded
    }

    /** True while the row carries any badge that marking the chat as read takes away. */
    val hasUnread: Boolean get() = count > 0 || marked || mentions > 0 || unreadReactions > 0
}

internal enum class DialogOutState { None, Sending, Sent, Read, Failed }

/** What the second line of a dialog row shows: typing > draft > "sender: preview". */
internal data class DialogSubtitle(val text: String, val highlight: Boolean, val prefix: String = "")

internal fun buildDialogSubtitle(row: DialogRow): DialogSubtitle = when {
    row.typing.isNotBlank() -> DialogSubtitle(row.typing, highlight = true)
    row.draft.isNotBlank() -> DialogSubtitle(row.draft.replace('\n', ' '), highlight = false, prefix = Ex.draftPrefix)
    else -> DialogSubtitle(row.preview, highlight = false, prefix = row.senderPrefix.takeIf { it.isNotBlank() }?.let { "${it}：" }.orEmpty())
}

internal fun resolveDialogOutState(
    out: Boolean,
    messageId: Int,
    sendState: Int,
    readOutboxMaxId: Int,
    encrypted: Boolean = false
): DialogOutState = when {
    !out -> DialogOutState.None
    sendState == 2 -> DialogOutState.Failed
    sendState == 1 || (!encrypted && messageId < 0) || messageId == 0 -> DialogOutState.Sending
    encrypted -> DialogOutState.Sent
    messageId <= readOutboxMaxId -> DialogOutState.Read
    else -> DialogOutState.Sent
}
