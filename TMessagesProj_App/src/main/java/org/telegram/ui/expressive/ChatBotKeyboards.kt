package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_keyboard

internal sealed interface InlineButtonAction {
    data class Callback(val data: ByteArray, val requiresPassword: Boolean = false) : InlineButtonAction
    data class Url(val url: String) : InlineButtonAction
    /** P1-6: login-url button (messages.requestUrlAuth → optional acceptUrlAuth). */
    data class UrlAuth(val url: String, val buttonId: Int) : InlineButtonAction
    data class SwitchInline(val query: String, val samePeer: Boolean) : InlineButtonAction
    data class CopyText(val copyText: String) : InlineButtonAction
    data class UserProfile(val userId: Long) : InlineButtonAction
    data class Unsupported(val reason: String) : InlineButtonAction
}

internal data class InlineKeyboardButtonItem(
    val text: String,
    val action: InlineButtonAction
)

internal data class ReplyKeyboardButtonItem(
    val text: String,
    val isSupported: Boolean = true,
    val unsupportedHint: String? = null
)

internal data class ActiveReplyKeyboard(
    val messageId: Int,
    val rows: List<List<ReplyKeyboardButtonItem>>,
    val resize: Boolean,
    val singleUse: Boolean,
    val persistent: Boolean,
    val placeholder: String
)

internal data class BotCallbackResult(
    val message: String? = null,
    val alert: Boolean = false,
    val url: String? = null
)

internal enum class ChatBottomBarMode {
    Normal,
    JoinChannel,
    JoinGroup,
    BotStart
}

internal fun extractInlineKeyboard(markup: TLRPC.ReplyMarkup?): List<List<InlineKeyboardButtonItem>> {
    val inline = markup as? TLRPC.TL_replyInlineMarkup ?: return emptyList()
    return inline.rows.orEmpty().mapNotNull { row ->
        val buttons = row?.buttons.orEmpty().mapNotNull { btn ->
            val label = btn?.text?.trim().orEmpty()
            if (label.isEmpty()) return@mapNotNull null
            val action = when (val t = btn.type) {
                is TL_keyboard.TL_inlineButtonTypeCallback -> InlineButtonAction.Callback(
                    data = t.data ?: ByteArray(0),
                    requiresPassword = t.requires_password
                )
                is TL_keyboard.TL_inlineButtonTypeUrl -> InlineButtonAction.Url(t.url.orEmpty())
                is TL_keyboard.TL_inlineButtonTypeUrlAuth -> InlineButtonAction.UrlAuth(t.url.orEmpty(), t.button_id)
                is TL_keyboard.TL_inlineButtonTypeWebView -> InlineButtonAction.Url(t.url.orEmpty())
                is TL_keyboard.TL_inlineButtonTypeSwitchInline -> InlineButtonAction.SwitchInline(
                    query = t.query.orEmpty(),
                    samePeer = t.same_peer
                )
                is TL_keyboard.TL_inlineButtonTypeCopy -> InlineButtonAction.CopyText(t.copy_text.orEmpty())
                is TL_keyboard.TL_inlineButtonTypeUserProfile -> InlineButtonAction.UserProfile(t.user_id)
                is TL_keyboard.TL_inlineButtonTypeGame -> InlineButtonAction.Unsupported("暂不支持内置游戏按钮")
                is TL_keyboard.TL_inlineButtonTypeBuy -> InlineButtonAction.Unsupported("当前独立版暂不支持应用内支付按钮")
                is TL_keyboard.TL_inlineButtonTypeDisabled -> InlineButtonAction.Unsupported("该按钮当前不可用")
                else -> InlineButtonAction.Unsupported("暂不支持该内联按钮类型")
            }
            InlineKeyboardButtonItem(label, action)
        }
        buttons.takeIf { it.isNotEmpty() }
    }
}

internal fun resolveActiveReplyKeyboard(messages: List<CachedMessage>): ActiveReplyKeyboard? {
    val candidate = messages
        .asSequence()
        // P1-6: inline markup belongs to its own message bubble; it must not hide / replace the reply keyboard.
        .filter { !it.mine && it.source?.reply_markup != null && it.source.reply_markup !is TLRPC.TL_replyInlineMarkup }
        .sortedWith(compareByDescending<CachedMessage> { it.date }.thenByDescending { it.id })
        .firstOrNull() ?: return null
    val markup = candidate.source?.reply_markup ?: return null
    return when (markup) {
        is TLRPC.TL_replyKeyboardHide -> null
        is TLRPC.TL_replyKeyboardForceReply -> null
        is TLRPC.TL_replyKeyboardMarkup -> {
            val rows = markup.rows.orEmpty().mapNotNull { row ->
                val buttons = row?.buttons.orEmpty().mapNotNull { btn ->
                    val label = btn?.text?.trim().orEmpty()
                    if (label.isEmpty()) return@mapNotNull null
                    when (btn.type) {
                        null, is TL_keyboard.TL_buttonTypeDefault -> ReplyKeyboardButtonItem(label, isSupported = true)
                        is TL_keyboard.TL_buttonTypeRequestPhone ->
                            ReplyKeyboardButtonItem(label, isSupported = false, unsupportedHint = "暂不支持一键发送手机号")
                        is TL_keyboard.TL_buttonTypeRequestGeoLocation ->
                            ReplyKeyboardButtonItem(label, isSupported = false, unsupportedHint = "暂不支持发送实时定位")
                        is TL_keyboard.TL_buttonTypeRequestPoll ->
                            ReplyKeyboardButtonItem(label, isSupported = false, unsupportedHint = "暂不支持创建投票快捷按钮")
                        is TL_keyboard.TL_buttonTypeRequestPeer ->
                            ReplyKeyboardButtonItem(label, isSupported = false, unsupportedHint = "暂不支持选择对话分享给机器人")
                        is TL_keyboard.TL_buttonTypeSimpleWebView ->
                            ReplyKeyboardButtonItem(label, isSupported = false, unsupportedHint = "暂不支持内置网页快捷按钮")
                        else -> ReplyKeyboardButtonItem(label, isSupported = false, unsupportedHint = "暂不支持该快捷键盘按钮")
                    }
                }
                buttons.takeIf { it.isNotEmpty() }
            }
            if (rows.isEmpty()) null
            else ActiveReplyKeyboard(
                messageId = candidate.id,
                rows = rows,
                resize = markup.resize,
                singleUse = markup.single_use,
                persistent = markup.is_persistent,
                placeholder = markup.placeholder.orEmpty()
            )
        }
        else -> null
    }
}

/** Outcome of messages.requestUrlAuth / acceptUrlAuth. */
internal sealed interface UrlAuthOutcome {
    data class Open(val url: String) : UrlAuthOutcome
    data class Ask(val url: String, val buttonId: Int, val domain: String, val botName: String, val requestWrite: Boolean) : UrlAuthOutcome
}

internal suspend fun nativeRequestUrlAuth(target: ChatKey, messageId: Int, buttonId: Int, url: String): UrlAuthOutcome {
    check(permissionIdentityValid(target)) { "账号已切换，请重试。" }
    val controller = MessagesController.getInstance(target.account.slot)
    val peer = controller.getInputPeer(target.dialogId) ?: return UrlAuthOutcome.Open(url)
    val req = TLRPC.TL_messages_requestUrlAuth().apply {
        flags = flags or 2
        this.peer = peer
        this.msg_id = messageId
        this.button_id = buttonId
    }
    val res = runCatching { withTimeout(12_000L) { sendExpressiveRpc(target.account.slot, req) } }.getOrNull()
    return when (res) {
        is TLRPC.TL_urlAuthResultAccepted -> UrlAuthOutcome.Open(res.url?.takeIf { it.isNotBlank() } ?: url)
        is TLRPC.TL_urlAuthResultRequest -> {
            if (res.match_codes.orEmpty().isNotEmpty()) return UrlAuthOutcome.Open(url)
            res.bot?.let { controller.putUser(it, false) }
            UrlAuthOutcome.Ask(
                url = url,
                buttonId = buttonId,
                domain = res.domain.orEmpty().ifBlank { runCatching { android.net.Uri.parse(url).host }.getOrNull().orEmpty() },
                botName = res.bot?.let { u -> listOfNotNull(u.first_name, u.last_name).joinToString(" ").ifBlank { u.username.orEmpty() } }.orEmpty(),
                requestWrite = res.request_write_access
            )
        }
        else -> UrlAuthOutcome.Open(url)
    }
}

internal suspend fun nativeAcceptUrlAuth(target: ChatKey, messageId: Int, ask: UrlAuthOutcome.Ask, allowWrite: Boolean): String {
    check(permissionIdentityValid(target)) { "账号已切换，请重试。" }
    val controller = MessagesController.getInstance(target.account.slot)
    val peer = controller.getInputPeer(target.dialogId) ?: return ask.url
    val req = TLRPC.TL_messages_acceptUrlAuth().apply {
        flags = flags or 2
        this.peer = peer
        this.msg_id = messageId
        this.button_id = ask.buttonId
        this.write_allowed = allowWrite && ask.requestWrite
    }
    val res = withTimeout(12_000L) { sendExpressiveRpc(target.account.slot, req) }
    return (res as? TLRPC.TL_urlAuthResultAccepted)?.url?.takeIf { it.isNotBlank() } ?: ask.url
}

/** P1-6: SwitchInline query text; prefers the via_bot that produced the message. */
internal fun buildSwitchInlineQuery(botUsername: String?, query: String): String =
    if (!botUsername.isNullOrBlank()) "@$botUsername $query" else query

internal fun determineChatBottomBarMode(
    isUnjoinedPublicChannel: Boolean,
    isUnjoinedPublicGroup: Boolean,
    isBot: Boolean,
    hasMessages: Boolean,
    hasBotStartParam: Boolean
): ChatBottomBarMode = when {
    isUnjoinedPublicChannel -> ChatBottomBarMode.JoinChannel
    isUnjoinedPublicGroup -> ChatBottomBarMode.JoinGroup
    isBot && (!hasMessages || hasBotStartParam) -> ChatBottomBarMode.BotStart
    else -> ChatBottomBarMode.Normal
}

internal fun readUnjoinedChannelMode(target: ChatKey): ChatBottomBarMode? {
    if (!permissionIdentityValid(target) || target.dialogId >= 0L) return null
    val chat = MessagesController.getInstance(target.account.slot).getChat(-target.dialogId) ?: return null
    if (!ChatObject.isChannel(chat) || !chat.left || chat.kicked || chat.deactivated) return null
    return if (chat.megagroup) ChatBottomBarMode.JoinGroup else ChatBottomBarMode.JoinChannel
}

internal suspend fun nativeSendBotCallback(
    target: ChatKey,
    messageId: Int,
    data: ByteArray
): BotCallbackResult {
    check(permissionIdentityValid(target)) { "账号已切换，请重试。" }
    val controller = MessagesController.getInstance(target.account.slot)
    val peer = controller.getInputPeer(target.dialogId) ?: error("会话目标不可用。")
    val req = TLRPC.TL_messages_getBotCallbackAnswer().apply {
        this.peer = peer
        this.msg_id = messageId
        if (data.isNotEmpty()) {
            this.data = data
            this.flags = this.flags or 1
        }
    }
    val res = withTimeout(12_000L) { sendExpressiveRpc(target.account.slot, req) }
    val answer = res as? TLRPC.TL_messages_botCallbackAnswer
        ?: error("未能解析机器人响应。")
    return BotCallbackResult(
        message = answer.message?.trim()?.takeIf { it.isNotEmpty() },
        alert = answer.alert,
        url = answer.url?.trim()?.takeIf { it.isNotEmpty() }
    )
}

internal suspend fun nativeJoinPublicChannel(target: ChatKey): String {
    check(permissionIdentityValid(target)) { "账号已切换，请重试。" }
    check(target.dialogId < 0L) { "当前不是群组或频道会话。" }
    val controller = MessagesController.getInstance(target.account.slot)
    val channelId = -target.dialogId
    val inputChannel = controller.getInputChannel(channelId) ?: error("频道参数不可用。")
    val req = TLRPC.TL_channels_joinChannel().apply { channel = inputChannel }
    val wasMegagroup = controller.getChat(channelId)?.megagroup == true
    val res = try {
        withTimeout(15_000L) { sendExpressiveRpc(target.account.slot, req) }
    } catch (err: ExpressiveRpcException) {
        when {
            err.rpcText.contains("INVITE_REQUEST_SENT") -> return "已提交加入申请，请等待管理员审批"
            err.rpcText.contains("USER_ALREADY_PARTICIPANT") -> {
                runCatching { controller.loadFullChat(channelId, 0, true) }
                return "你已加入该会话"
            }
            else -> throw IllegalStateException(formatExpressiveRpcError(err, "加入失败"))
        }
    }
    when (res) {
        is TLRPC.TL_chatInviteJoinResultOk -> {
            if (res.updates != null) controller.processUpdates(res.updates, false)
        }
        is TLRPC.TL_chatInviteJoinResultWebView -> {
            controller.putUsers(res.users, false)
            return "该频道需要通过小程序验证后加入"
        }
        is TLRPC.Updates -> {
            controller.processUpdates(res, false)
        }
    }
    runCatching { controller.loadFullChat(channelId, 0, true) }
    val center = NotificationCenter.getInstance(target.account.slot)
    center.postNotificationName(NotificationCenter.dialogsNeedReload)
    center.postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_CHAT)
    return if (wasMegagroup) "已加入群组" else "已订阅频道"
}

/** An allowed media send may still be in a chat that forbids plain text. */
internal fun ChatBusiness.requireSendPermission(kind: MediaKind? = null) {
    val reason = permissionState?.sendRestriction() ?: if (kind == null) permission() else mediaPermission(kind)
    if (reason != null) throw NotSubmitted(reason)
}

/** A result's thumbnail or attached document can just be a preview of a text message. */
internal fun inlineResultSendKind(result: TLRPC.BotInlineResult): MediaKind? = when (result.send_message) {
    is TLRPC.TL_botInlineMessageText -> null
    is TLRPC.TL_botInlineMessageMediaWebPage -> MediaKind.WebPage
    is TLRPC.TL_botInlineMessageMediaGeo, is TLRPC.TL_botInlineMessageMediaVenue -> MediaKind.Location
    is TLRPC.TL_botInlineMessageMediaContact -> MediaKind.Contact
    is TLRPC.TL_botInlineMessageMediaInvoice -> MediaKind.Invoice
    else -> when (result.type) {
        "game" -> MediaKind.Game
        "photo" -> MediaKind.Photo
        "gif", "mpeg4_gif" -> MediaKind.Gif
        "sticker" -> MediaKind.Sticker
        "voice" -> MediaKind.Voice
        "audio" -> MediaKind.Audio
        "video" -> MediaKind.Video
        else -> result.document?.let { inspectDocumentMedia(it).kind } ?: when {
            result.photo != null -> MediaKind.Photo
            result.type == "file" || result.type == "document" -> MediaKind.Document
            else -> null
        }
    }
}

internal suspend fun nativeSendBotStart(target: ChatKey, startParam: String?, business: ChatBusiness) {
    currentCoroutineContext().ensureActive()
    check(target.dialogId > 0L && !isSecretDialog(target.dialogId) && target.topicId == 0L && !target.isCommentThread) {
        "仅私聊机器人支持开始对话。"
    }
    business.requireSendPermission()
    check(permissionIdentityValid(target) && UserConfig.selectedAccount == target.account.slot) {
        "当前账号已切换或锁定，请重新打开会话。"
    }
    val controller = MessagesController.getInstance(target.account.slot)
    val user = controller.getUser(target.dialogId)?.takeIf { it.bot } ?: error("机器人资料已变化，请重新打开会话。")
    val cleanParam = startParam?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanParam != null) {
        val req = TLRPC.TL_messages_startBot().apply {
            bot = controller.getInputUser(user)
            peer = controller.getInputPeer(user.id)
            start_param = cleanParam
            random_id = Utilities.random.nextLong()
        }
        val res = sendTimedExpressiveRpc(target.account.slot, req, "启动结果尚未确认，请先核对聊天记录。", 12_000L)
            as? TLRPC.Updates ?: error("启动结果尚未确认，请先核对聊天记录。")
        if (target.account.isCurrent()) controller.processUpdates(res, false)
    } else {
        val params = SendMessagesHelper.SendMessageParams.of(
            "/start",
            target.dialogId,
            null,
            null,
            null,
            false,
            null,
            null,
            null,
            true,
            0,
            0,
            null,
            false
        )
        params.sendMessageChatArguments = target.outgoingArguments { business.permission() == null }
        check(SendMessagesHelper.getInstance(target.account.slot).sendPreparedMessages(listOf(params))) {
            "启动机器人未完成，请先核对聊天记录。"
        }
    }
}

@Composable
internal fun InlineKeyboardGrid(
    messageId: Int,
    rows: List<List<InlineKeyboardButtonItem>>,
    pendingKey: String?,
    onButtonClick: (Int, Int, InlineKeyboardButtonItem) -> Unit
) {
    if (rows.isEmpty()) return
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        rows.forEachIndexed { rowIdx, row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                row.forEachIndexed { colIdx, item ->
                    val btnKey = "$messageId:$rowIdx:$colIdx"
                    val isBusy = pendingKey == btnKey
                    val isExplicitlyDisabled = item.action is InlineButtonAction.Unsupported &&
                        item.action.reason == "该按钮当前不可用"
                    FilledTonalButton(
                        onClick = { onButtonClick(rowIdx, colIdx, item) },
                        enabled = pendingKey == null && !isExplicitlyDisabled,
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurface
                        ),
                        modifier = Modifier.weight(1f).heightIn(min = 36.dp)
                    ) {
                        if (isBusy) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(
                            item.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMedium
                        )
                        if (item.action is InlineButtonAction.Url) {
                            Spacer(Modifier.width(4.dp))
                            Text("↗", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReplyKeyboardPanel(
    keyboard: ActiveReplyKeyboard,
    enabled: Boolean,
    onButtonTap: (ReplyKeyboardButtonItem) -> Unit,
    onDismiss: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    if (keyboard.singleUse) "快捷指令（点击即发送）" else "机器人快捷键盘",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = onDismiss, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                    Text("收起", style = MaterialTheme.typography.labelMedium)
                }
            }
            Column(
                Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
            keyboard.rows.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    row.forEach { button ->
                        FilledTonalButton(
                            onClick = { onButtonTap(button) },
                            enabled = enabled,
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            modifier = Modifier.weight(1f).heightIn(min = if (keyboard.resize) 38.dp else 44.dp)
                        ) {
                            Text(
                                button.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }
            }
            }
        }
    }
}

@Composable
internal fun ChatSpecialBottomBar(
    mode: ChatBottomBarMode,
    busy: Boolean,
    notice: String?,
    onJoinChannel: () -> Unit,
    onBotStart: () -> Unit
) {
    val label = when (mode) {
        ChatBottomBarMode.JoinChannel -> "订阅频道"
        ChatBottomBarMode.JoinGroup -> "加入群组"
        ChatBottomBarMode.BotStart -> "开始 (/start)"
        ChatBottomBarMode.Normal -> return
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (!notice.isNullOrBlank()) {
                Text(notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            Button(
                onClick = if (mode == ChatBottomBarMode.BotStart) onBotStart else onJoinChannel,
                enabled = !busy,
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(label, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
