package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC

/** P2-B7: maps 2FA recovery RPC errors to user-facing text. */
internal fun describePasswordRecoveryError(rpcText: String): String = when {
    rpcText.contains("PASSWORD_RECOVERY_NA") -> "此账号未设置恢复邮箱，无法通过邮箱找回。"
    rpcText.contains("PASSWORD_EMPTY") -> "此账号未开启两步验证密码。"
    rpcText.contains("CODE_EMPTY") -> "请输入邮箱验证码。"
    rpcText.contains("CODE_INVALID") -> "验证码不正确，请检查邮件后重试。"
    rpcText.contains("PASSWORD_RECOVERY_EXPIRED") -> "验证码已过期，请重新获取。"
    waitAskedFor(rpcText) != null -> tooOftenText(waitAskedFor(rpcText)!!)
    else -> "找回失败（$rpcText）"
}

/**
 * P2-B7: auth.requestPasswordRecovery → email code → auth.recoverPassword.
 * Recovering removes the 2FA password; [onRecovered] receives the auth.Authorization result.
 */
@Composable
internal fun PasswordRecoveryDialog(
    rpc: suspend (TLObject) -> TLObject,
    rpcErrorText: (Throwable) -> String?,
    onRecovered: (TLObject) -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var pattern by remember { mutableStateOf<String?>(null) }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun requestCode() {
        busy = true
        error = null
        scope.launch {
            try {
                val res = rpc(TLRPC.TL_auth_requestPasswordRecovery()) as? TLRPC.TL_auth_passwordRecovery ?: error("服务器没有说明验证码寄到了哪里，请重试。")
                pattern = res.email_pattern.orEmpty()
            } catch (c: CancellationException) { throw c }
            catch (e: Exception) { error = rpcErrorText(e)?.let(::describePasswordRecoveryError) ?: failureText(e, "验证码没有寄出") }
            finally { busy = false }
        }
    }
    fun recover() {
        if (busy || code.isBlank()) return
        busy = true
        error = null
        scope.launch {
            try {
                onRecovered(rpc(TLRPC.TL_auth_recoverPassword().apply { this.code = code.trim() }))
            } catch (c: CancellationException) { throw c }
            catch (e: Exception) { error = rpcErrorText(e)?.let(::describePasswordRecoveryError) ?: failureText(e, "没有找回密码") }
            finally { busy = false }
        }
    }
    LaunchedEffect(Unit) { requestCode() }
    val sentTo = pattern
    val problem = error
    val leave = askingToLeave(code.isNotEmpty(), onDismiss)
    AlertDialog(
        onDismissRequest = { if (!busy) leave() },
        title = { Text("通过邮箱重置两步验证") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    sentTo != null -> {
                        Text("验证码已发送至 $sentTo。重置后两步验证密码将被移除，可稍后重新设置。", style = MaterialTheme.typography.bodyMedium)
                        OutlinedTextField(
                            code, { code = it.filter(Char::isLetterOrDigit).take(12); error = null },
                            Modifier.fillMaxWidth().focusRequester(rememberTypingFocus()),
                            label = { Text("邮箱验证码") }, singleLine = true, shape = RoundedCornerShape(16.dp),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { recover() })
                        )
                        if (problem != null) Text(problem, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        TextButton(::requestCode, enabled = !busy) { Text("重新发送验证码") }
                    }
                    problem != null -> PageNote(problem, onRetry = ::requestCode)
                    else -> PageLoading()
                }
            }
        },
        confirmButton = {
            TextButton(::recover, enabled = !busy && sentTo != null && code.isNotBlank()) {
                Text(if (busy && sentTo != null) "重置中…" else Ex.reset, color = if (busy || sentTo == null || code.isBlank()) Color.Unspecified else MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(leave, enabled = !busy) { Text(Ex.cancel) } }
    )
}
