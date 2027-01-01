package org.telegram.ui.expressive

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

/** The two kinds of unread content that have a button of their own in an open chat. */
internal enum class UnreadJump(val sign: String, val title: String) { Mention("@", ExChat.messagesMentioningYou), Reaction("❤", ExChat.newReaction) }

internal data class UnreadJumpTarget(val id: Int, val message: CachedMessage? = null)

/** Where the unread mentions and reactions of one chat or topic are. */
internal class UnreadJumps(
    val count: (UnreadJump) -> Int,
    val next: suspend (UnreadJump) -> UnreadJumpTarget?,
    val clear: (UnreadJump) -> Unit
)

/** The oldest of [ids] that is not in [visited] yet; after the last one the round starts again. */
internal fun nextUnreadJump(ids: Collection<Int>, visited: MutableSet<Int>): Int? {
    val sorted = ids.filter { it > 0 }.sorted()
    val next = sorted.firstOrNull { it !in visited } ?: sorted.firstOrNull()?.also { visited.clear() } ?: return null
    visited += next
    return next
}

/** A comment thread and a secret chat keep no such counts. */
private fun unreadJumpCount(key: ChatKey, kind: UnreadJump): Int {
    if (key.isCommentThread || isSecretDialog(key.dialogId) || !key.account.isCurrent()) return 0
    val controller = MessagesController.getInstance(key.account.slot)
    val topic = if (key.topicId == 0L) null else controller.topicsController.findTopic(-key.dialogId, key.topicId) ?: return 0
    val dialog = controller.dialogs_dict.get(key.dialogId) ?: return 0
    return when (kind) {
        UnreadJump.Mention -> topic?.unread_mentions_count ?: dialog.unread_mentions_count
        UnreadJump.Reaction -> topic?.unread_reactions_count ?: dialog.unread_reactions_count
    }
}

private const val UNREAD_JUMP_PAGE = 100

/** The oldest unread ones, as the server has them. */
private suspend fun loadUnread(key: ChatKey, kind: UnreadJump, known: Int): TLRPC.messages_Messages {
    val slot = key.account.slot
    val inputPeer = MessagesController.getInstance(slot).getInputPeer(key.dialogId)
    suspend fun page(count: Int): TLRPC.messages_Messages {
        // The list starts with the newest one, so the oldest page is as far down as there are unread ones.
        val skip = (count - UNREAD_JUMP_PAGE).coerceAtLeast(0)
        val request: TLObject = when (kind) {
            UnreadJump.Mention -> TLRPC.TL_messages_getUnreadMentions().apply {
                peer = inputPeer
                if (key.topicId != 0L) { flags = flags or 1; top_msg_id = key.topicId.toInt() }
                add_offset = skip
                limit = UNREAD_JUMP_PAGE
            }
            UnreadJump.Reaction -> TLRPC.TL_messages_getUnreadReactions().apply {
                peer = inputPeer
                if (key.topicId != 0L) { flags = flags or 1; top_msg_id = key.topicId.toInt() }
                add_offset = skip
                limit = UNREAD_JUMP_PAGE
            }
        }
        return sendTimedExpressiveRpc(slot, request, ExChat.networkTimedOutPleaseTryAgain) as? TLRPC.messages_Messages ?: error(ExChat.didnTReceiveMessageListPlease)
    }
    val first = page(known)
    return if (first.messages.isEmpty() && first.count > 0 && known > UNREAD_JUMP_PAGE) page(first.count) else first
}

/** Those among them that are on this device, for when the server cannot be asked. */
private suspend fun cachedUnread(key: ChatKey, kind: UnreadJump): List<Int> = readStorage(key, emptyList()) { database ->
    val topic = key.topicId != 0L
    val query = when (kind) {
        UnreadJump.Mention -> (if (topic) "SELECT mid FROM messages_topics WHERE uid = ? AND topic_id = ?" else "SELECT mid FROM messages_v2 WHERE uid = ?") +
            " AND mention = 1 AND read_state IN(0, 1)"
        UnreadJump.Reaction -> (if (topic) "SELECT message_id FROM reaction_mentions_topics WHERE dialog_id = ? AND topic_id = ?"
            else "SELECT message_id FROM reaction_mentions WHERE dialog_id = ?") + " AND state = 1"
    }
    val cursor = if (topic) database.queryFinalized(query, key.dialogId, key.topicId) else database.queryFinalized(query, key.dialogId)
    try { buildList { while (cursor.next()) add(cursor.intValue(0)) } } finally { cursor.dispose() }
}

internal fun nativeUnreadJumps(key: ChatKey): UnreadJumps {
    val slot = key.account.slot
    val controller = MessagesController.getInstance(slot)
    val visited = UnreadJump.entries.associateWith { HashSet<Int>() }
    return UnreadJumps(
        count = { unreadJumpCount(key, it) },
        next = next@{ kind ->
            check(permissionIdentityValid(key)) { ExChat.accountOrLockStateChangedPlease }
            val page = try {
                loadUnread(key, kind, unreadJumpCount(key, kind))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val cached = nextUnreadJump(cachedUnread(key, kind), visited.getValue(kind)) ?: throw failure
                return@next UnreadJumpTarget(cached)
            }
            currentCoroutineContext().ensureActive()
            check(permissionIdentityValid(key)) { ExChat.accountOrLockStateChangedPlease }
            controller.putUsers(page.users, false)
            controller.putChats(page.chats, false)
            val scoped = page.messages.filter { inChatSearchScope(key, it) }
            val id = nextUnreadJump(scoped.map { it.id }, visited.getValue(kind))
            if (id == null) {
                check(page.count == 0) { ExChat.couldnTFetchThisMessageRight }
                // They were read elsewhere, and only the count is still here.
                clearMentionAndReactionBadges(slot, key.dialogId, key.topicId, kind)
                return@next null
            }
            // The copy on this device may have been read already.
            if (kind == UnreadJump.Mention) MessagesStorage.getInstance(slot).markMessageAsMention(key.dialogId, id)
            val message = scoped.first { it.id == id }
            UnreadJumpTarget(id, cachedMessage(message, id, message.date, message.out, message.ttl_period))
        },
        clear = { kind ->
            if (permissionIdentityValid(key)) clearMentionAndReactionBadges(slot, key.dialogId, key.topicId, kind)
        }
    )
}

/**
 * Buttons that lead through the unread mentions and reactions of an open chat, the oldest first. Holding one marks all of
 * its kind as read. Only SeenContentEffect reports a target that actually stayed in the viewport.
 */
@Composable
internal fun UnreadJumpButtons(
    key: ChatKey,
    screen: ChatScreenState,
    onStart: () -> Unit,
    onFeedback: (String) -> Unit,
    jumps: UnreadJumps = remember(key) { nativeUnreadJumps(key) },
    onJump: (UnreadJumpTarget) -> Unit
) {
    val scope = rememberCoroutineScope()
    val deliver by rememberUpdatedState(onJump)
    val revision = rememberNotificationRevision(
        key.account.slot, NotificationCenter.updateInterfaces, NotificationCenter.dialogsNeedReload, NotificationCenter.topicsDidLoaded,
        NotificationCenter.updateMentionsCount, NotificationCenter.dialogsUnreadReactionsCounterChanged
    ) { id, args ->
        id != NotificationCenter.updateInterfaces ||
            isInterfaceUpdate(id, args, MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE or MessagesController.UPDATE_MASK_REACTIONS_READ)
    }
    for (kind in UnreadJump.entries) {
        val count = remember(jumps, kind, revision) { jumps.count(kind) }
        if (count <= 0) continue
        UnreadJumpButton(
            kind = kind,
            count = count,
            onClick = {
                if (!screen.resolvingUnread) {
                    onStart()
                    val lookup = ChatJump(null, fromSearch = false)
                    screen.replaceJump(lookup)
                    lookup.loading = scope.launch {
                        try {
                            val target = jumps.next(kind)
                            if (isActive && screen.jump === lookup && target != null) {
                                lookup.loading = null
                                deliver(target)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            if (isActive && screen.jump === lookup) onFeedback(failureText(failure, ExChat.messageNotFound))
                        } finally {
                            if (screen.jump === lookup) {
                                lookup.loading = null
                                screen.replaceJump()
                            }
                        }
                    }
                }
            },
            onClear = {
                if (screen.resolvingUnread) screen.replaceJump()
                jumps.clear(kind)
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UnreadJumpButton(kind: UnreadJump, count: Int, onClick: () -> Unit, onClear: () -> Unit) {
    var menuOpen by remember { mutableStateOf(false) }
    BadgedBox(badge = { Badge { Text(badgeCount(count)) } }) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shadowElevation = 3.dp,
            modifier = Modifier
                .size(40.dp)
                .combinedClickable(
                    role = Role.Button,
                    onLongClickLabel = ExChat.markAllAsRead,
                    onLongClick = { menuOpen = true },
                    onClick = onClick
                )
                .semantics { contentDescription = ExChat.jumpToRemaining(kind.title, count) }
        ) {
            Box(contentAlignment = Alignment.Center) { Text(kind.sign, fontWeight = FontWeight.Bold) }
        }
        PageMenu(menuOpen, { menuOpen = false }) {
            DropdownMenuItem(
                text = { Text(ExChat.markAllAsRead) },
                leadingIcon = { Icon(ExpressiveIcons.DoneAll, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onClick = { menuOpen = false; onClear() }
            )
        }
    }
}
