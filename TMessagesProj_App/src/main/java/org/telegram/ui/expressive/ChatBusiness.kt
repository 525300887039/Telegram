package org.telegram.ui.expressive

import android.os.Looper
import android.util.Base64
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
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
    fun matches(local: LocalChatDraft) = simple && text == local.text && replyId == local.replyId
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
    val keepDraft: Boolean = false,
    val beforeEnqueue: ((List<TLRPC.Message>) -> Boolean)? = null,
    val reviewedPhotos: PhotoReview? = null
) {
    /** Whether the cloud draft outlives this message. Only the plain text of that very draft uses it up. */
    fun leavesDraft(cloud: NativeDraft, draft: LocalChatDraft): Boolean =
        keepDraft || draft.hasAttachments || cloud.empty || !cloud.matches(draft)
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

internal fun ChatKey.requireSupportedSchedule(options: SendOptions) {
    if (options.scheduleDate != 0 && isSecretDialog(dialogId)) throw NotSubmitted("私密聊天不支持定时发送，请改为立即发送。")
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
    val unblockPeer: (suspend () -> Unit)? = null,
    val slowmodeRemaining: (() -> Int)? = null,
    val sendWithOptions: (suspend (LocalChatDraft, String, NativeDraft, SendOptions) -> Unit)? = null,
    val notifications: NotificationCenter? = null,
    val mayKeepCopy: () -> Boolean = { true },
    val permissionState: ChatPermissions? = null,
    val verifyHandoff: suspend (ChatKey, DraftHandoff) -> Boolean = { key, proof -> proof.persisted(key) }
) {
    // Only an edit based on the same plain cloud draft may replace it. Opening a chat is not an edit.
    private var editBase: NativeDraft? = null
    private var captionToClear: Pair<String, NativeDraft>? = null

    fun expectHandoff(pending: LocalChatDraft, expected: NativeDraft) {
        captionToClear = if (pending.hasAttachments && !expected.empty && expected.matches(pending)) pending.submission to expected else null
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

    fun matchesCloud(draft: LocalChatDraft): Boolean = runCatching { readDraft() }.getOrNull()?.matches(draft) == true

    /**
     * The cloud draft, if it belongs into the composer instead of [local]: because nothing is written here, or because it
     * was changed or sent on another device since the two were the same. Null leaves the composer alone.
     */
    fun newerDraft(local: LocalChatDraft): LocalChatDraft? {
        if (syncNativeDraft == null || editBase != null || local.submission.isNotEmpty() || local.hasAttachments ||
            local.entitySpans.isNotEmpty() || local.quoteReplyId != 0) return null
        if (!local.synced && (local.text.isNotBlank() || local.replyId != 0)) return null
        val cloud = runCatching { readDraft() }.getOrNull() ?: return null
        if (!cloud.simple || cloud.matches(local)) return null
        return local.withReply(cloud.replyId).copy(text = cloud.text, entitySpans = emptyList(), synced = true)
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
    val target = PermissionTarget(key, controller.permissionLoginGeneration)
    if (metadata?.target != null) {
        if (metadata.target != target) return "账号或会话已变化，请重新打开。"
        if (!permissionConnectionReady(ConnectionsManager.getInstance(key.account.slot).connectionState)) return CHAT_PERMISSION_WAITING
    }
    if (needsPermissionCheck(target)) return CHAT_PERMISSION_CHECKING
    if (isSecretDialog(key.dialogId)) return secretChatRestriction(secretChatState(secretChatOf(key.account.slot, key.dialogId)))
    if (!DialogObject.isUserDialog(key.dialogId) && !DialogObject.isChatDialog(key.dialogId)) return "此会话暂不支持发送。"
    if (controller.blockePeers.indexOfKey(key.dialogId) >= 0) return "此会话已被屏蔽，请先解除屏蔽后再发送。"
    if (key.dialogId > 0) {
        val user = controller.getUser(key.dialogId) ?: return "用户资料尚未加载。"
        if (UserObject.isDeleted(user) || user is TLRPC.TL_userEmpty) return "用户已不可用。"
        val current = controller.getUserFull(key.dialogId)?.takeIf { it.id == key.dialogId }
        val full = if (metadata == null) current else metadata.fullFor(key.dialogId, current)
        if (key.dialogId != key.account.userId && full == null) return "发送权限资料尚未加载。"
        val premium = UserConfig.getInstance(key.account.slot).isPremium
        userFullRestriction(full, current, premium)?.let { return it }
        if (!premium && (user.contact_require_premium || DialogObject.isPremiumBlocked(controller.isUserContactBlocked(key.dialogId, true))))
            return "对方仅接收联系人或 Telegram Premium 用户的消息。"
        if (user.bot && key.topicId != 0L) return "当前独立版暂不支持机器人话题内发送。"
    } else {
        val chat = controller.getChat(-key.dialogId) ?: return "群组资料尚未加载。"
        val full = controller.getChatFull(chat.id) ?: return "发送权限资料尚未加载。"
        if (full.blocked) return "此会话已被屏蔽，请先解除屏蔽后再发送。"
        // The group behind a channel takes comments from everybody, unless it asks them to join first (canSendMessages).
        val commenting = key.isCommentThread && chat.left && !chat.kicked && !chat.deactivated
        if (ChatObject.isNotInChat(chat) && !commenting || !ChatObject.canSendMessages(chat) || !(when (kind) {
                MediaKind.Photo -> ChatObject.canSendPhoto(chat)
                MediaKind.Video -> ChatObject.canSendVideo(chat)
                MediaKind.Document -> ChatObject.canSendDocument(chat)
                MediaKind.Voice -> ChatObject.canSendVoice(chat)
                MediaKind.Audio -> ChatObject.canSendMusic(chat)
                MediaKind.Sticker, MediaKind.Gif, MediaKind.Game -> ChatObject.canSendStickers(chat)
                MediaKind.Poll, MediaKind.Todo -> ChatObject.canSendPolls(chat)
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

/** Only an independent fallback is combined with the live controller. A superseded snapshot has no veto. */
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

/** The identity and login checked before any suspension also travel through native media preparation. */
internal fun ChatKey.outgoingArguments(current: (() -> Boolean)? = null): SendMessageChatArguments {
    check(permissionIdentityValid(this) && UserConfig.selectedAccount == account.slot) { "账号或锁定状态已变化。" }
    val controller = MessagesController.getInstance(account.slot)
    val chat = if (dialogId < 0) controller.getChat(-dialogId) else null
    val sender = if (chat != null && ChatObject.isChannel(chat)) {
        val full = checkNotNull(controller.getChatFull(chat.id)) { "发送身份尚未加载。" }
        val id = ChatObject.getSendAsPeerId(chat, full, true)
        check(id == account.userId || id < 0 && ChatObject.isChannel(controller.getChat(-id))) { "发言身份尚未加载。" }
        id
    } else 0L
    return SendMessageChatArguments.Builder().apply {
        setConfirmedSender(account.key, sender)
        setRejectPaidMessages(true)
        if (current != null) setCurrentCheck { current() }
    }.build()
}

internal fun ChatKey.outgoingIdentity(): TLRPC.InputPeer? {
    // Inline results and an already-open poll editor submit outside the normal text/media path.
    check(permissionConnectionReady(ConnectionsManager.getInstance(account.slot).connectionState)) { CHAT_PERMISSION_WAITING }
    return outgoingArguments().confirmedSenderId.takeIf { it != 0L }?.let {
        MessagesController.getInstance(account.slot).getInputPeer(it)
    }
}

private fun checkedChatSendRestriction(
    key: ChatKey, kind: MediaKind?, metadata: PermissionMetadata?, permissions: ChatPermissions?, confirmed: Boolean = false
): String? {
    if (confirmed && permissions != null) {
        if (!permissions.readyForSubmission) return permissions.sendRestriction() ?: CHAT_PERMISSION_CHECKING
    } else permissions?.sendRestriction()?.let { return it }
    // Both gates read connectedNow() synchronously. Native metadata also binds the login generation.
    return nativeSendRestriction(key, kind, metadata)
}

/** The sticker panel sends directly. Leave local emoji insertion and browsing available while offline. */
internal fun nativeStickerPanelProvider(
    key: ChatKey, metadata: PermissionMetadata, permissions: ChatPermissions
): StickerPanelProvider {
    val restriction: (MediaKind) -> String? = { checkedChatSendRestriction(key, it, metadata, permissions) }
    return nativeStickerPanelProvider(key) { checkedChatSendRestriction(key, it, metadata, permissions, confirmed = true) }
        .withSendPermission(restriction)
}

internal fun StickerPanelProvider.withSendPermission(restriction: (MediaKind) -> String?): StickerPanelProvider {
    val source = this
    return StickerPanelProvider(
        accountSlot = accountSlot, canSendStickers = canSendStickers, canSendGifs = canSendGifs,
        recentEmojis = recentEmojis, emojiPicked = emojiPicked, stickers = stickers, stickerPacks = stickerPacks,
        gifs = gifs, searchOnlineGifs = searchOnlineGifs, prefetchThumb = prefetchThumb, refreshGif = refreshGif,
        sendSticker = { sticker, replyId ->
            restriction(MediaKind.Sticker)?.let { throw NotSubmitted(it) }
            source.sendSticker(sticker, replyId)
        },
        sendGif = { gif, replyId ->
            restriction(MediaKind.Gif)?.let { throw NotSubmitted(it) }
            source.sendGif(gif, replyId)
        }
    )
}

internal fun nativeChatBusiness(
    key: ChatKey, metadata: PermissionMetadata? = null, permissions: ChatPermissions? = null,
    commentPost: String? = null
): ChatBusiness {
    val controller = MessagesController.getInstance(key.account.slot)
    val data = MediaDataController.getInstance(key.account.slot)
    fun sendAsId(): Long {
        val chat = if (key.dialogId < 0) controller.getChat(-key.dialogId) else null
        return if (chat != null) ChatObject.getSendAsPeerId(chat, controller.getChatFull(chat.id), true) else key.account.userId
    }
    fun restriction(kind: MediaKind? = null): String? = checkedChatSendRestriction(key, kind, metadata, permissions)
    fun checkCurrent(kind: MediaKind? = null) { check(Looper.myLooper() == Looper.getMainLooper()); check(restriction(kind) == null) { restriction(kind).orEmpty() } }
    /** Secret chats may reply to their own (negative id) delivered messages. */
    suspend fun loadReplySource(draft: LocalChatDraft): TLRPC.Message? {
        if (draft.replyId == 0) return null
        val allowNegativeReply = isSecretDialog(key.dialogId)
        return loadCachedMessage(key, draft.replyId)
            ?.takeIf { it.replyable && (it.id > 0 || (allowNegativeReply && it.id < 0 && it.sendState == 0)) }?.source
            ?: error("回复源已不可用，草稿已保留；请取消回复后重试。")
    }
    /** Slow mode lets one message, or one album, through at a time. */
    fun oneAtATime(): Boolean {
        val chat = if (key.dialogId < 0) controller.getChat(-key.dialogId) else null
        return chat?.slowmode_enabled == true && !ChatObject.hasAdminRights(chat)
    }
    fun checkSentKind(params: SendMessagesHelper.SendMessageParams) {
        check(Looper.myLooper() == Looper.getMainLooper())
        val kind = MediaKind.fromLabel(params.params["expressive_media_kind"])
        checkedChatSendRestriction(key, kind, metadata, permissions, confirmed = true)?.let { error(it) }
    }
    suspend fun dispatchWithOptions(draft: LocalChatDraft, token: String, expected: NativeDraft, options: SendOptions) {
        val attachments = draft.allAttachments
        val arguments = try { key.outgoingArguments() } catch (e: IllegalStateException) { throw NotSubmitted(e.message.orEmpty()) }
        key.requireSupportedSchedule(options)
        val helper = SendMessagesHelper.getInstance(key.account.slot)
        var refusedFirst = false
        suspend fun prepare(uploads: UploadPhotoFiles): List<SendMessagesHelper.SendMessageParams> {
            if (options.scheduleDate > 0) {
                validateScheduleDate(options.scheduleDate, ConnectionsManager.getInstance(key.account.slot).currentTime)?.let { error(it) }
            }
            check(Looper.myLooper() == Looper.getMainLooper())
            val sender = sendAsId()
            val photos = options.reviewedPhotos
                ?: readPhotoReview(attachments, usePhotoFiles(attachments, ::restriction))
            if (attachments.isEmpty()) checkCurrent() else photos.restriction(attachments, ::restriction)?.let { error(it) }
            val reply = loadReplySource(draft)
            val top = resolveThreadTopMessage(key)
            check(key.topicId == 0L || top?.id?.toLong() == key.topicId) { "话题起始消息尚未缓存，请刷新话题列表后重试。" }
            check(options.keepDraft || nativeDraftSnapshot(data.getDraft(key.dialogId, key.topicId)) == expected) { "原生草稿已变化，请重新核对。" }
            val messages = if (attachments.isEmpty()) listOf(textSendParams(key, draft, reply, top, token, options))
                else prepareOutgoingMedia(ApplicationLoader.applicationContext, key, draft, token, reply, top, options, photos.files, uploads)
            check(messages.size == 1 || !oneAtATime() || messages.first().params["groupId"] != null &&
                messages.all { it.params["groupId"] == messages.first().params["groupId"] }) {
                "慢速模式下一次只能发送一条消息。动图和很长的图片不能放进相册，请分开发送。"
            }
            if (attachments.isNotEmpty()) {
                check(messages.size == attachments.size) { "附件已变化，请重新核对。" }
                messages.forEachIndexed { index, message ->
                    val kind = MediaKind.fromLabel(message.params["expressive_media_kind"])
                    check(photos.matchesPreparedPhoto(attachments[index], kind, message.sendingHighQuality)) {
                        "图片发送格式已变化，请重新核对。"
                    }
                }
            }
            messages.forEach(::checkSentKind)
            check(sender == sendAsId()) { "发送身份已变化，请重新确认。" }
            check(options.keepDraft || nativeDraftSnapshot(data.getDraft(key.dialogId, key.topicId)) == expected) { "原生草稿已变化，请重新核对。" }
            return messages.onEach { message ->
                message.sendMessageChatArguments = arguments
                options.beforeEnqueue?.let { checkpoint ->
                    message.beforeEnqueue = Utilities.CallbackReturn { rows ->
                        val accepted = checkpoint(rows)
                        if (!accepted && messages.first() === message && message.params["groupId"] == null) refusedFirst = true
                        accepted
                    }
                }
                message.consumeMatchingDraft = !options.leavesDraft(expected, draft)
                if (!message.consumeMatchingDraft) message.params["expressive_keep_draft"] = "1"
            }
        }
        val uploads = UploadPhotoFiles()
        val prepared = try { uploads.prepare(::prepare) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: Exception) { throw NotSubmitted(error.message.orEmpty()) }
        // Only a refused first standalone checkpoint proves that no member has reached storage or upload.
        if (!helper.sendPreparedMessages(prepared)) {
            if (refusedFirst) {
                uploads.release()
                throw NotSubmitted("未能保存发送记录，已保留草稿。请检查剩余空间。")
            }
            error("发送中断，请核对原消息状态。")
        }
    }
    return ChatBusiness(
        readDraft = { check(key.account.isCurrent()) { "账号已变化。" }; nativeDraftSnapshot(data.getDraft(key.dialogId, key.topicId)) },
        permission = { restriction() },
        permissionState = permissions,
        send = { draft, token, expected -> dispatchWithOptions(draft, token, expected, SendOptions()) },
        sendWithOptions = ::dispatchWithOptions,
        notifications = NotificationCenter.getInstance(key.account.slot),
        mayKeepCopy = {
            val ttl = listOfNotNull(
                controller.dialogs_dict.get(key.dialogId)?.ttl_period,
                metadata?.userFull?.ttl_period,
                if (key.dialogId < 0) controller.getChatFull(-key.dialogId)?.ttl_period else controller.getUserFull(key.dialogId)?.ttl_period
            )
            !isSecretDialog(key.dialogId) && key.account.isCurrent() && ttl.isNotEmpty() && ttl.all { it == 0 }
        },
        retry = { message ->
            checkCurrent(MediaKind.fromLabel(message.source?.params?.get("expressive_media_kind")) ?: message.media?.kind)
            check(!SendMessagesHelper.getInstance(key.account.slot).isSendingMessage(message.id)) { "原消息已在发送中。" }
            // Re-read immediately before retry. Reuse the original id/random_id via Telegram's retry path.
            val fresh = loadCachedMessage(key, message.id)
            checkCurrent(MediaKind.fromLabel(fresh?.source?.params?.get("expressive_media_kind")) ?: fresh?.media?.kind)
            check(fresh != null && fresh.source != null && sameOutgoingSubmission(message, fresh, MessageObject.MESSAGE_SEND_STATE_SEND_ERROR)) { "原消息或发送标识已变化，请刷新后核对。" }
            check(!SendMessagesHelper.getInstance(key.account.slot).isSendingMessage(message.id)) { "原消息已在发送中。" }
            val source = fresh.source
            source.params?.get("expressive_sender")?.let { sender ->
                check(sender.toLongOrNull() == key.outgoingArguments().confirmedSenderId) { "发言身份已变化，请切回原身份再重试。" }
            }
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
                val identity = sender.ifBlank { senderId.toString() }
                if (commentPost == null) "$identity → ${recipient.ifBlank { key.dialogId.toString() }}"
                else "账号 ${key.account.slot + 1}（${key.account.userId}） · 发言身份 $identity（$senderId）\n$commentPost"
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
        unblockPeer = {
            val target = metadata?.target ?: PermissionTarget(key, controller.permissionLoginGeneration)
            unblockAndVerifyPeer(target)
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
    key.requireSupportedSchedule(options)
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

/** A receipt with no message body can also arrive during difference recovery. */
internal fun matchingReceipt(key: ChatKey, token: String, localId: Int, randomId: Long, args: Array<out Any?>): Int? {
    if (localId >= 0 || args.getOrNull(0) != localId || args.getOrNull(3) != key.dialogId) return null
    val serverId = args.getOrNull(1) as? Int ?: return null
    if (if (isSecretDialog(key.dialogId)) serverId != localId else serverId <= 0) return null
    val message = args.getOrNull(2) as? TLRPC.Message
    if (message != null) {
        if (message.random_id != 0L && message.random_id != randomId) return null
        if (message.params?.get("expressive_submission")?.let { it != token } == true) return null
    }
    return serverId
}

/** Telegram can assign a new id to the same album item. Never count that as another attachment. */
internal class DraftHandoff(val token: String, private val required: Int) {
    constructor(draft: LocalChatDraft) : this(draft.submission, draft.allAttachments.size.coerceAtLeast(1))
    private data class Item(val index: Int?, val randomId: Long, val serverId: Int = 0)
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

    /** Takes note of one of [HANDOFF_EVENTS] about the chat [key]. */
    fun observe(event: Int, args: Array<out Any?>, key: ChatKey) {
        when (event) {
            NotificationCenter.messageReceivedByServer -> {
                val localId = args.firstOrNull() as? Int ?: return
                val item = rows[localId] ?: return
                val serverId = matchingReceipt(key, token, localId, item.randomId, args) ?: return
                rows[localId] = item.copy(serverId = serverId)
            }
            NotificationCenter.messageSendError -> (args.firstOrNull() as? Int)?.let(::remove)
            NotificationCenter.messagesDeleted -> {
                val channel = args.getOrNull(1) as? Long ?: 0L
                if (channel != 0L && channel != -key.dialogId) return
                for (id in args.firstOrNull() as? List<*> ?: return) if (id is Int && (id < 0 || channel != 0L)) remove(id)
            }
            NotificationCenter.didReceiveNewMessages -> {
                if (args.firstOrNull() != key.dialogId) return
                for (row in args.getOrNull(1) as? List<*> ?: return) {
                    val item = row as? MessageObject ?: continue
                    if (item.currentAccount != key.account.slot || item.dialogId != key.dialogId) continue
                    val message = item.messageOwner ?: continue
                    if (message.out) record(message.id, message, message.send_state)
                }
            }
        }
    }

    fun restore(entries: List<DispatchEntry>) {
        for (entry in entries) {
            if (entry.localId == 0 || entry.index !in -1 until required) continue
            val index = entry.index.takeIf { it >= 0 }
            if (rows.values.any { it.index == index || it.randomId == entry.randomId }) continue
            rows[entry.localId] = Item(index, entry.randomId, entry.serverId)
        }
    }

    val seen get() = rows.isNotEmpty()

    suspend fun persisted(key: ChatKey): Boolean {
        if (!complete) return false
        val snapshot = rows.toMap()
        val durable = readStorage(key, false) { db ->
            snapshot.all { (id, item) ->
                hasStoredSubmission(db, key, token, id, item.index, item.randomId, item.serverId)
            }
        }
        return durable && snapshot == rows && key.account.isCurrent()
    }

    // Older versions only stored the submission token. Do not mix those rows with indexed items.
    val complete: Boolean get() = rows.size >= required &&
        (rows.values.all { it.index == null } || rows.values.count { it.index != null } == required)
}

internal val HANDOFF_EVENTS: IntArray
    get() = intArrayOf(NotificationCenter.didReceiveNewMessages, NotificationCenter.messageSendError, NotificationCenter.messagesDeleted, NotificationCenter.messageReceivedByServer)

private const val HANDOFF_WATCH_MS = 10 * 60_000L
private const val HANDOFF_PATIENCE_MS = 3_000L

/** A message that was submitted goes out even if its chat is left right away. */
internal val submissionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/** Preparation outlives the composition. A second screen for the same draft must also wait. */
internal val preparingSubmissions = mutableStateMapOf<String, Boolean>()

/** A synchronous SENDING notification only triggers a read behind putMessages on the storage queue. */
private fun watchHandoff(key: ChatKey, pending: LocalChatDraft, store: ChatDraftStore, business: ChatBusiness): kotlinx.coroutines.Job? {
    val center = business.notifications ?: return null
    val handoff = DraftHandoff(pending)
    return submissionScope.launch {
        val changes = Channel<Unit>(Channel.CONFLATED)
        val observer = NotificationCenter.NotificationCenterDelegate { event, slot, args ->
            if (slot != key.account.slot) return@NotificationCenterDelegate
            handoff.observe(event, args, key)
            if (event == NotificationCenter.messageReceivedByServer) store.recordReceipt(key, pending.submission, args)
            if (handoff.seen) store.noteHandoff(key, pending.submission)
            if (handoff.complete) changes.trySend(Unit)
        }
        HANDOFF_EVENTS.forEach { center.addObserver(observer, it) }
        try {
            withTimeoutOrNull(HANDOFF_WATCH_MS) {
                for (ignored in changes) {
                    if (store.read(key).submission != pending.submission) break
                    if (handoff.complete && business.verifyHandoff(key, handoff) && handoff.complete) {
                        finishSubmission(key, pending.submission, store, business)
                        break
                    }
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: Exception) { FileLog.e(error) }
        finally { HANDOFF_EVENTS.forEach { center.removeObserver(observer, it) } }
    }
}

/** Telegram has the message. Whoever notices first clears the composer, so a second call does nothing. */
internal fun finishSubmission(key: ChatKey, submission: String, store: ChatDraftStore, business: ChatBusiness) {
    if (store.endSubmission(key, submission, failed = false)) business.consumeCaption(submission)
}

internal fun LocalChatDraft.hasCachedHandoff(messages: List<CachedMessage>) = cachedHandoff(messages).complete

internal fun LocalChatDraft.cachedHandoff(messages: List<CachedMessage>): DraftHandoff {
    val handoff = DraftHandoff(this)
    for (row in messages) {
        if (row.mine && row.source != null) handoff.record(row.id, row.source, row.sendState)
    }
    return handoff
}

/** An own message that is not at the server. Not only the composer sends them: also the stickers, a forward, or a reply from a notification. */
internal fun CachedMessage.isOutgoingSubmission(state: Int): Boolean = mine && !service && id < 0 && sendState == state &&
    source != null && source.id == id && source.random_id != 0L

/** It waits to be sent, or could not be sent. In a secret chat, what has arrived has a negative id as well. */
internal val CachedMessage.unsent: Boolean get() = mine && id < 0 && sendState != MessageObject.MESSAGE_SEND_STATE_SENT

internal fun sameOutgoingSubmission(original: CachedMessage, fresh: CachedMessage, requiredState: Int): Boolean {
    val source = original.source ?: return false
    val current = fresh.source ?: return false
    return original.isOutgoingSubmission(requiredState) && fresh.isOutgoingSubmission(requiredState) &&
        original.id == fresh.id && source.dialog_id == current.dialog_id && source.random_id == current.random_id &&
        source.params?.get("expressive_submission") == current.params?.get("expressive_submission") && source.message == current.message &&
        source.grouped_id == current.grouped_id && source.attachPath == current.attachPath &&
        source.params?.get("expressive_album_index") == current.params?.get("expressive_album_index") &&
        source.params?.get("expressive_media_kind") == current.params?.get("expressive_media_kind") &&
        source.params?.get("expressive_sender") == current.params?.get("expressive_sender") &&
        source.media?.document?.id == current.media?.document?.id && source.media?.photo?.id == current.media?.photo?.id
}

internal class NotSubmitted(message: String) : IllegalStateException(message)



private fun ChatBusiness.draftRestriction(attachments: List<DraftAttachment>, photos: PhotoReview): String? =
    if (attachments.isEmpty()) permission() else photos.restriction(attachments, mediaPermission)

/** Persist a submission lock before dispatch. An uncertain/crashed handoff is never automatically resent. */
internal suspend fun submitChatDraft(
    key: ChatKey,
    expected: NativeDraft,
    draft: LocalChatDraft,
    store: ChatDraftStore,
    business: ChatBusiness,
    onPending: (LocalChatDraft) -> Unit = {},
    options: SendOptions = SendOptions(),
    reviewedPhotos: PhotoReview? = null
): LocalChatDraft {
    key.requireSupportedSchedule(options)
    val attachments = draft.allAttachments
    val limit = composerTextLimit(key.account.slot, attachments.isNotEmpty())
    check((draft.text.isNotBlank() || attachments.isNotEmpty()) && draft.text.length <= limit) {
        if (attachments.isEmpty()) "文字最多 4096 字符。" else "媒体说明最多 $limit 字符。"
    }
    // Non-composer callers also need an actual format. Re-read the draft after any bounds I/O.
    val photos = reviewedPhotos ?: readPhotoReview(attachments, usePhotoFiles(attachments, business.mediaPermission))
    val current = store.read(key)
    check(draft.submission.isEmpty() && current.submission.isEmpty()) { "这份草稿已提交，请查看消息状态。" }
    check(current.sameContent(draft)) {
        "本机草稿已变化，请重新核对。"
    }
    business.draftRestriction(attachments, photos)?.let { error(it) }
    business.checkDraft(expected) // Another draft in the cloud does not hold the message up. It stays there.
    val pending = current.copy(submission = UUID.randomUUID().toString(),
        noHistory = current.noHistory || isSecretDialog(key.dialogId) || !business.mayKeepCopy())
    store.beginSubmission(key, pending)
    onPending(pending)
    if (!options.keepDraft) business.expectHandoff(pending, expected)
    val watcher = watchHandoff(key, pending, store, business)
    preparingSubmissions[pending.submission] = true
    try {
        val dispatch = business.sendWithOptions
        if (dispatch != null) {
            dispatch(pending, pending.submission, expected, options.copy(
                reviewedPhotos = photos, beforeEnqueue = { rows -> store.checkpoint(key, pending.submission, rows) }
            ))
        } else business.send(pending, pending.submission, expected)
    }
    catch (error: NotSubmitted) {
        watcher?.cancel()
        store.endSubmission(key, pending.submission, failed = true)
        throw error
    } finally {
        preparingSubmissions.remove(pending.submission)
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

private data class SendReview(
    val native: NativeDraft, val draft: LocalChatDraft, val options: SendOptions, val destination: String, val photos: PhotoReview
)

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun NativeChatActions(
    key: ChatKey,
    screen: ChatScreenState,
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
    var toolsOpen by remember(key) { mutableStateOf(false) }
    var formatBarOpen by remember(key) { mutableStateOf(false) }
    var panel by remember(key) { mutableStateOf(false) }
    var confirm by remember(key) { mutableStateOf<SendReview?>(null) }
    var snapshot by remember(key) { mutableStateOf<NativeDraft?>(null) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var assistHint by remember(key) { mutableStateOf<String?>(null) }
    var busy by remember(key) { mutableStateOf(false) }
    var copies by remember(key) { mutableStateOf<List<String>?>(null) }
    var sendOptionsOpen by remember(key) { mutableStateOf(false) }
    var sendOptions by remember(key) { mutableStateOf(SendOptions()) }
    var voiceTriggerNonce by remember(key) { mutableIntStateOf(0) }
    // An open poll must stay composed when posting rights change. Only gate entry here.
    val canSendPoll = toolsOpen && key.dialogId < 0 && !isSecretDialog(key.dialogId) &&
        business.mediaPermission(MediaKind.Poll) == null && runCatching {
            MessagesController.getInstance(key.account.slot).getChat(-key.dialogId)?.let { ChatObject.canSendPolls(it) } == true
        }.getOrDefault(false)
    // P0-1: hold the full TextFieldValue (incl. IME composition) instead of rebuilding it every recomposition.
    val composerText = draft.composerText
    val sending = draft.submission.isNotEmpty()
    var textFieldValue by remember(key) { mutableStateOf(TextFieldValue(composerText, TextRange(composerText.length))) }
    var textSelection by remember(key) { mutableStateOf(TextRange(composerText.length)) }
    val fieldValue = syncComposerValue(textFieldValue, composerText, textSelection, cursorState?.pendingSelection)
    if (fieldValue !== textFieldValue) {
        SideEffect {
            textFieldValue = fieldValue
            textSelection = fieldValue.selection
            cursorState?.pendingSelection = null
        }
    }
    val clampedSelection = fieldValue.selection
    SideEffect { cursorState?.selection = clampedSelection }
    // What goes out with attachments is a caption. The text that is typed after them is a message of its own.
    val captioned = draft.hasAttachments && !sending
    val textLimit = remember(key.account.slot, captioned) { composerTextLimit(key.account.slot, captioned) }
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
    val photoReview = rememberPhotoReview(attachments, usePhotoFiles(attachments, business.mediaPermission), key)
    // The attachment banner already reports a pending or failed format check.
    val restriction = if (photoReview.blockingReason == null) business.draftRestriction(attachments, photoReview) else null
    val voiceRestriction = business.mediaPermission(MediaKind.Voice)
    val hasPickerProvider = LocalAttachmentPicker.current != null || LocalMultiAttachmentPicker.current != null
    val pickerController = rememberAttachmentPickerController(key, draft, store, onDraft)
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

    fun submit(native: NativeDraft, targetDraft: LocalChatDraft, chosenOptions: SendOptions, photos: PhotoReview) {
        if (busy) return
        busy = true
        error = null
        submissionScope.launch {
            try {
                val pending = submitChatDraft(key, native, targetDraft, store, business, onDraft, chosenOptions, photos)
                sendOptions = SendOptions()
                // A text is taken over at once. Nothing has to look locked then, not even for a moment.
                store.read(key).let { if (it.submission != pending.submission) onDraft(it) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message
                val kept = store.read(key)
                cursorState?.pendingSelection = TextRange(kept.composerText.length)
                onDraft(kept)
            } finally {
                busy = false
                confirm = null
                onRefresh()
            }
        }
    }

    fun requestSend(targetDraft: LocalChatDraft) {
        if (busy || confirm != null || targetDraft.submission.isNotEmpty() || business.permissionState?.ready == false) return
        runCatching {
            val items = targetDraft.allAttachments
            val photos = if (items.any { it.kind == MediaKind.Photo }) {
                check(items == attachments) { "附件已变化，请重新核对。" }
                photoReview
            } else PhotoReview(emptyMap(), true)
            business.draftRestriction(items, photos)?.let { error(it) }
            check(store.read(key).sameContent(targetDraft)) { "本机草稿已变化，请重新核对。" }
            business.syncEditedDraft(targetDraft)
            val native = business.readDraft()
            error = null
            if (confirmBeforeSend) confirm = SendReview(native, targetDraft, sendOptions, business.destination(), photos)
            else submit(native, targetDraft, sendOptions, photos)
        }.onFailure { error = it.message }
    }

    LaunchedEffect(externalSendNonce) {
        if (externalSendNonce > 0) {
            val targetDraft = externalDraftToSend ?: return@LaunchedEffect
            onExternalSendConsumed()
            requestSend(targetDraft)
        }
    }

    LockedReplyBanner(key, store, draft, active, onDraft)

    val complexNativeDraft = remember(key, draft.text, draft.replyId, panel, permissionTick) {
        runCatching { business.readDraft() }.getOrNull()?.takeIf { !it.empty && !it.simple }
    }
    if (complexNativeDraft != null && !complexDraftDismissed) {
        CloudDraftBanner(
            canImport = draft.submission.isEmpty(),
            onImport = {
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
            onClear = business.clearNativeDraft?.let { clear ->
                {
                    runCatching { business.checkDraft(complexNativeDraft); clear() }
                        .onSuccess { permissionTick++; error = null }
                        .onFailure { error = it.message }
                }
            },
            onDismiss = { complexDraftDismissed = true }
        )
    }

    if (sendOptions != SendOptions()) SendOptionsBanner(sendOptions, onClear = { sendOptions = SendOptions() })

    val voiceController = rememberVoiceRecorderController(
        key = key,
        draft = draft,
        voiceRestriction = voiceRestriction,
        store = store,
        onVoiceReady = { voice -> onDraft(store.read(key).withAttachments(listOf(voice))) }
    )

    // Usually the handoff takes no time. One that does not come needs a look at the messages.
    var uncertain by remember(key, draft.submission) { mutableStateOf(false) }
    LaunchedEffect(key, draft.submission, busy) {
        if (draft.submission.isNotEmpty() && !busy) { delay(HANDOFF_PATIENCE_MS); uncertain = true }
    }
    if ((hasPickerProvider || pickerController.canCapture || attachments.isNotEmpty()) && (!sending || uncertain)) {
        AttachmentBannerAndPreview(draft, pickerController, onDraft, photoReview.files, photoReview)
    }
    ChatVoiceRecorderBar(voiceController, voiceTriggerNonce)

    if (!isSecretDialog(key.dialogId) && draft.submission.isEmpty() && business.permissionState?.ready != false &&
        (restriction == null || parseInputAssistTrigger(draft.text, clampedSelection.end) is InputAssistTrigger.InlineBot &&
            business.mediaPermission(MediaKind.Document) == null)) {
        ChatInputAssistStrip(
            key = key, business = business,
            text = draft.text,
            cursor = clampedSelection.end,
            replyToId = draft.replyId,
            confirmTarget = if (confirmBeforeSend) business.destination else null,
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
                // Inline results are independent sends. Do not erase an edit made while the RPC was pending.
                val current = store.read(key)
                if (current.mayClearInlineQuery(draft, clampedSelection.end)) {
                    textSelection = TextRange(0)
                    cursorState?.pendingSelection = TextRange(0)
                    onDraft(current.copy(text = ""))
                }
                onRefresh()
            },
            onError = { error = it }
        )
    }

    if (!sending && (formatBarOpen || draft.entitySpans.isNotEmpty())) {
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
    if (captioned && draft.text.isNotEmpty()) {
        Text(
            "媒体说明 ${draft.text.length}/$textLimit",
            Modifier.padding(horizontal = 16.dp, vertical = 1.dp),
            color = if (draft.text.length > textLimit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall
        )
    }

    if (sending && uncertain && !busy && draft.submission !in preparingSubmissions) {
        UnconfirmedSendCard(
            key = key, draft = draft, store = store,
            allowCopy = !draft.noHistory && !isSecretDialog(key.dialogId) && business.mayKeepCopy(),
            onKeepCopy = { confirmedDiscard ->
                runCatching {
                    store.nextDraft(key, draft.submission, allowHistory = business.mayKeepCopy(), confirmedDiscard = confirmedDiscard)
                }.onSuccess(onDraft).onFailure { error = it.message }
            },
            onReturnText = {
                runCatching { store.restoreUnsubmitted(key, draft.submission); store.read(key) }.onSuccess {
                    cursorState?.pendingSelection = TextRange(it.composerText.length)
                    onDraft(it)
                }.onFailure { error = it.message }
            }
        )
    }
    // PermissionStatus already explains an outstanding check or offers a retry.
    restriction?.takeUnless { business.permissionState?.ready == false }?.let {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(it, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (business.isBlockedPeer?.invoke() == true && business.unblockPeer != null) {
                TextButton(
                    onClick = {
                        submissionScope.launch {
                            try {
                                business.unblockPeer.invoke()
                                error = null
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                error = failure.message ?: "解除屏蔽未确认，请重试。"
                            } finally {
                                permissionTick++
                                onRefresh()
                            }
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) { Text("解除屏蔽") }
            }
        }
    }
    error?.let {
        Text(it, Modifier.padding(horizontal = 16.dp, vertical = 2.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }

    val hasContentToSend = composerText.isNotBlank() || attachments.isNotEmpty() && !sending
    val canSendNow = business.permissionState?.ready != false && restriction == null && photoReview.blockingReason == null &&
        hasContentToSend && composerText.length <= textLimit && !sending && !busy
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
        val formatVisualTransformation = remember(draft.entitySpans, sending, composerAccent, spoilerBg) {
            if (draft.entitySpans.isEmpty() || sending) VisualTransformation.None
            else VisualTransformation { input ->
                TransformedText(
                    buildComposerAnnotatedString(input.text, draft.entitySpans, composerAccent, spoilerBg),
                    OffsetMapping.Identity
                )
            }
        }
        ComposerField(
            value = fieldValue,
            onValueChange = { nextValue ->
                val nextText = nextValue.text
                if (nextText != composerText) {
                    assistHint = null
                    val nextTooLong = nextText.length > textLimit
                    onTooLongChange(nextTooLong)
                    if (!nextTooLong || nextText.length < composerText.length) {
                        // Keep nextValue.composition so pinyin / CJK / glide input is never reset.
                        textFieldValue = nextValue
                        textSelection = nextValue.selection
                        onDraft(draft.withComposerText(nextText))
                        onTextEdited()
                    }
                } else {
                    textFieldValue = nextValue
                    textSelection = nextValue.selection
                }
            },
            visualTransformation = formatVisualTransformation,
            modifier = Modifier.weight(1f),
            placeholder = when {
                captioned -> "添加媒体说明…"
                replyKeyboardPlaceholder.isNotBlank() -> replyKeyboardPlaceholder
                else -> "消息"
            },
            tooLong = tooLong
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
                        onClick = { requestSend(draft) },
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
            VoiceRecordButton(key, enabled = voiceController.wanted, controller = voiceController)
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
                        ComposerToolButton(
                            if (kind == MediaKind.Photo) "选择照片/视频" else "选择$kind",
                            onClick = { pickerController.pick(kind); toolsOpen = false },
                            enabled = !pickerController.selecting && draft.submission.isEmpty(),
                            icon = icon
                        )
                    }
                }
                pickerController.capture?.takeIf { pickerController.canCapture }?.let { capture ->
                    val canCaptureNow = !pickerController.selecting && draft.submission.isEmpty()
                    ComposerToolButton("拍照", onClick = { capture(false); toolsOpen = false }, enabled = canCaptureNow, icon = ExpressiveIcons.Image)
                    ComposerToolButton("录像", onClick = { capture(true); toolsOpen = false }, enabled = canCaptureNow, icon = ExpressiveIcons.Video)
                }
                ComposerToolButton(
                    "录制语音",
                    onClick = { voiceTriggerNonce++; toolsOpen = false },
                    enabled = voiceController.wanted,
                    icon = ExpressiveIcons.Mic
                )
                ComposerToolButton(if (formatBarOpen) "隐藏格式栏" else "文本格式", onClick = { formatBarOpen = !formatBarOpen; toolsOpen = false })
                if (canSendPoll) ComposerToolButton("发起投票", onClick = { screen.pollOpen = true; toolsOpen = false })
                ComposerToolButton(
                    if (sendOptions != SendOptions()) "调整发送选项" else if (isSecretDialog(key.dialogId)) "发送选项" else "静音 / 定时发送",
                    onClick = { sendOptionsOpen = true }
                )
                TextButton(
                    onClick = { runCatching { business.readDraft() }.onSuccess { snapshot = it; panel = true }.onFailure { error = it.message } },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) { Text("原生草稿") }
                if (!isSecretDialog(key.dialogId)) TextButton(
                    onClick = { runCatching { store.submittedCopies(key) }.onSuccess { copies = it }.onFailure { error = it.message } },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) { Text("提交副本") }
            }
        }
    }



    if (sendOptionsOpen) {
        SendOptionsDialog(
            current = sendOptions,
            allowSchedule = !isSecretDialog(key.dialogId),
            onDismiss = { sendOptionsOpen = false },
            onApply = { next -> sendOptions = next; sendOptionsOpen = false }
        )
    }

    copies?.let { saved ->
        SubmittedCopiesDialog(saved, onClear = { store.clearSubmittedCopies(key); copies = null }, onDismiss = { copies = null })
    }
    if (panel) {
        NativeDraftDialog(
            snapshot = snapshot,
            localIsBlank = draft.text.isBlank(),
            canImport = draft.submission.isEmpty(),
            onImport = {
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
            },
            onClear = business.clearNativeDraft?.let { clear ->
                {
                    runCatching { business.checkDraft(checkNotNull(snapshot)); clear() }
                        .onSuccess { snapshot = NativeDraft(); panel = false; error = null }
                        .onFailure { error = it.message; panel = false }
                }
            },
            onDismiss = { panel = false }
        )
    }
    confirm?.let { review ->
        ConfirmSendDialog(
            destination = review.destination,
            key = key,
            draft = review.draft,
            review = review.photos,
            restriction = business.draftRestriction(review.draft.allAttachments, review.photos),
            options = review.options,
            busy = busy,
            onConfirm = {
                if (business.destination() != review.destination) {
                    confirm = null
                    error = "发送身份或目标已变化，请重新核对。"
                } else submit(review.native, review.draft, review.options, review.photos)
            },
            onDismiss = { confirm = null }
        )
    }
}

@Composable
internal fun SendOptionsDialog(
    current: SendOptions,
    allowSchedule: Boolean,
    onDismiss: () -> Unit,
    onApply: (SendOptions) -> Unit
) {
    var silent by remember(current) { mutableStateOf(!current.notify) }
    var scheduleDate by remember(current, allowSchedule) { mutableIntStateOf(if (allowSchedule) current.scheduleDate else 0) }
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
                if (allowSchedule) {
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
