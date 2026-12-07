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
        !AndroidUtilities.needShowPasscode(false)

internal fun nativeDialogListActions(account: DialogAccount, folderId: Int = 0): DialogListActions {
    val controller = MessagesController.getInstance(account.slot)
    val notifications = NotificationsController.getInstance(account.slot)
    fun checkActiveAccount() {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(dialogAccountIdentityValid(account)) { "账号或锁定状态已变化，请重新打开列表。" }
        check(UserConfig.selectedAccount == account.slot) { "请先在 Telegram 主界面切换到此账号，再操作会话。" }
    }
    return DialogListActions(
        pin = pinLabel@{ dialogId, pin ->
            checkActiveAccount()
            if (folderId > 0) {
                // P1-11: inside a custom folder, pins belong to that filter (pinned_peers), not the main list.
                pinDialogInFolder(account.slot, folderId, dialogId, pin)
                return@pinLabel
            }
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
                    if (isSecretDialog(dialogId) && (topId < 0 || maxDate > 0)) {
                        controller.markDialogAsRead(dialogId, 0, topId.takeIf { it < 0 } ?: 0, maxDate, false, 0L, 0, true, 0)
                    } else if (!isSecretDialog(dialogId) && topId > 0) {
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

/** P1-11: pin / unpin a dialog inside a custom folder (messages.updateDialogFilter with new pinned_peers). */
internal suspend fun pinDialogInFolder(slot: Int, folderId: Int, dialogId: Long, pin: Boolean) {
    val controller = MessagesController.getInstance(slot)
    val filter = controller.dialogFilters.firstOrNull { !it.isDefault() && it.id == folderId }
        ?: error("文件夹尚未加载，请稍后重试。")
    check(!filter.locked) { "该文件夹已锁定（Premium 已过期），无法修改。" }
    val sp = filter.pinnedDialogs
    val currentPinned = (0 until sp.size()).map { sp.keyAt(it) to sp.valueAt(it) }.sortedBy { it.second }.map { it.first }
    val nextPinned = updateFolderPinnedIds(currentPinned, dialogId, pin)
    val remote = runCatching {
        (sendExpressiveRpc(slot, TLRPC.TL_messages_getDialogFilters()) as? TLRPC.TL_messages_dialogFilters)
            ?.filters?.firstOrNull { it.id == folderId && it !is TLRPC.TL_dialogFilterDefault }
    }.getOrNull()
    val include = remote?.include_peers?.toList()
        ?: buildInputPeersFromIds(controller, filter.alwaysShow.filter { it !in currentPinned && it !in nextPinned })
    val exclude = (remote as? TLRPC.TL_dialogFilter)?.exclude_peers?.toList()
        ?: buildInputPeersFromIds(controller, filter.neverShow)
    val tlFilter = buildTlDialogFilterFromInternalFlags(
        id = folderId,
        title = filter.name.orEmpty(),
        internalFlags = filter.flags,
        pinned = buildInputPeersFromIds(controller, nextPinned),
        include = include,
        exclude = exclude,
        existingColor = filter.color,
        remote = remote,
        existingTitleEntities = filter.entities,
        existingTitle = filter.name
    )
    sendExpressiveRpc(slot, TLRPC.TL_messages_updateDialogFilter().apply {
        flags = 1
        id = folderId
        this.filter = asUpdatableDialogFilter(tlFilter)
    })
    controller.loadRemoteFilters(true)
}
