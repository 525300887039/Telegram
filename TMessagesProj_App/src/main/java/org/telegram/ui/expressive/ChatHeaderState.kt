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
        PeerKind.Self -> ChatHeaderSubtitle("")
        PeerKind.User -> ChatHeaderSubtitle(
            if (isBot) ExChat.bot else userStatus?.takeIf { it.isNotBlank() } ?: ExSettings.privateChats
        )
        PeerKind.Channel -> ChatHeaderSubtitle(
            if (membersCount > 0) ExChat.subscribers(membersCount) else ExSettings.channel
        )
        PeerKind.Group -> ChatHeaderSubtitle(
            when {
                membersCount > 0 && onlineCount > 0 -> ExChat.membersOnline(membersCount, onlineCount)
                membersCount > 0 -> ExChat.members(membersCount)
                else -> ExSettings.group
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
    ConnectionsManager.ConnectionStateWaitingForNetwork -> ExChat.waitingForNetwork3
    ConnectionsManager.ConnectionStateConnecting -> ExSettings.connecting
    ConnectionsManager.ConnectionStateConnectingToProxy -> ExChat.connectingToProxy
    ConnectionsManager.ConnectionStateUpdating -> ExChat.updating
    else -> null
}

@Composable
internal fun rememberWaitingForNetwork(slot: Int): Boolean {
    val revision = rememberNotificationRevision(slot, NotificationCenter.didUpdateConnectionState)
    return remember(slot, revision) {
        ConnectionsManager.getInstance(slot).connectionState == ConnectionsManager.ConnectionStateWaitingForNetwork
    }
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
            ChatHeaderSubtitle(ExProfile.chat)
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
                    }.takeIf { !it.isNullOrBlank() } ?: ExProfile.endToEndEncrypted
                    SecretChatState.Waiting -> ExProfile.waitingForKeyExchange
                    SecretChatState.Discarded -> ExProfile.secretChatEnded
                    SecretChatState.Missing -> Ex.secretChat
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
