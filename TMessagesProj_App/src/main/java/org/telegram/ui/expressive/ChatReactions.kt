package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_update
import java.io.File

// ---- What can be picked ----

/** Telegram names its reactions without the variation selector, so the heart is this one character. */
private val HEART = Char(0x2764).toString()
internal val DEFAULT_QUICK_REACTIONS = listOf("👍", HEART, "🔥", "🎉", "👏", "😁").map { ReactionOption(it) }
private const val QUICK_REACTIONS = 8

/** What the menu offers first: the [favorites] as far as the chat allows them, then the others that it allows. */
internal fun quickReactions(allowed: List<ReactionOption>, favorites: List<ReactionOption>): List<ReactionOption> =
    (favorites.filter { it in allowed } + allowed).distinct().take(QUICK_REACTIONS)

/** A message takes only so many different reactions. After that, one can only join those that are there. */
internal fun reactionChoices(allowed: List<ReactionOption>, message: CachedMessage, maxDifferent: Int): List<ReactionOption> {
    val there = message.reactions.filterNot { it.paid }.map { it.reaction }
    return if (there.size < maxDifferent) allowed else there
}

// ---- The own reactions ----

/** The reactions of this account on [message], the oldest first. */
internal fun ownReactions(message: CachedMessage): List<ReactionOption> =
    message.source?.reactions?.results?.filter { it.chosen }?.sortedBy { it.chosen_order }?.mapNotNull { ReactionOption.fromTl(it.reaction) }
        ?: message.reactions.filter { it.chosen && !it.paid }.map { it.reaction }

/** What [chips] look like once the own reactions are [own]. */
internal fun withOwnReactions(chips: List<MessageReactionChip>, own: List<ReactionOption>): List<MessageReactionChip> {
    val there = chips.mapNotNull { chip ->
        if (chip.paid) return@mapNotNull chip
        val chosen = chip.reaction in own
        val count = chip.count + (if (chosen) 1 else 0) - (if (chip.chosen) 1 else 0)
        chip.copy(count = count, chosen = chosen).takeIf { count > 0 }
    }
    val added = own.filter { option -> chips.none { !it.paid && it.reaction == option } }
    return there + added.map { MessageReactionChip(it.emoji, 1, chosen = true, customDocumentId = it.documentId) }
}

private const val SHOWN_PATIENCE_MS = 3_000L

/**
 * The own reactions as they were picked, ahead of Telegram. A pick shows at once, and goes back if it is refused. Taps on a
 * message whose request is still on its way wait for it, and only the last of them is sent then. Main thread only.
 */
@Stable
internal class OwnReactions(
    private val send: suspend (CachedMessage, List<ReactionOption>) -> Unit,
    private val onRefused: (String) -> Unit
) {
    private val picks: SnapshotStateMap<Int, List<ReactionOption>> = mutableStateMapOf()
    private var loaded by mutableStateOf<List<CachedMessage>>(emptyList())

    /** The messages as Telegram has them. */
    fun update(messages: List<CachedMessage>) { if (loaded !== messages) loaded = messages }

    fun of(message: CachedMessage): List<ReactionOption> = picks[message.id] ?: ownReactions(message)
    fun chips(message: CachedMessage): List<MessageReactionChip> =
        picks[message.id]?.let { withOwnReactions(message.reactions, it) } ?: message.reactions

    fun toggle(message: CachedMessage, reaction: ReactionOption, max: Int) =
        pick(message, toggleReactionSelection(of(message), reaction, max))

    fun pick(message: CachedMessage, reactions: List<ReactionOption>) {
        val id = message.id
        val underWay = id in picks
        picks[id] = reactions
        if (!underWay) submissionScope.launch {
            try {
                var sent: List<ReactionOption>
                do {
                    sent = picks.getValue(id)
                    send(message, sent)
                    // Until the list has caught up, the chips would jump back.
                    withTimeoutOrNull(SHOWN_PATIENCE_MS) { snapshotFlow { picks[id] != sent || isShown(id, sent) }.first { it } }
                } while (picks[id] != sent)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { onRefused(reactionErrorText(failure)) }
            finally { picks.remove(id) }
        }
    }

    private fun isShown(id: Int, sent: List<ReactionOption>): Boolean {
        val row = loaded.firstOrNull { it.id == id } ?: return true
        return ownReactions(row).toSet() == sent.toSet()
    }
}

/** What to tell the reader when a reaction was not taken. */
internal fun reactionErrorText(failure: Throwable): String {
    val code = (failure as? ExpressiveRpcException)?.rpcText
        ?: return failureText(failure, ExChat.reactionNotSent)
    return when (code) {
        "REACTION_INVALID" -> ExChat.thisChatDoesnTAcceptThis
        "REACTIONS_TOO_MANY" -> ExChat.reactionVarietyLimitReachedOnThis
        "PREMIUM_ACCOUNT_REQUIRED" -> ExChat.thisReactionRequiresTelegramPremium
        "MESSAGE_ID_INVALID", "MSG_ID_INVALID" -> ExChat.thisMessageIsNoLongerAvailable
        "CHANNEL_PRIVATE", "CHAT_WRITE_FORBIDDEN", "CHAT_ADMIN_REQUIRED", "CHAT_RESTRICTED", "USER_BANNED_IN_CHANNEL" -> ExChat.youCannotReactInThisChat
        else -> failureText(failure, ExChat.reactionNotSent)
    }
}

/** Replaces the own reactions on [message]. An empty list takes them back. */
internal suspend fun nativeSetReactions(key: ChatKey, message: CachedMessage, reactions: List<ReactionOption>) {
    val controller = MessagesController.getInstance(key.account.slot)
    val peer = checkNotNull(controller.inputPeerOrNull(key.dialogId)) { ExChat.chatPeerIsNotLoadedYet }
    val request = TLRPC.TL_messages_sendReaction().apply {
        this.peer = peer
        msg_id = message.id
        flags = flags or 1
        add_to_recent = reactions.isNotEmpty()
        reactions.forEach { reaction.add(it.toTl()) }
    }
    val response = try {
        sendTimedExpressiveRpc(key.account.slot, request, ExChat.networkDidnTRespondReactionWasn, 15_000)
    } catch (failure: ExpressiveRpcException) {
        if (failure.rpcText != "MESSAGE_NOT_MODIFIED") throw failure
        return nativePollReactions(key, listOf(message)) // They are like that already, only not on this device.
    }
    if (response is TLRPC.Updates && key.account.isCurrent()) controller.processUpdates(response, false)
}

// ---- The reactions of others ----

/** Telegram reports reactions by itself only on the own messages. The official apps ask for those in view as often as this. */
internal const val REACTION_POLL_MS = 15_000L

/** Whether [new] shows something else than [old]. Every update is written to the database and loads the chat again. */
internal fun reactionsChanged(old: TLRPC.MessageReactions?, new: TLRPC.MessageReactions?): Boolean {
    if (new == null) return false
    fun counts(reactions: TLRPC.MessageReactions?) = reactions?.results.orEmpty().filter { it.count > 0 }
    fun name(reaction: TLRPC.Reaction?): Any? = ReactionOption.fromTl(reaction) ?: reaction?.javaClass
    if (counts(old).map { name(it.reaction) to it.count } != counts(new).map { name(it.reaction) to it.count }) return true
    // A min answer says nothing about the own ones.
    return !new.min && counts(old).filter { it.chosen }.map { name(it.reaction) } != counts(new).filter { it.chosen }.map { name(it.reaction) }
}

/** Asks how the reactions on [messages] stand. Without an answer they stay as they are until the next time. */
internal suspend fun nativePollReactions(key: ChatKey, messages: List<CachedMessage>) {
    if (isSecretDialog(key.dialogId) || !permissionIdentityValid(key)) return
    val controller = MessagesController.getInstance(key.account.slot)
    val inputPeer = controller.inputPeerOrNull(key.dialogId) ?: return
    val request = TLRPC.TL_messages_getMessagesReactions().apply {
        peer = inputPeer
        id.addAll(messages.map { it.id })
    }
    val updates = try {
        withTimeoutOrNull(REACTION_POLL_MS) { sendExpressiveRpc(key.account.slot, request) } as? TLRPC.Updates ?: return
    } catch (_: ExpressiveRpcException) { return }
    if (!permissionIdentityValid(key)) return
    val known = messages.associateBy { it.id }
    updates.updates.removeAll { it is TL_update.TL_updateMessageReactions && !reactionsChanged(known[it.msg_id]?.source?.reactions, it.reactions) }
    if (updates.updates.isEmpty()) return
    updates.updates.forEach { (it as? TL_update.TL_updateMessageReactions)?.updateUnreadState = false }
    controller.processUpdates(updates, false)
}

internal data class ReactionUser(
    val peerId: Long, val name: String, val reaction: ReactionOption?, val kind: PeerKind = PeerKind.User, val avatar: File? = null
)
internal data class ReactionUsers(val users: List<ReactionUser>, val total: Int, val next: String? = null)

internal suspend fun nativeReactionUsers(key: ChatKey, message: CachedMessage, offset: String?): ReactionUsers {
    val controller = MessagesController.getInstance(key.account.slot)
    val request = TLRPC.TL_messages_getMessageReactionsList().apply {
        peer = controller.getInputPeer(key.dialogId)
        id = message.id
        limit = 50
        if (offset != null) { this.offset = offset; flags = flags or 2 }
    }
    val page = sendTimedExpressiveRpc(key.account.slot, request, ExProfile.networkDidnTRespondPleaseTry) as? TLRPC.TL_messages_messageReactionsList
        ?: error(ExChat.invalidReactionsResponsePleaseTryAgain)
    controller.putUsers(page.users, false)
    controller.putChats(page.chats, false)
    val users = withContext(Dispatchers.IO) {
        page.reactions.map { row ->
            val peerId = DialogObject.getPeerDialogId(row.peer_id)
            val chat = controller.getChat(-peerId)
            val peer = if (peerId > 0) controller.getUser(peerId) else chat
            ReactionUser(
                peerId, DialogObject.getDialogTitle(peer),
                if (row.reaction is TLRPC.TL_reactionPaid) ReactionOption(PAID_REACTION) else ReactionOption.fromTl(row.reaction),
                if (peerId > 0) PeerKind.User else if (ChatObject.isChannelAndNotMegaGroup(chat)) PeerKind.Channel else PeerKind.Group,
                localAvatarFile(key.account.slot, peer)
            )
        }
    }
    return ReactionUsers(users, page.count, page.next_offset?.takeIf { it.isNotEmpty() })
}

// ---- On the screen ----

/** The reactions to a message. A tap joins one or takes the own one back. */
@Composable
internal fun ReactionChips(account: DialogAccount, chips: List<MessageReactionChip>, onToggle: ((ReactionOption) -> Unit)?) {
    chips.forEach { chip ->
        val shape = RoundedCornerShape(12.dp)
        // Stars are paid for, which this app does not do.
        val toggle = if (chip.paid || onToggle == null) Modifier else Modifier.clip(shape).clickable(
            onClickLabel = if (chip.chosen) ExChat.removeReaction else ExChat.reactTheSame
        ) { onToggle(chip.reaction) }
        Surface(
            shape = shape,
            color = if (chip.chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = if (chip.chosen) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            modifier = toggle.semantics { selected = chip.chosen }
        ) {
            ReactionText(
                account,
                listOf(chip.reaction to chip.count.toString()),
                Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

/** The first reactions of the menu. Where they are too wide they scroll, and the way to the others stays in sight. */
@Composable
internal fun QuickReactionBar(
    account: DialogAccount, options: List<ReactionOption>, chosen: List<ReactionOption>, onPick: (ReactionOption) -> Unit, onMore: (() -> Unit)?
) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
            options.forEach { option ->
                val own = option in chosen
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (own) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.clickable(onClickLabel = if (own) ExChat.removeReaction else ExChat.react) { onPick(option) }.semantics { selected = own }
                ) {
                    ReactionText(
                        account, listOf(option to ""), Modifier.padding(horizontal = 10.dp, vertical = 6.dp), MaterialTheme.typography.titleMedium
                    )
                }
            }
        }
        if (onMore != null) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.clickable(onClickLabel = ExChat.moreReactions, onClick = onMore)
            ) {
                Text("＋", Modifier.padding(horizontal = 10.dp, vertical = 6.dp), style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

/** Who reacted, where Telegram tells. */
@Composable
internal fun ReactionUsersDialog(
    account: DialogAccount, load: suspend (offset: String?) -> ReactionUsers, onOpen: ((peerId: Long) -> Unit)?, onDismiss: () -> Unit
) {
    val list = remember { RowList<ReactionUser> { it.peerId to it.reaction } }
    val position = rememberLazyListState()
    var last by remember { mutableStateOf<ReactionUsers?>(null) }
    RowListEffect(list, position, Unit) { known ->
        val before = last?.takeIf { known.isNotEmpty() }
        // Telegram names a next page even after the last one.
        if (before != null && (before.next == null || known.size >= before.total)) emptyList()
        else load(before?.next).also { last = it }.users
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(last?.let { ExChat.reactedBy2(it.total) } ?: ExChat.reactedBy) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp), position) {
                items(list.rows.orEmpty()) { user ->
                    PeerRow(
                        user.name.ifBlank { ExGroup.user(user.peerId) }, user.peerId, user.kind, "", { onOpen?.invoke(user.peerId) }, enabled = onOpen != null,
                        avatarFile = user.avatar, end = { user.reaction?.let { ReactionText(account, listOf(it to ""), style = MaterialTheme.typography.titleMedium) } }
                    )
                }
                rowListEnd(list, ExChat.noReactionsYet)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(Ex.close) } }
    )
}
