package org.telegram.ui.expressive

import androidx.compose.runtime.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC

/** UnknownTopics keeps message-level evidence for filtering, with no exact number for the UI. */
internal enum class DialogBadgeUnit { Items, Topics, UnknownTopics }

internal data class DialogBadges(
    val unread: Int = 0,
    val mentions: Int = 0,
    val reactions: Int = 0,
    val unit: DialogBadgeUnit = DialogBadgeUnit.Items
)

private fun DialogBadges.withEvidence(other: DialogBadges?) = DialogBadges(
    maxOf(unread, other?.unread ?: 0, 0),
    maxOf(mentions, other?.mentions ?: 0, 0),
    maxOf(reactions, other?.reactions ?: 0, 0)
)

/** Storage queue only. A dialog total and a sum of topic rows can describe the same messages. */
internal fun storedForumEvidence(database: SQLiteDatabase, dialogIds: Collection<Long>): Map<Long, DialogBadges> {
    val evidence = HashMap<Long, DialogBadges>()
    for (batch in dialogIds.filter { it < 0 }.distinct().chunked(250)) {
        val ids = batch.joinToString(",")
        val cursor = database.queryFinalized(
            """SELECT did, unread_count, unread_count_i, unread_reactions FROM dialogs WHERE did IN ($ids)
               UNION ALL
               SELECT did, SUM(CASE WHEN top_message > 0 AND top_message <= max_read_id THEN 0 ELSE MAX(0, unread_count) END),
                      SUM(MAX(0, unread_mentions)), SUM(MAX(0, unread_reactions))
               FROM topics WHERE did IN ($ids) AND topic_id > 0 GROUP BY did"""
        )
        try {
            fun count(index: Int) = cursor.longValue(index).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            while (cursor.next()) {
                val id = cursor.longValue(0)
                val counts = DialogBadges(count(1), count(2), count(3)).withEvidence(evidence[id])
                if (counts.unread > 0 || counts.mentions > 0 || counts.reactions > 0) evidence[id] = counts
            }
        } finally { cursor.dispose() }
    }
    return evidence
}

/** A snapshot for the current login. Typing, presence and avatar changes do not query SQLite. */
@Composable
internal fun rememberForumEvidence(
    account: DialogAccount,
    main: List<TLRPC.Dialog>,
    archived: List<TLRPC.Dialog>
): Map<Long, DialogBadges> {
    val reset = rememberNotificationRevision(account.slot, NotificationCenter.onDatabaseReset, NotificationCenter.appDidLogout)
    val revision = rememberNotificationRevision(
        account.slot, NotificationCenter.topicsDidLoaded, NotificationCenter.dialogsNeedReload,
        NotificationCenter.dialogsUnreadReactionsCounterChanged, NotificationCenter.updateInterfaces
    ) { id, args ->
        id != NotificationCenter.updateInterfaces || isInterfaceUpdate(id, args,
            MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE or MessagesController.UPDATE_MASK_NEW_MESSAGE or
                MessagesController.UPDATE_MASK_REACTIONS_READ)
    }
    var evidence by remember(account, reset) { mutableStateOf<Map<Long, DialogBadges>>(emptyMap()) }
    val pending = remember(account, main, archived, reset, revision) {
        val controller = MessagesController.getInstance(account.slot)
        (main.asSequence() + archived.asSequence()).mapNotNullTo(HashSet<Long>()) { dialog ->
            if (dialog.id >= 0 || dialog is TLRPC.TL_dialogCommunity) return@mapNotNullTo null
            val chat = controller.getChat(-dialog.id) ?: return@mapNotNullTo null
            dialog.id.takeIf { chat.forum && !chat.monoforum && !controller.topicsController.hasCompleteTopicCounters(chat.id) }
        }
    }
    LaunchedEffect(account, reset, pending, revision) {
        val context = currentCoroutineContext()
        val result = if (pending.isEmpty()) emptyMap() else {
            readStorage<Map<Long, DialogBadges>>(ChatKey(account, account.userId), emptyMap()) { db ->
                if (context.isActive) storedForumEvidence(db, pending) else emptyMap()
            }
        }
        if (context.isActive && account.isCurrent()) evidence = result
    }
    return evidence
}

/**
 * A partial page overlaps the dialog counters. Compare like units independently, including muted topics.
 * Once all topics are known, their individual read cursors take precedence over stale dialog totals.
 */
internal fun forumBadges(
    totals: DialogBadges,
    loaded: List<TLRPC.TL_forumTopic>?,
    endReached: Boolean,
    storedEvidence: DialogBadges? = null
): DialogBadges {
    val evidence = totals.withEvidence(storedEvidence)
    if (loaded.isNullOrEmpty()) return evidence.copy(unit = DialogBadgeUnit.UnknownTopics)
    val complete = endReached && loaded.all(TopicsController::hasValidTopicCounters)
    val seen = HashSet<Int>()
    var unread = 0L
    var mentions = 0L
    var reactions = 0L
    fun units(count: Int) = if (complete) count.coerceIn(0, 1) else count.coerceAtLeast(0)
    for (topic in loaded) {
        if (topic.id <= 0 || topic is TLRPC.TL_forumTopicDeleted || !seen.add(topic.id)) continue
        if (topic.top_message <= 0 || topic.top_message > topic.read_inbox_max_id) unread += units(topic.unread_count)
        mentions += units(topic.unread_mentions_count)
        reactions += units(topic.unread_reactions_count)
    }
    fun count(total: Int, known: Long): Int =
        if (complete) known.toInt() else maxOf(total, known.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    return DialogBadges(
        count(evidence.unread, unread), count(evidence.mentions, mentions), count(evidence.reactions, reactions),
        unit = if (complete) DialogBadgeUnit.Topics else DialogBadgeUnit.UnknownTopics
    )
}

internal fun dialogBadges(
    slot: Int, dialog: TLRPC.Dialog, chat: TLRPC.Chat?, storedEvidence: DialogBadges? = null
): DialogBadges {
    val totals = DialogBadges(dialog.unread_count, dialog.unread_mentions_count, dialog.unread_reactions_count)
    if (chat?.forum != true || chat.monoforum || dialog is TLRPC.TL_dialogCommunity) return totals
    val topics = MessagesController.getInstance(slot).topicsController
    return forumBadges(totals, topics.getTopics(chat.id), topics.hasCompleteTopicCounters(chat.id), storedEvidence)
}

/** Native unread checks cover loaded messages and mentions, but omit reactions and any missing pages. */
internal fun hasExtraForumUnread(badges: DialogBadges?): Boolean {
    if (badges == null) return false
    return when (badges.unit) {
        DialogBadgeUnit.UnknownTopics -> badges.unread > 0 || badges.mentions > 0 || badges.reactions > 0
        DialogBadgeUnit.Topics -> badges.reactions > 0
        DialogBadgeUnit.Items -> false
    }
}

/** An encrypted chat belongs to its partner's folders. Its own ID still identifies the row and the conversation. */
internal inline fun folderPeerId(dialogId: Long, encryptedUser: (Int) -> Long?): Long? =
    if (DialogObject.isEncryptedDialog(dialogId)) encryptedUser(DialogObject.getEncryptedChatId(dialogId))?.takeIf(DialogObject::isUserDialog)
    else dialogId

/** Shared by the folder chips, their membership checks and the visible rows for one list revision. */
internal class DialogListBadges(
    private val account: AccountInstance,
    private val storedEvidence: Map<Long, DialogBadges> = emptyMap()
) {
    private val controller = account.messagesController
    private val forums = HashMap<Long, DialogBadges>()

    private fun forum(
        dialog: TLRPC.Dialog,
        chat: TLRPC.Chat? = if (dialog.id < 0) controller.getChat(-dialog.id) else null
    ): DialogBadges? {
        if (chat?.forum != true || chat.monoforum || dialog is TLRPC.TL_dialogCommunity) return null
        return forums.getOrPut(dialog.id) {
            dialogBadges(account.currentAccount, dialog, chat, storedEvidence[dialog.id])
        }
    }

    fun badges(dialog: TLRPC.Dialog, chat: TLRPC.Chat?): DialogBadges =
        forum(dialog, chat) ?: dialogBadges(account.currentAccount, dialog, chat)

    fun isUnread(dialog: TLRPC.Dialog): Boolean {
        val badges = forum(dialog) ?: return controller.isDialogUnreadForList(dialog)
        return dialog.unread_mark || badges.unread > 0 || badges.mentions > 0 || badges.reactions > 0
    }

    fun isPendingForum(dialog: TLRPC.Dialog): Boolean =
        forum(dialog)?.unit == DialogBadgeUnit.UnknownTopics

    fun count(dialogs: List<TLRPC.Dialog>, filter: MessagesController.DialogFilter? = null): Int =
        unreadFolderCount(dialogs) { dialog ->
            isUnread(dialog) && (filter == null || runCatching { includes(filter, dialog) }.getOrDefault(false))
        }

    fun includes(filter: MessagesController.DialogFilter, dialog: TLRPC.Dialog): Boolean {
        // Use the same topic snapshot for exclude_read and the native mention exception to exclude_muted.
        val badges = forum(dialog)
        val peerId = folderPeerId(dialog.id) { controller.getEncryptedChat(it)?.user_id } ?: return false
        return filter.includesDialog(account, peerId, dialog, hasExtraForumUnread(badges),
            badges?.mentions ?: dialog.unread_mentions_count)
    }
}

/** An unread chat contributes once per folder, even when it appears in both lists during an archive move. */
internal inline fun unreadFolderCount(dialogs: List<TLRPC.Dialog>, unread: (TLRPC.Dialog) -> Boolean): Int {
    val ids = HashSet<Long>()
    for (dialog in dialogs) if (unread(dialog)) ids.add(dialog.id)
    return ids.size
}

/** Load disk cursors before the first online page. A pending online request runs once the cache returns. */
internal fun preloadForumTopics(slot: Int, dialogId: Long) {
    if (dialogId >= 0) return
    val controller = MessagesController.getInstance(slot)
    val chat = controller.getChat(-dialogId) ?: return
    val topics = controller.topicsController
    if (!chat.forum || topics.getTopics(chat.id) != null) return
    val offline = ConnectionsManager.getInstance(slot).connectionState == ConnectionsManager.ConnectionStateWaitingForNetwork
    if (!offline && !chat.monoforum) topics.loadTopics(chat.id, true, TopicsController.LOAD_TYPE_PRELOAD)
    topics.loadTopics(chat.id, offline, TopicsController.LOAD_TYPE_PRELOAD)
}

/**
 * Visible partial forums may have come from disk or a single-topic lookup. Ask for at most one
 * more page on entry or reconnect. Never walk the entire forum just to display a badge.
 */
internal fun preloadForumBadge(account: DialogAccount, dialogId: Long, offline: Boolean) {
    if (dialogId >= 0 || !account.isCurrent()) return
    val controller = MessagesController.getInstance(account.slot)
    val topics = controller.topicsController
    val chatId = -dialogId
    val chat = controller.getChat(chatId) ?: return
    if (!chat.forum || chat.monoforum || topics.hasCompleteTopicCounters(chatId)) return
    if (topics.getTopics(chatId) == null) topics.loadTopics(chatId, true, TopicsController.LOAD_TYPE_PRELOAD)
    if (!offline) topics.loadTopics(chatId)
}

/** Only a real unread topic end is a read boundary. No read receipts are derived from dialog totals. */
internal fun unreadTopicEnds(topics: List<TLRPC.TL_forumTopic>): List<TLRPC.TL_forumTopic> =
    topics.filter { topic ->
        topic.id > 0 && topic !is TLRPC.TL_forumTopicDeleted && !topic.isShort &&
            topic.unread_count > 0 && topic.top_message in 1 until Int.MAX_VALUE &&
            topic.top_message > topic.read_inbox_max_id
    }.distinctBy { it.id }

private fun unreadTopics(slot: Int, dialogId: Long): List<TLRPC.TL_forumTopic> {
    val controller = MessagesController.getInstance(slot)
    if (dialogId >= 0 || controller.getChat(-dialogId)?.forum != true) return emptyList()
    return unreadTopicEnds(controller.topicsController.getTopics(-dialogId).orEmpty())
}

/** Marks the topics of a forum as read to their ends, those that [which] picks among the unread ones that are loaded. */
internal fun readForumTopics(slot: Int, dialogId: Long, which: (TLRPC.TL_forumTopic) -> Boolean = { true }) {
    for (topic in unreadTopics(slot, dialogId)) {
        if (!which(topic)) continue
        MessagesController.getInstance(slot)
            .markDialogAsRead(dialogId, topic.top_message, 0, topic.topMessage?.date ?: 0, false, topic.id.toLong(), 0, true, 0)
    }
}

/** The last messages of the unread topics, while a forum shows all messages in one list. Who sees such a message has read its topic. */
@Composable
internal fun rememberUnreadTopicEnds(key: ChatKey?): Set<Int> {
    if (key == null || key.topicId != 0L || key.dialogId >= 0) return emptySet()
    val revision = rememberNotificationRevision(key.account.slot, NotificationCenter.topicsDidLoaded) { _, args -> args.firstOrNull() == -key.dialogId }
    return remember(key, revision) { unreadTopics(key.account.slot, key.dialogId).mapTo(HashSet()) { it.top_message } }
}
