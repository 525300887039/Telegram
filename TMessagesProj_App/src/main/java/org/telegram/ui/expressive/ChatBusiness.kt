package org.telegram.ui.expressive

import android.os.Looper
import android.util.Base64
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.SerializedData
import org.telegram.tgnet.TLRPC
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.TimeZone
import java.util.UUID

/** Shared cursor between the composer field and external inserters (emoji panel, input assist). */
internal class ComposerCursorState {
    var selection by mutableStateOf(TextRange.Zero)
    /** Selection to apply after the next external rewrite of the draft text. */
    var pendingSelection by mutableStateOf<TextRange?>(null)
}

internal fun clampTextRange(range: TextRange, length: Int): TextRange =
    TextRange(range.start.coerceIn(0, length), range.end.coerceIn(0, length))

/** Inserts [insert] replacing the current selection; returns new text and collapsed cursor after the insertion. */
internal fun insertAtSelection(text: String, selection: TextRange, insert: String): Pair<String, TextRange> {
    val s = minOf(selection.start, selection.end).coerceIn(0, text.length)
    val e = maxOf(selection.start, selection.end).coerceIn(0, text.length)
    return (text.substring(0, s) + insert + text.substring(e)) to TextRange(s + insert.length)
}

/**
 * Keeps the IME composition intact: only when the draft text was rewritten outside the IME path
 * (send cleared, emoji inserted, draft imported…) is a fresh [TextFieldValue] produced.
 */
internal fun syncComposerValue(
    current: TextFieldValue, draftText: String, desiredSelection: TextRange, pendingSelection: TextRange? = null
): TextFieldValue = if (current.text == draftText && pendingSelection == null) current
    else TextFieldValue(draftText, clampTextRange(pendingSelection ?: desiredSelection, draftText.length))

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
            draft.media == null && draft.ai_style == null && !draft.invert_media && !draft.no_webpage &&
            (reply == null || reply is TLRPC.TL_inputReplyToMessage &&
                (reply.reply_to_peer_id == null || reply.reply_to_peer_id is TLRPC.TL_inputPeerEmpty) &&
                reply.quote_text.isNullOrEmpty() && reply.quote_entities.isNullOrEmpty() && reply.quote_rich.isNullOrEmpty() && reply.monoforum_peer_id == null))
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

/** P1-4: media captions follow the server caption limit (1024 default / 4096 premium). */
internal fun serverCaptionLimit(slot: Int): Int =
    runCatching { MessagesController.getInstance(slot).captionMaxLengthLimit }.getOrDefault(1024).coerceIn(1, 4096)

/** Plain text messages allow 4096 characters; with media the text is a caption. */
internal fun composerTextLimit(slot: Int, hasMedia: Boolean): Int = if (hasMedia) serverCaptionLimit(slot) else 4096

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

internal data class SendOptions(
    val notify: Boolean = true,
    val scheduleDate: Int = 0,
    /** P1-2: outgoing link previews are on unless the user disables them for this send. */
    val linkPreview: Boolean = true,
    /** For text that did not come from the composer: the cloud draft is neither compared nor consumed. */
    val keepDraft: Boolean = false
) {
    /** Whether the cloud draft outlives this message. Only plain text typed over that very draft uses it up. */
    fun leavesDraft(cloud: NativeDraft, hasAttachments: Boolean): Boolean =
        keepDraft || hasAttachments || !cloud.simple || cloud.empty
}

internal enum class SchedulePreset(val label: String) {
    In10Min("10 分钟后"),
    In1Hour("1 小时后"),
    Tonight21("今晚 21:00"),
    Tomorrow9("明天 09:00")
}

internal fun computeScheduleEpochSeconds(
    preset: SchedulePreset,
    nowMillis: Long,
    zone: TimeZone = TimeZone.getDefault()
): Int = when (preset) {
    SchedulePreset.In10Min -> ((nowMillis / 1000L) + 10L * 60L).toInt()
    SchedulePreset.In1Hour -> ((nowMillis / 1000L) + 60L * 60L).toInt()
    SchedulePreset.Tonight21 -> {
        val cal = Calendar.getInstance(zone).apply {
            timeInMillis = nowMillis
            set(Calendar.HOUR_OF_DAY, 21)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= nowMillis + 5L * 60_000L) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        (cal.timeInMillis / 1000L).toInt()
    }
    SchedulePreset.Tomorrow9 -> {
        val cal = Calendar.getInstance(zone).apply {
            timeInMillis = nowMillis
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 9)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        (cal.timeInMillis / 1000L).toInt()
    }
}

internal fun validateScheduleDate(scheduleDate: Int, nowSeconds: Int): String? {
    if (scheduleDate == 0) return null
    val minAllowed = nowSeconds.toLong() + 60L
    val maxAllowed = nowSeconds.toLong() + 365L * 86_400L
    return when {
        scheduleDate.toLong() < minAllowed -> "定时发送时间至少需在 1 分钟之后。"
        scheduleDate.toLong() > maxAllowed -> "定时发送时间不能超过 365 天。"
        else -> null
    }
}

internal fun formatScheduleLabel(scheduleDate: Int): String =
    if (scheduleDate <= 0) "" else formatBubbleDateTime(scheduleDate)

/** Callbacks allow isolated checks to exercise the same actions without a Telegram account or network. */
internal class ChatBusiness(
    val readDraft: () -> NativeDraft,
    val permission: () -> String?,
    val send: suspend (LocalChatDraft, String, NativeDraft) -> Unit,
    val retry: suspend (CachedMessage) -> Unit,
    val destination: () -> String = { "当前测试会话" },
    val mediaPermission: (MediaKind) -> String? = { permission() },
    val syncNativeDraft: ((String, Int) -> Unit)? = null,
    val clearNativeDraft: (() -> Unit)? = null,
    val isBlockedPeer: (() -> Boolean)? = null,
    val unblockPeer: ((() -> Unit) -> Unit)? = null,
    val slowmodeRemaining: (() -> Int)? = null,
    val sendWithOptions: (suspend (LocalChatDraft, String, NativeDraft, SendOptions) -> Unit)? = null,
    val notifications: NotificationCenter? = null
) {
    // Only an edit based on the same plain cloud draft may replace it. Opening a chat is not an edit.
    private var editBase: NativeDraft? = null
    private var captionToClear: Pair<String, NativeDraft>? = null

    fun expectHandoff(pending: LocalChatDraft, expected: NativeDraft) {
        captionToClear = if (pending.hasAttachments && expected.simple && !expected.empty) pending.submission to expected else null
    }

    fun consumeCaption(token: String) {
        val (submission, expected) = captionToClear ?: return
        if (submission != token) return
        captionToClear = null
        if (readDraft() == expected) clearNativeDraft?.invoke()
    }

    fun draftChanged(previous: LocalChatDraft, next: LocalChatDraft) {
        if (previous.submission.isNotEmpty() || next.submission.isNotEmpty()) {
            editBase = null
        } else if (syncNativeDraft != null && editBase == null && (previous.text != next.text || previous.replyId != next.replyId)) {
            editBase = runCatching { readDraft() }.getOrNull()?.takeIf {
                it.empty || it.simple && it.text == previous.text && it.replyId == previous.replyId
            }
        }
    }

    fun syncEditedDraft(draft: LocalChatDraft) {
        val expected = editBase ?: return
        editBase = null
        if (draft.submission.isEmpty() && (expected.text != draft.text || expected.replyId != draft.replyId) &&
            runCatching { readDraft() }.getOrNull() == expected) {
            syncNativeDraft?.invoke(draft.text, draft.replyId)
        }
    }

    fun checkDraft(expected: NativeDraft) {
        check(readDraft() == expected) { "原生草稿已变化，请重新核对。" }
    }
}

internal fun nativeSendRestriction(key: ChatKey, kind: MediaKind? = null, metadata: PermissionMetadata? = null): String? {
    if (!key.account.isCurrent()) return "账号已退出或重新登录，请重新打开会话。"
    if (SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter) return "请先解锁 Telegram。"
    if (UserConfig.selectedAccount != key.account.slot) return "请先在 Telegram 主界面切换到此账号，再发送。"
    val controller = MessagesController.getInstance(key.account.slot)
    if (isSecretDialog(key.dialogId)) return secretChatRestriction(secretChatState(secretChatOf(key.account.slot, key.dialogId)))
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
                MediaKind.Photo -> ChatObject.canSendPhoto(chat)
                MediaKind.Video -> ChatObject.canSendVideo(chat)
                MediaKind.Document -> ChatObject.canSendDocument(chat)
                MediaKind.Voice -> ChatObject.canSendVoice(chat)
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
        if (ChatObject.isForum(chat) && key.topicId == 0L && !key.isCommentThread) return "请先选择具体话题。"
        if (key.topicId != 0L && !key.isCommentThread) {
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

/**
 * Thread root used as replyToTopMsg: the forum topic start message, or (P0-6) for a channel comment thread
 * the discussion root message from the local cache / a lightweight placeholder carrying the root id.
 */
internal suspend fun resolveThreadTopMessage(key: ChatKey): TLRPC.Message? {
    if (key.topicId == 0L) return null
    val controller = MessagesController.getInstance(key.account.slot)
    if (!key.isCommentThread) return controller.topicsController.findTopic(-key.dialogId, key.topicId)?.topicStartMessage
    val rootId = key.topicId.toInt()
    val cached = runCatching { loadCachedMessage(key.copy(topicId = 0L, isCommentThread = false), rootId)?.source }.getOrNull()
    return cached ?: buildCommentThreadRootPlaceholder(key.dialogId, rootId, controller.getPeer(key.dialogId))
}

internal fun buildCommentThreadRootPlaceholder(dialogId: Long, rootId: Int, peer: TLRPC.Peer?): TLRPC.Message =
    TLRPC.TL_message().apply {
        id = rootId
        dialog_id = dialogId
        peer_id = peer
        message = ""
    }

private data class PreparedAlbum(
    val media: ArrayList<SendMessagesHelper.SendingMediaInfo>,
    val reply: MessageObject?,
    val top: MessageObject?,
    val quote: org.telegram.messenger.ReplyQuote?
)

internal fun nativeChatBusiness(key: ChatKey, metadata: PermissionMetadata? = null, permissions: ChatPermissions? = null): ChatBusiness {
    val controller = MessagesController.getInstance(key.account.slot)
    val data = MediaDataController.getInstance(key.account.slot)
    fun sendAsId(): Long {
        val chat = if (key.dialogId < 0) controller.getChat(-key.dialogId) else null
        return if (chat != null) ChatObject.getSendAsPeerId(chat, controller.getChatFull(chat.id), true) else key.account.userId
    }
    fun restriction(kind: MediaKind? = null): String? =
        if (permissions != null && !permissions.ready) "发送权限资料尚未就绪。"
        else nativeSendRestriction(key, kind, metadata)
    fun checkCurrent(kind: MediaKind? = null) { check(Looper.myLooper() == Looper.getMainLooper()); check(restriction(kind) == null) { restriction(kind).orEmpty() } }
    /** Secret chats may reply to their own (negative id) delivered messages. */
    suspend fun loadReplySource(draft: LocalChatDraft): TLRPC.Message? {
        if (draft.replyId == 0) return null
        val allowNegativeReply = isSecretDialog(key.dialogId)
        return loadCachedMessage(key, draft.replyId)
            ?.takeIf { it.replyable && (it.id > 0 || (allowNegativeReply && it.id < 0 && it.sendState == 0)) }?.source
            ?: error("回复源已不可用，草稿已保留；请取消回复后重试。")
    }
    suspend fun dispatchWithOptions(draft: LocalChatDraft, token: String, expected: NativeDraft, options: SendOptions) {
        val attachments = draft.allAttachments
        val firstKind = attachments.firstOrNull()?.kind
        if (options.scheduleDate > 0) {
            val nowSec = ConnectionsManager.getInstance(key.account.slot).currentTime
            validateScheduleDate(options.scheduleDate, nowSec)?.let { throw NotSubmitted(it) }
        }
        if (attachments.size >= 2) {
            val (preparedList, replyObj, topObj, quoteObj) = try {
                attachments.forEach { checkCurrent(it.kind) }
                val sender = sendAsId()
                val reply = loadReplySource(draft)
                val top = resolveThreadTopMessage(key)
                if (key.topicId != 0L) check(top?.id?.toLong() == key.topicId) { "话题起始消息尚未缓存，请刷新话题列表后重试。" }
                check(nativeDraftSnapshot(data.getDraft(key.dialogId, key.topicId)) == expected) { "原生草稿已变化，请重新核对。" }
                val prepared = prepareGroupedMediaInfo(ApplicationLoader.applicationContext, key, draft, token)
                attachments.forEach { checkCurrent(it.kind) }
                check(sender == sendAsId()) { "发送身份已变化，请重新确认。" }
                check(nativeDraftSnapshot(data.getDraft(key.dialogId, key.topicId)) == expected) { "原生草稿已变化，请重新核对。" }
                val topMessageObj = top?.let { MessageObject(key.account.slot, it, false, false).apply { isTopicMainMessage = !key.isCommentThread } }
                val replyMessageObj = reply?.let { MessageObject(key.account.slot, it, false, false) } ?: topMessageObj
                val quoteObj = if (replyMessageObj != null && draftQuoteText(draft, reply?.message) != null) {
                    runCatching { org.telegram.messenger.ReplyQuote.from(replyMessageObj, draft.quoteStart, draft.quoteEnd) }.getOrNull()
                } else null
                PreparedAlbum(prepared, replyMessageObj, topMessageObj, quoteObj)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { throw NotSubmitted(error.message.orEmpty()) }
            val forceDoc = attachments.any { it.kind == MediaKind.Document }
            SendMessagesHelper.prepareSendingMedia(
                AccountInstance.getInstance(key.account.slot),
                preparedList,
                key.dialogId,
                replyObj,
                topObj,
                null,
                quoteObj,
                forceDoc,
                !forceDoc,
                null,
                options.notify,
                options.scheduleDate,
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
                val reply = loadReplySource(draft)
                checkCurrent(firstKind)
                check(sender == sendAsId()) { "发送身份已变化，请重新确认。" }
                val top = resolveThreadTopMessage(key)
                if (key.topicId != 0L) check(top?.id?.toLong() == key.topicId) { "话题起始消息尚未缓存，请刷新话题列表后重试。" }
                check(options.keepDraft || nativeDraftSnapshot(data.getDraft(key.dialogId, key.topicId)) == expected) { "原生草稿已变化，请重新核对。" }
                val prepared = if (attachments.isEmpty()) textSendParams(key, draft, reply, top, token, options)
                else attachmentSendParams(ApplicationLoader.applicationContext, key, draft, reply, top, token, options)
                checkCurrent(firstKind)
                check(sender == sendAsId()) { "发送身份已变化，请重新确认。" }
                check(options.keepDraft || nativeDraftSnapshot(data.getDraft(key.dialogId, key.topicId)) == expected) { "原生草稿已变化，请重新核对。" }
                if (options.leavesDraft(expected, attachments.isNotEmpty())) prepared.params["expressive_keep_draft"] = "1"
                prepared
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { throw NotSubmitted(error.message.orEmpty()) }
            SendMessagesHelper.getInstance(key.account.slot).sendMessage(params)
        }

    }
    return ChatBusiness(
        readDraft = { check(key.account.isCurrent()) { "账号已变化。" }; nativeDraftSnapshot(data.getDraft(key.dialogId, key.topicId)) },
        permission = { restriction() },
        send = { draft, token, expected -> dispatchWithOptions(draft, token, expected, SendOptions()) },
        sendWithOptions = ::dispatchWithOptions,
        notifications = NotificationCenter.getInstance(key.account.slot),
        retry = { message ->
            checkCurrent(MediaKind.fromLabel(message.source?.params?.get("expressive_media_kind")) ?: message.media?.kind)
            check(!SendMessagesHelper.getInstance(key.account.slot).isSendingMessage(message.id)) { "原消息已在发送中。" }
            // Re-read immediately before retry. Reuse the original id/random_id via Telegram's retry path.
            val fresh = loadCachedMessage(key, message.id)
            checkCurrent(MediaKind.fromLabel(fresh?.source?.params?.get("expressive_media_kind")) ?: fresh?.media?.kind)
            check(fresh != null && fresh.source != null && sameOutgoingSubmission(message, fresh, MessageObject.MESSAGE_SEND_STATE_SEND_ERROR)) { "原消息或发送标识已变化，请刷新后核对。" }
            check(!SendMessagesHelper.getInstance(key.account.slot).isSendingMessage(message.id)) { "原消息已在发送中。" }
            val source = fresh.source
            check(SendMessagesHelper.getInstance(key.account.slot).retrySendMessage(MessageObject(key.account.slot, source, false, false), false, 0)) { "原消息重试失败，请检查网络或重新发送。" }
        },
        mediaPermission = { restriction(it) },
        destination = {
            if (isSecretDialog(key.dialogId)) {
                val sender = DialogObject.getDialogTitle(controller.getUser(key.account.userId))
                "${sender.ifBlank { "账号 ${key.account.slot + 1}" }} → ${secretChatTitle(key.account.slot, key.dialogId)}"
            } else {
                val chat = if (key.dialogId < 0) controller.getChat(-key.dialogId) else null
                val recipient = DialogObject.getDialogTitle(chat ?: controller.getUser(key.dialogId))
                val senderId = if (chat != null) ChatObject.getSendAsPeerId(chat, controller.getChatFull(chat.id), true) else key.account.userId
                val sender = DialogObject.getDialogTitle(if (senderId < 0) controller.getChat(-senderId) else controller.getUser(senderId))
                "${sender.ifBlank { "账号 ${key.account.slot + 1}" }} → ${recipient.ifBlank { key.dialogId.toString() }}"
            }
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
            check(Looper.myLooper() == Looper.getMainLooper() && permissionIdentityValid(key) &&
                UserConfig.selectedAccount == key.account.slot) { "账号或锁定状态已变化，请重新打开会话。" }
            data.saveDraft(key.dialogId, key.topicId.toInt(), "", null, null, false, 0L)
        },
        isBlockedPeer = {
            permissionIdentityValid(key) && !isSecretDialog(key.dialogId) && (
                controller.blockePeers.indexOfKey(key.dialogId) >= 0 ||
                    (key.dialogId > 0 && (metadata?.userFull?.blocked == true || controller.getUserFull(key.dialogId)?.blocked == true)) ||
                    (key.dialogId < 0 && controller.getChatFull(-key.dialogId)?.blocked == true)
                )
        },
        unblockPeer = { onDone ->
            if (Looper.myLooper() == Looper.getMainLooper() &&
                permissionIdentityValid(key) &&
                !isSecretDialog(key.dialogId) &&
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

internal fun sendNativeTypingAction(target: ChatKey, cancel: Boolean = false) {
    if (!permissionIdentityValid(target) || target.account.slot != UserConfig.selectedAccount || target.dialogId == target.account.userId) return
    val controller = MessagesController.getInstance(target.account.slot)
    if (target.dialogId < 0L) {
        val chat = controller.getChat(-target.dialogId) ?: return
        if (ChatObject.isChannelAndNotMegaGroup(chat)) return
    }
    if (cancel) {
        controller.cancelTyping(0, target.dialogId, target.topicId)
        controller.sendTyping(target.dialogId, target.topicId, 2, 0)
    } else {
        controller.sendTyping(target.dialogId, target.topicId, 0, 0)
    }
}

internal fun textSendParams(
    key: ChatKey,
    draft: LocalChatDraft,
    reply: TLRPC.Message?,
    top: TLRPC.Message?,
    token: String,
    options: SendOptions = SendOptions()
): SendMessagesHelper.SendMessageParams {
    val hasAttachments = draft.hasAttachments
    require((draft.text.isNotBlank() || hasAttachments) && draft.text.length <= composerTextLimit(key.account.slot, hasAttachments))
    require(token.isNotBlank())
    require(draft.replyId == 0 || (reply?.id == draft.replyId && (reply.id > 0 || (isSecretDialog(key.dialogId) && reply.id < 0))))
    require(key.topicId == 0L || top?.id?.toLong() == key.topicId)
    val topObject = top?.let { MessageObject(key.account.slot, it, false, false).apply { isTopicMainMessage = !key.isCommentThread } }
    val resolvedEntities = buildTlMessageEntities(draft.text, draft.entitySpans) { uid ->
        MessagesController.getInstance(key.account.slot).getInputUser(uid)
    }
    return SendMessagesHelper.SendMessageParams.of(draft.text, key.dialogId).apply {
        notify = options.notify; searchLinks = options.linkPreview && !hasAttachments
        scheduleDate = options.scheduleDate
        if (resolvedEntities.isNotEmpty()) entities = resolvedEntities
        replyToTopMsg = topObject
        val replyObject = reply?.let { MessageObject(key.account.slot, it, false, false) }
        replyToMsg = replyObject ?: topObject
        // P2-B5: quote reply (quote_text + quote_offset) when the draft carries a valid range.
        if (replyObject != null && draftQuoteText(draft, reply.message) != null) {
            replyQuote = runCatching { org.telegram.messenger.ReplyQuote.from(replyObject, draft.quoteStart, draft.quoteEnd) }.getOrNull()
        }
        params = hashMapOf("expressive_submission" to token)
    }
}

/** Telegram can assign a new id to the same album item. Never count that as another attachment. */
internal class DraftHandoff(draft: LocalChatDraft) {
    val token = draft.submission
    private val required = draft.allAttachments.size.coerceAtLeast(1)
    private data class Item(val index: Int?, val randomId: Long)
    private val rows = mutableMapOf<Int, Item>()

    fun record(id: Int, source: TLRPC.Message, state: Int) {
        if (id == 0 || token.isBlank() || source.params?.get("expressive_submission") != token) return
        if (state != MessageObject.MESSAGE_SEND_STATE_SENT && state != MessageObject.MESSAGE_SEND_STATE_SENDING) {
            remove(id)
            return
        }
        val raw = source.params?.get("expressive_album_index")
        val index = raw?.toIntOrNull()
        if (raw != null && (index == null || index !in 0 until required)) return
        val randomId = source.random_id
        rows.entries.removeAll { (_, item) ->
            (index != null && item.index == index) || (randomId != 0L && item.randomId == randomId)
        }
        rows[id] = Item(index, randomId)
    }

    fun remove(id: Int) { rows.remove(id) }

    // Older versions only stored the submission token. Do not mix those rows with indexed items.
    val complete: Boolean get() = rows.size >= required &&
        (rows.values.all { it.index == null } || rows.values.count { it.index != null } == required)
}

internal fun LocalChatDraft.hasCachedHandoff(messages: List<CachedMessage>): Boolean {
    val handoff = DraftHandoff(this)
    for (row in messages) {
        if (row.mine && row.source != null) handoff.record(row.id, row.source, row.sendState)
    }
    return handoff.complete
}

internal fun CachedMessage.isOutgoingSubmission(state: Int): Boolean = mine && id < 0 && sendState == state &&
    source != null && source.id == id && source.random_id != 0L && !source.params?.get("expressive_submission").isNullOrBlank()

internal fun sameOutgoingSubmission(original: CachedMessage, fresh: CachedMessage, requiredState: Int): Boolean {
    val source = original.source ?: return false
    val current = fresh.source ?: return false
    return original.isOutgoingSubmission(requiredState) && fresh.isOutgoingSubmission(requiredState) &&
        original.id == fresh.id && source.dialog_id == current.dialog_id && source.random_id == current.random_id &&
        source.params?.get("expressive_submission") == current.params?.get("expressive_submission") && source.message == current.message &&
        source.grouped_id == current.grouped_id && source.attachPath == current.attachPath &&
        source.params?.get("expressive_album_index") == current.params?.get("expressive_album_index") &&
        source.params?.get("expressive_media_kind") == current.params?.get("expressive_media_kind") &&
        source.media?.document?.id == current.media?.document?.id && source.media?.photo?.id == current.media?.photo?.id
}

internal class NotSubmitted(message: String) : IllegalStateException(message)

/** Persist a submission lock before dispatch. An uncertain/crashed handoff is never automatically resent. */
internal suspend fun submitChatDraft(
    key: ChatKey,
    expected: NativeDraft,
    draft: LocalChatDraft,
    store: ChatDraftStore,
    business: ChatBusiness,
    onPending: (LocalChatDraft) -> Unit = {},
    options: SendOptions = SendOptions()
): LocalChatDraft {
    val attachments = draft.allAttachments
    val limit = composerTextLimit(key.account.slot, attachments.isNotEmpty())
    check((draft.text.isNotBlank() || attachments.isNotEmpty()) && draft.text.length <= limit) {
        if (attachments.isEmpty()) "文字最多 4096 字符。" else "媒体说明最多 $limit 字符。"
    }
    val current = store.read(key)
    check(draft.submission.isEmpty() && current.submission.isEmpty()) { "这份草稿已提交，请查看消息状态。" }
    check(current == draft.copy(anchor = current.anchor, offset = current.offset, attachment = draft.primaryAttachment, attachments = attachments)) {
        "本机草稿已变化，请重新核对。"
    }
    val restriction = if (attachments.isEmpty()) business.permission() else attachments.firstNotNullOfOrNull { business.mediaPermission(it.kind) }
    check(restriction == null) { restriction.orEmpty() }
    business.checkDraft(expected)
    // P1-2: a formatted / non-simple cloud draft only shows a banner; it must not block new messages.
    check(expected.empty || !expected.simple || expected.text == draft.text && expected.replyId == draft.replyId) {
        "原生草稿与本机内容不同，已保留双方；请点击「原生草稿」合并或清空云端草稿。"
    }
    val pending = current.copy(submission = UUID.randomUUID().toString())
    store.write(key, pending)
    if (!store.flush()) { store.write(key, current); store.flush(); throw NotSubmitted("草稿未能落盘，未提交发送。") }
    onPending(pending)
    business.expectHandoff(pending, expected)
    try {
        val dispatch = business.sendWithOptions
        if (dispatch != null) dispatch(pending, pending.submission, expected, options)
        else business.send(pending, pending.submission, expected)
    }
    catch (error: NotSubmitted) {
        val latest = store.read(key)
        if (latest.submission == pending.submission) {
            store.write(key, latest.copy(submission = ""))
            store.flush()
        }
        throw error
    }
    return pending
}

/** Sends the text of a bot keyboard button on its own. The composer's draft, here and in the cloud, is left as it is. */
internal suspend fun submitReplyKeyboardText(business: ChatBusiness, text: String, replyId: Int) {
    check(text.isNotBlank()) { "这个按钮没有可发送的文字。" }
    business.permission()?.let { throw NotSubmitted(it) }
    // The token belongs to this message alone: no draft waits for it, but a failed message needs one to be retried.
    val message = LocalChatDraft(text = text.take(4096), replyId = replyId, submission = UUID.randomUUID().toString())
    val dispatch = business.sendWithOptions
    if (dispatch != null) dispatch(message, message.submission, business.readDraft(), SendOptions(keepDraft = true))
    else business.send(message, message.submission, business.readDraft())
}

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun NativeChatActions(
    key: ChatKey,
    draft: LocalChatDraft,
    store: ChatDraftStore,
    business: ChatBusiness,
    confirmBeforeSend: Boolean = false,
    tooLong: Boolean = false,
    onTooLongChange: (Boolean) -> Unit = {},
    onDraft: (LocalChatDraft) -> Unit,
    onRefresh: () -> Unit,
    onSendReviewChange: (Boolean) -> Unit = {},
    onTextEdited: () -> Unit = {},
    hasStickerProvider: Boolean = false,
    emojiPanelOpen: Boolean = false,
    onToggleEmojiPanel: () -> Unit = {},
    replyKeyboardPlaceholder: String = "",
    hasReplyKeyboard: Boolean = false,
    replyKeyboardOpen: Boolean = false,
    onToggleReplyKeyboard: () -> Unit = {},
    externalSendNonce: Int = 0,
    externalDraftToSend: LocalChatDraft? = null,
    onExternalSendConsumed: () -> Unit = {},
    cursorState: ComposerCursorState? = null
) {
    val scope = rememberCoroutineScope()
    var toolsOpen by remember(key) { mutableStateOf(false) }
    var formatBarOpen by remember(key) { mutableStateOf(false) }
    var panel by remember(key) { mutableStateOf(false) }
    var confirm by remember(key) { mutableStateOf<NativeDraft?>(null) }
    var snapshot by remember(key) { mutableStateOf<NativeDraft?>(null) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var assistHint by remember(key) { mutableStateOf<String?>(null) }
    var busy by remember(key) { mutableStateOf(false) }
    var copies by remember(key) { mutableStateOf<List<String>?>(null) }
    var sendOptionsOpen by remember(key) { mutableStateOf(false) }
    var sendOptions by remember(key) { mutableStateOf(SendOptions()) }
    var voiceTriggerNonce by remember(key) { mutableIntStateOf(0) }
    var pollDialogOpen by remember(key) { mutableStateOf(false) }
    // P2-B4: polls are a group/channel feature and honour the send_polls restriction.
    val canSendPoll = remember(key) {
        key.dialogId < 0 && runCatching {
            MessagesController.getInstance(key.account.slot).getChat(-key.dialogId)?.let { org.telegram.messenger.ChatObject.canSendPolls(it) } == true
        }.getOrDefault(false)
    }
    // P0-1: hold the full TextFieldValue (incl. IME composition) instead of rebuilding it every recomposition.
    var textFieldValue by remember(key) { mutableStateOf(TextFieldValue(draft.text, TextRange(draft.text.length))) }
    var textSelection by remember(key) { mutableStateOf(TextRange(draft.text.length)) }
    val fieldValue = syncComposerValue(textFieldValue, draft.text, textSelection, cursorState?.pendingSelection)
    if (fieldValue !== textFieldValue) {
        SideEffect {
            textFieldValue = fieldValue
            textSelection = fieldValue.selection
            cursorState?.pendingSelection = null
        }
    }
    val clampedSelection = fieldValue.selection
    SideEffect { cursorState?.selection = clampedSelection }
    val textLimit = remember(key.account.slot, draft.hasAttachments) { composerTextLimit(key.account.slot, draft.hasAttachments) }
    val active = LocalChatMediaActive.current
    val slowmodeLeftInitial = business.slowmodeRemaining?.invoke() ?: 0
    var slowmodeTick by remember { mutableIntStateOf(0) }
    // P2-A5: the tick is a key too, otherwise an unchanged "remaining" value stops the countdown.
    LaunchedEffect(key, slowmodeLeftInitial, slowmodeTick) {
        if (slowmodeLeftInitial > 0) {
            delay(1000)
            slowmodeTick++
        }
    }
    val attachments = draft.allAttachments
    var permissionTick by remember(key) { mutableIntStateOf(0) }
    var complexDraftDismissed by remember(key) { mutableStateOf(false) }
    // Read business.permission() directly in composition so Compose state updates (permissions.ready, unblock) re-evaluate immediately.
    @Suppress("UNUSED_EXPRESSION")
    permissionTick
    @Suppress("UNUSED_EXPRESSION")
    slowmodeTick
    val restriction = if (attachments.isEmpty()) business.permission()
        else attachments.firstNotNullOfOrNull { business.mediaPermission(it.kind) }
    val voiceRestriction = business.mediaPermission(MediaKind.Voice)
    val hasPickerProvider = LocalAttachmentPicker.current != null || LocalMultiAttachmentPicker.current != null
    val pickerController = rememberAttachmentPickerController(key, draft, onDraft)
    LaunchedEffect(confirm != null || busy || sendOptionsOpen) {
        onSendReviewChange(confirm != null || busy || sendOptionsOpen)
    }
    DisposableEffect(Unit) { onDispose { onSendReviewChange(false) } }
    LaunchedEffect(active) {
        if (!active) {
            panel = false; confirm = null; copies = null; sendOptionsOpen = false; toolsOpen = false
        }
    }
    LaunchedEffect(emojiPanelOpen, replyKeyboardOpen) {
        if (emojiPanelOpen || replyKeyboardOpen) toolsOpen = false
    }

    fun executeDirectSend(targetDraft: LocalChatDraft, chosenOptions: SendOptions) {
        if (busy) return
        val native = runCatching {
            val targetAtts = targetDraft.allAttachments
            val r = if (targetAtts.isEmpty()) business.permission() else targetAtts.firstNotNullOfOrNull { business.mediaPermission(it.kind) }
            check(r == null) { r.orEmpty() }
            business.syncEditedDraft(targetDraft)
            business.readDraft()
        }.getOrElse {
            error = it.message
            return
        }
        busy = true
        error = null
        scope.launch {
            runCatching { submitChatDraft(key, native, targetDraft, store, business, onDraft, chosenOptions) }
                .onSuccess { sendOptions = SendOptions() }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    error = it.message
                    onDraft(store.read(key))
                }
            busy = false
            onRefresh()
        }
    }

    LaunchedEffect(externalSendNonce) {
        if (externalSendNonce > 0) {
            val targetDraft = externalDraftToSend ?: draft
            onExternalSendConsumed()
            if (confirmBeforeSend) {
                runCatching {
                    val targetAtts = targetDraft.allAttachments
                    val r = if (targetAtts.isEmpty()) business.permission() else targetAtts.firstNotNullOfOrNull { business.mediaPermission(it.kind) }
                    check(r == null) { r.orEmpty() }
                    business.syncEditedDraft(targetDraft)
                    business.readDraft()
                }.onSuccess { confirm = it; error = null }.onFailure { error = it.message }
            } else {
                executeDirectSend(targetDraft, sendOptions)
            }
        }
    }

    val complexNativeDraft = remember(key, draft.text, draft.replyId, panel, permissionTick) {
        runCatching { business.readDraft() }.getOrNull()?.takeIf { !it.empty && !it.simple }
    }
    if (complexNativeDraft != null && !complexDraftDismissed) {
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    "检测到含格式/引用的云端草稿（不阻止发新消息）",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
                TextButton(
                    enabled = draft.submission.isEmpty(),
                    onClick = {
                        runCatching {
                            business.checkDraft(complexNativeDraft)
                            mergeNativeDraft(draft, complexNativeDraft, allowPlainTextFallback = true)
                        }
                            .onSuccess { merged ->
                                textSelection = TextRange(merged.text.length)
                                cursorState?.pendingSelection = TextRange(merged.text.length)
                                onDraft(merged)
                                complexDraftDismissed = true
                                error = null
                            }
                            .onFailure { error = it.message }
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                ) { Text("按纯文本导入") }
                if (business.clearNativeDraft != null) {
                    TextButton(
                        onClick = {
                            runCatching { business.checkDraft(complexNativeDraft); business.clearNativeDraft.invoke() }
                                .onSuccess { permissionTick++; error = null }
                                .onFailure { error = it.message }
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) { Text("清空云端", color = MaterialTheme.colorScheme.error) }
                }
                TextButton(
                    onClick = { complexDraftDismissed = true },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                ) { Text(Ex.close) }
            }
        }
    }

    if (sendOptions != SendOptions()) {
        Surface(
            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.72f),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val summary = buildList {
                    if (!sendOptions.notify) add("静音发送")
                    if (!sendOptions.linkPreview) add("无网页预览")
                    if (sendOptions.scheduleDate > 0) add("定时 · ${formatScheduleLabel(sendOptions.scheduleDate)}")
                }.joinToString(" · ")
                Text(summary, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onTertiaryContainer)
                TextButton(
                    onClick = { sendOptions = SendOptions() },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) { Text("清除") }
            }
        }
    }

    val onVoiceReady = { voiceAtt: DraftAttachment -> onDraft(draft.withAttachments(listOf(voiceAtt))) }
    val voiceController = rememberVoiceRecorderController(
        key = key,
        enabled = draft.submission.isEmpty(),
        voiceRestriction = voiceRestriction,
        onVoiceReady = onVoiceReady
    )

    if (hasPickerProvider || pickerController.canCapture) {
        AttachmentBannerAndPreview(draft, pickerController, onDraft)
    }
    ChatVoiceRecorderBar(
        key = key,
        enabled = draft.submission.isEmpty(),
        voiceRestriction = voiceRestriction,
        onVoiceReady = onVoiceReady,
        triggerRecordNonce = voiceTriggerNonce,
        controller = voiceController
    )

    if (draft.submission.isEmpty() && restriction == null) {
        ChatInputAssistStrip(
            key = key,
            text = draft.text,
            cursor = clampedSelection.end,
            replyToId = draft.replyId,
            onApplyMention = { mention, trig ->
                val insertText = if (mention.username.isNotBlank()) "@${mention.username} " else "${mention.displayName} "
                val before = draft.text.substring(0, trig.replaceStart)
                val after = draft.text.substring(trig.replaceEnd)
                val nextText = before + insertText + after
                var adjusted = adjustEntitySpansForTextEdit(draft.text, nextText, draft.entitySpans)
                if (mention.username.isBlank() && mention.userId > 0L) {
                    val entityEnd = trig.replaceStart + mention.displayName.length
                    adjusted = toggleEntitySpan(adjusted, trig.replaceStart, entityEnd, ComposerFormatStyle.MentionName, userId = mention.userId)
                }
                onTooLongChange(nextText.length > textLimit)
                if (nextText.length <= textLimit) {
                    textSelection = TextRange(trig.replaceStart + insertText.length)
                    onDraft(draft.copy(text = nextText, entitySpans = adjusted))
                    onTextEdited()
                }
            },
            onApplyCommand = { cmd, trig ->
                val insertText = "/${cmd.command} "
                val nextText = draft.text.substring(0, trig.replaceStart) + insertText + draft.text.substring(trig.replaceEnd)
                onTooLongChange(nextText.length > textLimit)
                if (nextText.length <= textLimit) {
                    val adjusted = adjustEntitySpansForTextEdit(draft.text, nextText, draft.entitySpans)
                    textSelection = TextRange(trig.replaceStart + insertText.length)
                    onDraft(draft.copy(text = nextText, entitySpans = adjusted))
                    onTextEdited()
                }
            },
            onInlineSent = {
                textSelection = TextRange(0)
                cursorState?.pendingSelection = TextRange(0)
                onDraft(draft.withReply(0).copy(text = "", entitySpans = emptyList()))
                onRefresh()
            },
            onError = { error = it }
        )
    }

    if (formatBarOpen || draft.entitySpans.isNotEmpty()) {
        ComposerFormatBar(
            selectionStart = clampedSelection.start,
            selectionEnd = clampedSelection.end,
            spans = draft.entitySpans,
            onToggleStyle = { style, url ->
                assistHint = null
                val nextSpans = toggleEntitySpan(draft.entitySpans, clampedSelection.start, clampedSelection.end, style, url = url)
                onDraft(draft.copy(entitySpans = nextSpans))
            },
            onClearAll = {
                assistHint = null
                onDraft(draft.copy(entitySpans = emptyList()))
            },
            onHint = { assistHint = it }
        )
    }
    assistHint?.let {
        Text(it, Modifier.padding(horizontal = 16.dp, vertical = 2.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
    }
    if (draft.hasAttachments && draft.text.isNotEmpty()) {
        Text(
            "媒体说明 ${draft.text.length}/$textLimit",
            Modifier.padding(horizontal = 16.dp, vertical = 1.dp),
            color = if (draft.text.length > textLimit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall
        )
    }

    if (draft.submission.isNotEmpty() && !busy) {
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                Text("已记录本次提交，请刷新核对消息状态；失败时从原消息重试。", style = MaterialTheme.typography.bodySmall)
                TextButton(
                    onClick = { runCatching { store.nextDraft(key, draft.submission) }.onSuccess(onDraft).onFailure { error = it.message } },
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
                    onClick = { business.unblockPeer.invoke { error = null; permissionTick++; onRefresh() } },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) { Text("解除屏蔽") }
            }
        }
    }
    error?.let {
        Text(it, Modifier.padding(horizontal = 16.dp, vertical = 2.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }

    val hasContentToSend = draft.text.isNotBlank() || attachments.isNotEmpty()
    val canSendNow = restriction == null && hasContentToSend && draft.text.length <= textLimit && draft.submission.isEmpty() && !busy
    val sendLabel = when {
        attachments.isEmpty() -> "发送"
        attachments.size > 1 -> "发送 ${attachments.size} 个附件"
        else -> "发送附件"
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        IconButton(
            enabled = draft.submission.isEmpty(),
            onClick = { toolsOpen = !toolsOpen },
            modifier = Modifier.size(44.dp)
        ) {
            Icon(
                if (toolsOpen) ExpressiveIcons.Close else ExpressiveIcons.Add,
                contentDescription = "附件与工具",
                tint = if (toolsOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp)
            )
        }
        if (hasStickerProvider) {
            IconButton(
                enabled = draft.submission.isEmpty(),
                onClick = {
                    if (!emojiPanelOpen) toolsOpen = false
                    onToggleEmojiPanel()
                },
                modifier = Modifier.size(44.dp)
            ) {
                Icon(
                    ExpressiveIcons.Emoji,
                    contentDescription = if (emojiPanelOpen) "收起表情面板" else "打开表情与贴纸面板",
                    tint = if (emojiPanelOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
        if (hasReplyKeyboard) {
            IconButton(
                enabled = draft.submission.isEmpty(),
                onClick = {
                    if (!replyKeyboardOpen) toolsOpen = false
                    onToggleReplyKeyboard()
                },
                modifier = Modifier.size(44.dp)
            ) {
                Icon(
                    ExpressiveIcons.Chat,
                    contentDescription = if (replyKeyboardOpen) "收起快捷键盘" else "打开快捷键盘",
                    tint = if (replyKeyboardOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        val composerAccent = MaterialTheme.colorScheme.primary
        val spoilerBg = MaterialTheme.colorScheme.surfaceVariant
        val formatVisualTransformation = remember(draft.entitySpans, composerAccent, spoilerBg) {
            if (draft.entitySpans.isEmpty()) VisualTransformation.None
            else VisualTransformation { input ->
                TransformedText(
                    buildComposerAnnotatedString(input.text, draft.entitySpans, composerAccent, spoilerBg),
                    OffsetMapping.Identity
                )
            }
        }
        OutlinedTextField(
            value = fieldValue,
            onValueChange = { nextValue ->
                val nextText = nextValue.text
                if (nextText != draft.text) {
                    assistHint = null
                    val nextTooLong = nextText.length > textLimit
                    onTooLongChange(nextTooLong)
                    if (!nextTooLong || nextText.length < draft.text.length) {
                        // Keep nextValue.composition so pinyin / CJK / glide input is never reset.
                        textFieldValue = nextValue
                        textSelection = nextValue.selection
                        val adjusted = adjustEntitySpansForTextEdit(draft.text, nextText, draft.entitySpans)
                        onDraft(draft.copy(text = nextText, entitySpans = adjusted))
                        onTextEdited()
                    }
                } else {
                    textFieldValue = nextValue
                    textSelection = nextValue.selection
                }
            },
            visualTransformation = formatVisualTransformation,
            modifier = Modifier.weight(1f),
            placeholder = {
                Text(
                    when {
                        draft.hasAttachments -> "添加媒体说明…"
                        replyKeyboardPlaceholder.isNotBlank() -> replyKeyboardPlaceholder
                        else -> "消息"
                    }
                )
            },
            enabled = draft.submission.isEmpty(),
            maxLines = 4,
            shape = RoundedCornerShape(24.dp),
            isError = tooLong,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surface,
                unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )
        )
        if (hasContentToSend) {
            Surface(
                shape = CircleShape,
                color = if (canSendNow) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = if (canSendNow) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(44.dp)
                    .semantics { contentDescription = sendLabel }
                    .combinedClickable(
                        enabled = canSendNow,
                        onClickLabel = sendLabel,
                        onLongClickLabel = "发送选项",
                        onClick = {
                            if (confirmBeforeSend) {
                                runCatching {
                                    check(restriction == null) { restriction.orEmpty() }
                                    business.syncEditedDraft(draft)
                                    business.readDraft()
                                }.onSuccess { confirm = it; error = null }.onFailure { error = it.message }
                            } else {
                                executeDirectSend(draft, sendOptions)
                            }
                        },
                        onLongClick = { sendOptionsOpen = true }
                    )
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                    } else {
                        Icon(ExpressiveIcons.Send, contentDescription = null, modifier = Modifier.size(20.dp))
                    }
                }
            }
        } else {
            val voiceEnabled = draft.submission.isEmpty() && voiceRestriction == null
            val density = androidx.compose.ui.platform.LocalDensity.current
            val lockPx = with(density) { 72.dp.toPx() }
            val cancelPx = with(density) { 96.dp.toPx() }
            Surface(
                shape = CircleShape,
                color = if (voiceController.recording || voiceController.holdActive) {
                    MaterialTheme.colorScheme.tertiaryContainer
                } else Color.Transparent,
                modifier = Modifier
                    .size(44.dp)
                    .semantics {
                        contentDescription = "录制语音"
                        role = Role.Button
                        onClick(label = "录制语音") {
                            if (voiceEnabled && !voiceController.recording && !voiceController.stopping && voiceController.recordedFile == null) {
                                voiceController.requestAndStartRecording()
                                true
                            } else false
                        }
                    }
                    .then(
                        if (!voiceEnabled) Modifier else Modifier.pointerInput(key, voiceEnabled) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val downMs = android.os.SystemClock.uptimeMillis()
                                if (voiceController.recording || voiceController.stopping || voiceController.recordedFile != null) {
                                    return@awaitEachGesture
                                }
                                voiceController.beginHold()
                                var decided = RecordGesture.None
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    val dx = change.position.x - down.position.x
                                    val dy = change.position.y - down.position.y
                                    if (decided == RecordGesture.None) {
                                        decided = classifyRecordGesture(dx, dy, lockPx, cancelPx)
                                        when (decided) {
                                            RecordGesture.Lock -> voiceController.lockHold()
                                            RecordGesture.Cancel -> voiceController.cancelHold()
                                            RecordGesture.None -> Unit
                                        }
                                    }
                                    if (!change.pressed) break
                                    change.consume()
                                }
                                if (decided == RecordGesture.None) {
                                    voiceController.finishHold(android.os.SystemClock.uptimeMillis() - downMs)
                                }
                            }
                        }
                    )
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        ExpressiveIcons.Mic,
                        contentDescription = null,
                        tint = when {
                            voiceController.recording || voiceController.holdActive -> MaterialTheme.colorScheme.tertiary
                            voiceEnabled -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }
    }

    if (toolsOpen) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (hasPickerProvider) {
                    listOf(
                        MediaKind.Photo to ExpressiveIcons.Image,
                        MediaKind.Video to ExpressiveIcons.Video,
                        MediaKind.Document to ExpressiveIcons.File
                    ).forEach { (kind, icon) ->
                        FilledTonalButton(
                            enabled = !pickerController.selecting && draft.submission.isEmpty(),
                            onClick = { pickerController.pick(kind); toolsOpen = false },
                            shape = RoundedCornerShape(16.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 36.dp)
                        ) {
                            Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (kind == MediaKind.Photo) "选择照片/视频" else "选择$kind", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                if (pickerController.canCapture && pickerController.capture != null) {
                    FilledTonalButton(
                        enabled = !pickerController.selecting && draft.submission.isEmpty(),
                        onClick = { pickerController.capture.invoke(false); toolsOpen = false },
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 36.dp)
                    ) {
                        Icon(ExpressiveIcons.Image, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("拍照", style = MaterialTheme.typography.labelMedium)
                    }
                    FilledTonalButton(
                        enabled = !pickerController.selecting && draft.submission.isEmpty(),
                        onClick = { pickerController.capture.invoke(true); toolsOpen = false },
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 36.dp)
                    ) {
                        Icon(ExpressiveIcons.Video, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("录像", style = MaterialTheme.typography.labelMedium)
                    }
                }
                FilledTonalButton(
                    enabled = draft.submission.isEmpty() && voiceRestriction == null,
                    onClick = { voiceTriggerNonce++; toolsOpen = false },
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = 36.dp)
                ) {
                    Icon(ExpressiveIcons.Mic, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("录制语音", style = MaterialTheme.typography.labelMedium)
                }
                FilledTonalButton(
                    onClick = { formatBarOpen = !formatBarOpen; toolsOpen = false },
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = 36.dp)
                ) {
                    Text(if (formatBarOpen) "隐藏格式栏" else "文本格式", style = MaterialTheme.typography.labelMedium)
                }
                if (canSendPoll) {
                    FilledTonalButton(
                        onClick = { pollDialogOpen = true; toolsOpen = false },
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 36.dp)
                    ) {
                        Text("发起投票", style = MaterialTheme.typography.labelMedium)
                    }
                }
                FilledTonalButton(
                    onClick = { sendOptionsOpen = true },
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = 36.dp)
                ) {
                    Text(if (sendOptions == SendOptions()) "静音 / 定时发送" else "调整发送选项", style = MaterialTheme.typography.labelMedium)
                }
                TextButton(
                    onClick = { runCatching { business.readDraft() }.onSuccess { snapshot = it; panel = true }.onFailure { error = it.message } },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) { Text("原生草稿") }
                TextButton(
                    onClick = { runCatching { store.submittedCopies(key) }.onSuccess { copies = it }.onFailure { error = it.message } },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) { Text("提交副本") }
            }
        }
    }

    if (pollDialogOpen) {
        CreatePollDialog(
            key = key,
            replyToId = draft.replyId,
            onSent = { msg -> pollDialogOpen = false; assistHint = msg; onRefresh() },
            onDismiss = { pollDialogOpen = false }
        )
    }

    if (sendOptionsOpen) {
        SendOptionsDialog(
            current = sendOptions,
            onDismiss = { sendOptionsOpen = false },
            onApply = { next -> sendOptions = next; sendOptionsOpen = false }
        )
    }

    copies?.let { saved -> AlertDialog(onDismissRequest = { copies = null }, title = { Text("提交副本") }, text = {
        Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
            Text("${saved.size} 份历史副本，仅供核对；发送结果请以会话消息状态为准。")
            saved.forEach { HorizontalDivider(); androidx.compose.foundation.text.selection.SelectionContainer { Text(it) } }
        }
    }, confirmButton = { TextButton(onClick = { copies = null }) { Text(Ex.close) } }) }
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
                        runCatching { business.checkDraft(checkNotNull(snapshot)); business.clearNativeDraft.invoke() }
                            .onSuccess { snapshot = NativeDraft(); panel = false; error = null }
                            .onFailure { error = it.message; panel = false }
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
        }.onSuccess { merged ->
            textSelection = TextRange(merged.text.length)
            cursorState?.pendingSelection = TextRange(merged.text.length)
            onDraft(merged)
            panel = false
            error = null
        }.onFailure { error = it.message; panel = false }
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
            if (sendOptions != SendOptions()) {
                val extra = buildList {
                    if (!sendOptions.notify) add("静音发送")
                    if (!sendOptions.linkPreview) add("无网页预览")
                    if (sendOptions.scheduleDate > 0) add("定时 · ${formatScheduleLabel(sendOptions.scheduleDate)}")
                }.joinToString(" · ")
                Text(extra, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
            }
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
            runCatching { submitChatDraft(key, native, draft, store, business, onDraft, sendOptions) }
                .onSuccess { error = null; sendOptions = SendOptions() }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it; error = it.message; onDraft(store.read(key)) }
            busy = false; confirm = null; onRefresh()
        } }
    }) { Text("确认发送") } }, dismissButton = { TextButton(enabled = !busy, onClick = { confirm = null }) { Text(Ex.cancel) } }) }
}

@Composable
internal fun SendOptionsDialog(
    current: SendOptions,
    onDismiss: () -> Unit,
    onApply: (SendOptions) -> Unit
) {
    var silent by remember(current) { mutableStateOf(!current.notify) }
    var scheduleDate by remember(current) { mutableIntStateOf(current.scheduleDate) }
    var linkPreview by remember(current) { mutableStateOf(current.linkPreview) }
    val pickerContext = androidx.compose.ui.platform.LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text("发送选项") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    Modifier.fillMaxWidth().clickable { silent = !silent }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("静音发送", style = MaterialTheme.typography.titleSmall)
                        Text("接收方收到消息时不响铃或震动提醒", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = silent, onCheckedChange = { silent = it })
                }
                Row(
                    Modifier.fillMaxWidth().clickable { linkPreview = !linkPreview }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("链接预览", style = MaterialTheme.typography.titleSmall)
                        Text("为本次消息中的链接生成网页预览卡片", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = linkPreview, onCheckedChange = { linkPreview = it })
                }
                HorizontalDivider()
                Text("定时发送", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = scheduleDate == 0,
                        onClick = { scheduleDate = 0 },
                        label = { Text("立即发送") },
                        shape = RoundedCornerShape(14.dp)
                    )
                    SchedulePreset.entries.forEach { preset ->
                        val computed = remember(preset) { computeScheduleEpochSeconds(preset, System.currentTimeMillis()) }
                        FilterChip(
                            selected = scheduleDate != 0 && kotlin.math.abs(scheduleDate - computed) < 120,
                            onClick = { scheduleDate = computeScheduleEpochSeconds(preset, System.currentTimeMillis()) },
                            label = { Text(preset.label) },
                            shape = RoundedCornerShape(14.dp)
                        )
                    }
                    // P2-B5: any date + time via the system pickers.
                    val isCustom = scheduleDate != 0 && SchedulePreset.entries.none {
                        kotlin.math.abs(scheduleDate - computeScheduleEpochSeconds(it, System.currentTimeMillis())) < 120
                    }
                    FilterChip(
                        selected = isCustom,
                        onClick = { showScheduleDateTimePicker(pickerContext, scheduleDate) { picked -> scheduleDate = picked } },
                        label = { Text("自定义日期时间…") },
                        shape = RoundedCornerShape(14.dp)
                    )
                }
                if (scheduleDate > 0) {
                    Text(
                        "计划于 ${formatScheduleLabel(scheduleDate)} 发送",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(SendOptions(notify = !silent, scheduleDate = scheduleDate, linkPreview = linkPreview)) }) {
                Text(Ex.ok)
            }
        },
        dismissButton = {
            TextButton(onClick = { onApply(SendOptions()) }) {
                Text(Ex.reset)
            }
        }
    )
}
