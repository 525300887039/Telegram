package org.telegram.ui.expressive

import android.os.Looper
import android.util.Base64
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.SerializedData
import org.telegram.tgnet.TLRPC
import java.util.UUID

internal data class NativeDraft(val text: String = "", val replyId: Int = 0, val token: String = "", val simple: Boolean = true) {
    val empty get() = text.isEmpty() && replyId == 0 && simple
}

internal fun nativeDraftSnapshot(draft: TLRPC.DraftMessage?): NativeDraft {
    if (draft == null || draft is TLRPC.TL_draftMessageEmpty) return NativeDraft()
    val buffer = SerializedData(draft.objectSize)
    val token = try { draft.serializeToStream(buffer); Base64.encodeToString(buffer.toByteArray(), Base64.NO_WRAP) } finally { buffer.cleanup() }
    val reply = draft.reply_to
    return NativeDraft(draft.message.orEmpty(), reply?.reply_to_msg_id ?: 0, token,
        draft.entities.isEmpty() && draft.rich_message == null && draft.suggested_post == null && draft.effect == 0L &&
            (reply == null || reply is TLRPC.TL_inputReplyToMessage &&
                (reply.reply_to_peer_id == null || reply.reply_to_peer_id is TLRPC.TL_inputPeerEmpty) &&
                reply.quote_text.isNullOrEmpty() && reply.quote_entities.isNullOrEmpty() && reply.monoforum_peer_id == null))
}

internal fun slowmodeRemainingSeconds(
    slowmodeEnabled: Boolean,
    isAdmin: Boolean,
    nextSendDate: Int,
    currentTimeSeconds: Int
): Int {
    if (!slowmodeEnabled || isAdmin || nextSendDate <= 0) return 0
    return (nextSendDate - currentTimeSeconds).coerceAtLeast(0)
}

internal fun formatSlowmodeNotice(remainingSeconds: Int, actionLabel: String = "发送"): String? =
    if (remainingSeconds <= 0) null
    else "慢速模式冷却中，请 ${formatTtlDuration(remainingSeconds)} 后再$actionLabel。"

internal fun mergeNativeDraft(
    local: LocalChatDraft,
    native: NativeDraft,
    allowPlainTextFallback: Boolean = false
): LocalChatDraft {
    check(native.simple || allowPlainTextFallback) { "原生草稿含格式、引用或特殊内容，请点击「按纯文本导入」合并。" }
    check(local.replyId == 0 || native.replyId == 0 || local.replyId == native.replyId) { "两份草稿回复不同消息，已保留双方内容。" }
    val text = if (local.text.isBlank() || local.text == native.text) native.text else if (native.text.isBlank()) local.text else local.text + "\n\n" + native.text
    check(text.length <= 4096) { "合并后超过 4096 字符，已保留双方内容。" }
    return local.copy(text = text, replyId = if (local.replyId != 0) local.replyId else native.replyId)
}

/** Callbacks allow isolated checks to exercise the same actions without a Telegram account or network. */
internal class ChatBusiness(
    val readDraft: () -> NativeDraft,
    val permission: () -> String?,
    val send: suspend (LocalChatDraft, String, NativeDraft) -> Unit,
    val retry: suspend (CachedMessage) -> Unit,
    val destination: () -> String = { "当前测试会话" },
    val mediaPermission: (String) -> String? = { permission() },
    val syncNativeDraft: ((String, Int) -> Unit)? = null,
    val clearNativeDraft: (() -> Unit)? = null,
    val isBlockedPeer: (() -> Boolean)? = null,
    val unblockPeer: ((() -> Unit) -> Unit)? = null,
    val slowmodeRemaining: (() -> Int)? = null
)

internal fun nativeSendRestriction(key: ChatKey, kind: String? = null, metadata: PermissionMetadata? = null): String? {
    if (!key.account.isCurrent()) return "账号已退出或重新登录，请重新打开会话。"
    if (SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter) return "请先解锁 Telegram。"
    if (UserConfig.selectedAccount != key.account.slot) return "请先在 Telegram 主界面切换到此账号，再发送。"
    val controller = MessagesController.getInstance(key.account.slot)
    if (!DialogObject.isUserDialog(key.dialogId) && !DialogObject.isChatDialog(key.dialogId)) return "此会话暂不支持发送。"
    if (controller.blockePeers.indexOfKey(key.dialogId) >= 0) return "此会话已被屏蔽，请先解除屏蔽后再发送。"
    if (key.dialogId > 0) {
        val user = controller.getUser(key.dialogId) ?: return "用户资料尚未加载。"
        if (UserObject.isDeleted(user) || user is TLRPC.TL_userEmpty) return "用户已不可用。"
        val full = metadata?.userFull ?: controller.getUserFull(key.dialogId)
        if (key.dialogId != key.account.userId && full == null) return "发送权限资料尚未加载。"
        userFullRestriction(full, controller.getUserFull(key.dialogId), UserConfig.getInstance(key.account.slot).isPremium)?.let { return it }
        if ((full?.contact_require_premium == true || user.contact_require_premium) && !UserConfig.getInstance(key.account.slot).isPremium)
            return "对方仅接收联系人或 Telegram Premium 用户的消息。"
        if (user.bot && key.topicId != 0L) return "当前独立版暂不支持机器人话题内发送。"
    } else {
        val chat = controller.getChat(-key.dialogId) ?: return "群组资料尚未加载。"
        val full = controller.getChatFull(chat.id) ?: return "发送权限资料尚未加载。"
        if (full.blocked) return "此会话已被屏蔽，请先解除屏蔽后再发送。"
        if (ChatObject.isNotInChat(chat) || !ChatObject.canSendMessages(chat) || !(when (kind) {
                "图片" -> ChatObject.canSendPhoto(chat)
                "视频" -> ChatObject.canSendVideo(chat)
                "文件" -> ChatObject.canSendDocument(chat)
                "语音" -> ChatObject.canSendVoice(chat)
                else -> ChatObject.canSendPlain(chat)
            }) ||
            ChatObject.isChannelAndNotMegaGroup(chat) && !ChatObject.canPost(chat)) return "当前没有发送${kind ?: "文字"}的权限。"
        if (ChatObject.isMonoForum(chat)) return "当前独立版暂不支持频道私信发送。"
        val remaining = slowmodeRemainingSeconds(
            slowmodeEnabled = chat.slowmode_enabled,
            isAdmin = ChatObject.hasAdminRights(chat),
            nextSendDate = full.slowmode_next_send_date,
            currentTimeSeconds = ConnectionsManager.getInstance(key.account.slot).currentTime
        )
        formatSlowmodeNotice(remaining, "发送")?.let { return it }
        if (ChatObject.isForum(chat) && key.topicId == 0L) return "请先选择具体话题。"
        if (key.topicId != 0L) {
            val topic = controller.topicsController.findTopic(chat.id, key.topicId) ?: return "话题资料尚未加载。"
            if (topic.closed || topic.hidden) return "该话题已关闭或隐藏，暂无法发送消息。"
        }
        // The helper uses this same loaded send-as profile; show its identity in the confirmation below.
        if (full.default_send_as != null && controller.getInputPeer(full.default_send_as) == null) return "发送身份尚未加载。"
    }
    val stars = maxOf(
        controller.getSendPaidMessagesStars(key.dialogId),
        DialogObject.getMessagesStarsPrice(controller.isUserContactBlocked(key.dialogId, true))
    )
    if (stars > 0) return "此会话发送消息需支付 $stars Stars，当前独立版暂不支持付费消息确认。"
    val peer = controller.getInputPeer(key.dialogId)
    if (peer == null || peer is TLRPC.TL_inputPeerEmpty) return "会话地址尚未加载。"
    return null
}

/** Neither a stale controller snapshot nor a local fallback may relax the other's restrictions. */
internal fun userFullRestriction(fetched: TLRPC.UserFull?, current: TLRPC.UserFull?, premium: Boolean): String? {
    val snapshots = listOfNotNull(fetched, current)
    if (snapshots.any { it.blocked }) return "此用户已被屏蔽，请先解除屏蔽后再发送。"
    if (!premium && snapshots.any { it.contact_require_premium }) return "对方仅接收联系人或 Telegram Premium 用户的消息。"
    val paidStars = snapshots.maxOfOrNull { it.send_paid_messages_stars } ?: 0L
    if (paidStars > 0) return "此会话发送消息需支付 $paidStars Stars，当前独立版暂不支持付费发送。"
    return null
}

internal fun nativeChatBusiness(key: ChatKey, metadata: PermissionMetadata? = null, permissions: ChatPermissions? = null): ChatBusiness {
    val controller = MessagesController.getInstance(key.account.slot)
    val data = MediaDataController.getInstance(key.account.slot)
    fun sendAsId(): Long {
        val chat = if (key.dialogId < 0) controller.getChat(-key.dialogId) else null
        return if (chat != null) ChatObject.getSendAsPeerId(chat, controller.getChatFull(chat.id), true) else key.account.userId
    }
    fun restriction(kind: String? = null): String? =
        if (permissions != null && !permissions.ready) "发送权限资料尚未就绪。"
        else nativeSendRestriction(key, kind, metadata)
    fun checkCurrent(kind: String? = null) { check(Looper.myLooper() == Looper.getMainLooper()); check(restriction(kind) == null) { restriction(kind).orEmpty() } }
    return ChatBusiness(
        readDraft = { check(key.account.isCurrent()) { "账号已变化。" }; nativeDraftSnapshot(data.getDraft(key.dialogId, key.topicId)) },
        permission = { restriction() },
        send = { draft, token, expected ->
            val attachments = draft.allAttachments
            val firstKind = attachments.firstOrNull()?.kind
            if (attachments.size >= 2) {
                val (mediaList, replyObj, topObj) = try {
                    attachments.forEach { checkCurrent(it.kind) }
                    val sender = sendAsId()
                    val reply = if (draft.replyId == 0) null else {
                        loadCachedMessages(key, CacheQuery(anchorId = draft.replyId, limit = 1))
                            .firstOrNull { it.id == draft.replyId && it.replyable && it.id > 0 }?.source
                            ?: error("回复源已不可用，草稿已保留；请取消回复后重试。")
                    }
                    val top = if (key.topicId != 0L) controller.topicsController.findTopic(-key.dialogId, key.topicId)?.topicStartMessage else null
                    if (key.topicId != 0L) check(top?.id?.toLong() == key.topicId) { "话题起始消息尚未缓存，请刷新话题列表后重试。" }
                    check(nativeDraftSnapshot(data.getDraft(key.dialogId, key.topicId)) == expected) { "原生草稿已变化，请重新核对。" }
                    val prepared = prepareGroupedMediaInfo(ApplicationLoader.applicationContext, key, draft, token)
                    attachments.forEach { checkCurrent(it.kind) }
                    check(sender == sendAsId()) { "发送身份已变化，请重新确认。" }
                    check(nativeDraftSnapshot(data.getDraft(key.dialogId, key.topicId)) == expected) { "原生草稿已变化，请重新核对。" }
                    val topMessageObj = top?.let { MessageObject(key.account.slot, it, false, false).apply { isTopicMainMessage = true } }
                    val replyMessageObj = reply?.let { MessageObject(key.account.slot, it, false, false) } ?: topMessageObj
                    Triple(prepared, replyMessageObj, topMessageObj)
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { throw NotSubmitted(error.message.orEmpty()) }
                val forceDoc = attachments.any { it.kind == "文件" }
                SendMessagesHelper.prepareSendingMedia(
                    AccountInstance.getInstance(key.account.slot),
                    mediaList,
                    key.dialogId,
                    replyObj,
                    topObj,
                    null,
                    null,
                    forceDoc,
                    !forceDoc,
                    null,
                    true,
                    0,
                    0,
                    0,
                    false,
                    null,
                    null,
                    0L,
                    false,
                    0L,
                    0L,
                    null
                )
            } else {
                val params = try {
                    checkCurrent(firstKind)
                    val sender = sendAsId()
                    val reply = if (draft.replyId == 0) null else {
                        loadCachedMessages(key, CacheQuery(anchorId = draft.replyId, limit = 1))
                            .firstOrNull { it.id == draft.replyId && it.replyable && it.id > 0 }?.source
                            ?: error("回复源已不可用，草稿已保留；请取消回复后重试。")
                    }
                    checkCurrent(firstKind)
                    check(sender == sendAsId()) { "发送身份已变化，请重新确认。" }
                    val top = if (key.topicId != 0L) controller.topicsController.findTopic(-key.dialogId, key.topicId)?.topicStartMessage else null
                    if (key.topicId != 0L) check(top?.id?.toLong() == key.topicId) { "话题起始消息尚未缓存，请刷新话题列表后重试。" }
                    check(nativeDraftSnapshot(data.getDraft(key.dialogId, key.topicId)) == expected) { "原生草稿已变化，请重新核对。" }
                    val prepared = if (attachments.isEmpty()) textSendParams(key, draft, reply, top, token)
                    else attachmentSendParams(ApplicationLoader.applicationContext, key, draft, reply, top, token)
                    checkCurrent(firstKind)
                    check(sender == sendAsId()) { "发送身份已变化，请重新确认。" }
                    check(nativeDraftSnapshot(data.getDraft(key.dialogId, key.topicId)) == expected) { "原生草稿已变化，请重新核对。" }
                    prepared
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) { throw NotSubmitted(error.message.orEmpty()) }
                SendMessagesHelper.getInstance(key.account.slot).sendMessage(params)
            }
        },
        retry = { message ->
            checkCurrent(message.source?.params?.get("expressive_media_kind") ?: message.media?.kind)
            check(!SendMessagesHelper.getInstance(key.account.slot).isSendingMessage(message.id)) { "原消息已在发送中。" }
            // Re-read immediately before retry. Reuse the original id/random_id via Telegram's retry path.
            val fresh = loadCachedMessages(key, CacheQuery(anchorId = message.id, limit = 1)).firstOrNull { it.id == message.id }
            checkCurrent(fresh?.source?.params?.get("expressive_media_kind") ?: fresh?.media?.kind)
            check(fresh != null && fresh.mine && fresh.source != null && fresh.sendState == MessageObject.MESSAGE_SEND_STATE_SEND_ERROR &&
                fresh.source.params?.containsKey("expressive_submission") == true) { "此消息状态已变化，请刷新。" }
            check(!SendMessagesHelper.getInstance(key.account.slot).isSendingMessage(message.id)) { "原消息已在发送中。" }
            val source = fresh.source
            check(source.message == message.source?.message && source.random_id != 0L) { "原消息缺少发送标识，无法直接重试；请复制内容后重新发送。" }
            check(SendMessagesHelper.getInstance(key.account.slot).retrySendMessage(MessageObject(key.account.slot, source, false, false), false, 0)) { "原消息重试失败，请检查网络或重新发送。" }
        },
        mediaPermission = { restriction(it) },
        destination = {
            val chat = if (key.dialogId < 0) controller.getChat(-key.dialogId) else null
            val recipient = DialogObject.getDialogTitle(chat ?: controller.getUser(key.dialogId))
            val senderId = if (chat != null) ChatObject.getSendAsPeerId(chat, controller.getChatFull(chat.id), true) else key.account.userId
            val sender = DialogObject.getDialogTitle(if (senderId < 0) controller.getChat(-senderId) else controller.getUser(senderId))
            "${sender.ifBlank { "账号 ${key.account.slot + 1}" }} → ${recipient.ifBlank { key.dialogId.toString() }}"
        },
        syncNativeDraft = { text, replyId ->
            if (Looper.myLooper() == Looper.getMainLooper() &&
                permissionIdentityValid(key) &&
                UserConfig.selectedAccount == key.account.slot
            ) {
                val existing = nativeDraftSnapshot(data.getDraft(key.dialogId, key.topicId))
                // Never overwrite rich-text / quote / effect native drafts.
                if (existing.simple && (existing.text != text || existing.replyId != replyId)) {
                    val replyMsg = if (replyId > 0) {
                        TLRPC.TL_message().apply {
                            id = replyId
                            dialog_id = key.dialogId
                            peer_id = controller.getPeer(key.dialogId)
                        }
                    } else null
                    runCatching {
                        data.saveDraft(key.dialogId, key.topicId.toInt(), text, null, replyMsg, false, 0L)
                    }
                }
            }
        },
        clearNativeDraft = {
            if (Looper.myLooper() == Looper.getMainLooper() &&
                permissionIdentityValid(key) &&
                UserConfig.selectedAccount == key.account.slot
            ) {
                data.saveDraft(key.dialogId, key.topicId.toInt(), "", null, null, false, 0L)
            }
        },
        isBlockedPeer = {
            permissionIdentityValid(key) && (
                controller.blockePeers.indexOfKey(key.dialogId) >= 0 ||
                    (key.dialogId > 0 && (metadata?.userFull?.blocked == true || controller.getUserFull(key.dialogId)?.blocked == true)) ||
                    (key.dialogId < 0 && controller.getChatFull(-key.dialogId)?.blocked == true)
                )
        },
        unblockPeer = { onDone ->
            if (Looper.myLooper() == Looper.getMainLooper() &&
                permissionIdentityValid(key) &&
                UserConfig.selectedAccount == key.account.slot
            ) {
                controller.unblockPeer(key.dialogId) { onDone() }
            }
        },
        slowmodeRemaining = {
            if (key.dialogId >= 0) 0 else {
                val chat = controller.getChat(-key.dialogId)
                val full = chat?.let { controller.getChatFull(it.id) }
                if (chat == null || full == null) 0 else slowmodeRemainingSeconds(
                    slowmodeEnabled = chat.slowmode_enabled,
                    isAdmin = ChatObject.hasAdminRights(chat),
                    nextSendDate = full.slowmode_next_send_date,
                    currentTimeSeconds = ConnectionsManager.getInstance(key.account.slot).currentTime
                )
            }
        }
    )
}

internal fun textSendParams(key: ChatKey, draft: LocalChatDraft, reply: TLRPC.Message?, top: TLRPC.Message?, token: String): SendMessagesHelper.SendMessageParams {
    val hasAttachments = draft.hasAttachments
    require((draft.text.isNotBlank() || hasAttachments) && draft.text.length <= if (!hasAttachments) 4096 else 1024)
    require(token.isNotBlank())
    require(draft.replyId == 0 || reply?.id == draft.replyId && reply.id > 0)
    require(key.topicId == 0L || top?.id?.toLong() == key.topicId)
    val topObject = top?.let { MessageObject(key.account.slot, it, false, false).apply { isTopicMainMessage = true } }
    return SendMessagesHelper.SendMessageParams.of(draft.text, key.dialogId).apply {
        notify = true; searchLinks = false
        replyToTopMsg = topObject
        replyToMsg = reply?.let { MessageObject(key.account.slot, it, false, false) } ?: topObject
        params = hashMapOf("expressive_submission" to token)
    }
}

internal class NotSubmitted(message: String) : IllegalStateException(message)

/** Persist a submission lock before dispatch. An uncertain/crashed handoff is never automatically resent. */
internal suspend fun submitChatDraft(key: ChatKey, expected: NativeDraft, draft: LocalChatDraft, store: ChatDraftStore,
    business: ChatBusiness, onPending: (LocalChatDraft) -> Unit = {}): LocalChatDraft {
    val attachments = draft.allAttachments
    check((draft.text.isNotBlank() || attachments.isNotEmpty()) && draft.text.length <= if (attachments.isEmpty()) 4096 else 1024) { "文字最多 4096 字符，媒体说明最多 1024 字符。" }
    val current = store.read(key)
    check(draft.submission.isEmpty() && current.submission.isEmpty()) { "这份草稿已提交，请查看消息状态。" }
    check(current.text == draft.text && current.replyId == draft.replyId && current.allAttachments == attachments) { "本机草稿已变化，请重新核对。" }
    val restriction = if (attachments.isEmpty()) business.permission() else attachments.firstNotNullOfOrNull { business.mediaPermission(it.kind) }
    check(restriction == null) { restriction.orEmpty() }
    check(business.readDraft() == expected) { "原生草稿已变化，请重新核对。" }
    check(expected.empty || expected.simple && expected.text == draft.text && expected.replyId == draft.replyId) {
        "原生草稿与本机内容不同，已保留双方；请点击「原生草稿」合并或清空云端草稿。"
    }
    val pending = draft.copy(submission = UUID.randomUUID().toString())
    store.write(key, pending)
    if (!store.flush()) { store.write(key, draft); store.flush(); throw NotSubmitted("草稿未能落盘，未提交发送。") }
    onPending(pending)
    try { business.send(pending, pending.submission, expected) }
    catch (error: NotSubmitted) { store.write(key, draft); store.flush(); throw error }
    return pending
}

@Composable internal fun NativeChatActions(key: ChatKey, draft: LocalChatDraft, store: ChatDraftStore, business: ChatBusiness,
    onDraft: (LocalChatDraft) -> Unit, onRefresh: () -> Unit, onSendReviewChange: (Boolean) -> Unit = {}) {
    val scope = rememberCoroutineScope()
    var panel by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<NativeDraft?>(null) }
    var snapshot by remember { mutableStateOf<NativeDraft?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var copies by remember { mutableStateOf<List<String>?>(null) }
    val active = LocalChatMediaActive.current
    val slowmodeLeftInitial = business.slowmodeRemaining?.invoke() ?: 0
    var slowmodeTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(key, slowmodeLeftInitial) {
        if (slowmodeLeftInitial > 0) {
            delay(1000)
            slowmodeTick++
        }
    }
    val attachments = draft.allAttachments
    val restriction = remember(attachments, draft.submission, slowmodeTick) {
        if (attachments.isEmpty()) business.permission() else attachments.firstNotNullOfOrNull { business.mediaPermission(it.kind) }
    }
    LaunchedEffect(confirm != null || busy) { onSendReviewChange(confirm != null || busy) }
    DisposableEffect(Unit) { onDispose { onSendReviewChange(false) } }
    AttachmentActions(key, draft, onDraft)
    ChatVoiceRecorderBar(
        key = key,
        enabled = draft.submission.isEmpty(),
        voiceRestriction = business.mediaPermission("语音"),
        onVoiceReady = { voiceAtt -> onDraft(draft.withAttachments(listOf(voiceAtt))) }
    )
    LaunchedEffect(active) { if (!active) { panel = false; confirm = null; copies = null } }
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(
                onClick = { runCatching { business.readDraft() }.onSuccess { snapshot = it; panel = true }.onFailure { error = it.message } },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) { Text("原生草稿") }
            TextButton(
                onClick = { runCatching { store.submittedCopies(key) }.onSuccess { copies = it }.onFailure { error = it.message } },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) { Text("提交副本") }
        }
        Button(
            enabled = restriction == null && (draft.text.isNotBlank() || attachments.isNotEmpty()) && draft.submission.isEmpty() && !busy,
            onClick = {
                runCatching {
                    check(restriction == null) { restriction.orEmpty() }
                    business.syncNativeDraft?.invoke(draft.text, draft.replyId)
                    business.readDraft()
                }
                    .onSuccess { confirm = it; error = null }.onFailure { error = it.message }
            },
            shape = RoundedCornerShape(18.dp),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
        ) {
            Icon(ExpressiveIcons.Send, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                when {
                    attachments.isEmpty() -> "发送文字…"
                    attachments.size > 1 -> "发送 ${attachments.size} 个附件…"
                    else -> "发送附件…"
                }
            )
        }
    }
    if (draft.submission.isNotEmpty()) {
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                Text("已记录本次提交，请刷新核对消息状态；失败时从原消息重试。", style = MaterialTheme.typography.bodySmall)
                TextButton(
                    onClick = { runCatching { store.nextDraft(key) }.onSuccess(onDraft).onFailure { error = it.message } },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                ) { Text("保留提交副本，写新草稿") }
            }
        }
    }
    restriction?.let {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(it, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (business.isBlockedPeer?.invoke() == true && business.unblockPeer != null) {
                TextButton(
                    onClick = { business.unblockPeer.invoke { error = null; onRefresh() } },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) { Text("解除屏蔽") }
            }
        }
    }
    error?.let {
        Text(it, Modifier.padding(horizontal = 16.dp, vertical = 2.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    copies?.let { saved -> AlertDialog(onDismissRequest = { copies = null }, title = { Text("提交副本") }, text = {
        Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
            Text("${saved.size} 份历史副本，仅供核对；发送结果请以会话消息状态为准。")
            saved.forEach { HorizontalDivider(); androidx.compose.foundation.text.selection.SelectionContainer { Text(it) } }
        }
    }, confirmButton = { TextButton(onClick = { copies = null }) { Text("关闭") } }) }
    if (panel) AlertDialog(onDismissRequest = { panel = false }, title = { Text("原生草稿") }, text = {
        Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(snapshot?.text?.ifEmpty { "暂无文字" }.orEmpty())
            if (snapshot?.replyId != 0) Text("回复消息 #${snapshot?.replyId}")
            if (snapshot?.simple == false) {
                Text(
                    "该云端草稿含富文本、引用或特效，可按纯文本导入或清空云端草稿。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Text("复制或合并只修改本机草稿，原生草稿继续保留。")
            if (snapshot?.empty == false && business.clearNativeDraft != null) {
                TextButton(
                    onClick = {
                        runCatching { business.clearNativeDraft.invoke() }
                            .onSuccess { snapshot = NativeDraft(); panel = false; error = null }
                            .onFailure { error = it.message }
                    },
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp)
                ) { Text("清空云端草稿", color = MaterialTheme.colorScheme.error) }
            }
        }
    }, confirmButton = { TextButton(enabled = draft.submission.isEmpty(), onClick = {
        runCatching {
            check(business.readDraft() == snapshot) { "原生草稿已变化，请重新打开。" }
            val snap = checkNotNull(snapshot)
            mergeNativeDraft(draft, snap, allowPlainTextFallback = !snap.simple)
        }.onSuccess { onDraft(it); panel = false; error = null }.onFailure { error = it.message; panel = false }
    }) {
        Text(
            if (snapshot?.simple == false) "按纯文本导入"
            else if (draft.text.isBlank()) "复制到本机"
            else "合并到本机"
        )
    } }, dismissButton = { TextButton(onClick = { panel = false }) { Text("保留双方") } })
    confirm?.let { native -> AlertDialog(onDismissRequest = { if (!busy) confirm = null }, title = { Text("发送到当前会话") }, text = {
        Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
            Text(business.destination())
            Text("账号 ${key.account.slot + 1} · 会话 ${key.dialogId}" + if (key.topicId != 0L) " · 话题 ${key.topicId}" else "")
            if (attachments.size == 1) {
                CachedMediaContent(attachments.first().media(), audioEnabled = false)
            } else if (attachments.size > 1) {
                Text("共 ${attachments.size} 个媒体附件：${attachments.joinToString("、") { it.name }}", style = MaterialTheme.typography.bodySmall)
            }
            Text(draft.text)
            if (draft.replyId != 0) Text("回复消息 #${draft.replyId}")
            Text("确认后使用 Telegram 发送；相同的原生草稿会被消费。本机保留已提交副本。")
        }
    }, confirmButton = { TextButton(enabled = !busy, onClick = {
        if (!busy) { busy = true; scope.launch {
            runCatching { submitChatDraft(key, native, draft, store, business, onDraft) }
                .onSuccess { onDraft(it); error = null }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; error = it.message; onDraft(store.read(key)) }
            busy = false; confirm = null; onRefresh()
        } }
    }) { Text("确认发送") } }, dismissButton = { TextButton(enabled = !busy, onClick = { confirm = null }) { Text("取消") } }) }
}
