package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_forum
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One chat lifetime. Cancellation/identity checks precede both shared writes and UI delivery. */
internal class ChatPermissions(
    private val current: () -> Boolean,
    initialReady: Boolean = false,
    private val fetch: suspend () -> Unit
) {
    var loading by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var ready by mutableStateOf(initialReady); private set
    private var closed = false
    suspend fun load(timeoutMillis: Long = 20_000) {
        if (closed || loading || !current()) return
        loading = true; error = null
        try {
            withTimeout(timeoutMillis) { fetch() }
            currentCoroutineContext().ensureActive()
            if (!closed && current()) ready = true
        } catch (timeout: TimeoutCancellationException) {
            if (!closed && current()) error = "权限资料加载超时，请检查网络后重试。"
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            if (!closed && current()) error = failure.message ?: "权限资料加载失败，请重试。"
        } finally { loading = false }
    }
    suspend fun reload(timeoutMillis: Long = 20_000) {
        if (!closed && current()) {
            ready = false
        }
        load(timeoutMillis)
    }
    fun close() { closed = true }
}

internal class PermissionMetadata {
    // UserFull has no side-effect-free controller setter. Keep this fallback scoped to the selected login/chat.
    var userFull: TLRPC.UserFull? = null
}

internal fun permissionIdentityValid(key: ChatKey) = key.account.isCurrent() &&
    !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter && !AndroidUtilities.needShowPasscode(false)

internal fun isPermissionMetadataCached(key: ChatKey, metadata: PermissionMetadata): Boolean {
    if (!permissionIdentityValid(key)) return false
    val controller = MessagesController.getInstance(key.account.slot)
    // P2-B6: secret chats need only the local encrypted-chat record.
    if (isSecretDialog(key.dialogId)) return secretChatOf(key.account.slot, key.dialogId) != null
    if (key.dialogId > 0L) {
        if (key.dialogId == key.account.userId) return true
        controller.getUser(key.dialogId) ?: return false
        val full = controller.getUserFull(key.dialogId) ?: return false
        metadata.userFull = full
        return true
    }
    val chat = controller.getChat(-key.dialogId) ?: return false
    if (chat is TLRPC.TL_community) return false
    if (ChatObject.isChannel(chat) && chat.left && !chat.kicked && !chat.deactivated) return true
    controller.getChatFull(chat.id) ?: return false
    if (ChatObject.isForum(chat) && !ChatObject.isMonoForum(chat) && !key.isCommentThread) {
        val topics = controller.topicsController
        return if (key.topicId != 0L) topics.findTopic(chat.id, key.topicId) != null
        else !topics.getTopics(chat.id).isNullOrEmpty()
    }
    return true
}

/** A chat that was not joined opens without its ChatFull. What it allows, such as which reactions, is only in there. */
internal suspend fun loadMissingChatFull(key: ChatKey) {
    if (key.dialogId >= 0 || !permissionIdentityValid(key)) return
    val controller = MessagesController.getInstance(key.account.slot)
    val chat = controller.getChat(-key.dialogId) ?: return
    if (chat is TLRPC.TL_community || controller.getChatFull(chat.id) != null) return
    try { withTimeout(20_000) { loadPermissionMetadata(key, PermissionMetadata()) } }
    catch (_: TimeoutCancellationException) {}
    catch (cancelled: CancellationException) { throw cancelled }
    catch (failure: Exception) { FileLog.e(failure) }
}

internal suspend fun permissionRequest(key: ChatKey, request: TLObject): TLObject = suspendCancellableCoroutine { continuation ->
    if (!permissionIdentityValid(key)) { continuation.cancel(); return@suspendCancellableCoroutine }
    val manager = ConnectionsManager.getInstance(key.account.slot)
    val id = manager.sendRequest(request, { response, error -> AndroidUtilities.runOnUIThread {
        if (continuation.isActive) {
            if (!permissionIdentityValid(key)) continuation.cancel()
            else if (error != null || response == null) continuation.resumeWithException(IllegalStateException("权限资料加载失败，请检查网络或访问权限后重试。"))
            else continuation.resume(response)
        }
    } })
    continuation.invokeOnCancellation { manager.cancelRequest(id, true) }
}

/** The native full-peer loaders also sync read counters/stickers/stories; request metadata only here. */
internal suspend fun loadPermissionMetadata(key: ChatKey, metadata: PermissionMetadata) {
    val controller = MessagesController.getInstance(key.account.slot)
    fun checkCurrent() { check(permissionIdentityValid(key)) { "账号或锁定状态已变化，请重新打开会话。" } }
    suspend fun request(value: TLObject): TLObject {
        val result = permissionRequest(key, value)
        currentCoroutineContext().ensureActive(); checkCurrent()
        return result
    }
    fun putPeers(users: ArrayList<TLRPC.User>, chats: ArrayList<TLRPC.Chat>) {
        controller.putUsers(users, false)
        // putChat(TL_community) starts the broad native full loader; keep that unrelated path out.
        controller.putChats(ArrayList(chats.filter { it !is TLRPC.TL_community }), false)
    }
    checkCurrent()
    if (isSecretDialog(key.dialogId)) {
        if (secretChatOf(key.account.slot, key.dialogId) == null) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                controller.getEncryptedChatDB(DialogObject.getEncryptedChatId(key.dialogId), true)
            }
            checkCurrent()
        }
        checkNotNull(secretChatOf(key.account.slot, key.dialogId)) { "私密聊天资料尚未加载。" }
        return
    }
    if (key.dialogId > 0) {
        if (key.dialogId != key.account.userId && controller.getUserFull(key.dialogId) == null) {
            val user = controller.getUser(key.dialogId) ?: error("会话地址尚未就绪，请返回列表后重试。")
            val response = request(TLRPC.TL_users_getFullUser().apply { id = controller.getInputUser(user) }) as? TLRPC.TL_users_userFull
                ?: error("权限资料格式异常，请重试。")
            check(response.full_user.id == key.dialogId) { "权限资料与会话不匹配。" }
            putPeers(response.users, response.chats)
            metadata.userFull = response.full_user
            // P1-6: publish the UserFull so bot command lists (loadBotCommandCandidates) are non-empty in 1v1 bot chats.
            runCatching {
                MessagesStorage.getInstance(key.account.slot).updateUserInfo(response.full_user, false)
                controller.processUserInfo(user, response.full_user, false, false, 0, null, null, 0, false)
            }
        }
    } else {
        val chat = controller.getChat(-key.dialogId) ?: error("会话地址尚未就绪，请返回列表后重试。")
        check(chat !is TLRPC.TL_community) { "当前客户端暂不支持在此类特殊社区发言。" }
        if (controller.getChatFull(chat.id) == null) {
            val query = if (ChatObject.isChannel(chat)) TLRPC.TL_channels_getFullChannel().apply { channel = controller.getInputChannel(chat.id) }
                else TLRPC.TL_messages_getFullChat().apply { chat_id = chat.id }
            val response = request(query) as? TLRPC.TL_messages_chatFull ?: error("权限资料格式异常，请重试。")
            check(response.full_chat.id == chat.id) { "权限资料与会话不匹配。" }
            putPeers(response.users, response.chats)
            controller.putChatFull(response.full_chat)
            NotificationCenter.getInstance(key.account.slot).postNotificationName(NotificationCenter.chatInfoDidLoad, response.full_chat, 0, false, false)
        }
        val currentChat = controller.getChat(chat.id)
        if (ChatObject.isForum(currentChat) && !ChatObject.isMonoForum(currentChat) && !key.isCommentThread) {
            val topics = controller.topicsController
            if (key.topicId != 0L || topics.getTopics(chat.id).isNullOrEmpty()) {
                val query = if (key.topicId != 0L) TL_forum.TL_messages_getForumTopicsByID().apply {
                    peer = controller.getInputPeer(key.dialogId); this.topics.add(key.topicId.toInt())
                } else TL_forum.TL_messages_getForumTopics().apply {
                    peer = controller.getInputPeer(key.dialogId); limit = 100
                }
                val response = request(query) as? TLRPC.TL_messages_forumTopics ?: error("话题资料格式异常，请重试。")
                putPeers(response.users, response.chats)
                // Ignore response.messages. Routing needs only the topic id, as in native processTopics.
                response.topics.filter { it !is TLRPC.TL_forumTopicDeleted }.forEach { topic ->
                    if (key.topicId == 0L || topic.id.toLong() == key.topicId) {
                        val old = topics.findTopic(chat.id, topic.id.toLong())
                        if (old == null) {
                            topic.topicStartMessage = TLRPC.TL_message().apply {
                                id = topic.id; message = ""; peer_id = controller.getPeer(key.dialogId)
                                action = TLRPC.TL_messageActionTopicCreate().apply { title = topic.title }
                            }
                            topics.onTopicCreated(key.dialogId, topic, false)
                        } else { old.closed = topic.closed; old.hidden = topic.hidden; old.title = topic.title }
                    }
                }
                NotificationCenter.getInstance(key.account.slot).postNotificationName(NotificationCenter.topicsDidLoaded, chat.id, true)
                if (key.topicId != 0L) check(response.topics.any { it.id.toLong() == key.topicId && it !is TLRPC.TL_forumTopicDeleted }) { "话题已删除或不可访问。" }
            }
        }
    }
}

@Composable internal fun PermissionStatus(permissions: ChatPermissions) {
    val scope = rememberCoroutineScope()
    if (permissions.loading) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Text("正在加载发送权限…", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    permissions.error?.let {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(it, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { scope.launch { permissions.load() } }) { Text("重试加载权限") }
            }
        }
    }
}
