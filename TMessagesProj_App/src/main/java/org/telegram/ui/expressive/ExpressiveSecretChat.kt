package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC

// ---------------------------------------------------------------------------------------------
// P2-B6: secret (end-to-end encrypted) chats
// ---------------------------------------------------------------------------------------------

internal fun isSecretDialog(dialogId: Long): Boolean = DialogObject.isEncryptedDialog(dialogId)

/** Dialog ids the standalone UI can open: users, groups/channels and secret chats. */
internal fun isSupportedDialogId(dialogId: Long): Boolean =
    DialogObject.isUserDialog(dialogId) || DialogObject.isChatDialog(dialogId) || DialogObject.isEncryptedDialog(dialogId)

internal fun secretChatOf(slot: Int, dialogId: Long): TLRPC.EncryptedChat? {
    if (!isSecretDialog(dialogId)) return null
    val controller = MessagesController.getInstance(slot)
    val id = DialogObject.getEncryptedChatId(dialogId)
    return controller.getEncryptedChat(id)
}

internal fun secretChatUser(slot: Int, dialogId: Long): TLRPC.User? =
    secretChatOf(slot, dialogId)?.let { MessagesController.getInstance(slot).getUser(it.user_id) }

internal enum class SecretChatState { Ready, Waiting, Discarded, Missing }

internal fun secretChatState(chat: TLRPC.EncryptedChat?): SecretChatState = when (chat) {
    null -> SecretChatState.Missing
    is TLRPC.TL_encryptedChat -> SecretChatState.Ready
    is TLRPC.TL_encryptedChatDiscarded -> SecretChatState.Discarded
    else -> SecretChatState.Waiting
}

internal fun secretChatRestriction(state: SecretChatState): String? = when (state) {
    SecretChatState.Ready -> null
    SecretChatState.Waiting -> "正在等待对方上线以完成密钥交换…"
    SecretChatState.Discarded -> "此私密聊天已结束，无法继续发送。"
    SecretChatState.Missing -> "私密聊天资料尚未加载。"
}

/** Upper-case hex of the key visualisation hash, in groups of 8 hex chars, 4 groups per line. */
internal fun formatSecretKeyFingerprint(keyHash: ByteArray?): String {
    if (keyHash == null || keyHash.isEmpty()) return ""
    val hex = keyHash.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
    return hex.chunked(8).chunked(4).joinToString("\n") { it.joinToString(" ") }
}

/** Self-destruct timers offered for secret chats (seconds, 0 = off). */
internal val SECRET_TTL_CHOICES = listOf(0, 1, 2, 3, 5, 10, 15, 30, 60, 3600, 86_400, 604_800)

internal fun formatSecretTtl(seconds: Int): String = when {
    seconds <= 0 -> "关闭"
    seconds < 60 -> "${seconds} 秒"
    seconds < 3600 -> "${seconds / 60} 分钟"
    seconds < 86_400 -> "${seconds / 3600} 小时"
    seconds < 604_800 -> "${seconds / 86_400} 天"
    else -> "${seconds / 604_800} 周"
}

internal fun secretChatTitle(slot: Int, dialogId: Long): String =
    "🔒 " + DialogObject.getDialogTitle(secretChatUser(slot, dialogId)).ifBlank { "私密聊天" }

/** Applies a new self-destruct timer and notifies the peer with a service message. */
internal fun applySecretChatTtl(slot: Int, chat: TLRPC.EncryptedChat, seconds: Int) {
    chat.ttl = seconds
    SecretChatHelper.getInstance(slot).sendTTLMessage(chat, null)
    MessagesStorage.getInstance(slot).updateEncryptedChatTTL(chat)
}

/**
 * Starts key negotiation with [userId]; [onCreated] receives the new encrypted dialog id.
 * The helper shows its own progress dialog, so [context] must be the hosting Activity.
 */
@Composable
internal fun rememberSecretChatStarter(slot: Int, onCreated: (Long) -> Unit): (android.content.Context, Long) -> Unit {
    val latest by rememberUpdatedState(onCreated)
    var waiting by remember(slot) { mutableStateOf(false) }
    DisposableEffect(slot, waiting) {
        if (!waiting) return@DisposableEffect onDispose { }
        val center = NotificationCenter.getInstance(slot)
        val observer = NotificationCenter.NotificationCenterDelegate { _, _, args ->
            val chat = args.firstOrNull() as? TLRPC.EncryptedChat ?: return@NotificationCenterDelegate
            waiting = false
            latest(DialogObject.makeEncryptedDialogId(chat.id.toLong()))
        }
        center.addObserver(observer, NotificationCenter.encryptedChatCreated)
        onDispose { center.removeObserver(observer, NotificationCenter.encryptedChatCreated) }
    }
    return remember(slot) {
        { context, userId ->
            val user = MessagesController.getInstance(slot).getUser(userId)
            val activity = AndroidUtilities.findActivity(context)
            if (user != null && activity != null) {
                waiting = true
                runCatching { SecretChatHelper.getInstance(slot).startSecretChat(activity, user) }
                    .onFailure { waiting = false }
            }
        }
    }
}

/** Key fingerprint + self-destruct timer for a secret chat. */
@Composable
internal fun SecretChatInfoDialog(slot: Int, dialogId: Long, onFeedback: (String) -> Unit, onDismiss: () -> Unit) {
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(slot, dialogId) {
        val center = NotificationCenter.getInstance(slot)
        val observer = NotificationCenter.NotificationCenterDelegate { _, _, _ -> revision++ }
        center.addObserver(observer, NotificationCenter.encryptedChatUpdated)
        onDispose { center.removeObserver(observer, NotificationCenter.encryptedChatUpdated) }
    }
    val chat = remember(revision) { secretChatOf(slot, dialogId) }
    val state = secretChatState(chat)
    val user = remember(chat) { chat?.let { MessagesController.getInstance(slot).getUser(it.user_id) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text("私密聊天 · ${DialogObject.getDialogTitle(user).ifBlank { "对方" }}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    when (state) {
                        SecretChatState.Ready -> "端到端加密已建立，消息仅保存在双方设备上。"
                        else -> secretChatRestriction(state).orEmpty()
                    },
                    style = MaterialTheme.typography.bodySmall
                )
                val fingerprint = formatSecretKeyFingerprint(chat?.key_hash)
                if (fingerprint.isNotEmpty()) {
                    Text("加密密钥指纹（与对方设备上显示的一致即表示未被窃听）", style = MaterialTheme.typography.labelMedium)
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Text(fingerprint, Modifier.padding(10.dp), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (state == SecretChatState.Ready && chat != null) {
                    Text("消息自毁计时器：${formatSecretTtl(chat.ttl)}", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        SECRET_TTL_CHOICES.forEach { sec ->
                            FilterChip(
                                selected = chat.ttl == sec,
                                onClick = {
                                    runCatching { applySecretChatTtl(slot, chat, sec) }
                                        .onSuccess { onFeedback("自毁计时器已设为 ${formatSecretTtl(sec)}"); revision++ }
                                        .onFailure { onFeedback(failureText(it, "没有设好")) }
                                },
                                label = { Text(formatSecretTtl(sec)) }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(Ex.close) } }
    )
}
