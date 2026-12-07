package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
    rpcText.startsWith("FLOOD_WAIT_") -> "操作过于频繁，请 ${rpcText.removePrefix("FLOOD_WAIT_").toIntOrNull() ?: 60} 秒后再试。"
    else -> "找回失败（$rpcText）"
}

/**
 * P2-B7: auth.requestPasswordRecovery → email code → auth.recoverPassword.
 * Recovering removes the 2FA password; [onRecovered] receives the auth.Authorization result.
 */
@Composable
internal fun PasswordRecoveryDialog(
    rpc: suspend (TLObject) -> TLObject,
    rpcErrorText: (Throwable) -> String,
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
                val res = rpc(TLRPC.TL_auth_requestPasswordRecovery()) as? TLRPC.TL_auth_passwordRecovery ?: error("EMPTY_RESPONSE")
                pattern = res.email_pattern.orEmpty()
            } catch (c: CancellationException) { throw c }
            catch (e: Exception) { error = describePasswordRecoveryError(rpcErrorText(e)) }
            finally { busy = false }
        }
    }
    LaunchedEffect(Unit) { requestCode() }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        shape = RoundedCornerShape(24.dp),
        title = { Text("通过邮箱重置两步验证") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    pattern == null && busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    pattern != null -> {
                        Text("验证码已发送至 $pattern。重置后两步验证密码将被移除，可稍后重新设置。", style = MaterialTheme.typography.bodySmall)
                        OutlinedTextField(
                            code, { code = it.filter(Char::isLetterOrDigit).take(12) },
                            label = { Text("邮箱验证码") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth()
                        )
                        TextButton(enabled = !busy, onClick = { requestCode() }) { Text("重新发送验证码") }
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && pattern != null && code.isNotBlank(), onClick = {
                busy = true
                error = null
                scope.launch {
                    try {
                        val res = rpc(TLRPC.TL_auth_recoverPassword().apply { this.code = code.trim() })
                        onRecovered(res)
                    } catch (c: CancellationException) { throw c }
                    catch (e: Exception) { error = describePasswordRecoveryError(rpcErrorText(e)) }
                    finally { busy = false }
                }
            }) { Text(Ex.reset) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text(Ex.cancel) } }
    )
}
