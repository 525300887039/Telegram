package org.telegram.debug

import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import org.telegram.ui.expressive.*

/** Run on the signed-out host's main thread. No account database or network access is needed. */
internal fun checkOfflineAccess() {
    val controller = MessagesController.getInstance(0)
    val account = DialogAccount(0, 0, UserConfig.getInstance(0).loginTime)
    val request = OfflineDialogQuery(account, "猫", false)
    val uid = 923406L
    val did = -923407L
    fun user() = TLRPC.TL_user().apply { id = uid; first_name = "小猫" }
    fun group() = TLRPC.TL_channel().apply { id = -did; title = "猫群"; megagroup = true }
    fun dialog(targetId: Long) = TLRPC.TL_dialog().apply { id = targetId; unread_count = 1 }
    val restriction = TLRPC.TL_reastrictionReason().apply {
        platform = "all"
        reason = "offline_access_fixture"
        text = "禁止访问"
    }
    val memoryUser = user()
    val memoryChat = group()
    val diskUser = user()
    val diskChat = group()
    val userRow = DialogRow(uid, "小猫", 1, false)
    val chatRow = DialogRow(did, "猫群", 1, false, kind = PeerKind.Group)
    val savedUser = OfflineDialogBatch(listOf(dialog(uid)), users = mapOf(uid to diskUser))
    val savedChat = OfflineDialogBatch(listOf(dialog(did)), chats = mapOf(-did to diskChat))
    val absent = OfflineDialogBatch(emptyList())
    fun hit(batch: OfflineDialogBatch, loaded: DialogRow? = null, query: OfflineDialogQuery = request) =
        resolveOfflineDialogs(query, batch, loaded).rows.singleOrNull()?.id
    val previousUser = controller.getUsers().put(uid, memoryUser)
    val previousChat = controller.getChats().put(-did, memoryChat)
    val previousDialog = controller.dialogs_dict.get(uid)
    val previousGroup = controller.dialogs_dict.get(did)
    val previousMessage = controller.dialogMessage.get(uid)
    try {
        controller.dialogs_dict.remove(uid)
        controller.dialogs_dict.remove(did)
        controller.dialogMessage.remove(uid)
        check(hit(absent) == null && hit(savedUser, userRow) == null)
        for (loaded in listOf(false, true)) {
            if (loaded) {
                controller.dialogs_dict.put(uid, dialog(uid))
                controller.dialogs_dict.put(did, dialog(did))
            }
            val person = userRow.takeIf { loaded }
            val channel = chatRow.takeIf { loaded }
            check(hit(savedUser, person) == uid && hit(savedChat, channel) == did)
            for (peer in listOf(memoryUser, diskUser)) {
                peer.restriction_reason.add(restriction)
                check(hit(savedUser, person) == null)
                peer.restriction_reason.clear()
            }
            for (chat in listOf(memoryChat, diskChat)) {
                chat.banned_rights = TLRPC.TL_chatBannedRights().apply { view_messages = true }
                check(hit(savedChat, channel) == null)
                chat.banned_rights = null
                chat.restriction_reason.add(restriction)
                check(hit(savedChat, channel) == null)
                chat.restriction_reason.clear()
            }
        }
        // The live name may be ahead of the index. Only a disk-only hit needs both names to still match.
        diskUser.first_name = "小王"
        diskChat.title = "旧群"
        check(hit(savedUser) == null && hit(savedChat) == null)
        check(hit(savedUser, userRow) == uid && hit(savedChat, chatRow) == did)
        check(hit(absent, userRow) == uid && hit(absent, chatRow) == did)
        checkNotNull(controller.dialogs_dict.get(uid)).folder_id = 1
        check(hit(absent, userRow) == uid) { "An archived chat cannot be found" }
        checkNotNull(controller.dialogs_dict.get(uid)).folder_id = 0
        checkNotNull(controller.dialogs_dict.get(uid)).unread_count = 0
        check(hit(absent, userRow, request.copy(unread = true)) == null)
        checkNotNull(controller.dialogs_dict.get(uid)).unread_count = 1
        memoryUser.first_name = "小王"
        val preview = userRow.copy(name = "小王", preview = "猫图")
        check(hit(absent, preview) == null)
        val message = TLRPC.TL_message().apply {
            id = 11
            date = 1_700_000_000
            peer_id = TLRPC.TL_peerUser().apply { user_id = uid }
            from_id = peer_id
            this.message = "猫图"
        }
        controller.dialogMessage.put(uid, arrayListOf(MessageObject(0, message, false, false)))
        check(hit(absent, preview) == uid)
        message.message = "已撤回"
        check(hit(absent, preview) == null)
        check(controller.getUser(uid) === memoryUser && controller.getChat(-did) === memoryChat)
    } finally {
        if (previousMessage == null) controller.dialogMessage.remove(uid) else controller.dialogMessage.put(uid, previousMessage)
        if (previousDialog == null) controller.dialogs_dict.remove(uid) else controller.dialogs_dict.put(uid, previousDialog)
        if (previousGroup == null) controller.dialogs_dict.remove(did) else controller.dialogs_dict.put(did, previousGroup)
        if (previousUser == null) controller.getUsers().remove(uid) else controller.getUsers().put(uid, previousUser)
        if (previousChat == null) controller.getChats().remove(-did) else controller.getChats().put(-did, previousChat)
    }
}
