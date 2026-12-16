package org.telegram.ui.expressive

import androidx.compose.runtime.*
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC

/** The numbers on the badges of a chat in the list. */
internal data class DialogBadges(val unread: Int = 0, val mentions: Int = 0, val reactions: Int = 0)

/**
 * A forum counts the topics with something new, as soon as they are loaded. Every topic has counters of its own, and reading
 * one leaves those of the dialog alone.
 */
internal fun dialogBadges(slot: Int, dialog: TLRPC.Dialog, chat: TLRPC.Chat?): DialogBadges {
    val topics = MessagesController.getInstance(slot).topicsController
    if (chat?.forum != true || topics.getTopics(chat.id).isNullOrEmpty()) {
        return DialogBadges(dialog.unread_count, dialog.unread_mentions_count, dialog.unread_reactions_count)
    }
    val counts = topics.getForumUnreadCount(chat.id)
    return DialogBadges(counts[0], counts[1], counts[2])
}

/**
 * Loads the topics of a forum once. They come from the server if it can be reached: the copy in the database does not know
 * what was read elsewhere, and nothing would correct its counters later.
 */
internal fun preloadForumTopics(slot: Int, dialogId: Long) {
    if (dialogId >= 0) return
    val controller = MessagesController.getInstance(slot)
    if (controller.getChat(-dialogId)?.forum != true || controller.topicsController.getTopics(-dialogId) != null) return
    val offline = ConnectionsManager.getInstance(slot).connectionState == ConnectionsManager.ConnectionStateWaitingForNetwork
    controller.topicsController.loadTopics(-dialogId, offline, TopicsController.LOAD_TYPE_PRELOAD)
}

private fun unreadTopics(slot: Int, dialogId: Long): List<TLRPC.TL_forumTopic> {
    val controller = MessagesController.getInstance(slot)
    if (dialogId >= 0 || controller.getChat(-dialogId)?.forum != true) return emptyList()
    return controller.topicsController.getTopics(-dialogId).orEmpty().filter { it.unread_count > 0 }
}

/** Marks the topics of a forum as read to their ends, those that [which] picks among the unread ones that are loaded. */
internal fun readForumTopics(slot: Int, dialogId: Long, which: (TLRPC.TL_forumTopic) -> Boolean = { true }) {
    for (topic in unreadTopics(slot, dialogId)) {
        if (!which(topic)) continue
        MessagesController.getInstance(slot)
            .markDialogAsRead(dialogId, topic.top_message, 0, topic.topMessage?.date ?: 0, false, topic.id.toLong(), 0, true, 0)
        MessagesStorage.getInstance(slot).updateRepliesMaxReadId(-dialogId, topic.id.toLong(), topic.top_message, 0, true)
    }
}

/** The last messages of the unread topics, while a forum shows all messages in one list. Who sees such a message has read its topic. */
@Composable
internal fun rememberUnreadTopicEnds(key: ChatKey?): Set<Int> {
    if (key == null || key.topicId != 0L || key.dialogId >= 0) return emptySet()
    val revision = rememberNotificationRevision(key.account.slot, NotificationCenter.topicsDidLoaded) { _, args -> args.firstOrNull() == -key.dialogId }
    return remember(key, revision) { unreadTopics(key.account.slot, key.dialogId).mapTo(HashSet()) { it.top_message } }
}
