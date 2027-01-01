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
    rpcText.contains("PASSWORD_RECOVERY_NA") -> ExCommon.noRecoveryEmailIsSetFor
    rpcText.contains("PASSWORD_EMPTY") -> ExCommon.twoStepVerificationIsnTEnabled
    rpcText.contains("CODE_EMPTY") -> ExSettings.pleaseEnterTheEmailVerificationCode
    rpcText.contains("CODE_INVALID") -> ExCommon.incorrectCodeCheckYourEmailAnd
    rpcText.contains("PASSWORD_RECOVERY_EXPIRED") -> ExCommon.verificationCodeExpiredPleaseRequestA
    waitAskedFor(rpcText) != null -> tooOftenText(waitAskedFor(rpcText)!!)
    else -> ExCommon.recoveryFailed(rpcText)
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
                val res = rpc(TLRPC.TL_auth_requestPasswordRecovery()) as? TLRPC.TL_auth_passwordRecovery ?: error(ExCommon.serverDidnTSpecifyWhereThe)
                pattern = res.email_pattern.orEmpty()
            } catch (c: CancellationException) { throw c }
            catch (e: Exception) { error = rpcErrorText(e)?.let(::describePasswordRecoveryError) ?: failureText(e, ExCommon.verificationCodeWasnTSent) }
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
            catch (e: Exception) { error = rpcErrorText(e)?.let(::describePasswordRecoveryError) ?: failureText(e, ExCommon.couldnTRecoverPassword) }
            finally { busy = false }
        }
    }
    LaunchedEffect(Unit) { requestCode() }
    val sentTo = pattern
    val problem = error
    val leave = askingToLeave(code.isNotEmpty(), onDismiss)
    AlertDialog(
        onDismissRequest = { if (!busy) leave() },
        title = { Text(ExCommon.resetTwoStepVerificationViaEmail) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    sentTo != null -> {
                        Text(ExCommon.codeSentToResettingRemovesYour(sentTo), style = MaterialTheme.typography.bodyMedium)
                        OutlinedTextField(
                            code, { code = it.filter(Char::isLetterOrDigit).take(12); error = null },
                            Modifier.fillMaxWidth().focusRequester(rememberTypingFocus()),
                            label = { Text(ExCommon.emailVerificationCode) }, singleLine = true, shape = RoundedCornerShape(16.dp),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { recover() })
                        )
                        if (problem != null) Text(problem, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        TextButton(::requestCode, enabled = !busy) { Text(ExCommon.resendCode) }
                    }
                    problem != null -> PageNote(problem, onRetry = ::requestCode)
                    else -> PageLoading()
                }
            }
        },
        confirmButton = {
            TextButton(::recover, enabled = !busy && sentTo != null && code.isNotBlank()) {
                Text(if (busy && sentTo != null) ExCommon.resetting else Ex.reset, color = if (busy || sentTo == null || code.isBlank()) Color.Unspecified else MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(leave, enabled = !busy) { Text(Ex.cancel) } }
    )
}
