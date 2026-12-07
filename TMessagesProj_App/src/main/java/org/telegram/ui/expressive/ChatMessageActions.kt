package org.telegram.ui.expressive

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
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
    val topicTitle: String = ""
)

internal val DEFAULT_QUICK_REACTIONS = listOf("👍", "❤️", "🔥", "😂", "🎉", "👏")

/** Callbacks isolate clipboard, reactions, edit, delete, pin, batch and forward actions for both live accounts and offline tests. */
internal class ChatMessageActions(
    val canEdit: (CachedMessage) -> Boolean = { false },
    val canDelete: (CachedMessage) -> Boolean = { false },
    val canDeleteForAll: (CachedMessage) -> Boolean = { false },
    val canForward: (CachedMessage) -> Boolean = { false },
    /** P1-3: protected chat + "send copy" enabled → forward as a copy without the forward header. */
    val forwardAsCopy: (CachedMessage) -> Boolean = { false },
    val canReact: (CachedMessage) -> Boolean = { false },
    val quickReactions: () -> List<String> = { DEFAULT_QUICK_REACTIONS },
    val toggleReaction: suspend (CachedMessage, String) -> Unit = { _, _ -> error("不支持表情反应") },
    val copyText: (CachedMessage) -> Unit = {},
    val editMessage: suspend (CachedMessage, String) -> Unit = { _, _ -> error("不支持编辑") },
    val deleteMessage: suspend (CachedMessage, Boolean) -> Unit = { _, _ -> error("不支持删除") },
    val forwardTargets: () -> List<ForwardTarget> = { emptyList() },
    val forwardMessage: suspend (CachedMessage, ForwardTarget) -> Unit = { _, _ -> error("不支持转发") },
    val canCopy: (CachedMessage) -> Boolean = { true },
    val privacyCopyAllowed: (CachedMessage) -> Boolean = { false },
    val canPin: (CachedMessage) -> Boolean = { false },
    /** (message, unpin, oneSide, notify) */
    val pinMessage: suspend (CachedMessage, Boolean, Boolean, Boolean) -> Unit = { _, _, _, _ -> error("不支持置顶") },
    val pinScope: () -> PinScope = { PinScope.Group },
    val copyBatch: (List<CachedMessage>) -> Unit = { list ->
        val first = list.firstOrNull() ?: error("没有可复制的消息。")
        copyText(first)
    },
    val forwardBatch: suspend (List<CachedMessage>, ForwardTarget) -> Unit = { list, target ->
        list.forEach { forwardMessage(it, target) }
    },
    /** P2-B5: archived chats and contacts beyond [forwardTargets]; argument = dialog ids already listed. */
    val extraForwardTargets: (Set<Long>) -> List<ForwardTarget> = { emptyList() },
    val forwardWithOptions: suspend (List<CachedMessage>, ForwardTarget, ForwardOptions) -> Unit = { list, target, _ ->
        forwardBatch(list, target)
    },
    /** P2-B5: full reaction list, per-user limit and "set the complete reaction set". */
    val availableReactions: (CachedMessage) -> List<ReactionOption> = { emptyList() },
    val maxReactions: () -> Int = { 1 },
    val setReactions: (suspend (CachedMessage, List<ReactionOption>) -> Unit)? = null,
    val deleteBatch: suspend (List<CachedMessage>, Boolean) -> Unit = { list, forAll ->
        list.forEach { deleteMessage(it, forAll) }
    },
    /** Empty option list = retract vote. */
    val votePoll: (suspend (CachedMessage, List<ByteArray>) -> Unit)? = null,
    val canExportMedia: (CachedMessage) -> Boolean = { false },
    val openExternal: (suspend (CachedMessage) -> Unit)? = null,
    val saveMedia: (suspend (CachedMessage) -> Result<String>)? = null
)

internal fun copyTextToClipboard(context: Context, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: error("系统剪贴板不可用。")
    manager.setPrimaryClip(ClipData.newPlainText("Telegram", text))
}

internal fun nativeForwardRestriction(account: DialogAccount, targetDialogId: Long, targetTopicId: Long = 0L): String? {
    if (!account.isCurrent()) return "账号已退出或重新登录，请重新打开会话。"
    if (SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter) return "请先解锁 Telegram。"
    if (UserConfig.selectedAccount != account.slot) return "请先在 Telegram 主界面切换到此账号，再转发。"
    val controller = MessagesController.getInstance(account.slot)
    if (!DialogObject.isUserDialog(targetDialogId) && !DialogObject.isChatDialog(targetDialogId)) return "目标会话不支持转发。"
    if (controller.blockePeers.indexOfKey(targetDialogId) >= 0) return "目标会话已被屏蔽，无法转发。"
    if (targetDialogId > 0) {
        val user = controller.getUser(targetDialogId) ?: return "目标用户资料尚未加载。"
        if (UserObject.isDeleted(user) || user is TLRPC.TL_userEmpty) return "目标用户已不可用。"
        val full = controller.getUserFull(targetDialogId)
        userFullRestriction(full, full, UserConfig.getInstance(account.slot).isPremium)?.let { return it }
    } else {
        val chat = controller.getChat(-targetDialogId) ?: return "目标群组资料尚未加载。"
        if (ChatObject.isNotInChat(chat) || !ChatObject.canSendMessages(chat) ||
            (ChatObject.isChannelAndNotMegaGroup(chat) && !ChatObject.canPost(chat))) return "当前没有向该目标发送消息的权限。"
        if (ChatObject.isMonoForum(chat)) return "当前独立版暂不支持向频道私信转发。"
        if (ChatObject.isForum(chat) && targetTopicId != 0L) {
            val topic = controller.topicsController.findTopic(chat.id, targetTopicId)
            if (topic != null && (topic.closed || topic.hidden)) return "目标话题已关闭或隐藏，无法转发。"
        }
        val full = controller.getChatFull(chat.id)
        if (full?.blocked == true) return "目标会话已被屏蔽。"
        if (full != null) {
            val remaining = slowmodeRemainingSeconds(
                slowmodeEnabled = chat.slowmode_enabled,
                isAdmin = ChatObject.hasAdminRights(chat),
                nextSendDate = full.slowmode_next_send_date,
                currentTimeSeconds = ConnectionsManager.getInstance(account.slot).currentTime
            )
            formatSlowmodeNotice(remaining, "转发")?.let { return it }
        }
    }
    val stars = maxOf(
        controller.getSendPaidMessagesStars(targetDialogId),
        DialogObject.getMessagesStarsPrice(controller.isUserContactBlocked(targetDialogId, true))
    )
    if (stars > 0) return "目标会话需支付 $stars Stars，当前独立版暂不支持付费转发。"
    val peer = controller.getInputPeer(targetDialogId)
    if (peer == null || peer is TLRPC.TL_inputPeerEmpty) return "目标会话地址尚未就绪。"
    return null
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
                        val detail = error?.text?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                        continuation.resumeWithException(IllegalStateException("$errorPrefix$detail，请重试。"))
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

/**
 * P1-3: sends a header-less copy instead of messages.forwardMessages (which the server rejects with
 * CHAT_FORWARDS_RESTRICTED): text + entities as a new message, downloaded media re-uploaded from disk.
 */
internal fun sendProtectedCopy(
    slot: Int,
    source: TLRPC.Message,
    targetDialogId: Long,
    replyTop: MessageObject?,
    notify: Boolean = true
) {
    val text = source.message.orEmpty()
    val media = source.media
    val helper = SendMessagesHelper.getInstance(slot)
    val hasRealMedia = media != null && media !is TLRPC.TL_messageMediaEmpty && media !is TLRPC.TL_messageMediaWebPage
    if (!hasRealMedia) {
        check(text.isNotBlank()) { "此消息没有可复制的内容。" }
        val params = SendMessagesHelper.SendMessageParams.of(text, targetDialogId).apply {
            if (!source.entities.isNullOrEmpty()) entities = ArrayList(source.entities)
            replyToTopMsg = replyTop
            replyToMsg = replyTop
            this.notify = notify
        }
        helper.sendMessage(params)
        return
    }
    val local = listOfNotNull(
        source.attachPath?.takeIf { it.isNotBlank() }?.let { java.io.File(it) },
        runCatching { FileLoader.getInstance(slot).getPathToMessage(source) }.getOrNull(),
        runCatching { cachedMedia(source, slot)?.file }.getOrNull()
    ).firstOrNull { it.isFile && it.length() > 0L } ?: error("受保护的媒体需先下载到本机后才能以副本转发。")
    val caption = text.takeIf { it.isNotBlank() }
    val isPhoto = media is TLRPC.TL_messageMediaPhoto
    val isVideo = !isPhoto && MessageObject.isVideoMessage(source)
    if (isPhoto || isVideo) {
        val info = SendMessagesHelper.SendingMediaInfo().apply {
            path = local.absolutePath
            this.isVideo = isVideo
            forceImage = isPhoto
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
            AccountInstance.getInstance(slot), paths, paths, null, caption, media.document?.mime_type,
            targetDialogId, replyTop, replyTop, null, null, null, notify, 0, null, null, 0L, false, 0L
        )
    }
}

private fun resolveForwardTopMessage(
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
            title = target.topicTitle.ifBlank { "话题 #${target.topicId}" }
        }
    }
    return MessageObject(slot, msg, false, false).apply { isTopicMainMessage = true }
}

internal fun nativeChatMessageActions(key: ChatKey, context: Context): ChatMessageActions {
    val controller = MessagesController.getInstance(key.account.slot)
    fun currentChat(): TLRPC.Chat? = if (key.dialogId < 0) controller.getChat(-key.dialogId) else null
    fun checkActiveAccount() {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(permissionIdentityValid(key)) { "账号或锁定状态已变化，请重新打开会话。" }
        check(UserConfig.selectedAccount == key.account.slot) { "请先在 Telegram 主界面切换到此账号，再操作消息。" }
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
                (secret && message.id < 0) ||
                    (message.id > 0 && runCatching { MessageObject(key.account.slot, source, false, false).canDeleteMessage(false, currentChat()) }.getOrDefault(false))
                )
        },
        canDeleteForAll = { message ->
            val chat = currentChat()
            when {
                isSecretDialog(key.dialogId) -> false
                key.dialogId == key.account.userId -> false
                key.dialogId > 0 -> true
                chat != null && !ChatObject.isChannel(chat) -> message.mine || ChatObject.canUserDoAction(chat, ChatObject.ACTION_DELETE_MESSAGES)
                else -> false
            }
        },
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
            val full = chat?.let { controller.getChatFull(it.id) }
            !isSecretDialog(key.dialogId) && message.id > 0 && !message.service && message.source != null && message.sendState == 0 &&
                full?.available_reactions !is TLRPC.TL_chatReactionsNone
        },
        quickReactions = {
            val chat = currentChat()
            val available = chat?.let { controller.getChatFull(it.id)?.available_reactions }
            val allowed = (available as? TLRPC.TL_chatReactionsSome)?.reactions
                ?.mapNotNull { (it as? TLRPC.TL_reactionEmoji)?.emoticon?.takeIf { e -> e.isNotBlank() } }
                ?.take(6)
            if (!allowed.isNullOrEmpty()) allowed else DEFAULT_QUICK_REACTIONS
        },
        toggleReaction = { message, emoji ->
            checkActiveAccount()
            val fresh = loadCachedMessages(key, CacheQuery(anchorId = message.id, limit = 1)).firstOrNull { it.id == message.id }
            checkActiveAccount()
            val source = fresh?.source ?: error("原消息已不可用，请刷新。")
            val peer = controller.getInputPeer(key.dialogId)
            check(peer != null && peer !is TLRPC.TL_inputPeerEmpty) { "会话地址尚未加载。" }
            val currentChosen = nativeChosenReactions(fresh)
            val targetOption = ReactionOption(emoji = emoji)
            val nextChosen = toggleReactionSelection(currentChosen, targetOption, nativeMaxReactions(key.account.slot))
            val adding = targetOption in nextChosen
            val req = TLRPC.TL_messages_sendReaction().apply {
                this.peer = peer
                this.msg_id = source.id
                this.flags = this.flags or TLObject.FLAG_0
                if (adding) this.add_to_recent = true
                nextChosen.forEach { opt -> this.reaction.add(opt.toTl()) }
            }
            val updates = suspendCancellableCoroutine<TLRPC.Updates> { continuation ->
                if (!permissionIdentityValid(key)) { continuation.cancel(); return@suspendCancellableCoroutine }
                val manager = ConnectionsManager.getInstance(key.account.slot)
                val reqId = manager.sendRequest(req, { response, error ->
                    AndroidUtilities.runOnUIThread {
                        if (continuation.isActive) {
                            if (!permissionIdentityValid(key)) continuation.cancel()
                            else if (error != null || response !is TLRPC.Updates) {
                                val detail = error?.text?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                                continuation.resumeWithException(IllegalStateException("表情反应发送失败$detail，请重试。"))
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
        },
        copyText = { message ->
            val content = message.source?.message?.takeIf { it.isNotBlank() } ?: message.text
            check(content.isNotBlank()) { "此消息没有可复制的文字。" }
            copyTextToClipboard(context, content)
        },
        editMessage = { message, newText ->
            checkActiveAccount()
            val fresh = loadCachedMessages(key, CacheQuery(anchorId = message.id, limit = 1)).firstOrNull { it.id == message.id }
            checkActiveAccount()
            val source = fresh?.source ?: error("原消息已不可用，请刷新。")
            val chat = currentChat()
            check(MessageObject(key.account.slot, source, false, false).canEditMessage(chat)) { "当前消息已超过编辑权限或时限。" }
            val hasMedia = source.media != null && source.media !is TLRPC.TL_messageMediaEmpty && source.media !is TLRPC.TL_messageMediaWebPage
            val maxLen = if (hasMedia) runCatching { controller.captionMaxLengthLimit }.getOrDefault(1024).coerceIn(1, 4096) else 4096
            val trimmed = newText.trim()
            check(hasMedia || trimmed.isNotEmpty()) { "文字消息不能为空。" }
            check(trimmed.length <= maxLen) { "内容最多 $maxLen 字符。" }
            check(trimmed != source.message.orEmpty().trim()) { "内容未发生变化。" }
            val peer = controller.getInputPeer(key.dialogId)
            check(peer != null && peer !is TLRPC.TL_inputPeerEmpty) { "会话地址尚未加载。" }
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
            val updates = suspendCancellableCoroutine<TLRPC.Updates> { continuation ->
                if (!permissionIdentityValid(key)) { continuation.cancel(); return@suspendCancellableCoroutine }
                val manager = ConnectionsManager.getInstance(key.account.slot)
                val reqId = manager.sendRequest(req, { response, error ->
                    AndroidUtilities.runOnUIThread {
                        if (continuation.isActive) {
                            if (!permissionIdentityValid(key)) continuation.cancel()
                            else if (error != null || response !is TLRPC.Updates) {
                                val detail = error?.text?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                                continuation.resumeWithException(IllegalStateException("编辑失败$detail，请重试。"))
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
        },
        deleteMessage = { message, forAll ->
            checkActiveAccount()
            val fresh = loadCachedMessages(key, CacheQuery(anchorId = message.id, limit = 1)).firstOrNull { it.id == message.id }
            checkActiveAccount()
            val source = fresh?.source ?: error("原消息已不在缓存中，请刷新。")
            val chat = currentChat()
            check(MessageObject(key.account.slot, source, false, false).canDeleteMessage(false, chat)) { "当前没有删除该消息的权限。" }
            val revoke = if (chat != null && ChatObject.isChannel(chat)) true else forAll
            controller.deleteMessages(arrayListOf(source.id), null, null, key.dialogId, key.topicId.toInt(), revoke, CHAT_MODE_DEFAULT)
        },
        forwardTargets = {
            if (!key.account.isCurrent()) emptyList() else {
                val dialogs = controller.getDialogs(0)
                    .filter { DialogObject.isUserDialog(it.id) || DialogObject.isChatDialog(it.id) }
                val mapped = dialogs.flatMap { d ->
                    val user = if (DialogObject.isUserDialog(d.id)) controller.getUser(d.id) else null
                    val chat = if (user == null) controller.getChat(-d.id) else null
                    val peer = user ?: chat
                    val kind = when {
                        d.id == key.account.userId -> PeerKind.Self
                        chat != null && ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
                        chat != null -> PeerKind.Group
                        else -> PeerKind.User
                    }
                    val title = if (kind == PeerKind.Self) "收藏消息" else DialogObject.getDialogTitle(peer).ifBlank { "会话 ${d.id}" }
                    val avatar = if (kind == PeerKind.Self) null else localAvatarFile(key.account.slot, peer)
                    if (chat != null && ChatObject.isForum(chat)) {
                        val openTopics = controller.topicsController.getTopics(chat.id).orEmpty()
                            .filter { !it.closed && !it.hidden }
                        if (openTopics.isNotEmpty()) {
                            openTopics.map { topic ->
                                val tTitle = topic.title.orEmpty().ifBlank { "话题 #${topic.id}" }
                                ForwardTarget(d.id, "$title · $tTitle", kind, avatar, topicId = topic.id.toLong(), topicTitle = tTitle)
                            }
                        } else {
                            listOf(ForwardTarget(d.id, "$title · 默认话题", kind, avatar, topicId = 1L, topicTitle = "默认话题"))
                        }
                    } else {
                        listOf(ForwardTarget(d.id, title, kind, avatar))
                    }
                }
                val self = mapped.firstOrNull { it.kind == PeerKind.Self }
                    ?: ForwardTarget(key.account.userId, "收藏消息", PeerKind.Self, null)
                listOf(self) + mapped.filter { it.dialogId != self.dialogId }
            }
        },
        forwardMessage = { message, target ->
            checkActiveAccount()
            val restriction = nativeForwardRestriction(key.account, target.dialogId, target.topicId)
            check(restriction == null) { restriction.orEmpty() }
            val fresh = loadCachedMessages(key, CacheQuery(anchorId = message.id, limit = 1)).firstOrNull { it.id == message.id }
            checkActiveAccount()
            val source = fresh?.source ?: error("原消息已不可用，请刷新。")
            val chat = currentChat()
            val replyTop = resolveForwardTopMessage(controller, key.account.slot, target)
            if ((chat?.noforwards == true || source.noforwards) && canSendProtectedCopy(key.account.slot, source, chat)) {
                sendProtectedCopy(key.account.slot, source, target.dialogId, replyTop)
                return@ChatMessageActions
            }
            check(chat?.noforwards != true && MessageObject(key.account.slot, source, false, false).canForwardMessage()) { "此消息不允许转发。" }
            val messageObject = MessageObject(key.account.slot, source, false, false)
            SendMessagesHelper.getInstance(key.account.slot).sendMessage(arrayListOf(messageObject), target.dialogId, false, false, true, 0, replyTop, -1, 0L)
        },
        privacyCopyAllowed = { message ->
            val chat = currentChat()
            val source = message.source
            chat?.noforwards == true && source != null &&
                runCatching {
                    PrivacyControls.canIgnoreNoForwards(
                        PrivacyControls.ProtectedContentAction.COPY,
                        MessageObject(key.account.slot, source, false, false)
                    )
                }.getOrDefault(false)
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
                key.dialogId > 0 || (chat != null && (
                    ChatObject.canUserDoAction(chat, ChatObject.ACTION_PIN) ||
                        (ChatObject.isChannel(chat) && !chat.megagroup && chat.admin_rights?.edit_messages == true)
                    ))
                )
        },
        pinMessage = { message, unpin, oneSide, notify ->
            checkActiveAccount()
            val chat = currentChat()
            val user = if (!isSecretDialog(key.dialogId) && key.dialogId > 0) controller.getUser(key.dialogId) else null
            check(chat != null || user != null) { "会话资料尚未加载。" }
            controller.pinMessage(chat, user, message.id, unpin, oneSide, notify)
        },
        pinScope = { nativePinScope(key) },
        extraForwardTargets = { existing -> nativeExtraForwardTargets(key, existing) },
        forwardWithOptions = { messages, target, options ->
            checkActiveAccount()
            val restriction = nativeForwardRestriction(key.account, target.dialogId, target.topicId)
            check(restriction == null) { restriction.orEmpty() }
            val chat = currentChat()
            val sorted = messages.sortedWith(compareBy<CachedMessage> { it.date }.thenBy { it.id })
            val sources = ArrayList<TLRPC.Message>(sorted.size)
            for (msg in sorted) {
                val fresh = loadCachedMessages(key, CacheQuery(anchorId = msg.id, limit = 1)).firstOrNull { it.id == msg.id }
                checkActiveAccount()
                sources += fresh?.source ?: error("部分消息已不可用，请刷新后重试。")
            }
            check(sources.isNotEmpty()) { "没有可转发的消息。" }
            val protectedCopies = chat?.noforwards == true || sources.any { it.noforwards }
            if (protectedCopies) {
                check(sources.all { canSendProtectedCopy(key.account.slot, it, chat) }) { "当前会话受转发保护限制。" }
            } else {
                check(sources.all { MessageObject(key.account.slot, it, false, false).canForwardMessage() }) { "部分所选消息不允许转发。" }
            }
            val replyTop = resolveForwardTopMessage(controller, key.account.slot, target)
            val helper = SendMessagesHelper.getInstance(key.account.slot)
            val comment = options.comment.trim()
            if (comment.isNotEmpty()) {
                helper.sendMessage(SendMessagesHelper.SendMessageParams.of(comment, target.dialogId).apply {
                    replyToTopMsg = replyTop
                    replyToMsg = replyTop
                    notify = !options.silent
                })
            }
            if (protectedCopies) {
                sources.forEach { sendProtectedCopy(key.account.slot, it, target.dialogId, replyTop, notify = !options.silent) }
            } else {
                val objs = ArrayList(sources.map { MessageObject(key.account.slot, it, false, false) })
                helper.sendMessage(objs, target.dialogId, options.hideSender || options.hideCaptions, options.hideCaptions, !options.silent, 0, replyTop, -1, 0L)
            }
        },
        availableReactions = { nativeAvailableReactions(key) },
        maxReactions = { nativeMaxReactions(key.account.slot) },
        setReactions = { message, reactions ->
            checkActiveAccount()
            nativeSetReactions(key, message.id, reactions)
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
                else "${msg.sender}: $body"
            }
            check(parts.isNotEmpty()) { "所选消息没有可复制的文字或受转发保护限制。" }
            copyTextToClipboard(context, parts.joinToString("\n"))
        },
        forwardBatch = { messages, target ->
            checkActiveAccount()
            val restriction = nativeForwardRestriction(key.account, target.dialogId, target.topicId)
            check(restriction == null) { restriction.orEmpty() }
            val chat = currentChat()
            val sorted = messages.sortedWith(compareBy<CachedMessage> { it.date }.thenBy { it.id })
            if (chat?.noforwards == true) {
                // P1-3: protected chat — only possible as copies when "send copy" is enabled.
                val replyTopCopy = resolveForwardTopMessage(controller, key.account.slot, target)
                var sent = 0
                for (msg in sorted) {
                    val fresh = loadCachedMessages(key, CacheQuery(anchorId = msg.id, limit = 1)).firstOrNull { it.id == msg.id }
                    checkActiveAccount()
                    val source = fresh?.source ?: continue
                    check(canSendProtectedCopy(key.account.slot, source, chat)) { "当前会话受转发保护限制。" }
                    sendProtectedCopy(key.account.slot, source, target.dialogId, replyTopCopy)
                    sent++
                }
                check(sent > 0) { "没有可转发的消息。" }
                return@ChatMessageActions
            }
            val objs = ArrayList<MessageObject>(sorted.size)
            for (msg in sorted) {
                val fresh = loadCachedMessages(key, CacheQuery(anchorId = msg.id, limit = 1)).firstOrNull { it.id == msg.id }
                checkActiveAccount()
                val source = fresh?.source ?: error("部分消息已不可用，请刷新后重试。")
                val obj = MessageObject(key.account.slot, source, false, false)
                check(obj.canForwardMessage()) { "部分所选消息不允许转发。" }
                objs.add(obj)
            }
            check(objs.isNotEmpty()) { "没有可转发的消息。" }
            val replyTop = resolveForwardTopMessage(controller, key.account.slot, target)
            SendMessagesHelper.getInstance(key.account.slot).sendMessage(objs, target.dialogId, false, false, true, 0, replyTop, -1, 0L)
        },
        deleteBatch = { messages, forAll ->
            checkActiveAccount()
            val chat = currentChat()
            val ids = ArrayList<Int>(messages.size)
            for (msg in messages) {
                val fresh = loadCachedMessages(key, CacheQuery(anchorId = msg.id, limit = 1)).firstOrNull { it.id == msg.id }
                checkActiveAccount()
                val source = fresh?.source ?: error("部分消息已不在缓存中，请刷新。")
                check(MessageObject(key.account.slot, source, false, false).canDeleteMessage(false, chat)) { "部分消息没有删除权限。" }
                ids.add(source.id)
            }
            check(ids.isNotEmpty()) { "没有可删除的消息。" }
            val revoke = if (chat != null && ChatObject.isChannel(chat)) true else forAll
            controller.deleteMessages(ids, null, null, key.dialogId, key.topicId.toInt(), revoke, CHAT_MODE_DEFAULT)
        },
        votePoll = { message, optionBytes ->
            checkActiveAccount()
            val fresh = loadCachedMessages(key, CacheQuery(anchorId = message.id, limit = 1)).firstOrNull { it.id == message.id }
            checkActiveAccount()
            val source = fresh?.source ?: error("原投票消息已不可用，请刷新。")
            val media = source.media as? TLRPC.TL_messageMediaPoll ?: error("该消息不是投票。")
            media.poll ?: error("投票内容不可用。")
            val cachedPoll = fresh.media?.poll ?: error("投票内容不可用。")
            validatePollVote(cachedPoll, optionBytes)?.let { error(it) }
            val peer = controller.getInputPeer(key.dialogId)
            check(peer != null && peer !is TLRPC.TL_inputPeerEmpty) { "会话地址尚未加载。" }
            val req = TLRPC.TL_messages_sendVote().apply {
                this.peer = peer
                this.msg_id = source.id
                this.options.addAll(optionBytes)
            }
            sendMessageUpdateRequest(key, req, "投票失败", ::checkActiveAccount)
        },
        canExportMedia = { message ->
            val file = message.media?.file
            file != null && file.isFile && file.length() > 0L && !isMessageProtectedFromExport(key, message)
        },
        openExternal = { message ->
            val media = message.media ?: error("没有可打开的本机媒体。")
            val file = media.file ?: error("文件尚未下载到本机。")
            val doc = (message.source?.media as? TLRPC.TL_messageMediaDocument)?.document
            val mime = doc?.mime_type.orEmpty()
            openFileWithSystemApp(context, file, media.title, mime, media.kind).getOrThrow()
        },
        saveMedia = { message ->
            val media = message.media ?: return@ChatMessageActions Result.failure(IllegalStateException("没有可保存的本机媒体。"))
            val file = media.file ?: return@ChatMessageActions Result.failure(IllegalStateException("文件尚未下载到本机。"))
            val doc = (message.source?.media as? TLRPC.TL_messageMediaDocument)?.document
            val mime = doc?.mime_type.orEmpty()
            saveFileToLocalStorage(context, file, media.title, mime, media.kind)
        }
    )
}

private sealed interface MessageActionModal {
    data class Menu(val message: CachedMessage) : MessageActionModal
    data class Edit(val message: CachedMessage) : MessageActionModal
    data class Delete(val message: CachedMessage) : MessageActionModal
    data class Forward(val message: CachedMessage) : MessageActionModal
    data class Quote(val message: CachedMessage) : MessageActionModal
    data class PinOptions(val message: CachedMessage) : MessageActionModal
    data class Reactions(val message: CachedMessage) : MessageActionModal
}

@Composable
internal fun MessageActionDialogs(
    selectedMessage: CachedMessage?,
    actions: ChatMessageActions,
    canReply: Boolean,
    onReply: (CachedMessage) -> Unit,
    onFeedback: (String) -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    pinnedMessageId: Int = 0,
    onEnterMultiSelect: ((CachedMessage) -> Unit)? = null,
    /** P2-B5: quote-reply with (start, end) offsets into the message text. */
    onQuoteReply: ((CachedMessage, Int, Int) -> Unit)? = null,
    mediaCaptionLimit: Int = 1024
) {
    var modal by remember(selectedMessage) {
        mutableStateOf<MessageActionModal?>(selectedMessage?.let { MessageActionModal.Menu(it) })
    }
    var busy by remember(selectedMessage) { mutableStateOf(false) }
    var dialogError by remember(selectedMessage) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val active = LocalChatMediaActive.current
    LaunchedEffect(active) { if (!active) { modal = null; onDismiss() } }

    fun closeAll() {
        if (!busy) {
            modal = null
            onDismiss()
        }
    }

    when (val current = modal) {
        null -> Unit
        is MessageActionModal.Menu -> {
            val msg = current.message
            val hasCopyableText = (msg.source?.message?.takeIf { it.isNotBlank() } ?: msg.text).isNotBlank()
            val editable = actions.canEdit(msg)
            val forwardable = actions.canForward(msg)
            val deletable = actions.canDelete(msg)
            AlertDialog(
                onDismissRequest = ::closeAll,
                shape = RoundedCornerShape(28.dp),
                title = { Text("消息操作", style = MaterialTheme.typography.titleLarge) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                msg.text.replace('\n', ' ').ifBlank { "媒体消息" },
                                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (actions.canReact(msg)) {
                            val quick = remember(msg) { actions.quickReactions() }
                            val chosenSet = remember(msg.reactions) { msg.reactions.filter { it.chosen }.map { it.emoji }.toSet() }
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
                            ) {
                                quick.forEach { emoji ->
                                    val chosen = emoji in chosenSet
                                    Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = if (chosen) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                                        modifier = Modifier.clickable(enabled = !busy) {
                                            busy = true; dialogError = null
                                            scope.launch {
                                                try {
                                                    actions.toggleReaction(msg, emoji)
                                                    onFeedback(if (chosen) "已取消 $emoji 反应" else "已添加 $emoji 反应")
                                                    busy = false
                                                    modal = null
                                                    onDismiss()
                                                    onRefresh()
                                                } catch (cancelled: CancellationException) {
                                                    busy = false
                                                    throw cancelled
                                                } catch (failure: Exception) {
                                                    busy = false
                                                    dialogError = failure.message ?: "反应操作失败，请重试。"
                                                }
                                            }
                                        }
                                    ) {
                                        Text(
                                            emoji,
                                            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                            style = MaterialTheme.typography.titleMedium
                                        )
                                    }
                                }
                                if (actions.setReactions != null) {
                                    Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        modifier = Modifier.clickable(enabled = !busy, onClickLabel = "更多回应") {
                                            dialogError = null
                                            modal = MessageActionModal.Reactions(msg)
                                        }
                                    ) {
                                        Text("＋", Modifier.padding(horizontal = 10.dp, vertical = 6.dp), style = MaterialTheme.typography.titleMedium)
                                    }
                                }
                            }
                        }
                        if (hasCopyableText && actions.canCopy(msg)) {
                            val privacyBypass = actions.privacyCopyAllowed(msg)
                            ActionSheetItem(
                                ExpressiveIcons.Copy,
                                if (privacyBypass) "复制文字（隐私控制已放行本机复制）" else "复制文字"
                            ) {
                                runCatching { actions.copyText(msg) }
                                    .onSuccess {
                                        onFeedback(if (privacyBypass) "已复制（隐私控制已放行本机复制）" else "已复制到剪贴板")
                                        closeAll()
                                    }
                                    .onFailure { dialogError = it.message }
                            }
                        }
                        if (onEnterMultiSelect != null && msg.id > 0 && !msg.service) {
                            ActionSheetItem(ExpressiveIcons.SelectAll, "多选消息") {
                                onEnterMultiSelect(msg)
                                closeAll()
                            }
                        }
                        if (actions.canPin(msg)) {
                            val isPinned = (pinnedMessageId != 0 && pinnedMessageId == msg.id) || msg.source?.pinned == true
                            ActionSheetItem(
                                if (isPinned) ExpressiveIcons.Unpin else ExpressiveIcons.Pin,
                                if (isPinned) "取消置顶" else "置顶消息"
                            ) {
                                if (!isPinned) {
                                    dialogError = null
                                    modal = MessageActionModal.PinOptions(msg)
                                    return@ActionSheetItem
                                }
                                busy = true; dialogError = null
                                scope.launch {
                                    try {
                                        actions.pinMessage(msg, true, false, false)
                                        onFeedback(if (isPinned) "已取消置顶" else "已置顶消息")
                                        busy = false
                                        modal = null
                                        onDismiss()
                                        onRefresh()
                                    } catch (cancelled: CancellationException) {
                                        busy = false
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        busy = false
                                        dialogError = failure.message ?: "置顶操作失败，请重试。"
                                    }
                                }
                            }
                        }
                        if (canReply && msg.replyable) {
                            ActionSheetItem(ExpressiveIcons.Reply, "回复此消息") {
                                onReply(msg)
                                closeAll()
                            }
                            if (onQuoteReply != null && !msg.source?.message.isNullOrBlank()) {
                                ActionSheetItem(ExpressiveIcons.Reply, "引用部分文字回复") {
                                    dialogError = null
                                    modal = MessageActionModal.Quote(msg)
                                }
                            }
                        }
                        if (msg.media?.file != null && actions.canExportMedia(msg)) {
                            actions.openExternal?.let { opener ->
                                ActionSheetItem(ExpressiveIcons.File, "用系统应用打开") {
                                    scope.launch {
                                        runCatching { opener(msg) }
                                            .onSuccess { closeAll() }
                                            .onFailure { dialogError = it.message ?: "无法使用系统应用打开" }
                                    }
                                }
                            }
                            actions.saveMedia?.let { saver ->
                                ActionSheetItem(ExpressiveIcons.Download, "保存到本地") {
                                    busy = true; dialogError = null
                                    scope.launch {
                                        val res = saver(msg)
                                        busy = false
                                        res.onSuccess { notice ->
                                            onFeedback(notice)
                                            modal = null
                                            onDismiss()
                                        }.onFailure { err ->
                                            dialogError = err.message ?: "保存失败，请重试。"
                                        }
                                    }
                                }
                            }
                        }
                        if (editable) {
                            ActionSheetItem(ExpressiveIcons.Edit, "编辑消息") {
                                dialogError = null
                                modal = MessageActionModal.Edit(msg)
                            }
                        }
                        if (forwardable) {
                            ActionSheetItem(ExpressiveIcons.Forward, if (actions.forwardAsCopy(msg)) "以无来源副本转发" else "转发消息") {
                                dialogError = null
                                modal = MessageActionModal.Forward(msg)
                            }
                        }
                        if (deletable) {
                            ActionSheetItem(ExpressiveIcons.Delete, "删除消息", tint = MaterialTheme.colorScheme.error) {
                                dialogError = null
                                modal = MessageActionModal.Delete(msg)
                            }
                        }
                        dialogError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    }
                },
                confirmButton = { TextButton(onClick = ::closeAll) { Text(Ex.cancel) } }
            )
        }
        is MessageActionModal.Edit -> {
            val msg = current.message
            val initial = remember(msg) { msg.source?.message ?: msg.text }
            // Web page previews are not media: they keep the 4096 text limit and the "edit text" title.
            val hasMedia = msg.media != null && msg.media.kind != "网页"
            val maxLen = if (hasMedia) mediaCaptionLimit.coerceIn(1, 4096) else 4096
            var text by remember(msg) { mutableStateOf(initial) }
            val trimmed = text.trim()
            val unchanged = trimmed == initial.trim()
            val invalid = (!hasMedia && trimmed.isEmpty()) || trimmed.length > maxLen
            AlertDialog(
                onDismissRequest = ::closeAll,
                shape = RoundedCornerShape(28.dp),
                title = { Text("编辑消息", style = MaterialTheme.typography.titleLarge) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = text,
                            onValueChange = { text = it; dialogError = null },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                            minLines = 2,
                            maxLines = 6,
                            shape = RoundedCornerShape(18.dp),
                            placeholder = { Text(if (hasMedia) "编辑媒体说明…" else "编辑消息内容…") },
                            isError = invalid,
                            supportingText = {
                                Text("${trimmed.length} / $maxLen")
                            }
                        )
                        dialogError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    }
                },
                confirmButton = {
                    Button(
                        enabled = !busy && !invalid && !unchanged,
                        shape = RoundedCornerShape(18.dp),
                        onClick = {
                            busy = true; dialogError = null
                            scope.launch {
                                try {
                                    actions.editMessage(msg, text)
                                    onFeedback("消息已更新")
                                    busy = false
                                    modal = null
                                    onDismiss()
                                    onRefresh()
                                } catch (cancelled: CancellationException) {
                                    busy = false
                                    throw cancelled
                                } catch (failure: Exception) {
                                    busy = false
                                    dialogError = failure.message ?: "编辑失败，请重试。"
                                }
                            }
                        }
                    ) { Text(if (busy) "保存中…" else "确认保存编辑") }
                },
                dismissButton = { TextButton(enabled = !busy, onClick = ::closeAll) { Text(Ex.cancel) } }
            )
        }
        is MessageActionModal.Delete -> {
            val msg = current.message
            val allowForAll = remember(msg) { actions.canDeleteForAll(msg) }
            var forAll by remember(msg) { mutableStateOf(allowForAll) }
            AlertDialog(
                onDismissRequest = ::closeAll,
                shape = RoundedCornerShape(28.dp),
                title = { Text("删除消息？", style = MaterialTheme.typography.titleLarge) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            msg.text.replace('\n', ' ').take(120).ifBlank { "媒体消息" },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (allowForAll) {
                            Row(
                                Modifier.fillMaxWidth().clickable(enabled = !busy) { forAll = !forAll }.padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Checkbox(checked = forAll, onCheckedChange = { if (!busy) forAll = it })
                                Text("同时为对方删除", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        dialogError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    }
                },
                confirmButton = {
                    Button(
                        enabled = !busy,
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        onClick = {
                            busy = true; dialogError = null
                            scope.launch {
                                try {
                                    actions.deleteMessage(msg, forAll)
                                    onFeedback("已删除消息")
                                    busy = false
                                    modal = null
                                    onDismiss()
                                    onRefresh()
                                } catch (cancelled: CancellationException) {
                                    busy = false
                                    throw cancelled
                                } catch (failure: Exception) {
                                    busy = false
                                    dialogError = failure.message ?: "删除失败，请重试。"
                                }
                            }
                        }
                    ) { Text(if (busy) "删除中…" else "确认删除") }
                },
                dismissButton = { TextButton(enabled = !busy, onClick = ::closeAll) { Text(Ex.cancel) } }
            )
        }
        is MessageActionModal.Forward -> {
            AdvancedForwardDialog(
                messages = listOf(current.message),
                actions = actions,
                onFeedback = onFeedback,
                onDone = { modal = null; onDismiss(); onRefresh() },
                onDismiss = ::closeAll
            )
        }
        is MessageActionModal.Quote -> {
            val msg = current.message
            val text = msg.source?.message.orEmpty()
            QuoteSelectDialog(
                text = text,
                onConfirm = { start, end ->
                    onQuoteReply?.invoke(msg, start, end)
                    closeAll()
                },
                onDismiss = ::closeAll
            )
        }
        is MessageActionModal.PinOptions -> {
            val msg = current.message
            val pinScope = remember(msg) { actions.pinScope() }
            PinOptionsDialog(
                scope = pinScope,
                onConfirm = { oneSide, notify ->
                    busy = true
                    scope.launch {
                        try {
                            actions.pinMessage(msg, false, oneSide, notify)
                            onFeedback(if (oneSide) "已仅为自己置顶" else if (!notify && pinScope != PinScope.Self && pinScope != PinScope.Private) "已静默置顶" else "已置顶消息")
                            busy = false
                            modal = null
                            onDismiss()
                            onRefresh()
                        } catch (cancelled: CancellationException) {
                            busy = false
                            throw cancelled
                        } catch (failure: Exception) {
                            busy = false
                            dialogError = failure.message ?: "置顶操作失败，请重试。"
                            modal = MessageActionModal.Menu(msg)
                        }
                    }
                },
                onDismiss = ::closeAll
            )
        }
        is MessageActionModal.Reactions -> {
            val msg = current.message
            val setter = actions.setReactions
            val options = remember(msg) { actions.availableReactions(msg) }
            val initial = remember(msg) { nativeChosenReactions(msg) }
            val limit = remember(msg) { actions.maxReactions() }
            if (setter == null) {
                LaunchedEffect(msg) { modal = MessageActionModal.Menu(msg) }
            } else {
                FullReactionPickerDialog(
                    options = options,
                    initial = initial,
                    maxReactions = limit,
                    onApply = { picked -> setter(msg, picked) },
                    onDone = { note -> onFeedback(note); modal = null; onDismiss(); onRefresh() },
                    onDismiss = ::closeAll
                )
            }
        }
    }
}

@Composable
private fun ActionSheetItem(
    icon: ImageVector,
    label: String,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
            Text(label, style = MaterialTheme.typography.bodyLarge, color = tint, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
internal fun BatchDeleteDialog(
    messages: List<CachedMessage>,
    actions: ChatMessageActions,
    onFeedback: (String) -> Unit,
    onDone: () -> Unit,
    onDismiss: () -> Unit
) {
    val allowForAll = remember(messages) { messages.isNotEmpty() && messages.all { actions.canDeleteForAll(it) } }
    var forAll by remember(messages) { mutableStateOf(allowForAll) }
    var busy by remember(messages) { mutableStateOf(false) }
    var dialogError by remember(messages) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        shape = RoundedCornerShape(28.dp),
        title = { Text("批量删除 ${messages.size} 条消息？", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("确认删除选中的 ${messages.size} 条消息？此操作不可撤销。", style = MaterialTheme.typography.bodyMedium)
                if (allowForAll) {
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = !busy) { forAll = !forAll }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Checkbox(checked = forAll, onCheckedChange = { if (!busy) forAll = it })
                        Text("同时为对方删除", style = MaterialTheme.typography.bodyMedium)
                    }
                }
                dialogError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy,
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                onClick = {
                    busy = true; dialogError = null
                    scope.launch {
                        try {
                            actions.deleteBatch(messages, forAll)
                            onFeedback("已批量删除 ${messages.size} 条消息")
                            busy = false
                            onDone()
                        } catch (cancelled: CancellationException) {
                            busy = false; throw cancelled
                        } catch (failure: Exception) {
                            busy = false; dialogError = failure.message ?: "批量删除失败，请重试。"
                        }
                    }
                }
            ) { Text(if (busy) "删除中…" else "确认批量删除") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(Ex.cancel) } }
    )
}
