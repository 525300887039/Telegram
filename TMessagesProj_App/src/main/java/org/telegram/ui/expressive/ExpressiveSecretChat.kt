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
    SecretChatState.Waiting -> ExChat.waitingForTheOtherUserTo
    SecretChatState.Discarded -> ExChat.thisSecretChatHasEndedAnd
    SecretChatState.Missing -> ExChat.secretChatInfoIsNotLoaded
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
    seconds <= 0 -> Ex.close
    seconds < 60 -> ExCommon.s(seconds)
    seconds < 3600 -> ExSettings.min(seconds / 60)
    seconds < 86_400 -> ExSettings.hr(seconds / 3600)
    seconds < 604_800 -> ExSettings.days(seconds / 86_400)
    else -> ExChat.wk(seconds / 604_800)
}

internal fun secretChatTitle(slot: Int, dialogId: Long): String =
    "🔒 " + DialogObject.getDialogTitle(secretChatUser(slot, dialogId)).ifBlank { Ex.secretChat }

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
        title = { Text(ExChat.secretChat(DialogObject.getDialogTitle(user).ifBlank { ExChat.otherParty })) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    when (state) {
                        SecretChatState.Ready -> ExChat.endToEndEncryptionEstablishedMessages
                        else -> secretChatRestriction(state).orEmpty()
                    },
                    style = MaterialTheme.typography.bodySmall
                )
                val fingerprint = formatSecretKeyFingerprint(chat?.key_hash)
                if (fingerprint.isNotEmpty()) {
                    Text(ExChat.encryptionKeyFingerprintIfItMatches, style = MaterialTheme.typography.labelMedium)
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Text(fingerprint, Modifier.padding(10.dp), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (state == SecretChatState.Ready && chat != null) {
                    Text(ExChat.selfDestructTimer(formatSecretTtl(chat.ttl)), style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        SECRET_TTL_CHOICES.forEach { sec ->
                            FilterChip(
                                selected = chat.ttl == sec,
                                onClick = {
                                    runCatching { applySecretChatTtl(slot, chat, sec) }
                                        .onSuccess { onFeedback(ExChat.selfDestructTimerSetTo(formatSecretTtl(sec))); revision++ }
                                        .onFailure { onFeedback(failureText(it, ExChat.couldnTSave)) }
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
