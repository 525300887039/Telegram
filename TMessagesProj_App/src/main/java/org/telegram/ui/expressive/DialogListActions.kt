package org.telegram.ui.expressive

import android.os.Looper
import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

/** Callbacks isolate dialog-level mutations for both live accounts and offline tests. */
internal class DialogListActions(
    val pin: suspend (Long, Boolean) -> Unit = { _, _ -> },
    val mute: suspend (Long, Boolean) -> Unit = { _, _ -> },
    val archive: suspend (List<Long>, Boolean) -> Unit = { _, _ -> },
    val markRead: suspend (List<Long>, Boolean) -> Unit = { _, _ -> },
    val delete: suspend (Long, Boolean, Boolean) -> Unit = { _, _, _ -> },
    /** Whether clearing the history of this chat only drops the copy on this device. */
    val clearsCacheOnly: (Long) -> Boolean = { false }
)

/** The server keeps the history of a channel and of a public group for everybody, so it cannot be cleared for one member. */
internal fun clearsCacheOnly(chat: TLRPC.Chat?): Boolean =
    ChatObject.isChannel(chat) && (chat?.megagroup != true || ChatObject.isPublic(chat))

/** Why one more chat cannot be pinned, or null if it can. The server turns down what is over the limit, but nobody would hear of it. */
internal fun pinLimitError(pinned: Int, limit: Int): String? =
    if (pinned < limit) null else ExDialogs.youCanPinAtMostChats(limit)

/** Secret chats are pinned on this device only and have a limit of their own. */
private fun checkPinLimit(slot: Int, dialogId: Long) {
    val controller = MessagesController.getInstance(slot)
    val dialog = controller.dialogs_dict.get(dialogId) ?: return
    if (dialog.pinned) return
    val secret = isSecretDialog(dialogId)
    val pinned = controller.getDialogs(dialog.folder_id).count { it.pinned && it !is TLRPC.TL_dialogFolder && isSecretDialog(it.id) == secret }
    val premium = UserConfig.getInstance(slot).isPremium
    val limit = when {
        dialog.folder_id != 0 -> if (premium) controller.maxFolderPinnedDialogsCountPremium else controller.maxFolderPinnedDialogsCountDefault
        premium -> controller.config.maxPinnedDialogsCountPremium.get()
        else -> controller.config.maxPinnedDialogsCountDefault.get()
    }
    pinLimitError(pinned, limit)?.let { error(it) }
}

/** Whether the passcode hides the app now, or is about to. */
internal fun appLocked(): Boolean =
    SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter || AndroidUtilities.needShowPasscode(false)

internal fun dialogAccountIdentityValid(account: DialogAccount): Boolean = account.isCurrent() && !appLocked()

/** Whether [this] is the account in front, still signed in as before, while the app is not locked. */
internal fun DialogAccount.isActive(): Boolean = UserConfig.selectedAccount == slot && dialogAccountIdentityValid(this)

internal fun nativeDialogListActions(account: DialogAccount, folderId: Int = 0): DialogListActions {
    val controller = MessagesController.getInstance(account.slot)
    val notifications = NotificationsController.getInstance(account.slot)
    fun checkActiveAccount() {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(dialogAccountIdentityValid(account)) { ExDialogs.accountOrLockStateChangedPlease }
        check(UserConfig.selectedAccount == account.slot) { ExDialogs.switchToThisAccountInTelegram }
    }
    return DialogListActions(
        pin = pinLabel@{ dialogId, pin ->
            checkActiveAccount()
            if (folderId > 0) {
                // P1-11: inside a custom folder, pins belong to that filter (pinned_peers), not the main list.
                pinDialogInFolder(account.slot, folderId, dialogId, pin)
                return@pinLabel
            }
            if (pin) checkPinLimit(account.slot, dialogId)
            val peer = controller.getInputPeer(dialogId)
            val ok = controller.pinDialog(dialogId, pin, peer, 0)
            if (pin && !ok) {
                error(ExDialogs.thisChatCannotBePinned)
            }
        },
        mute = { dialogId, mute ->
            checkActiveAccount()
            notifications.muteDialog(dialogId, 0, mute)
        },
        archive = { dialogIds, archive ->
            checkActiveAccount()
            val allowed = dialogIds.filter { it != account.userId && (DialogObject.isUserDialog(it) || DialogObject.isChatDialog(it)) }
            check(allowed.isNotEmpty()) { ExDialogs.specialChatsLikeSavedMessagesCannot }
            val folderId = if (archive) 1 else 0
            val peers = ArrayList<TLRPC.TL_inputFolderPeer>(allowed.size)
            allowed.forEach { id ->
                val inputPeer = controller.inputPeerOrNull(id)
                if (inputPeer != null) {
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
                    // Every topic of a forum has to be read by itself.
                    if (controller.isForum(dialogId) || controller.isMonoForumWithManageRights(dialogId)) {
                        if (controller.topicsController.getTopics(-dialogId).isNullOrEmpty()) controller.markAllTopicsAsRead(dialogId)
                        else readForumTopics(account.slot, dialogId)
                    }
                    clearMentionAndReactionBadges(account.slot, dialogId)
                } else {
                    val peer = controller.getInputPeer(dialogId)
                    controller.markDialogAsUnread(dialogId, peer, 0)
                }
            }
        },
        delete = { dialogId, onlyHistory, revoke ->
            checkActiveAccount()
            when {
                !onlyHistory -> leaveAndDeleteDialog(account, dialogId, revoke)
                clearsCacheOnly(controller.getChat(-dialogId)) -> controller.deleteDialog(dialogId, 2, false)
                else -> {
                    controller.deleteDialog(dialogId, 1, revoke)
                    clearDialogCopies(account, dialogId)
                }
            }
        },
        clearsCacheOnly = { dialogId -> dialogId < 0 && clearsCacheOnly(controller.getChat(-dialogId)) }
    )
}

/** What has to happen on the server before a chat may disappear from the list. */
internal enum class DialogExit { DeleteOnly, LeaveGroup, LeaveChannel, OwnerMustDecide }

internal fun dialogExitFor(chat: TLRPC.Chat?): DialogExit = when {
    ChatObject.isNotInChat(chat) || ChatObject.isMonoForum(chat) -> DialogExit.DeleteOnly
    !ChatObject.isChannel(chat) -> DialogExit.LeaveGroup
    // The server hands a channel to somebody else when its owner leaves. Never do that as a side effect.
    chat?.creator == true -> DialogExit.OwnerMustDecide
    else -> DialogExit.LeaveChannel
}

/** The server no longer counts us as a member, so only the local dialog is left to remove. */
internal fun isAlreadyOutOfChat(error: ExpressiveRpcException): Boolean =
    error.rpcText == "USER_NOT_PARTICIPANT" || error.rpcText == "CHANNEL_PRIVATE"

/**
 * Leaves a group or channel, then removes its dialog. MessagesController.deleteDialog alone only clears the local copy
 * of a channel: the account stays a member and the chat comes back with the next message.
 */
internal suspend fun leaveAndDeleteDialog(account: DialogAccount, dialogId: Long, revoke: Boolean) {
    val controller = MessagesController.getInstance(account.slot)
    val chat = if (DialogObject.isChatDialog(dialogId)) controller.getChat(-dialogId) else null
    val request: TLObject? = when (dialogExitFor(chat)) {
        DialogExit.DeleteOnly -> null
        DialogExit.LeaveGroup -> TLRPC.TL_messages_deleteChatUser().apply {
            chat_id = -dialogId
            user_id = TLRPC.TL_inputUserSelf()
            revoke_history = true
        }
        DialogExit.LeaveChannel -> TLRPC.TL_channels_leaveChannel().apply { channel = MessagesController.getInputChannel(chat) }
        DialogExit.OwnerMustDecide ->
            error(ExDialogs.youAreTheOwnerLeavingWill)
    }
    if (request != null) {
        val updates = try {
            sendTimedExpressiveRpc(account.slot, request, ExDialogs.networkTimedOutCouldnTConfirm)
        } catch (e: ExpressiveRpcException) {
            if (!isAlreadyOutOfChat(e)) error(failureText(e, ExDialogs.failedToLeave))
            null
        }
        check(account.isCurrent()) { ExDialogs.accountStateChangedPleaseReopenThe }
        (updates as? TLRPC.Updates)?.let { controller.processUpdates(it, false) }
    }
    controller.deleteDialog(dialogId, 0, revoke)
    clearDialogCopies(account, dialogId)
}

internal fun clearDialogCopies(account: DialogAccount, dialogId: Long) {
    ChatDraftStore.open(org.telegram.messenger.ApplicationLoader.applicationContext)
        .clearSubmittedCopies(ChatKey(account, dialogId), allTopics = true)
}

/** P1-11: pin / unpin a dialog inside a custom folder (messages.updateDialogFilter with new pinned_peers). */
internal suspend fun pinDialogInFolder(slot: Int, folderId: Int, dialogId: Long, pin: Boolean) {
    val controller = MessagesController.getInstance(slot)
    val filter = controller.dialogFilters.firstOrNull { !it.isDefault() && it.id == folderId }
        ?: error(ExDialogs.foldersArenTLoadedYetPlease)
    check(!filter.locked) { ExDialogs.thisFolderIsLockedPremiumExpired }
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
