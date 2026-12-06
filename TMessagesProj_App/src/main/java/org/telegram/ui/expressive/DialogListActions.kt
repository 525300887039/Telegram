package org.telegram.ui.expressive

import android.os.Looper
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC

/** Callbacks isolate dialog-level mutations for both live accounts and offline tests. */
internal class DialogListActions(
    val pin: suspend (Long, Boolean) -> Unit = { _, _ -> },
    val mute: suspend (Long, Boolean) -> Unit = { _, _ -> },
    val archive: suspend (List<Long>, Boolean) -> Unit = { _, _ -> },
    val markRead: suspend (List<Long>, Boolean) -> Unit = { _, _ -> },
    val delete: suspend (Long, Boolean, Boolean) -> Unit = { _, _, _ -> }
)

internal fun dialogAccountIdentityValid(account: DialogAccount): Boolean =
    account.isCurrent() &&
        !SharedConfig.appLocked &&
        !SharedConfig.isWaitingForPasscodeEnter &&
        !AndroidUtilities.needShowPasscode(true)

internal fun nativeDialogListActions(account: DialogAccount): DialogListActions {
    val controller = MessagesController.getInstance(account.slot)
    val notifications = NotificationsController.getInstance(account.slot)
    fun checkActiveAccount() {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(dialogAccountIdentityValid(account)) { "账号或锁定状态已变化，请重新打开列表。" }
        check(UserConfig.selectedAccount == account.slot) { "请先在 Telegram 主界面切换到此账号，再操作会话。" }
    }
    return DialogListActions(
        pin = { dialogId, pin ->
            checkActiveAccount()
            val peer = controller.getInputPeer(dialogId)
            val ok = controller.pinDialog(dialogId, pin, peer, 0)
            if (pin && !ok) {
                error("置顶数量已达上限或该会话无法置顶。")
            }
        },
        mute = { dialogId, mute ->
            checkActiveAccount()
            notifications.muteDialog(dialogId, 0, mute)
        },
        archive = { dialogIds, archive ->
            checkActiveAccount()
            val allowed = dialogIds.filter { it != account.userId && (DialogObject.isUserDialog(it) || DialogObject.isChatDialog(it)) }
            check(allowed.isNotEmpty()) { "收藏消息等特殊会话不支持归档。" }
            val folderId = if (archive) 1 else 0
            val peers = ArrayList<TLRPC.TL_inputFolderPeer>(allowed.size)
            allowed.forEach { id ->
                val inputPeer = controller.getInputPeer(id)
                if (inputPeer != null && inputPeer !is TLRPC.TL_inputPeerEmpty) {
                    peers.add(TLRPC.TL_inputFolderPeer().apply {
                        peer = inputPeer
                        folder_id = folderId
                    })
                }
            }
            controller.addDialogToFolder(ArrayList(allowed), folderId, 0, peers.takeIf { it.isNotEmpty() }, 0)
        },
        markRead = { dialogIds, read ->
            checkActiveAccount()
            dialogIds.forEach { dialogId ->
                if (read) {
                    val dialog = controller.dialogs_dict.get(dialogId)
                    val topId = dialog?.top_message ?: 0
                    val maxDate = dialog?.last_message_date ?: 0
                    if (topId > 0) {
                        controller.markDialogAsRead(dialogId, topId, topId, maxDate, false, 0L, 0, true, 0)
                    } else if (dialog?.unread_mark == true) {
                        controller.markDialogAsUnread(dialogId, controller.getInputPeer(dialogId), 0)
                    }
                } else {
                    val peer = controller.getInputPeer(dialogId)
                    controller.markDialogAsUnread(dialogId, peer, 0)
                }
            }
        },
        delete = { dialogId, onlyHistory, revoke ->
            checkActiveAccount()
            controller.deleteDialog(dialogId, if (onlyHistory) 1 else 0, revoke)
        }
    )
}
