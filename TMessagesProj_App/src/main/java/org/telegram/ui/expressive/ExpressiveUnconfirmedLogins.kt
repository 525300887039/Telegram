package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account

/** All the server tells about an unconfirmed login: the device and a rough location. */
internal fun loginSourceText(device: String?, location: String?): String =
    listOf(device, location).filter { !it.isNullOrBlank() }.joinToString("，").ifEmpty { ExSettings.unknownDevice }

/** Tells the server that the login with this hash is the owner's own. */
internal suspend fun confirmLogin(slot: Int, hash: Long) =
    sendLoginAnswer(slot, hash, TL_account.changeAuthorizationSettings().apply { this.hash = hash; confirmed = true })

/** Confirms a pending login or bot, or ends its access when it is not [mine]. */
internal suspend fun answerUnconfirmedLogin(slot: Int, login: UnconfirmedAuthController.UnconfirmedAuth, mine: Boolean) {
    val controller = MessagesController.getInstance(slot)
    when {
        login.bot && mine -> sendLoginAnswer(slot, login.hash, TL_account.confirmBotConnection().apply {
            bot_id = controller.getInputUser(login.hash)
        })
        login.bot -> sendLoginAnswer(slot, login.hash, TL_account.updateConnectedBot().apply {
            deleted = true
            bot = controller.getInputUser(login.hash)
            recipients = TL_account.TL_inputBusinessBotRecipients()
        })
        mine -> confirmLogin(slot, login.hash)
        else -> sendLoginAnswer(slot, login.hash, TL_account.resetAuthorization().apply { hash = login.hash })
    }
}

private suspend fun sendLoginAnswer(slot: Int, hash: Long, request: TLObject) {
    val controller = MessagesController.getInstance(slot)
    try {
        val response = sendTimedExpressiveRpc(slot, request, ExChat.networkTimedOutPleaseTryAgain)
        check(response !is TLRPC.TL_boolFalse) { ExAuth.serverRejectedThisRequestPleaseTry }
        (response as? TLRPC.Updates)?.let { controller.processUpdates(it, false) }
    } catch (e: ExpressiveRpcException) {
        // HASH_INVALID: that login has already ended, so nothing is left to answer.
        if (e.rpcText != "HASH_INVALID") throw e
    }
    controller.unconfirmedAuthController.forget(hash)
}

/**
 * "Somebody logged in" card above the chat list, one login at a time. It stays until the login is confirmed or ended,
 * here or on the devices page, or until the server confirms it on its own after about a week.
 */
@Composable
internal fun UnconfirmedLoginCard(account: DialogAccount) {
    val controller = MessagesController.getInstance(account.slot)
    val pending = controller.unconfirmedAuthController
    val revision = rememberNotificationRevision(account.slot, NotificationCenter.unconfirmedAuthUpdate)
    val logins = remember(pending, revision) { pending.auths.toList() }
    val scope = rememberCoroutineScope()
    var endedSource by remember(account) { mutableStateOf<String?>(null) }

    logins.firstOrNull()?.let { login ->
        var busy by remember(account, login.hash) { mutableStateOf(false) }
        var error by remember(account, login.hash) { mutableStateOf<String?>(null) }
        val source = loginSourceText(login.device, login.location)
        val time = remember(login.date) {
            runCatching { LocaleController.formatDateTime(login.date.toLong(), true) }.getOrDefault("")
        }
        fun answer(mine: Boolean) {
            busy = true
            error = null
            scope.launch {
                try {
                    check(dialogAccountIdentityValid(account)) { ExAuth.accountOrLockStateChangedPlease }
                    answerUnconfirmedLogin(account.slot, login, mine)
                    if (!mine && !login.bot) endedSource = source
                } catch (c: CancellationException) { throw c }
                catch (e: Exception) { error = failureText(e, if (mine) ExAuth.confirmationFailed else ExSettings.terminationFailed) }
                finally { busy = false }
            }
        }
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    (if (login.bot) ExAuth.aBotConnectedToYourAccount else ExAuth.newDeviceLoggedIntoYourAccount) +
                        (if (logins.size > 1) ExAuth.pendingConfirmation(logins.size) else ""),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                val bot = if (login.bot) DialogObject.getDialogTitle(controller.getUser(login.hash)).ifBlank { ExAuth.unknownBot } + "\n" else ""
                Text(
                    bot + source + (if (time.isBlank()) "" else "\n${time}") + ExAuth.wasThisYou,
                    style = MaterialTheme.typography.bodySmall
                )
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold) }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        enabled = !busy,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
                        onClick = { answer(mine = true) }
                    ) { Text(ExSettings.yesItSMe) }
                    Button(
                        enabled = !busy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        onClick = { answer(mine = false) }
                    ) { Text(if (busy) ExSettings.processing else if (login.bot) ExAuth.notMeDisconnect else ExAuth.notMeTerminateLogin) }
                }
            }
        }
    }
    endedSource?.let { source ->
        AlertDialog(
            onDismissRequest = { endedSource = null },
            shape = RoundedCornerShape(24.dp),
            title = { Text(ExAuth.loginTerminated) },
            text = { Text(ExAuth.loginFromHasExpiredNeverShare(source)) },
            confirmButton = { TextButton(onClick = { endedSource = null }) { Text(Ex.gotIt) } }
        )
    }
}
