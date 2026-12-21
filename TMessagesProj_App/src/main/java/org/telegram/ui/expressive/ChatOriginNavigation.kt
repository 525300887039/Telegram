package org.telegram.ui.expressive

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** A place in one visit, independent of later visits to the same dialog or thread. */
internal data class ChatReadingPlace(val key: ChatKey, val messageId: Int, val offset: Int)

internal fun DiscussionAnchor.matches(destination: ExpressiveDestination.ChannelComments): Boolean =
    destination.channelMessageId > 0 && rootMessageId > 0 && discussionDialogId < 0L &&
        discussionDialogId != destination.selection.dialogId &&
        (destination.discussionDialogId == 0L || destination.discussionDialogId == discussionDialogId)

/** Keep chat links out of the activity's external-intent slot, including when the post is already on the stack. */
internal class ChatOriginNavigation(private val source: ExpressiveDestination) {
    var pending by mutableStateOf<ChatOriginRequest?>(null)
        private set

    fun openPeer(dialogId: Long, messageId: Int) {
        pending = ChatOriginRequest(source, PeerLink(dialogId, messageId))
    }

    fun openUsername(username: String) {
        pending = ChatOriginRequest(source, action = ExpressiveIncomingAction.OpenUsername(username))
    }

    fun openUrl(url: String, fallback: (String) -> Unit) {
        val action = runCatching { chatOriginAction(url) }.getOrNull()
        pending = when (action) {
            is ExpressiveIncomingAction.OpenUsername,
            is ExpressiveIncomingAction.OpenPrivateChannelPost,
            is ExpressiveIncomingAction.OpenChatById -> ChatOriginRequest(source, action = action)
            else -> null
        }
        if (pending == null) fallback(url)
    }

    // A local jump may not have moved the list yet. Invalidate synchronously at the tap.
    fun cancel() { pending = null }

    fun current(request: ChatOriginRequest, destination: ExpressiveDestination, account: DialogAccount) =
        pending === request && request.current(destination, account)
}

/** Use the host parser so proxy, share, sticker, invite and login links retain their own handlers. */
private fun chatOriginAction(raw: String): ExpressiveIncomingAction? {
    val uri = Uri.parse(normalizeEntityUrl(raw) ?: raw)
    val action = parseExpressiveUri(uri)
    val parts = uri.pathSegments
    val preview = parts.firstOrNull().equals("s", ignoreCase = true)
    if (action is ExpressiveIncomingAction.OpenUsername && preview) {
        return action.copy(commentId = uri.getQueryParameter("comment")?.toIntOrNull() ?: 0)
    }
    if (action != null) return action
    // The shared parser accepts ordinary names of four or more characters. Keep short post links in this visit too.
    if (uri.scheme?.lowercase() !in setOf("http", "https") ||
        uri.host?.lowercase()?.removePrefix("www.") !in setOf("t.me", "telegram.me", "telegram.dog") ||
        parts.size !in 2..3) return null
    val name = parts.first()
    if (!name.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,2}")) || name.lowercase() in setOf("c", "s", "m", "iv", "bg")) return null
    val post = parts.last().toIntOrNull()?.takeIf { it > 0 } ?: return null
    val topic = if (parts.size == 3) parts[1].toLongOrNull()?.takeIf { it > 0 } ?: return null
        else uri.getQueryParameter("thread")?.toLongOrNull() ?: uri.getQueryParameter("topic")?.toLongOrNull() ?: 0L
    return ExpressiveIncomingAction.OpenUsername(name, post, topicId = topic,
        commentId = uri.getQueryParameter("comment")?.toIntOrNull() ?: 0)
}

/** A resolver can outlive the tap, the selected topic, or even a round trip to another page. */
internal class ChatOriginRequest(
    private val source: ExpressiveDestination,
    val peer: PeerLink? = null,
    private val action: ExpressiveIncomingAction? = null
) {
    private val visit = when (source) {
        is ExpressiveDestination.Chat -> source.visit
        is ExpressiveDestination.ChannelComments -> source.visit
        else -> null
    }
    private val selection = when (source) {
        is ExpressiveDestination.Chat -> source.selection
        is ExpressiveDestination.ChannelComments -> source.selection
        else -> null
    }
    private val selectedKey = visit?.selectedKey
    private val reader = visit?.reader
    private val before = reader?.invoke()

    fun current(destination: ExpressiveDestination, account: DialogAccount): Boolean {
        if (source !== destination || selection?.account != account || visit == null) return false
        return visit.selectedKey == selectedKey && visit.reader === reader && reader?.invoke() == before
    }

    val messageId: Int = when (action) {
        is ExpressiveIncomingAction.OpenUsername -> action.anchorMessageId
        is ExpressiveIncomingAction.OpenPrivateChannelPost -> action.anchorMessageId
        is ExpressiveIncomingAction.OpenChatById -> action.anchorMessageId
        else -> peer?.messageId ?: 0
    }

    suspend fun resolve(
        byName: suspend (DialogAccount, String) -> ChatSelection? = ::resolveUsernameSelection,
        lookup: suspend (DialogAccount, Long) -> ChatSelection? = { account, id -> resolveDialogSelectionById(account, id) }
    ): ExpressiveDestination? {
        val from = selection ?: return null
        if (messageId < 0 || messageId > 0 && isSecretDialog(from.dialogId)) return null
        val comments = source as? ExpressiveDestination.ChannelComments
        val discussion = comments?.let { page -> page.visit.discussion?.takeIf { it.matches(page) } }

        suspend fun byId(id: Long): ChatSelection? {
            if (!isSupportedDialogId(id) || isSecretDialog(id)) return null
            if (id == from.dialogId) return from
            return lookup(from.account, id)?.takeIf { it.account == from.account && it.dialogId == id }
        }

        fun linkedChat(target: ChatSelection?, topic: Long, comment: Int = 0, start: String? = null): ExpressiveDestination? {
            if (target == null || target.account != from.account || !isSupportedDialogId(target.dialogId) ||
                isSecretDialog(target.dialogId) || topic !in 0L..Int.MAX_VALUE.toLong() || comment < 0) return null
            if (comment > 0) {
                if (messageId == 0 || target.kind != PeerKind.Channel || target.dialogId >= 0) return null
                if (comments != null && discussion != null && target.dialogId == from.dialogId && comments.channelMessageId == messageId) {
                    return comments.copy(commentId = comment, visit = ChatVisit().also { it.discussion = discussion })
                }
                // The comment is the direct destination. Back goes straight to the reader's original page.
                return ExpressiveDestination.ChannelComments(target, messageId, 0L, commentId = comment)
            }
            return ExpressiveDestination.Chat(
                target.copy(initialAnchorId = messageId, initialTopicId = topic, botStartParam = start), messageId
            )
        }

        when (action) {
            is ExpressiveIncomingAction.OpenUsername -> return linkedChat(
                byName(from.account, action.username), action.topicId, action.commentId, action.botStartParam
            )
            is ExpressiveIncomingAction.OpenPrivateChannelPost -> {
                if (action.channelId <= 0) return null
                return linkedChat(byId(-action.channelId), action.topicId, action.commentId)
            }
            is ExpressiveIncomingAction.OpenChatById -> {
                if (!action.matches(from.account)) return null
                return linkedChat(byId(action.dialogId), action.topicId)
            }
            null -> Unit
            else -> return null
        }
        val link = peer ?: return null
        if (comments != null && discussion != null && link.dialogId == discussion.discussionDialogId && link.messageId > 0) {
            // The discussion root is outside the replies returned by getReplies. Open its channel post.
            if (link.messageId == discussion.rootMessageId) return from.atMessage(comments.channelMessageId)
            return comments.copy(commentId = link.messageId, visit = ChatVisit().also { it.discussion = discussion })
        }
        val target = byId(link.dialogId) ?: return null
        if (link.messageId > 0) return target.atMessage(link.messageId)
        return if (link.dialogId > 0 || link.dialogId == from.dialogId || link.dialogId == discussion?.discussionDialogId) {
            ExpressiveDestination.Profile(target)
        } else ExpressiveDestination.Chat(target)
    }

    private fun ChatSelection.atMessage(id: Int) = ExpressiveDestination.Chat(
        copy(initialAnchorId = id, botStartParam = null), initialAnchorId = id
    )
}
