package org.telegram.debug

import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.AccountInstance
import org.telegram.messenger.MessagesController
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.NotificationsController
import org.telegram.tgnet.TLRPC
import org.telegram.ui.expressive.DialogBadges
import org.telegram.ui.expressive.DialogListBadges
import org.telegram.ui.expressive.storedForumEvidence

/** Called by the signed-out instrumentation host. All dialog and topic SQL uses the in-memory fixture. */
internal fun ReadOnlyDialogsCheck.checkStoredForumEvidence() {
    val db = SQLiteDatabase(":memory:")
    fun execute(sql: String) {
        val statement = db.executeFast(sql)
        try { statement.step() } finally { statement.dispose() }
    }
    try {
        MessagesStorage.createTables(db)
        execute("INSERT INTO dialogs(did, unread_count, unread_count_i, unread_reactions) VALUES (-1, 2, 8, 0), (-2, 0, 0, 3)")
        execute("""INSERT INTO topics(did, topic_id, top_message, max_read_id, unread_count, unread_mentions, unread_reactions)
            VALUES (-1, 1, 10, 2, 4, 1, 0), (-1, 7, 11, 3, 2, 2, 4), (-1, 9, 25, 25, 5, 1, 2),
                   (-1, 0, 15, 0, 99, 99, 99), (-3, 11, 95, 90, 1, 0, 0), (-4, 1, 12, 0, 1, 1, 1)""")
        val ids = listOf(-1L, -2L, -3L, -1L, 1L)
        check(storedForumEvidence(db, ids) == mapOf(
            -1L to DialogBadges(6, 8, 6), -2L to DialogBadges(reactions = 3), -3L to DialogBadges(unread = 1)
        ))
        val did = -923405L
        execute("INSERT INTO dialogs(did, unread_count, unread_count_i, unread_reactions) VALUES ($did, 0, 0, 0)")
        execute("INSERT INTO topics(did, topic_id, unread_count, unread_mentions, unread_reactions) VALUES ($did, 11, 0, 2, 0)")
        val mentions = storedForumEvidence(db, listOf(did))
        check(mentions[did] == DialogBadges(mentions = 2))
        onMain { runCatching { checkMutedForum(did, mentions) } }.getOrThrow()
        execute("UPDATE topics SET unread_count = 0, unread_mentions = 0, unread_reactions = 0")
        execute("DELETE FROM dialogs")
        check(storedForumEvidence(db, ids).isEmpty())
        check(storedForumEvidence(db, emptyList()).isEmpty())
    } finally { db.close() }
    onMain { runCatching { checkOfflineAccess() } }.getOrThrow()
}

private fun checkMutedForum(did: Long, evidence: Map<Long, DialogBadges>) {
    val account = AccountInstance.getInstance(0)
    val controller = account.messagesController
    val peer = TLRPC.TL_channel().apply { id = -did; megagroup = true; forum = true }
    val dialog = TLRPC.TL_dialog().apply { id = did }
    val filter = MessagesController.DialogFilter().apply {
        flags = MessagesController.DIALOG_FILTER_FLAG_GROUPS or MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_MUTED or
            MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_READ
    }
    val settings = MessagesController.getNotificationsSettings(0)
    val key = "notify2_" + NotificationsController.getSharedPrefKey(did, 0)
    val oldMute = if (settings.contains(key)) settings.getInt(key, -1) else null
    val previous = controller.getChats().put(peer.id, peer)
    try {
        settings.edit().putInt(key, 2).apply()
        check(controller.isDialogMuted(did, 0))
        val badges = DialogListBadges(account, evidence)
        check(!filter.includesDialog(account, did, dialog, true))
        check(badges.includes(filter, dialog))
        check(badges.count(listOf(dialog, dialog), filter) == 1)
        check(dialog.unread_mentions_count == 0 && !filter.includesDialog(account, did, dialog, true))
        for (other in listOf(DialogBadges(unread = 1), DialogBadges(reactions = 1))) {
            check(!DialogListBadges(account, mapOf(did to other)).includes(filter, dialog))
        }
        filter.neverShow.add(did)
        check(!badges.includes(filter, dialog))
        filter.neverShow.clear()
        dialog.folder_id = 1
        filter.flags = filter.flags or MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED
        check(!badges.includes(filter, dialog))
        filter.alwaysShow.add(did)
        check(badges.includes(filter, dialog))
    } finally {
        if (previous == null) controller.getChats().remove(peer.id) else controller.getChats().put(peer.id, previous)
        val restore = settings.edit()
        if (oldMute == null) restore.remove(key) else restore.putInt(key, oldMute)
        restore.apply()
    }
}
