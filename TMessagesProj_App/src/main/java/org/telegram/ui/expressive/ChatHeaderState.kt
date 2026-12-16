package org.telegram.ui.expressive

import androidx.compose.runtime.*
import kotlinx.coroutines.delay
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC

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

/** updateInterfaces masks that change the header subtitle: typing, online status, members. */
internal val CHAT_HEADER_UPDATE_MASK: Int
    get() = MessagesController.UPDATE_MASK_USER_PRINT or MessagesController.UPDATE_MASK_STATUS or
        MessagesController.UPDATE_MASK_CHAT or MessagesController.UPDATE_MASK_CHAT_MEMBERS

/** Whether a NotificationCenter event can change the header subtitle of [dialogId]. */
internal fun isChatHeaderEvent(id: Int, args: Array<out Any?>, dialogId: Long): Boolean = when (id) {
    NotificationCenter.updateInterfaces -> isInterfaceUpdate(id, args, CHAT_HEADER_UPDATE_MASK)
    // Secret chats show the peer user's status; its id is not the dialog id, so accept every user load.
    NotificationCenter.userInfoDidLoad -> isSecretDialog(dialogId) || dialogId > 0 && (args.getOrNull(0) as? Long) == dialogId
    NotificationCenter.chatInfoDidLoad -> dialogId < 0 && ((args.getOrNull(0) as? TLRPC.ChatFull)?.id ?: -dialogId) == -dialogId
    else -> false
}

/** Says why nothing new arrives, or null while the app is connected. */
internal fun connectionNote(state: Int): String? = when (state) {
    ConnectionsManager.ConnectionStateWaitingForNetwork -> "等待网络…"
    ConnectionsManager.ConnectionStateConnecting -> "连接中…"
    ConnectionsManager.ConnectionStateConnectingToProxy -> "正在连接代理…"
    ConnectionsManager.ConnectionStateUpdating -> "正在更新…"
    else -> null
}

/** How long the app has to be without a connection before it says so. Most gaps are over sooner. */
private const val CONNECTION_NOTE_DELAY_MS = 800L

/** [connectionNote] for the account in [slot], once it has lasted for a moment. */
@Composable
internal fun rememberConnectionNote(slot: Int): String? {
    val revision = rememberNotificationRevision(slot, NotificationCenter.didUpdateConnectionState)
    val note = remember(slot, revision) { connectionNote(ConnectionsManager.getInstance(slot).connectionState) }
    var shown by remember(slot) { mutableStateOf<String?>(null) }
    LaunchedEffect(slot, note) {
        if (note != null && shown == null) delay(CONNECTION_NOTE_DELAY_MS)
        shown = note
    }
    return shown
}

@Composable
internal fun rememberChatHeaderSubtitle(selection: ChatSelection, topicId: Long = 0L): ChatHeaderSubtitle {
    rememberConnectionNote(selection.account.slot)?.let { return ChatHeaderSubtitle(it) }
    val dialogId = selection.dialogId
    val generation = rememberNotificationRevision(
        selection.account.slot,
        NotificationCenter.updateInterfaces,
        NotificationCenter.userInfoDidLoad,
        NotificationCenter.chatInfoDidLoad
    ) { id, args -> isChatHeaderEvent(id, args, dialogId) }
    return remember(selection, topicId, generation) {
        if (!selection.account.isCurrent()) {
            ChatHeaderSubtitle("会话")
        } else {
            val controller = MessagesController.getInstance(selection.account.slot)
            val printing = runCatching {
                controller.getPrintingString(selection.dialogId, topicId, false)?.toString()
            }.getOrNull()
            if (isSecretDialog(selection.dialogId)) {
                val enc = secretChatOf(selection.account.slot, selection.dialogId)
                val user = enc?.let { controller.getUser(it.user_id) }
                val baseStatus = when (val st = secretChatState(enc)) {
                    SecretChatState.Ready -> user?.let {
                        runCatching { LocaleController.formatUserStatus(selection.account.slot, it) }.getOrNull()
                    }.takeIf { !it.isNullOrBlank() } ?: "端到端加密"
                    SecretChatState.Waiting -> "等待对方完成密钥交换"
                    SecretChatState.Discarded -> "私密聊天已结束"
                    SecretChatState.Missing -> "私密聊天"
                }
                ChatHeaderSubtitle(
                    text = printing?.trim()?.takeIf { it.isNotEmpty() } ?: baseStatus,
                    highlighted = !printing.isNullOrBlank()
                )
            } else if (selection.dialogId > 0) {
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
    if (!key.account.isCurrent() || isSecretDialog(key.dialogId)) return fallback
    val res = kotlinx.coroutines.suspendCancellableCoroutine<Pair<Int?, Int?>> { cont ->
        val storage = MessagesStorage.getInstance(key.account.slot)
        storage.storageQueue.postRunnable {
            val result = runCatching {
                val mid = storage.database.queryFinalized("SELECT mid FROM chat_pinned_v2 WHERE uid = ? ORDER BY mid DESC LIMIT 1", key.dialogId).let { c ->
                    try { if (c.next()) c.intValue(0) else 0 } finally { c.dispose() }
                }
                val cnt = storage.database.queryFinalized("SELECT count FROM chat_pinned_count WHERE uid = ?", key.dialogId).let { c ->
                    try { if (c.next()) c.intValue(0) else null } finally { c.dispose() }
                }
                mid to cnt
            }.getOrDefault(null to null)
            AndroidUtilities.runOnUIThread { if (cont.isActive) cont.resumeWith(Result.success(result)) }
        }
    }
    val (stored, pinCount) = res
    // Once chat_pinned_count records 0 pins (after unpinning the last one), ignore stale ChatFull/UserFull.
    if (pinCount == 0 && (stored ?: 0) <= 0) return 0
    // chat_pinned_v2 may be empty when pins were never synced locally; fall back to ChatFull then.
    return stored?.takeIf { it > 0 } ?: fallback
}

internal fun readNativePinnedMessageId(key: ChatKey, metadata: PermissionMetadata? = null): Int {
    if (!key.account.isCurrent() || isSecretDialog(key.dialogId)) return 0
    val controller = MessagesController.getInstance(key.account.slot)
    return if (key.dialogId > 0) {
        metadata?.userFull?.pinned_msg_id ?: controller.getUserFull(key.dialogId)?.pinned_msg_id ?: 0
    } else {
        controller.getChatFull(-key.dialogId)?.pinned_msg_id ?: 0
    }
}
