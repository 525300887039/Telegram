package org.telegram.ui.expressive

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class ForwardTarget(
    val dialogId: Long,
    val name: String,
    val kind: PeerKind = PeerKind.User,
    val avatarFile: File? = null,
    val topicId: Long = 0L,
    val topicTitle: String = "",
    /** What there is to say about it besides its name. */
    val about: String = ""
)

/** Callbacks isolate clipboard, reactions, edit, delete, pin, batch and forward actions for both live accounts and offline tests. */
internal class ChatMessageActions(
    val canEdit: (CachedMessage) -> Boolean = { false },
    val canDelete: (CachedMessage) -> Boolean = { false },
    val canDeleteForAll: (CachedMessage) -> Boolean = { false },
    /** Secret chats: deleting here always deletes the other side's copy too, so the dialogs only say so. */
    val alwaysDeletesForPeer: () -> Boolean = { false },
    val canForward: (CachedMessage) -> Boolean = { false },
    /** P1-3: protected chat + "send copy" enabled → forward as a copy without the forward header. */
    val forwardAsCopy: (CachedMessage) -> Boolean = { false },
    val canReact: (CachedMessage) -> Boolean = { false },
    /** The few that the menu offers first. */
    val quickReactions: (CachedMessage) -> List<ReactionOption> = { DEFAULT_QUICK_REACTIONS },
    val copyText: (CachedMessage) -> Unit = {},
    val editMessage: suspend (CachedMessage, String) -> Unit = { _, _ -> error(ExChat.editingNotSupported) },
    val deleteMessage: suspend (CachedMessage, Boolean) -> Unit = { _, _ -> error(ExChat.deleteNotSupported) },
    val forwardTargets: () -> List<ForwardTarget> = { emptyList() },
    val forwardMessage: suspend (CachedMessage, ForwardTarget) -> Unit = { _, _ -> error(ExChat.forwardingNotSupported) },
    val canCopy: (CachedMessage) -> Boolean = { true },
    val canPin: (CachedMessage) -> Boolean = { false },
    /** (message, unpin, oneSide, notify) */
    val pinMessage: suspend (CachedMessage, Boolean, Boolean, Boolean) -> Unit = { _, _, _, _ -> error(ExChat.pinningNotSupported) },
    val pinScope: () -> PinScope = { PinScope.Group },
    val copyBatch: (List<CachedMessage>) -> Unit = { list ->
        val first = list.firstOrNull() ?: error(ExChat.noMessagesToCopy)
        copyText(first)
    },
    val forwardBatch: suspend (List<CachedMessage>, ForwardTarget) -> Unit = { list, target ->
        list.forEach { forwardMessage(it, target) }
    },
    /** P2-B5: archived chats and contacts beyond [forwardTargets]; argument = dialog ids already listed. */
    val extraForwardTargets: (Set<Long>) -> List<ForwardTarget> = { emptyList() },
    /** Waits until [forwardTargets] has more chats than now. False when that was all. */
    val moreForwardTargets: suspend () -> Boolean = { false },
    /** Chats by their name, also those that neither list has. */
    val findForwardTargets: suspend (String) -> List<ForwardTarget> = { emptyList() },
    val forwardWithOptions: suspend (List<CachedMessage>, ForwardTarget, ForwardOptions) -> Unit = { list, target, _ ->
        forwardBatch(list, target)
    },
    val availableReactions: (CachedMessage) -> List<ReactionOption> = { emptyList() },
    /** How many reactions this account may leave on one message. */
    val maxReactions: () -> Int = { 1 },
    /** Replaces the own reactions on a message. */
    val setReactions: (suspend (CachedMessage, List<ReactionOption>) -> Unit)? = null,
    /** Asks how the reactions on these messages stand now. */
    val pollReactions: (suspend (List<CachedMessage>) -> Unit)? = null,
    /** Asks how the polls in these messages stand now. */
    val pollVotes: (suspend (List<CachedMessage>) -> Unit)? = null,
    /** Counts these messages as seen, and asks how often they were. */
    val countViews: (suspend (List<CachedMessage>) -> Unit)? = null,
    /** Asks for what these messages reply to. */
    val loadReplies: ((List<CachedMessage>) -> Unit)? = null,
    /** Who reacted, page by page: the second value is the offset of the page. */
    val reactionUsers: (suspend (CachedMessage, String?) -> ReactionUsers)? = null,
    val deleteBatch: suspend (List<CachedMessage>, Boolean) -> Unit = { list, forAll ->
        list.forEach { deleteMessage(it, forAll) }
    },
    /** Empty option list = retract vote. */
    val votePoll: (suspend (CachedMessage, List<ByteArray>) -> Unit)? = null,
    val canExportMedia: (CachedMessage) -> Boolean = { false },
    val openExternal: (suspend (CachedMessage) -> Unit)? = null,
    /** Offers the file of a message to other apps, to send it on from there. */
    val shareMedia: (suspend (CachedMessage) -> Unit)? = null,
    val saveMedia: (suspend (CachedMessage) -> Result<String>)? = null
)

internal fun copyTextToClipboard(context: Context, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: error(ExChat.systemClipboardIsUnavailable)
    manager.setPrimaryClip(ClipData.newPlainText("Telegram", text))
}

internal fun nativeForwardRestriction(account: DialogAccount, targetDialogId: Long, targetTopicId: Long = 0L): String? {
    if (!account.isCurrent()) return ExChat.accountLoggedOutOrReAuthenticated
    if (SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter) return ExChat.pleaseUnlockTelegramFirst
    if (UserConfig.selectedAccount != account.slot) return ExChat.switchToThisAccountInTelegram4
    val controller = MessagesController.getInstance(account.slot)
    if (!DialogObject.isUserDialog(targetDialogId) && !DialogObject.isChatDialog(targetDialogId)) return ExChat.targetChatDoesnTSupportForwarding
    if (controller.blockePeers.indexOfKey(targetDialogId) >= 0) return ExChat.targetChatIsBlockedCannotForward
    if (targetDialogId > 0) {
        val user = controller.getUser(targetDialogId) ?: return ExChat.targetUserInfoIsnTLoaded
        if (UserObject.isDeleted(user) || user is TLRPC.TL_userEmpty) return ExChat.targetUserIsNoLongerAvailable
        val full = controller.getUserFull(targetDialogId)
        userFullRestriction(full, full, UserConfig.getInstance(account.slot).isPremium)?.let { return it }
    } else {
        val chat = controller.getChat(-targetDialogId) ?: return ExChat.targetGroupInfoIsnTLoaded
        if (ChatObject.isNotInChat(chat) || !ChatObject.canSendMessages(chat) ||
            (ChatObject.isChannelAndNotMegaGroup(chat) && !ChatObject.canPost(chat))) return ExChat.youDonTHavePermissionTo3
        if (ChatObject.isMonoForum(chat)) return ExChat.forwardingToChannelDirectMessagesIsn
        if (ChatObject.isForum(chat) && targetTopicId != 0L) {
            val topic = controller.topicsController.findTopic(chat.id, targetTopicId)
            if (topic != null && (topic.closed || topic.hidden)) return ExChat.targetTopicIsClosedOrHidden
        }
        val full = controller.getChatFull(chat.id)
        if (full?.blocked == true) return ExChat.targetChatIsBlocked
        if (full != null) {
            val remaining = slowmodeRemainingSeconds(
                slowmodeEnabled = chat.slowmode_enabled,
                isAdmin = ChatObject.hasAdminRights(chat),
                nextSendDate = full.slowmode_next_send_date,
                currentTimeSeconds = ConnectionsManager.getInstance(account.slot).currentTime
            )
            formatSlowmodeNotice(remaining, Ex.forward)?.let { return it }
        }
    }
    val stars = maxOf(
        controller.getSendPaidMessagesStars(targetDialogId),
        DialogObject.getMessagesStarsPrice(controller.isUserContactBlocked(targetDialogId, true))
    )
    if (stars > 0) return ExChat.targetChatCostsStarsPaidForwarding(stars)
    val peer = controller.inputPeerOrNull(targetDialogId) ?: return ExChat.targetChatPeerIsnTReady
    return null
}

/** A chat, or every open topic of a forum, as something to forward to. */
private fun nativeForwardTargets(account: DialogAccount, dialogId: Long): List<ForwardTarget> {
    if (!DialogObject.isUserDialog(dialogId) && !DialogObject.isChatDialog(dialogId)) return emptyList()
    val controller = MessagesController.getInstance(account.slot)
    val user = if (DialogObject.isUserDialog(dialogId)) controller.getUser(dialogId) else null
    val chat = if (user == null) controller.getChat(-dialogId) else null
    val peer = user ?: chat
    val kind = when {
        dialogId == account.userId -> PeerKind.Self
        chat != null && ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
        chat != null -> PeerKind.Group
        else -> PeerKind.User
    }
    val title = if (kind == PeerKind.Self) Ex.savedMessages else DialogObject.getDialogTitle(peer).ifBlank { ExCommon.chat(dialogId) }
    val avatar = if (kind == PeerKind.Self) null else localAvatarFile(account.slot, peer)
    if (chat == null || !ChatObject.isForum(chat)) return listOf(ForwardTarget(dialogId, title, kind, avatar))
    val openTopics = controller.topicsController.getTopics(chat.id).orEmpty().filter { !it.closed && !it.hidden }
    if (openTopics.isEmpty()) return listOf(ForwardTarget(dialogId, ExChat.generalTopic(title), kind, avatar, topicId = 1L, topicTitle = ExChat.generalTopic2))
    return openTopics.map { topic ->
        val name = topic.title.orEmpty().ifBlank { ExChat.topic(topic.id) }
        ForwardTarget(dialogId, "${title} · ${name}", kind, avatar, topicId = topic.id.toLong(), topicTitle = name)
    }
}

private suspend fun sendMessageUpdateRequest(
    key: ChatKey,
    req: TLObject,
    errorPrefix: String,
    checkActiveAccount: () -> Unit
) {
    val controller = MessagesController.getInstance(key.account.slot)
    val updates = suspendCancellableCoroutine<TLRPC.Updates> { continuation ->
        if (!permissionIdentityValid(key)) { continuation.cancel(); return@suspendCancellableCoroutine }
        val manager = ConnectionsManager.getInstance(key.account.slot)
        val reqId = manager.sendRequest(req, { response, error ->
            AndroidUtilities.runOnUIThread {
                if (continuation.isActive) {
                    if (!permissionIdentityValid(key)) continuation.cancel()
                    else if (error != null || response !is TLRPC.Updates) {
                        val detail = error?.text?.takeIf { it.isNotBlank() }?.let { "（${it}）" }.orEmpty()
                        continuation.resumeWithException(IllegalStateException(ExGroup.pleaseTryAgain(errorPrefix, detail)))
                    } else {
                        continuation.resume(response)
                    }
                }
            }
        })
        continuation.invokeOnCancellation { manager.cancelRequest(reqId, true) }
    }
    currentCoroutineContext().ensureActive()
    checkActiveAccount()
    controller.processUpdates(updates, false)
}

/** P1-3: PrivacyControls SEND_COPY switch for a protected (noforwards) message. */
internal fun canSendProtectedCopy(slot: Int, source: TLRPC.Message, chat: TLRPC.Chat?): Boolean {
    if (source.id <= 0 || source is TLRPC.TL_messageService) return false
    return runCatching {
        PrivacyControls.canIgnoreNoForwards(PrivacyControls.ProtectedContentAction.SEND_COPY, MessageObject(slot, source, false, false))
    }.getOrDefault(false)
}

private fun sendForwardComment(
    helper: SendMessagesHelper, comment: String, targetDialogId: Long, replyTop: MessageObject?, notify: Boolean
) {
    if (comment.isEmpty()) return
    helper.sendMessage(SendMessagesHelper.SendMessageParams.of(comment, targetDialogId).also {
        it.replyToTopMsg = replyTop
        it.replyToMsg = replyTop
        it.notify = notify
    })
}

private fun prepareForwardPhoto(helper: SendMessagesHelper, file: File, created: ArrayList<File>): TLRPC.TL_photo {
    return try {
        helper.generatePhotoSizesForUpload(file.absolutePath, false, created)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: OutOfMemoryError) {
        throw IllegalStateException(ExChat.outOfMemoryNotForwardedOriginal, failure)
    } catch (failure: Exception) {
        val reason = if (AndroidUtilities.isENOSPC(failure)) ExChat.notEnoughStorageSpace else ExChat.couldnTSavePhoto
        throw IllegalStateException(ExChat.notForwardedOriginalKeptCheckStorage(reason), failure)
    } ?: error(ExChat.couldnTDecodeImageNotForwarded)
}

/** Prepare the entire selection before handing off even the comment. The sender takes ownership one photo at a time. */
internal suspend fun sendProtectedCopies(
    slot: Int, helper: SendMessagesHelper, sources: List<TLRPC.Message>, targetDialogId: Long,
    comment: String, notify: Boolean, checkedReplyTop: () -> MessageObject?
) {
    check(Looper.myLooper() == Looper.getMainLooper())
    val files = sources.map { protectedCopyFile(slot, it) }
    val photoIndices = sources.indices.filter { sources[it].media is TLRPC.TL_messageMediaPhoto }
    val pending = mutableMapOf<Int, TLRPC.TL_photo>()
    val owned = mutableMapOf<Int, ArrayList<File>>()
    fun discard(batches: Collection<List<File>>) {
        for (batch in batches) for (file in batch) runCatching { file.delete() }
    }
    try {
        if (photoIndices.isNotEmpty()) {
            // The media queue can reject a post. A late result after cancellation/timeout only releases its files.
            kotlinx.coroutines.withTimeoutOrNull(120_000L) {
                suspendCancellableCoroutine<Unit> { waiting ->
                    helper.postForwardPhotoPreparation {
                        val generated = mutableMapOf<Int, TLRPC.TL_photo>()
                        val created = mutableMapOf<Int, ArrayList<File>>()
                        val result = runCatching {
                            for (index in photoIndices) {
                                waiting.context.ensureActive()
                                val photo = prepareForwardPhoto(helper, checkNotNull(files[index]), created.getOrPut(index) { ArrayList(2) })
                                generated[index] = photo
                                check(photo.sizes.size >= 2 && photo.sizes.last().size > 0) {
                                    ExChat.failedToSaveMainImageNot
                                }
                            }
                        }
                        AndroidUtilities.runOnUIThread {
                            if (waiting.isActive) {
                                owned.putAll(created)
                                pending.putAll(generated)
                                waiting.resumeWith(result)
                            } else discard(created.values)
                        }
                    }
                }
            } ?: error(ExChat.preparingPhotoTimedOutNotForwarded)
        }
        currentCoroutineContext().ensureActive()
        val replyTop = checkedReplyTop()
        currentCoroutineContext().ensureActive()
        sendForwardComment(helper, comment, targetDialogId, replyTop, notify)
        sources.forEachIndexed { index, source ->
            owned.remove(index) // Dispatch may have accepted the photo even if it later reports an error.
            sendProtectedCopy(slot, helper, source, files[index], pending[index], targetDialogId, replyTop, notify)
        }
    } finally {
        discard(owned.values)
    }
}

private fun sendProtectedCopy(
    slot: Int, helper: SendMessagesHelper, source: TLRPC.Message, local: File?, photo: TLRPC.TL_photo?,
    targetDialogId: Long, replyTop: MessageObject?, notify: Boolean
) {
    val text = source.message.orEmpty()
    val media = source.media
    if (local == null) {
        val params = SendMessagesHelper.SendMessageParams.of(text, targetDialogId).apply {
            if (!source.entities.isNullOrEmpty()) entities = ArrayList(source.entities)
            replyToTopMsg = replyTop
            replyToMsg = replyTop
            this.notify = notify
        }
        helper.sendMessage(params)
        return
    }
    val caption = text.takeIf { it.isNotBlank() }
    if (media is TLRPC.TL_messageMediaPhoto) {
        val params = SendMessagesHelper.SendMessageParams.of(
            checkNotNull(photo), null, targetDialogId, replyTop, replyTop, caption,
            source.entities?.let { ArrayList(it) }, null, hashMapOf("expressive_keep_draft" to "1"),
            notify, 0, 0, 0, null, false, media.spoiler
        )
        check(helper.sendPreparedMessages(listOf(params))) { ExChat.forwardingInterruptedCheckTheTargetChat }
    } else if (MessageObject.isVideoMessage(source)) {
        val info = SendMessagesHelper.SendingMediaInfo().apply {
            path = local.absolutePath
            this.isVideo = true
            this.caption = caption
            if (!source.entities.isNullOrEmpty()) entities = ArrayList(source.entities)
        }
        SendMessagesHelper.prepareSendingMedia(
            AccountInstance.getInstance(slot), arrayListOf(info), targetDialogId, replyTop, replyTop, null, null,
            false, false, null, notify, 0, 0, CHAT_MODE_DEFAULT, false, null, null, 0L, false, 0L, 0L, null
        )
    } else {
        val paths = arrayListOf(local.absolutePath)
        SendMessagesHelper.prepareSendingDocuments(
            AccountInstance.getInstance(slot), paths, paths, null, caption, media?.document?.mime_type,
            targetDialogId, replyTop, replyTop, null, null, null, notify, 0, null, null, 0L, false, 0L
        )
    }
}

/** The downloaded file that [sendProtectedCopy] sends again, or null for a message without one. Fails if there is nothing to send yet. */
internal fun protectedCopyFile(slot: Int, source: TLRPC.Message): java.io.File? {
    val media = source.media
    if (media == null || media is TLRPC.TL_messageMediaEmpty || media is TLRPC.TL_messageMediaWebPage) {
        check(!source.message.isNullOrBlank()) { ExChat.thisMessageHasNoCopyableContent }
        return null
    }
    return listOfNotNull(
        source.attachPath?.takeIf { it.isNotBlank() }?.let { java.io.File(it) },
        runCatching { FileLoader.getInstance(slot).getPathToMessage(source) }.getOrNull(),
        runCatching { cachedMedia(source, slot)?.file }.getOrNull()
    ).firstOrNull { it.isFile && it.length() > 0L } ?: error(ExChat.protectedMediaMustBeDownloadedLocally)
}

/**
 * Why a chat that can be written to would not take this message. [SendMessagesHelper] leaves such a message out and only returns
 * a number; the server would refuse the rest. The conditions are those of both.
 */
internal fun forwardKindRestriction(slot: Int, targetDialogId: Long, source: TLRPC.Message): String? {
    val controller = MessagesController.getInstance(slot)
    val message = MessageObject(slot, source, false, false)
    val media = source.media
    val voice = MessageObject.isVoiceMessage(source)
    val round = MessageObject.isRoundVideoMessage(source)
    if (targetDialogId > 0) return if ((voice || round) && controller.getUserFull(targetDialogId)?.voice_messages_forbidden == true) {
        ExChat.thisUserDoesnTAcceptVoice
    } else null
    val chat = controller.getChat(-targetDialogId) ?: return null
    val sticker = message.isSticker || message.isAnimatedSticker || message.isGif || message.isGame
    val refused = when {
        sticker -> if (ChatObject.canSendStickers(chat)) null else ExChat.stickersAndGifs
        media is TLRPC.TL_messageMediaPhoto -> if (ChatObject.canSendPhoto(chat)) null else ExChat.photo
        media is TLRPC.TL_messageMediaPoll || media is TLRPC.TL_messageMediaToDo -> if (ChatObject.canSendPolls(chat)) null else ExChat.poll
        media is TLRPC.TL_messageMediaDocument -> when {
            voice && !ChatObject.canSendVoice(chat) -> ExMedia.voiceMessage
            round && !ChatObject.canSendRoundVideo(chat) -> ExChat.videoMessage
            message.isMusic && !ChatObject.canSendMusic(chat) -> ExMedia.music
            message.isVideo && !ChatObject.canSendVideo(chat) -> ExChat.video
            !ChatObject.canSendDocument(chat) -> ExChat.file
            else -> null
        }
        media == null || media is TLRPC.TL_messageMediaEmpty || media is TLRPC.TL_messageMediaWebPage ->
            if (ChatObject.canSendPlain(chat)) null else ExChat.text
        else -> null
    }
    return refused?.let { ExChat.thisChatDoesnTAllowSending(it) }
}

internal fun resolveForwardTopMessage(
    controller: MessagesController,
    slot: Int,
    target: ForwardTarget
): MessageObject? {
    if (target.topicId == 0L || target.dialogId >= 0) return null
    val cachedStart = controller.topicsController.findTopic(-target.dialogId, target.topicId)?.topicStartMessage
    val msg = cachedStart ?: TLRPC.TL_messageService().apply {
        id = target.topicId.toInt()
        dialog_id = target.dialogId
        peer_id = controller.getPeer(target.dialogId)
        action = TLRPC.TL_messageActionTopicCreate().apply {
            title = target.topicTitle.ifBlank { ExChat.topic(target.topicId) }
        }
    }
    return MessageObject(slot, msg, false, false).apply { isTopicMainMessage = true }
}

/** Random ids the other device needs to delete its copy of [sources]. Service rows exist on this device only. */
internal fun secretDeleteRandomIds(sources: List<TLRPC.Message>): ArrayList<Long> =
    sources.filter { it.random_id != 0L && (it.action == null || it.action is TLRPC.TL_messageActionEmpty) }
        .mapTo(ArrayList()) { it.random_id }

private val DELETE_STATE_CHANGED: String get() = ExChat.sendStatusChangedTheMessageMay

/** Secret chats also use negative ids for delivered messages. Never switch deletion paths on reload. */
private fun sameLocalDeleteTarget(original: CachedMessage, fresh: CachedMessage): Boolean {
    val before = original.source ?: return false
    val now = fresh.source ?: return false
    if (original.mine != fresh.mine || original.service != fresh.service || before.random_id != now.random_id ||
        original.sendState != fresh.sendState || before.send_state != original.sendState || now.send_state != fresh.sendState) return false
    return when (original.sendState) {
        MessageObject.MESSAGE_SEND_STATE_SENT -> isSecretDialog(now.dialog_id)
        MessageObject.MESSAGE_SEND_STATE_SENDING -> sameOutgoingSubmission(original, fresh, original.sendState)
        // A failed local record can lack a random id. Match the stored item even when it cannot be retried.
        MessageObject.MESSAGE_SEND_STATE_SEND_ERROR -> original.mine && original.date == fresh.date &&
            before.params == now.params && before.grouped_id == now.grouped_id && before.message == now.message &&
            before.attachPath == now.attachPath && before.media?.document?.id == now.media?.document?.id &&
            before.media?.photo?.id == now.media?.photo?.id
        else -> false
    }
}

internal fun nativeChatMessageActions(key: ChatKey, context: Context): ChatMessageActions {
    val controller = MessagesController.getInstance(key.account.slot)
    fun currentChat(): TLRPC.Chat? = if (key.dialogId < 0) controller.getChat(-key.dialogId) else null
    fun checkActiveAccount() {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(permissionIdentityValid(key)) { ExChat.accountOrLockStateChangedPlease }
        check(UserConfig.selectedAccount == key.account.slot) { ExChat.switchToThisAccountInTelegram2 }
    }
    fun reactionsFor(message: CachedMessage): List<ReactionOption> =
        reactionChoices(nativeAvailableReactions(key), message, controller.getChatMaxUniqReactions(key.dialogId))
    fun deleteSent(sent: List<TLRPC.Message>, forAll: Boolean) {
        if (sent.isEmpty()) return
        val chat = currentChat()
        // The server keeps no copy of a secret chat. The other device deletes only what it is told to over the encrypted chat.
        val secretChat = secretChatOf(key.account.slot, key.dialogId)
        val randomIds = if (secretChat != null) secretDeleteRandomIds(sent) else null
        val revoke = if (chat != null && ChatObject.isChannel(chat)) true else forAll
        controller.deleteMessages(sent.mapTo(ArrayList()) { it.id }, randomIds, secretChat, key.dialogId, key.topicId.toInt(), revoke, CHAT_MODE_DEFAULT)
    }
    suspend fun deleteSelected(messages: List<CachedMessage>, forAll: Boolean) {
        checkActiveAccount()
        currentCoroutineContext().ensureActive()
        check(messages.isNotEmpty()) { ExChat.noMessagesToDelete }
        val pending = ArrayList<TLRPC.Message>()
        for (msg in messages) {
            val source = msg.source ?: error(DELETE_STATE_CHANGED)
            check(msg.id != 0 && source.id == msg.id && source.dialog_id == key.dialogId) { DELETE_STATE_CHANGED }
            if (msg.unsent) {
                check(source.out && source.send_state == msg.sendState) { DELETE_STATE_CHANGED }
                pending.add(source)
            }
        }
        // A predecessor can release a waiting album as soon as the first storage read suspends.
        val sender = SendMessagesHelper.getInstance(key.account.slot)
        val release = if (pending.isEmpty()) null else checkNotNull(sender.holdForDeletion(pending)) { DELETE_STATE_CHANGED }
        try {
            val unsent = ArrayList<MessageObject>(pending.size)
            val sent = ArrayList<TLRPC.Message>()
            val verified = messages.map { msg ->
                val fresh = loadCachedMessage(key, msg.id)
                checkActiveAccount()
                val source = fresh?.source ?: error(if (msg.id < 0) DELETE_STATE_CHANGED else ExChat.originalMessageIsNoLongerCached)
                check(source.id == msg.id && source.dialog_id == key.dialogId &&
                    (msg.id > 0 || sameLocalDeleteTarget(msg, fresh))) { DELETE_STATE_CHANGED }
                val obj = MessageObject(key.account.slot, source, false, false)
                if (msg.unsent) unsent.add(obj) else sent.add(source)
                obj
            }
            val chat = currentChat()
            check(verified.all { it.canDeleteMessage(false, chat) }) { ExChat.youDonTHavePermissionTo }
            currentCoroutineContext().ensureActive()
            if (unsent.isNotEmpty()) check(sender.cancelBeforeDispatch(unsent)) { DELETE_STATE_CHANGED }
            deleteSent(sent, forAll)
        } finally {
            release?.run()
        }
    }
    return ChatMessageActions(
        canEdit = { message ->
            val source = message.source
            message.id > 0 && !message.service && source != null &&
                message.sendState == 0 &&
                runCatching { MessageObject(key.account.slot, source, false, false).canEditMessage(currentChat()) }.getOrDefault(false)
        },
        canDelete = { message ->
            val source = message.source
            val secret = isSecretDialog(key.dialogId)
            source != null && (
                message.unsent || (secret && message.id < 0) ||
                    (message.id > 0 && runCatching { MessageObject(key.account.slot, source, false, false).canDeleteMessage(false, currentChat()) }.getOrDefault(false))
                )
        },
        canDeleteForAll = { message ->
            val chat = currentChat()
            when {
                message.unsent -> false
                isSecretDialog(key.dialogId) -> false
                key.dialogId == key.account.userId -> false
                key.dialogId > 0 -> true
                chat != null && !ChatObject.isChannel(chat) -> message.mine || ChatObject.canUserDoAction(chat, ChatObject.ACTION_DELETE_MESSAGES)
                else -> false
            }
        },
        alwaysDeletesForPeer = { secretChatState(secretChatOf(key.account.slot, key.dialogId)) == SecretChatState.Ready },
        canForward = { message ->
            val source = message.source
            val chat = currentChat()
            !isSecretDialog(key.dialogId) && message.id > 0 && !message.service && source != null && (
                (chat?.noforwards != true && !source.noforwards &&
                    runCatching { MessageObject(key.account.slot, source, false, false).canForwardMessage() }.getOrDefault(false)) ||
                    canSendProtectedCopy(key.account.slot, source, chat)
                )
        },
        forwardAsCopy = { message ->
            val source = message.source
            val chat = currentChat()
            source != null && (chat?.noforwards == true || source.noforwards) && canSendProtectedCopy(key.account.slot, source, chat)
        },
        canReact = { message ->
            val chat = currentChat()
            !isSecretDialog(key.dialogId) && message.id > 0 && !message.service && message.source != null && message.sendState == 0 &&
                // Reactions on the own saved messages are tags, which only Premium has.
                (key.dialogId != key.account.userId || UserConfig.getInstance(key.account.slot).isPremium) &&
                chat?.let { controller.getChatFull(it.id)?.available_reactions } !is TLRPC.TL_chatReactionsNone &&
                (chat == null || ChatObject.isChannelAndNotMegaGroup(chat) || ChatObject.canUserDoAction(chat, ChatObject.ACTION_SEND_REACTIONS))
        },
        quickReactions = { message ->
            quickReactions(reactionsFor(message), MediaDataController.getInstance(key.account.slot).topReactions.orEmpty().mapNotNull { ReactionOption.fromTl(it) })
        },
        copyText = { message ->
            val content = message.source?.message?.takeIf { it.isNotBlank() } ?: message.text
            check(content.isNotBlank()) { ExChat.thisMessageHasNoCopyableText }
            copyTextToClipboard(context, content)
        },
        editMessage = { message, newText ->
            checkActiveAccount()
            val fresh = loadCachedMessage(key, message.id)
            checkActiveAccount()
            val source = fresh?.source ?: error(ExChat.originalMessageIsNoLongerAvailable)
            val chat = currentChat()
            check(MessageObject(key.account.slot, source, false, false).canEditMessage(chat)) { ExChat.thisMessageCanNoLongerBe }
            val hasMedia = source.media != null && source.media !is TLRPC.TL_messageMediaEmpty && source.media !is TLRPC.TL_messageMediaWebPage
            val maxLen = composerTextLimit(key.account.slot, hasMedia)
            val trimmed = newText.trim()
            check(hasMedia || trimmed.isNotEmpty()) { ExChat.textMessageCannotBeEmpty }
            check(trimmed.length <= maxLen) { ExChat.contentCanBeAtMostCharacters(maxLen) }
            check(trimmed != source.message.orEmpty().trim()) { ExChat.noChangesMade }
            val peer = checkNotNull(controller.inputPeerOrNull(key.dialogId)) { ExChat.chatPeerIsNotLoadedYet }
            // P1-2: keep bold/links/spoilers etc. by re-mapping the original entities onto the edited text.
            val keptEntities = adjustMessageEntitiesForEdit(source.message.orEmpty(), trimmed, source.entities.orEmpty())
            val req = TLRPC.TL_messages_editMessage().apply {
                this.peer = peer
                this.id = source.id
                this.message = trimmed
                this.flags = this.flags or TLObject.FLAG_11
                if (keptEntities.isNotEmpty() || source.entities.orEmpty().isNotEmpty()) {
                    // Send the (possibly empty) list explicitly so removed formatting is also applied.
                    this.entities.addAll(keptEntities)
                    this.flags = this.flags or TLObject.FLAG_3
                }
                // Link previews are regenerated by the server; never force-disable them for text messages.
            }
            sendMessageUpdateRequest(key, req, ExChat.editFailed, ::checkActiveAccount)
        },
        deleteMessage = { message, forAll -> deleteSelected(listOf(message), forAll) },
        forwardTargets = {
            if (!key.account.isCurrent()) emptyList() else {
                val mapped = controller.getDialogs(0).flatMap { nativeForwardTargets(key.account, it.id) }
                val self = mapped.firstOrNull { it.kind == PeerKind.Self }
                    ?: ForwardTarget(key.account.userId, Ex.savedMessages, PeerKind.Self, null)
                listOf(self) + mapped.filter { it.dialogId != self.dialogId }
            }
        },
        canCopy = { message ->
            val chat = currentChat()
            val source = message.source
            val text = source?.message?.takeIf { it.isNotBlank() } ?: message.text
            if (text.isBlank()) false
            else if (chat?.noforwards != true) true
            else source != null && runCatching {
                PrivacyControls.canIgnoreNoForwards(
                    PrivacyControls.ProtectedContentAction.COPY,
                    MessageObject(key.account.slot, source, false, false)
                )
            }.getOrDefault(false)
        },
        canPin = { message ->
            val chat = currentChat()
            !isSecretDialog(key.dialogId) && message.id > 0 && !message.service && message.source != null && message.sendState == 0 && (
                key.dialogId > 0 || (chat != null && ChatObject.canPinMessages(chat))
            )
        },
        pinMessage = { message, unpin, oneSide, notify ->
            checkActiveAccount()
            val chat = currentChat()
            val user = if (!isSecretDialog(key.dialogId) && key.dialogId > 0) controller.getUser(key.dialogId) else null
            check(chat != null || user != null) { ExChat.chatInfoIsNotLoadedYet }
            controller.pinMessage(chat, user, message.id, unpin, oneSide, notify)
        },
        pinScope = { nativePinScope(key) },
        extraForwardTargets = { existing -> nativeExtraForwardTargets(key, existing) },
        moreForwardTargets = { loadMoreChats(key.account) },
        findForwardTargets = { query -> findStoredChats(key.account, query).flatMap { nativeForwardTargets(key.account, it) } },
        forwardWithOptions = { messages, target, options ->
            checkActiveAccount()
            val restriction = nativeForwardRestriction(key.account, target.dialogId, target.topicId)
            check(restriction == null) { restriction.orEmpty() }
            val sorted = messages.sortedWith(compareBy<CachedMessage> { it.date }.thenBy { it.id })
            val sources = ArrayList<TLRPC.Message>(sorted.size)
            for (msg in sorted) {
                val fresh = loadCachedMessage(key, msg.id)
                checkActiveAccount()
                sources += fresh?.source ?: error(ExChat.someMessagesAreNoLongerAvailable)
            }
            check(sources.isNotEmpty()) { ExChat.noMessagesToForward }
            val protectedCopies = currentChat()?.noforwards == true || sources.any { it.noforwards }
            val comment = options.comment.trim()
            fun checkForward() {
                checkActiveAccount()
                nativeForwardRestriction(key.account, target.dialogId, target.topicId)?.let { error(it) }
                if (protectedCopies) {
                    val chat = currentChat()
                    check(!isSecretDialog(key.dialogId) && sources.all { canSendProtectedCopy(key.account.slot, it, chat) }) {
                        ExChat.forwardingIsRestrictedInThisChat
                    }
                } else {
                    check(sources.all { MessageObject(key.account.slot, it, false, false).canForwardMessage() }) { ExChat.someSelectedMessagesCannotBeForwarded }
                }
                sources.firstNotNullOfOrNull { forwardKindRestriction(key.account.slot, target.dialogId, it) }?.let { error(it) }
                check(comment.isEmpty() || target.dialogId > 0 || controller.getChat(-target.dialogId).let { it == null || ChatObject.canSendPlain(it) }) {
                    ExChat.thisChatDoesnTAllowText
                }
            }
            checkForward()
            val helper = SendMessagesHelper.getInstance(key.account.slot)
            if (protectedCopies) {
                sendProtectedCopies(key.account.slot, helper, sources, target.dialogId, comment, !options.silent) {
                    checkForward()
                    resolveForwardTopMessage(controller, key.account.slot, target)
                }
            } else {
                val replyTop = resolveForwardTopMessage(controller, key.account.slot, target)
                sendForwardComment(helper, comment, target.dialogId, replyTop, !options.silent)
                val objs = ArrayList(sources.map { MessageObject(key.account.slot, it, false, false) })
                val refused = helper.sendMessage(objs, target.dialogId, options.hideSender || options.hideCaptions, options.hideCaptions, !options.silent, 0, replyTop, -1, 0L)
                check(refused == 0) { ExChat.thisChatDidnTReceiveAll }
            }
        },
        availableReactions = ::reactionsFor,
        maxReactions = { nativeMaxReactions(key.account.slot) },
        setReactions = { message, reactions ->
            checkActiveAccount()
            nativeSetReactions(key, message, reactions)
        },
        pollReactions = { messages -> nativePollReactions(key, messages) },
        pollVotes = { messages -> nativePollVotes(key, messages) },
        countViews = { messages -> nativeCountViews(key, messages) },
        loadReplies = { messages -> nativeLoadReplies(key, messages) },
        reactionUsers = { message, offset ->
            checkActiveAccount()
            nativeReactionUsers(key, message, offset)
        },
        copyBatch = { messages ->
            val chat = currentChat()
            val sorted = messages.sortedWith(compareBy<CachedMessage> { it.date }.thenBy { it.id })
            val parts = sorted.mapNotNull { msg ->
                val source = msg.source
                val allowed = chat?.noforwards != true || (source != null && runCatching {
                    PrivacyControls.canIgnoreNoForwards(
                        PrivacyControls.ProtectedContentAction.COPY,
                        MessageObject(key.account.slot, source, false, false)
                    )
                }.getOrDefault(false))
                if (!allowed) return@mapNotNull null
                val body = source?.message?.takeIf { it.isNotBlank() } ?: msg.text
                if (body.isBlank()) null
                else if (sorted.size == 1 || msg.sender.isBlank()) body
                else "${msg.sender}: ${body}"
            }
            check(parts.isNotEmpty()) { ExChat.selectedMessagesHaveNoCopyableText }
            copyTextToClipboard(context, parts.joinToString("\n"))
        },
        deleteBatch = ::deleteSelected,
        votePoll = { message, optionBytes ->
            checkActiveAccount()
            val fresh = loadCachedMessage(key, message.id)
            checkActiveAccount()
            val source = fresh?.source ?: error(ExChat.originalPollIsNoLongerAvailable)
            val media = source.media as? TLRPC.TL_messageMediaPoll ?: error(ExChat.thisMessageIsNotAPoll)
            media.poll ?: error(ExChat.pollContentIsUnavailable)
            val cachedPoll = fresh.media?.poll ?: error(ExChat.pollContentIsUnavailable)
            validatePollVote(cachedPoll, optionBytes)?.let { error(it) }
            val peer = checkNotNull(controller.inputPeerOrNull(key.dialogId)) { ExChat.chatPeerIsNotLoadedYet }
            val req = TLRPC.TL_messages_sendVote().apply {
                this.peer = peer
                this.msg_id = source.id
                this.options.addAll(optionBytes)
            }
            sendMessageUpdateRequest(key, req, ExChat.voteFailed, ::checkActiveAccount)
        },
        canExportMedia = { message ->
            val file = message.media?.file
            file != null && file.isFile && file.length() > 0L && !isMessageProtectedFromExport(key, message)
        },
        openExternal = { message ->
            val media = message.media ?: error(ExChat.noLocalMediaToOpen)
            val file = media.file ?: error(ExChat.fileIsNotDownloadedLocallyYet)
            val doc = (message.source?.media as? TLRPC.TL_messageMediaDocument)?.document
            val mime = doc?.mime_type.orEmpty()
            openFileWithSystemApp(context, file, media.title, mime, media.kind).getOrThrow()
        },
        shareMedia = { message ->
            val media = message.media ?: error(ExChat.nothingToShare)
            val file = media.file ?: error(ExChat.downloadHasnTFinishedYetShare)
            shareFileWithOtherApps(context, file, exportName(message), (message.source?.media as? TLRPC.TL_messageMediaDocument)?.document?.mime_type.orEmpty(), media.kind)
        },
        saveMedia = { message ->
            val media = message.media ?: return@ChatMessageActions Result.failure(IllegalStateException(ExChat.noLocalMediaToSave))
            val file = media.file ?: return@ChatMessageActions Result.failure(IllegalStateException(ExChat.fileIsNotDownloadedLocallyYet))
            val doc = (message.source?.media as? TLRPC.TL_messageMediaDocument)?.document
            val mime = doc?.mime_type.orEmpty()
            saveFileToLocalStorage(context, file, exportName(message), mime, media.kind)
        }
    )
}

private sealed interface MessageActionModal {
    data class Menu(val message: CachedMessage) : MessageActionModal
    data class Edit(val message: CachedMessage) : MessageActionModal
    data class Delete(val message: CachedMessage, val row: List<CachedMessage>) : MessageActionModal
    data class Forward(val message: CachedMessage) : MessageActionModal
    data class SelectText(val message: CachedMessage) : MessageActionModal
    data class PinOptions(val message: CachedMessage) : MessageActionModal
    data class Reactions(val message: CachedMessage) : MessageActionModal
    data class ReactionUsers(val message: CachedMessage) : MessageActionModal
}

@Composable
internal fun MessageActionDialogs(
    account: DialogAccount,
    selectedMessage: CachedMessage?,
    actions: ChatMessageActions,
    canReply: Boolean,
    onReply: (CachedMessage) -> Unit,
    onFeedback: (String) -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    pinnedMessageId: Int = 0,
    /** P2-B5: quote-reply with (start, end) offsets into the message text. */
    onQuoteReply: ((CachedMessage, Int, Int) -> Unit)? = null,
    mediaCaptionLimit: Int = 1024,
    /** All messages of the selected row: reactions, forwarding, saving and deleting are for an album as a whole. */
    row: List<CachedMessage> = listOfNotNull(selectedMessage),
    ownReactions: OwnReactions? = null,
    onMarkAd: ((List<CachedMessage>) -> Unit)? = null,
    onOpenPeer: ((peerId: Long) -> Unit)? = null
) {
    var modal by remember(selectedMessage) {
        mutableStateOf<MessageActionModal?>(selectedMessage?.let { MessageActionModal.Menu(it) })
    }
    var busy by remember(selectedMessage) { mutableStateOf(false) }
    var dialogError by remember(selectedMessage) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val active = LocalChatMediaActive.current
    LaunchedEffect(active) { if (!active) { modal = null; onDismiss() } }

    fun closeAll() {
        if (!busy) {
            modal = null
            onDismiss()
        }
    }
    fun go(next: MessageActionModal) { dialogError = null; modal = next }
    /** Does what was asked for, and closes the window after it. Why it did not work stands in the window [at], or in the open one. */
    fun run(failed: String, at: MessageActionModal? = null, action: suspend () -> Unit) {
        if (busy) return
        busy = true; dialogError = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                action()
                busy = false
                closeAll()
            } catch (cancelled: CancellationException) {
                busy = false
                throw cancelled
            } catch (failure: Exception) {
                busy = false
                dialogError = failureText(failure, failed)
                if (at != null) modal = at
            }
        }
    }
    fun copy(text: () -> Unit) = runCatching(text).onSuccess { copiedNote()?.let(onFeedback); closeAll() }.onFailure { dialogError = failureText(it, ExChat.couldnTCopy) }

    when (val current = modal) {
        null -> Unit
        is MessageActionModal.Menu -> {
            val msg = current.message
            // The words of an album belong to one of its pictures.
            val said = row.firstOrNull { !it.source?.message.isNullOrBlank() } ?: msg
            // What the chat allows can arrive while the menu is open.
            val rules = rememberNotificationRevision(account.slot, NotificationCenter.chatInfoDidLoad)
            val host = row.reactionHost()
            ActionMenu(ExChat.messageActions, ::closeAll, dialogError) {
                if (ownReactions != null && actions.canReact(host)) Box(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                    QuickReactionBar(
                        account = account,
                        options = remember(host, rules) { actions.quickReactions(host) },
                        chosen = ownReactions.of(host),
                        onPick = { ownReactions.toggle(host, it, actions.maxReactions()); closeAll() },
                        onMore = { go(MessageActionModal.Reactions(host)) }
                    )
                }
                if (actions.reactionUsers != null && host.reactions.isNotEmpty() && host.source?.reactions?.can_see_list == true)
                    ActionItem(ExpressiveIcons.Emoji, ExChat.viewWhoReacted) { go(MessageActionModal.ReactionUsers(host)) }
                if (canReply && msg.replyable) ActionItem(ExpressiveIcons.Reply, Ex.reply) { onReply(msg); closeAll() }
                if (said.words.isNotBlank() && actions.canCopy(said)) ActionItem(ExpressiveIcons.Copy, ExChat.copy) { copy { actions.copyText(said) } }
                if (row.all(actions.canForward)) ActionItem(ExpressiveIcons.Forward, Ex.forward) { go(MessageActionModal.Forward(msg)) }
                if (actions.canEdit(said)) ActionItem(ExpressiveIcons.Edit, Ex.edit) { go(MessageActionModal.Edit(said)) }
                val files = row.filter { it.media?.file != null && actions.canExportMedia(it) }
                if (files.isNotEmpty() && actions.saveMedia != null) ActionItem(
                    ExpressiveIcons.Download, if (files.size > 1) ExChat.saveItems(files.size) else Ex.save, enabled = !busy
                ) { run(ExGroup.couldnTSave) { onFeedback(saveAll(files, actions.saveMedia)) } }
                // Pictures and videos offer that where they are shown, and files open there at a tap.
                if (files.isNotEmpty() && actions.openExternal != null && (msg.media?.kind == MediaKind.Audio || msg.media?.kind == MediaKind.Voice))
                    ActionItem(ExpressiveIcons.File, ExMedia.openWithAnotherApp) { run(ExChat.couldnTOpenThisFile) { actions.openExternal.invoke(msg) } }
                if (!said.source?.message.isNullOrBlank() && (actions.canCopy(said) || canReply && said.replyable && onQuoteReply != null))
                    ActionItem(ExpressiveIcons.SelectText, ExChat.selectText) { go(MessageActionModal.SelectText(said)) }
                if (actions.canPin(msg)) {
                    val pinned = (pinnedMessageId != 0 && pinnedMessageId == msg.id) || msg.source?.pinned == true
                    ActionItem(if (pinned) ExpressiveIcons.Unpin else ExpressiveIcons.Pin, if (pinned) ExGroup.unpin else Ex.pin, enabled = !busy) {
                        // Only others have to be asked about.
                        if (!pinned && actions.pinScope() != PinScope.Self) go(MessageActionModal.PinOptions(msg))
                        else run(ExChat.couldnTUpdatePin) { actions.pinMessage(msg, pinned, false, false); onRefresh() }
                    }
                }
                if (onMarkAd != null && !msg.service && msg.sendState == 0 && row.isNotEmpty()) {
                    ActionItem(ExpressiveIcons.Block, ExChat.markAsAd, enabled = !busy) { onMarkAd(row); closeAll() }
                }
                if (row.all(actions.canDelete)) ActionItem(ExpressiveIcons.Delete, Ex.delete, tint = MaterialTheme.colorScheme.error) {
                    go(MessageActionModal.Delete(msg, row.map { if (it.id == msg.id) msg else it }))
                }
            }
        }
        is MessageActionModal.Edit -> {
            val msg = current.message
            val initial = remember(msg) { msg.words }
            // Web page previews are not media: they keep the 4096 text limit.
            val hasMedia = msg.media != null && msg.media.kind != MediaKind.WebPage
            val maxLen = if (hasMedia) mediaCaptionLimit else 4096
            var text by remember(msg) { mutableStateOf(TextFieldValue(initial, TextRange(initial.length))) }
            val trimmed = text.text.trim()
            val changed = trimmed != initial.trim()
            val invalid = (!hasMedia && trimmed.isEmpty()) || trimmed.length > maxLen
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            AskDialog(
                ExChat.editMessage, if (busy) ExMedia.saving else Ex.save, enabled = !busy && !invalid && changed,
                onAction = { run(ExChat.couldnTEditThisMessage) { actions.editMessage(msg, text.text); onRefresh() } },
                onDismiss = askingToLeave(changed && !busy, ::closeAll)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it; dialogError = null },
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false).focusRequester(focus),
                        enabled = !busy,
                        minLines = 2,
                        shape = RoundedCornerShape(16.dp),
                        placeholder = { Text(if (hasMedia) ExChat.caption2 else Ex.tabChats) },
                        isError = invalid,
                        supportingText = if (trimmed.length > maxLen * 9 / 10) ({ Text("${trimmed.length} / ${maxLen}") }) else null
                    )
                    dialogError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
        is MessageActionModal.Delete -> DeleteDialog(
            messages = current.row,
            actions = actions,
            delete = { forAll -> if (current.row.size > 1) actions.deleteBatch(current.row, forAll) else actions.deleteMessage(current.message, forAll) },
            onDone = { modal = null; onDismiss(); onRefresh() },
            onDismiss = ::closeAll
        )
        is MessageActionModal.Forward -> AdvancedForwardDialog(
            messages = row,
            actions = actions,
            onFeedback = onFeedback,
            onDone = { modal = null; onDismiss(); onRefresh() },
            onDismiss = ::closeAll
        )
        is MessageActionModal.SelectText -> {
            val msg = current.message
            SelectTextDialog(
                msg.source?.message.orEmpty(),
                onCopy = if (actions.canCopy(msg)) ({ part -> copy { copyTextToClipboard(context, part) } }) else null,
                onQuote = if (canReply && msg.replyable && onQuoteReply != null) ({ start, end -> onQuoteReply(msg, start, end); closeAll() }) else null,
                onDismiss = ::closeAll
            )
        }
        is MessageActionModal.PinOptions -> {
            val msg = current.message
            PinOptionsDialog(
                scope = remember(msg) { actions.pinScope() },
                onConfirm = { oneSide, notify ->
                    run(ExChat.notPinned, at = MessageActionModal.Menu(msg)) { actions.pinMessage(msg, false, oneSide, notify); onRefresh() }
                },
                onDismiss = ::closeAll
            )
        }
        is MessageActionModal.Reactions -> {
            val msg = current.message
            if (ownReactions == null) LaunchedEffect(msg) { modal = MessageActionModal.Menu(msg) }
            else FullReactionPickerDialog(
                account = account,
                options = remember(msg) { actions.availableReactions(msg) },
                initial = remember(msg) { ownReactions.of(msg) },
                maxReactions = remember(msg) { actions.maxReactions() },
                onPick = { ownReactions.pick(msg, it); closeAll() },
                onDismiss = ::closeAll
            )
        }
        is MessageActionModal.ReactionUsers -> {
            val load = actions.reactionUsers
            if (load == null) LaunchedEffect(current) { modal = null }
            else ReactionUsersDialog(
                account, load = { offset -> load(current.message, offset) },
                onOpen = onOpenPeer?.let { open -> { id -> closeAll(); open(id) } }, onDismiss = ::closeAll
            )
        }
    }
}

/** What a message says, without what was put together to stand for a picture or a file. */
private val CachedMessage.words: String get() = source?.message ?: text

/** Keeps a copy of each of these files where other apps find it, and says where. */
internal suspend fun saveAll(messages: List<CachedMessage>, save: suspend (CachedMessage) -> Result<String>): String {
    if (messages.size == 1) return save(messages.single()).getOrThrow()
    var failure: Throwable? = null
    val saved = messages.count { message -> save(message).onFailure { failure = it }.isSuccess }
    failure?.let {
        val why = failureText(it, ExGroup.couldnTSave)
        error(if (saved == 0) why else ExChat.savedItemsFailed(saved, why))
    }
    return ExChat.savedItemsToGallery(saved)
}

/** Asks before messages are deleted, and for whom. */
@Composable
private fun DeleteDialog(
    messages: List<CachedMessage>,
    actions: ChatMessageActions,
    delete: suspend (forAll: Boolean) -> Unit,
    onDone: () -> Unit,
    onDismiss: () -> Unit
) {
    // Keep the confirmed selection and error visible across cache refreshes.
    val selection = remember(actions) { messages.toList() }
    val allowForAll = remember(selection) { selection.isNotEmpty() && selection.all { actions.canDeleteForAll(it) } }
    var forAll by remember(selection) { mutableStateOf(allowForAll) }
    var busy by remember(selection) { mutableStateOf(false) }
    var error by remember(selection) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    AskDialog(
        if (selection.size > 1) ExChat.deleteMessages(selection.size) else ExChat.deleteThisMessage,
        if (busy) ExChat.deleting else Ex.delete,
        enabled = !busy,
        dangerous = true,
        onAction = {
            if (!busy) {
                busy = true; error = null
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        delete(forAll)
                        busy = false
                        onDone()
                    } catch (cancelled: CancellationException) {
                        busy = false; throw cancelled
                    } catch (failure: Exception) {
                        busy = false; error = failureText(failure, ExChat.couldnTDelete)
                    }
                }
            }
        },
        onDismiss = { if (!busy) onDismiss() }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (selection.size == 1) Text(
                selection[0].text.replace('\n', ' ').ifBlank { ExChat.photoOrFile }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            when {
                allowForAll -> Row(
                    Modifier.fillMaxWidth().toggleable(forAll, enabled = !busy, role = Role.Checkbox) { forAll = it }.padding(vertical = 8.dp),
                    Arrangement.spacedBy(8.dp), Alignment.CenterVertically
                ) {
                    Checkbox(checked = forAll, onCheckedChange = null)
                    Text(ExDialogs.alsoDeleteForTheOtherParty)
                }
                selection.any { it.unsent } -> Text(ExChat.willTryToCancelSendingFirst)
                actions.alwaysDeletesForPeer() -> Text(ExChat.thisIsASecretChatIt)
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
internal fun BatchDeleteDialog(messages: List<CachedMessage>, actions: ChatMessageActions, onDone: () -> Unit, onDismiss: () -> Unit) {
    val selection = remember(actions) { messages.toList() }
    DeleteDialog(selection, actions, { forAll -> actions.deleteBatch(selection, forAll) }, onDone, onDismiss)
}
