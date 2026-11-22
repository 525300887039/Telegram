package org.telegram.debug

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
import org.telegram.ui.ChatActivity
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class ForwardTarget(
    val dialogId: Long,
    val name: String,
    val kind: PeerKind = PeerKind.User,
    val avatarFile: File? = null
)

internal val DEFAULT_QUICK_REACTIONS = listOf("👍", "❤️", "🔥", "😂", "🎉", "👏")

/** Callbacks isolate clipboard, reactions, edit, delete and forward actions for both live accounts and offline tests. */
internal class ChatMessageActions(
    val canEdit: (CachedMessage) -> Boolean = { false },
    val canDelete: (CachedMessage) -> Boolean = { false },
    val canDeleteForAll: (CachedMessage) -> Boolean = { false },
    val canForward: (CachedMessage) -> Boolean = { false },
    val canReact: (CachedMessage) -> Boolean = { false },
    val quickReactions: () -> List<String> = { DEFAULT_QUICK_REACTIONS },
    val toggleReaction: suspend (CachedMessage, String) -> Unit = { _, _ -> error("不支持表情反应") },
    val copyText: (CachedMessage) -> Unit = {},
    val editMessage: suspend (CachedMessage, String) -> Unit = { _, _ -> error("不支持编辑") },
    val deleteMessage: suspend (CachedMessage, Boolean) -> Unit = { _, _ -> error("不支持删除") },
    val forwardTargets: () -> List<ForwardTarget> = { emptyList() },
    val forwardMessage: suspend (CachedMessage, ForwardTarget) -> Unit = { _, _ -> error("不支持转发") }
)

internal fun copyTextToClipboard(context: Context, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: error("系统剪贴板不可用。")
    manager.setPrimaryClip(ClipData.newPlainText("Telegram", text))
}

internal fun nativeForwardRestriction(account: DialogAccount, targetDialogId: Long): String? {
    if (!account.isCurrent()) return "账号已退出或重新登录，请重新打开会话。"
    if (SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter) return "请先解锁 Telegram。"
    if (UserConfig.selectedAccount != account.slot) return "请先在 Telegram 主界面切换到此账号，再转发。"
    val controller = MessagesController.getInstance(account.slot)
    if (!DialogObject.isUserDialog(targetDialogId) && !DialogObject.isChatDialog(targetDialogId)) return "目标会话不支持转发。"
    if (controller.blockePeers.indexOfKey(targetDialogId) >= 0) return "目标会话已被屏蔽，请在原会话处理。"
    if (targetDialogId > 0) {
        val user = controller.getUser(targetDialogId) ?: return "目标用户资料尚未加载。"
        if (UserObject.isDeleted(user) || user is TLRPC.TL_userEmpty) return "目标用户已不可用。"
        val full = controller.getUserFull(targetDialogId)
        userFullRestriction(full, full, UserConfig.getInstance(account.slot).isPremium)?.let { return it }
    } else {
        val chat = controller.getChat(-targetDialogId) ?: return "目标群组资料尚未加载。"
        if (ChatObject.isNotInChat(chat) || !ChatObject.canSendMessages(chat) ||
            (ChatObject.isChannelAndNotMegaGroup(chat) && !ChatObject.canPost(chat))) return "当前没有向该目标发送消息的权限。"
        if (ChatObject.isForum(chat) || ChatObject.isMonoForum(chat)) return "话题群或频道私信转发请在原会话处理。"
        if (chat.slowmode_enabled && !ChatObject.hasAdminRights(chat)) return "目标群启用了慢速模式，请在原会话转发。"
        val full = controller.getChatFull(chat.id)
        if (full?.blocked == true) return "目标会话已被屏蔽。"
    }
    if (controller.getSendPaidMessagesStars(targetDialogId) > 0 ||
        DialogObject.getMessagesStarsPrice(controller.isUserContactBlocked(targetDialogId, true)) > 0) {
        return "目标会话需要付费确认，请在原会话转发。"
    }
    val peer = controller.getInputPeer(targetDialogId)
    if (peer == null || peer is TLRPC.TL_inputPeerEmpty) return "目标会话地址尚未就绪。"
    return null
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
            message.id > 0 && source != null &&
                runCatching { MessageObject(key.account.slot, source, false, false).canDeleteMessage(false, currentChat()) }.getOrDefault(false)
        },
        canDeleteForAll = { message ->
            val chat = currentChat()
            when {
                key.dialogId == key.account.userId -> false
                key.dialogId > 0 -> true
                chat != null && !ChatObject.isChannel(chat) -> message.mine || ChatObject.canUserDoAction(chat, ChatObject.ACTION_DELETE_MESSAGES)
                else -> false
            }
        },
        canForward = { message ->
            val source = message.source
            val chat = currentChat()
            message.id > 0 && !message.service && source != null &&
                chat?.noforwards != true &&
                runCatching { MessageObject(key.account.slot, source, false, false).canForwardMessage() }.getOrDefault(false)
        },
        canReact = { message ->
            val chat = currentChat()
            val full = chat?.let { controller.getChatFull(it.id) }
            message.id > 0 && !message.service && message.source != null && message.sendState == 0 &&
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
            val alreadyChosen = source.reactions?.results.orEmpty().any { rc ->
                rc.chosen && (rc.reaction as? TLRPC.TL_reactionEmoji)?.emoticon == emoji
            }
            val req = TLRPC.TL_messages_sendReaction().apply {
                this.peer = peer
                this.msg_id = source.id
                this.flags = this.flags or TLObject.FLAG_0
                if (!alreadyChosen) {
                    this.add_to_recent = true
                    this.reaction.add(TLRPC.TL_reactionEmoji().apply { emoticon = emoji })
                }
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
            val maxLen = if (hasMedia) 1024 else 4096
            val trimmed = newText.trim()
            check(hasMedia || trimmed.isNotEmpty()) { "文字消息不能为空。" }
            check(trimmed.length <= maxLen) { "内容最多 $maxLen 字符。" }
            check(trimmed != source.message.orEmpty().trim()) { "内容未发生变化。" }
            val peer = controller.getInputPeer(key.dialogId)
            check(peer != null && peer !is TLRPC.TL_inputPeerEmpty) { "会话地址尚未加载。" }
            val req = TLRPC.TL_messages_editMessage().apply {
                this.peer = peer
                this.id = source.id
                this.message = trimmed
                this.flags = this.flags or TLObject.FLAG_11
                if (source.media is TLRPC.TL_messageMediaEmpty) this.no_webpage = true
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
            controller.deleteMessages(arrayListOf(source.id), null, null, key.dialogId, key.topicId.toInt(), revoke, ChatActivity.MODE_DEFAULT)
        },
        forwardTargets = {
            if (!key.account.isCurrent()) emptyList() else {
                val dialogs = controller.getDialogs(0)
                    .filter { DialogObject.isUserDialog(it.id) || DialogObject.isChatDialog(it.id) }
                val mapped = dialogs.map { d ->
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
                    ForwardTarget(d.id, title, kind, avatar)
                }
                val self = mapped.firstOrNull { it.kind == PeerKind.Self }
                    ?: ForwardTarget(key.account.userId, "收藏消息", PeerKind.Self, null)
                listOf(self) + mapped.filter { it.dialogId != self.dialogId }
            }
        },
        forwardMessage = { message, target ->
            checkActiveAccount()
            val restriction = nativeForwardRestriction(key.account, target.dialogId)
            check(restriction == null) { restriction.orEmpty() }
            val fresh = loadCachedMessages(key, CacheQuery(anchorId = message.id, limit = 1)).firstOrNull { it.id == message.id }
            checkActiveAccount()
            val source = fresh?.source ?: error("原消息已不可用，请刷新。")
            val chat = currentChat()
            check(chat?.noforwards != true && MessageObject(key.account.slot, source, false, false).canForwardMessage()) { "此消息不允许转发。" }
            val messageObject = MessageObject(key.account.slot, source, false, false)
            SendMessagesHelper.getInstance(key.account.slot).sendMessage(arrayListOf(messageObject), target.dialogId, false, false, true, 0, 0L)
        }
    )
}

private sealed interface MessageActionModal {
    data class Menu(val message: CachedMessage) : MessageActionModal
    data class Edit(val message: CachedMessage) : MessageActionModal
    data class Delete(val message: CachedMessage) : MessageActionModal
    data class ForwardPick(val message: CachedMessage) : MessageActionModal
    data class ForwardConfirm(val message: CachedMessage, val target: ForwardTarget) : MessageActionModal
}

@Composable
internal fun MessageActionDialogs(
    selectedMessage: CachedMessage?,
    actions: ChatMessageActions,
    canReply: Boolean,
    onReply: (CachedMessage) -> Unit,
    onFeedback: (String) -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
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
                            }
                        }
                        if (hasCopyableText) {
                            ActionSheetItem(ExpressiveIcons.Copy, "复制文字") {
                                runCatching { actions.copyText(msg) }
                                    .onSuccess { onFeedback("已复制到剪贴板"); closeAll() }
                                    .onFailure { dialogError = it.message }
                            }
                        }
                        if (canReply && msg.replyable) {
                            ActionSheetItem(ExpressiveIcons.Reply, "回复此消息") {
                                onReply(msg)
                                closeAll()
                            }
                        }
                        if (editable) {
                            ActionSheetItem(ExpressiveIcons.Edit, "编辑消息") {
                                dialogError = null
                                modal = MessageActionModal.Edit(msg)
                            }
                        }
                        if (forwardable) {
                            ActionSheetItem(ExpressiveIcons.Forward, "转发消息") {
                                dialogError = null
                                modal = MessageActionModal.ForwardPick(msg)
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
                confirmButton = { TextButton(onClick = ::closeAll) { Text("取消") } }
            )
        }
        is MessageActionModal.Edit -> {
            val msg = current.message
            val initial = remember(msg) { msg.source?.message ?: msg.text }
            val hasMedia = msg.media != null
            val maxLen = if (hasMedia) 1024 else 4096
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
                dismissButton = { TextButton(enabled = !busy, onClick = ::closeAll) { Text("取消") } }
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
                dismissButton = { TextButton(enabled = !busy, onClick = ::closeAll) { Text("取消") } }
            )
        }
        is MessageActionModal.ForwardPick -> {
            val msg = current.message
            val targets = remember(msg) { actions.forwardTargets() }
            var query by remember(msg) { mutableStateOf("") }
            val filtered = targets.filter { query.isBlank() || it.name.contains(query.trim(), ignoreCase = true) }
            AlertDialog(
                onDismissRequest = ::closeAll,
                shape = RoundedCornerShape(28.dp),
                title = { Text("转发到…", style = MaterialTheme.typography.titleLarge) },
                text = {
                    Column(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = RoundedCornerShape(24.dp),
                            leadingIcon = { Icon(ExpressiveIcons.Search, null, Modifier.size(18.dp)) },
                            placeholder = { Text("搜索转发目标") }
                        )
                        if (filtered.isEmpty()) {
                            Text("没有可用的目标会话", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(filtered, key = { it.dialogId }) { target ->
                                    Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                                        modifier = Modifier.fillMaxWidth().clickable {
                                            dialogError = null
                                            modal = MessageActionModal.ForwardConfirm(msg, target)
                                        }
                                    ) {
                                        Row(
                                            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            ExpressiveAvatar(target.name, target.dialogId, target.kind, target.avatarFile, size = 34.dp)
                                            Text(target.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = ::closeAll) { Text("取消") } }
            )
        }
        is MessageActionModal.ForwardConfirm -> {
            val msg = current.message
            val target = current.target
            AlertDialog(
                onDismissRequest = ::closeAll,
                shape = RoundedCornerShape(28.dp),
                title = { Text("转发消息确认", style = MaterialTheme.typography.titleLarge) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("目标会话：${target.name}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                msg.text.replace('\n', ' ').take(160).ifBlank { "媒体消息" },
                                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Text("确认后将通过 Telegram 转发该消息。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        dialogError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                    }
                },
                confirmButton = {
                    Button(
                        enabled = !busy,
                        shape = RoundedCornerShape(18.dp),
                        onClick = {
                            busy = true; dialogError = null
                            scope.launch {
                                try {
                                    actions.forwardMessage(msg, target)
                                    onFeedback("已转发到 ${target.name}")
                                    busy = false
                                    modal = null
                                    onDismiss()
                                    onRefresh()
                                } catch (cancelled: CancellationException) {
                                    busy = false
                                    throw cancelled
                                } catch (failure: Exception) {
                                    busy = false
                                    dialogError = failure.message ?: "转发失败，请重试。"
                                }
                            }
                        }
                    ) { Text(if (busy) "转发中…" else "确认转发") }
                },
                dismissButton = {
                    TextButton(enabled = !busy, onClick = { dialogError = null; modal = MessageActionModal.ForwardPick(msg) }) { Text("返回重选") }
                }
            )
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
