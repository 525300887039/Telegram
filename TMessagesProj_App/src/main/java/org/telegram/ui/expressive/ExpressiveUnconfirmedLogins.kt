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
    listOf(device, location).filter { !it.isNullOrBlank() }.joinToString("，").ifEmpty { "未知设备" }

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
        val response = sendTimedExpressiveRpc(slot, request, "网络超时，请稍后重试。")
        check(response !is TLRPC.TL_boolFalse) { "服务器没有接受这次操作，请稍后重试。" }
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
                    check(dialogAccountIdentityValid(account)) { "账号或锁定状态已变化，请重试。" }
                    answerUnconfirmedLogin(account.slot, login, mine)
                    if (!mine && !login.bot) endedSource = source
                } catch (c: CancellationException) { throw c }
                catch (e: Exception) { error = formatExpressiveRpcError(e, if (mine) "确认失败" else "终止失败") }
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
                    (if (login.bot) "有机器人连接了你的账号" else "有新设备登录了你的账号") +
                        (if (logins.size > 1) "（共 ${logins.size} 条待确认）" else ""),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                val bot = if (login.bot) DialogObject.getDialogTitle(controller.getUser(login.hash)).ifBlank { "未知机器人" } + "\n" else ""
                Text(
                    bot + source + (if (time.isBlank()) "" else "\n$time") + "\n是你本人操作的吗？",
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
                    ) { Text("是我本人") }
                    Button(
                        enabled = !busy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        onClick = { answer(mine = false) }
                    ) { Text(if (busy) "处理中…" else if (login.bot) "不是我，断开" else "不是我，终止登录") }
                }
            }
        }
    }
    endedSource?.let { source ->
        AlertDialog(
            onDismissRequest = { endedSource = null },
            shape = RoundedCornerShape(24.dp),
            title = { Text("已终止该登录") },
            text = { Text("来自 $source 的登录已失效。\n\n登录验证码不要告诉任何人，也不要扫描别人发来的登录二维码，否则账号可能被盗。") },
            confirmButton = { TextButton(onClick = { endedSource = null }) { Text(Ex.gotIt) } }
        )
    }
}
