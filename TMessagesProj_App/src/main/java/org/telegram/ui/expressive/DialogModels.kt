package org.telegram.ui.expressive

import androidx.compose.runtime.Immutable
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import java.io.File

internal const val ARCHIVE_FOLDER_ID = -1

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
        if (folder.unreadCount > 0) "${folder.title} · ${folder.unreadCount} 未读" else folder.title

internal fun formatDialogPreview(
    message: TLRPC.Message,
    ignoredRestrictionReasons: Set<String> = emptySet()
): String {
    val safe = cachedMessage(message, message.id, message.date, message.out, message.ttl_period, ignoredRestrictionReasons)
    val raw = if (safe.hasTextSpoiler && safe.source != null && !safe.source.message.isNullOrBlank()) {
        maskSpoilerText(safe.source.message, safe.source.entities)
    } else {
        safe.text
    }
    return raw.replace('\n', ' ').trim()
}

internal data class DialogAccount(val slot: Int, val userId: Long, val loginTime: Int = 0) {
    val key: String get() = "$slot:$userId:$loginTime"
    fun isCurrent(): Boolean = UserConfig.getInstance(slot).let { it.clientUserId == userId && it.loginTime == loginTime }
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
    val online: Boolean = false
) {
    /** True while the row carries any badge that marking the chat as read takes away. */
    val hasUnread: Boolean get() = count > 0 || marked || mentions > 0 || unreadReactions > 0
}

internal enum class DialogOutState { None, Sending, Sent, Read, Failed }

/** What the second line of a dialog row shows: typing > draft > "sender: preview". */
internal data class DialogSubtitle(val text: String, val highlight: Boolean, val prefix: String = "")

internal fun buildDialogSubtitle(row: DialogRow): DialogSubtitle = when {
    row.typing.isNotBlank() -> DialogSubtitle(row.typing, highlight = true)
    row.draft.isNotBlank() -> DialogSubtitle(row.draft.replace('\n', ' '), highlight = false, prefix = Ex.draftPrefix)
    else -> DialogSubtitle(row.preview, highlight = false, prefix = row.senderPrefix.takeIf { it.isNotBlank() }?.let { "$it：" }.orEmpty())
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
