package org.telegram.ui.expressive

import androidx.compose.runtime.*
import org.telegram.messenger.*

internal data class ChatHeaderSubtitle(
    val text: String,
    val highlighted: Boolean = false
)

internal fun formatChatHeaderSubtitle(
    kind: PeerKind,
    printing: String? = null,
    userStatus: String? = null,
    isBot: Boolean = false,
    membersCount: Int = 0,
    onlineCount: Int = 0
): ChatHeaderSubtitle {
    val typing = printing?.trim().orEmpty()
    if (typing.isNotEmpty()) {
        return ChatHeaderSubtitle(typing, highlighted = true)
    }
    return when (kind) {
        PeerKind.Self -> ChatHeaderSubtitle("个人云端收藏")
        PeerKind.User -> ChatHeaderSubtitle(
            if (isBot) "机器人" else userStatus?.takeIf { it.isNotBlank() } ?: "私聊"
        )
        PeerKind.Channel -> ChatHeaderSubtitle(
            if (membersCount > 0) "$membersCount 位订阅者" else "频道"
        )
        PeerKind.Group -> ChatHeaderSubtitle(
            when {
                membersCount > 0 && onlineCount > 0 -> "$membersCount 位成员 · $onlineCount 人在线"
                membersCount > 0 -> "$membersCount 位成员"
                else -> "群组"
            }
        )
    }
}

@Composable
internal fun rememberChatHeaderSubtitle(selection: ChatSelection, topicId: Long = 0L): ChatHeaderSubtitle {
    var generation by remember(selection, topicId) { mutableIntStateOf(0) }
    DisposableEffect(selection.account, selection.dialogId) {
        val center = NotificationCenter.getInstance(selection.account.slot)
        val events = intArrayOf(
            NotificationCenter.updateInterfaces,
            NotificationCenter.userInfoDidLoad,
            NotificationCenter.chatInfoDidLoad
        )
        val observer = NotificationCenter.NotificationCenterDelegate { _, _, _ -> generation++ }
        events.forEach { center.addObserver(observer, it) }
        onDispose { events.forEach { center.removeObserver(observer, it) } }
    }
    return remember(selection, topicId, generation) {
        if (!selection.account.isCurrent()) {
            ChatHeaderSubtitle("会话")
        } else {
            val controller = MessagesController.getInstance(selection.account.slot)
            val printing = runCatching {
                controller.getPrintingString(selection.dialogId, topicId, false)?.toString()
            }.getOrNull()
            if (selection.dialogId > 0) {
                val user = controller.getUser(selection.dialogId)
                val status = if (user != null) {
                    runCatching { LocaleController.formatUserStatus(selection.account.slot, user) }.getOrNull()
                } else null
                formatChatHeaderSubtitle(
                    kind = selection.kind,
                    printing = printing,
                    userStatus = status,
                    isBot = user?.bot == true
                )
            } else {
                val chat = controller.getChat(-selection.dialogId)
                val full = chat?.let { controller.getChatFull(it.id) }
                val members = full?.participants_count?.takeIf { it > 0 } ?: chat?.participants_count ?: 0
                val online = full?.online_count ?: 0
                formatChatHeaderSubtitle(
                    kind = selection.kind,
                    printing = printing,
                    membersCount = members,
                    onlineCount = online
                )
            }
        }
    }
}

/** Latest pinned message id from chat_pinned_v2 (kept current by didLoadPinnedMessages / updates). */
internal suspend fun loadNativePinnedMessageId(key: ChatKey, metadata: PermissionMetadata? = null): Int {
    val fallback = readNativePinnedMessageId(key, metadata)
    if (!key.account.isCurrent()) return fallback
    val stored = kotlinx.coroutines.suspendCancellableCoroutine<Int?> { cont ->
        val storage = MessagesStorage.getInstance(key.account.slot)
        storage.storageQueue.postRunnable {
            val result = runCatching {
                val c = storage.database.queryFinalized("SELECT mid FROM chat_pinned_v2 WHERE uid = ? ORDER BY mid DESC LIMIT 1", key.dialogId)
                try { if (c.next()) c.intValue(0) else 0 } finally { c.dispose() }
            }.getOrNull()
            AndroidUtilities.runOnUIThread { if (cont.isActive) cont.resumeWith(Result.success(result)) }
        }
    }
    // chat_pinned_v2 may be empty when pins were never synced locally; fall back to ChatFull then.
    return stored?.takeIf { it > 0 } ?: fallback
}

internal fun readNativePinnedMessageId(key: ChatKey, metadata: PermissionMetadata? = null): Int {
    if (!key.account.isCurrent()) return 0
    val controller = MessagesController.getInstance(key.account.slot)
    return if (key.dialogId > 0) {
        metadata?.userFull?.pinned_msg_id ?: controller.getUserFull(key.dialogId)?.pinned_msg_id ?: 0
    } else {
        controller.getChatFull(-key.dialogId)?.pinned_msg_id ?: 0
    }
}
