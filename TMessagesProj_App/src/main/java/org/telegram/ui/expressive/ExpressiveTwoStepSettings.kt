package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.SRPHelper
import org.telegram.messenger.UserConfig
import org.telegram.messenger.Utilities
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account
import java.nio.charset.StandardCharsets

internal enum class TwoStepDialogMode {
    Enable,
    Change,
    Disable,
    ConfirmEmail,
    /** P2-B7: add or change the recovery email of an existing password. */
    Email
}

internal fun validateTwoStepPasswordInput(
    newPwd: String,
    confirmPwd: String,
    hint: String
): String? = when {
    newPwd.isBlank() -> ExSettings.newPasswordCannotBeEmpty
    newPwd != confirmPwd -> ExSettings.newPasswordsDonTMatch
    hint.trim() == newPwd.trim() -> ExSettings.passwordHintCannotBeTheSame
    else -> null
}

internal fun buildSaltedKdfAlgo(
    base: TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow,
    extraRandom32: ByteArray
): TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow {
    val existing = base.salt1 ?: ByteArray(0)
    val mergedSalt1 = ByteArray(existing.size + extraRandom32.size)
    System.arraycopy(existing, 0, mergedSalt1, 0, existing.size)
    System.arraycopy(extraRandom32, 0, mergedSalt1, existing.size, extraRandom32.size)
    return TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow().apply {
        salt1 = mergedSalt1
        salt2 = (base.salt2 ?: ByteArray(0)).copyOf()
        g = base.g
        p = (base.p ?: ByteArray(0)).copyOf()
    }
}

private suspend fun computeCurrentPasswordCheck(
    info: TL_account.Password,
    oldPassword: String
): TLRPC.InputCheckPasswordSRP {
    if (!info.has_password) return TLRPC.TL_inputCheckPasswordEmpty()
    val algo = info.current_algo as? TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow
        ?: error(ExSettings.unsupportedCurrent2faVerificationAlgorithm)
    return withContext(Dispatchers.Default) {
        val x = SRPHelper.getX(oldPassword.toByteArray(StandardCharsets.UTF_8), algo)
        SRPHelper.startCheck(x, info.srp_id, info.srp_B, algo)
            ?: error(ExSettings.couldnTInitializeTwoStepVerification)
    }
}

private val TWO_STEP: String get() = ExSettings.twoStepVerificationPassword

/** The password that a login on a new device asks for. */
@Composable
internal fun TwoStepPasswordLines(accountSlot: Int, note: MutableState<ActionNote?>) {
    val scope = rememberCoroutineScope()
    var info by remember(accountSlot) { mutableStateOf<TL_account.Password?>(null) }
    var failure by remember(accountSlot) { mutableStateOf<String?>(null) }
    var mode by remember(accountSlot) { mutableStateOf<TwoStepDialogMode?>(null) }
    var recovering by remember(accountSlot) { mutableStateOf(false) }
    fun load() {
        failure = null
        scope.launch {
            runCatching { sendExpressiveRpc(accountSlot, TL_account.getPassword()) as TL_account.Password }
                .onSuccess { info = it }.onFailure { failure = failureText(it, ExSettings.failedToLoadTwoStepVerification) }
        }
    }
    LaunchedEffect(accountSlot) { load() }
    fun changed(news: String?) {
        mode = null
        recovering = false
        info = null
        note.value = news?.let { ActionNote(it) }
        load()
    }

    val known = info
    val problem = failure
    when {
        problem != null -> SettingsLine(TWO_STEP, about = problem, end = { TextButton(::load) { Text(Ex.retry) } })
        known == null -> SettingsLine(TWO_STEP, end = { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) })
        else -> {
            SwitchLine(TWO_STEP, known.has_password, about = known.hint?.takeIf { known.has_password && it.isNotBlank() }?.let { ExSettings.hint(it) }.orEmpty()) {
                mode = if (it) TwoStepDialogMode.Enable else TwoStepDialogMode.Disable
            }
            if (!known.email_unconfirmed_pattern.isNullOrBlank()) SettingsLine(ExSettings.enterEmailCodeToFinishBinding, about = known.email_unconfirmed_pattern) { mode = TwoStepDialogMode.ConfirmEmail }
            if (known.has_password) {
                SettingsLine(ExSettings.changeTwoStepPassword) { mode = TwoStepDialogMode.Change }
                SettingsLine(if (known.has_recovery) ExSettings.changeRecoveryEmail else ExSettings.bindRecoveryEmail) { mode = TwoStepDialogMode.Email }
                if (known.has_recovery) SettingsLine(ExSettings.forgotTwoStepPassword, about = ExSettings.resetViaRecoveryEmail) { recovering = true }
            }
        }
    }
    val asked = mode
    if (asked != null && known != null) TwoStepDialog(
        accountSlot, asked, known,
        // The rest of it goes on with the code from the letter. How the address looks comes with the new state.
        onUnconfirmed = { mode = TwoStepDialogMode.ConfirmEmail; load() },
        onDone = ::changed, onDismiss = { mode = null }
    )
    if (recovering) PasswordRecoveryDialog(
        rpc = { req -> sendExpressiveRpc(accountSlot, req) },
        rpcErrorText = { (it as? ExpressiveRpcException)?.rpcText },
        onRecovered = { changed(null) },
        onDismiss = { recovering = false }
    )
}

/** What was typed about the password of an account. */
internal class TwoStepInput(val old: String = "", val new: String = "", val again: String = "", val hint: String = "", val email: String = "", val code: String = "")

/** What is still missing or wrong before the server can be asked. */
internal fun twoStepProblem(mode: TwoStepDialogMode, typed: TwoStepInput): String? = when {
    mode == TwoStepDialogMode.ConfirmEmail -> if (typed.code.isEmpty()) ExSettings.pleaseEnterTheEmailVerificationCode else null
    mode != TwoStepDialogMode.Enable && typed.old.isEmpty() -> ExSettings.enterYourCurrentTwoStepVerification
    mode == TwoStepDialogMode.Enable || mode == TwoStepDialogMode.Change -> validateTwoStepPasswordInput(typed.new, typed.again, typed.hint)
    mode == TwoStepDialogMode.Email && !EMAIL.matches(typed.email) -> ExSettings.enterAValidEmailAddress
    else -> null
}

private val EMAIL = Regex("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")

private suspend fun changeTwoStep(accountSlot: Int, mode: TwoStepDialogMode, info: TL_account.Password, typed: TwoStepInput) {
    check(UserConfig.selectedAccount == accountSlot) { ExSettings.activeAccountSwitchedPleaseTryAgain }
    val settings = TL_account.passwordInputSettings().apply {
        when (mode) {
            TwoStepDialogMode.Email -> {
                flags = 2
                email = typed.email
            }
            TwoStepDialogMode.Disable -> {
                flags = 1
                new_algo = TLRPC.TL_passwordKdfAlgoUnknown()
                new_password_hash = ByteArray(0)
                hint = ""
            }
            else -> {
                val algo = buildSaltedKdfAlgo(
                    info.new_algo as? TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow ?: error(ExSettings.unsupportedServerPasswordAlgorithm),
                    ByteArray(32).also { Utilities.random.nextBytes(it) }
                )
                flags = 1
                new_algo = algo
                new_password_hash = withContext(Dispatchers.Default) { SRPHelper.getVBytes(typed.new.toByteArray(StandardCharsets.UTF_8), algo) } ?: error(ExSettings.failedToComputePasswordHash)
                hint = typed.hint.trim()
                if (typed.email.isNotEmpty()) {
                    flags = flags or 2
                    email = typed.email
                }
            }
        }
    }
    val proof = computeCurrentPasswordCheck(info, typed.old)
    sendExpressiveRpc(accountSlot, TL_account.updatePasswordSettings().apply {
        password = proof
        new_settings = settings
    })
}

@Composable
private fun TwoStepDialog(
    accountSlot: Int, mode: TwoStepDialogMode, info: TL_account.Password,
    onUnconfirmed: () -> Unit, onDone: (String?) -> Unit, onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var busy by remember(mode) { mutableStateOf(false) }
    var error by remember(mode) { mutableStateOf<String?>(null) }
    var old by remember(mode) { mutableStateOf("") }
    var new by remember(mode) { mutableStateOf("") }
    var again by remember(mode) { mutableStateOf("") }
    var hint by remember(mode) { mutableStateOf("") }
    var email by remember(mode) { mutableStateOf("") }
    var code by remember(mode) { mutableStateOf("") }

    fun submit() {
        if (busy) return
        val typed = TwoStepInput(old, new, again, hint, email, code)
        error = twoStepProblem(mode, typed)
        if (error != null) return
        busy = true
        scope.launch {
            val result = runCatching {
                if (mode == TwoStepDialogMode.ConfirmEmail) sendExpressiveRpc(accountSlot, TL_account.confirmPasswordEmail().apply { this.code = typed.code })
                else try {
                    changeTwoStep(accountSlot, mode, info, typed)
                } catch (outdated: ExpressiveRpcException) {
                    if (!outdated.rpcText.contains("SRP_ID_INVALID")) throw outdated
                    changeTwoStep(accountSlot, mode, sendExpressiveRpc(accountSlot, TL_account.getPassword()) as TL_account.Password, typed)
                }
            }
            busy = false
            result.onSuccess {
                onDone(when (mode) {
                    TwoStepDialogMode.Change -> ExSettings.twoStepVerificationPasswordUpdated
                    TwoStepDialogMode.ConfirmEmail -> ExSettings.recoveryEmailConfirmed
                    TwoStepDialogMode.Email -> ExSettings.recoveryEmailUpdated
                    TwoStepDialogMode.Enable, TwoStepDialogMode.Disable -> null
                })
            }.onFailure { failure ->
                val raw = (failure as? ExpressiveRpcException)?.rpcText.orEmpty()
                when {
                    raw.contains("EMAIL_UNCONFIRMED") -> onUnconfirmed()
                    raw.contains("PASSWORD_HASH_INVALID") -> error = ExSettings.incorrectCurrentTwoStepPassword
                    raw.contains("EMAIL_INVALID") -> error = ExSettings.invalidRecoveryEmailFormat
                    else -> error = failureText(failure, if (mode == TwoStepDialogMode.ConfirmEmail) ExSettings.emailVerificationFailed else ExSettings.couldnTSaveTwoStepVerification)
                }
            }
        }
    }

    val leave = askingToLeave(old.isNotEmpty() || new.isNotEmpty() || hint.isNotEmpty() || email.isNotEmpty() || code.isNotEmpty(), onDismiss)
    AlertDialog(
        onDismissRequest = { if (!busy) leave() },
        title = {
            Text(when (mode) {
                TwoStepDialogMode.Enable -> ExSettings.enableTwoStepVerification
                TwoStepDialogMode.Change -> ExSettings.changeTwoStepPassword
                TwoStepDialogMode.Disable -> ExSettings.turnOffTwoStepVerification
                TwoStepDialogMode.ConfirmEmail -> ExSettings.confirmRecoveryEmail
                TwoStepDialogMode.Email -> ExSettings.setRecoveryEmail
            })
        },
        text = {
            val first = Modifier.focusRequester(rememberTypingFocus(mode))
            @Composable
            fun plain(
                value: String, label: String, modifier: Modifier = Modifier, type: KeyboardType = KeyboardType.Text, last: Boolean = false, onChange: (String) -> Unit
            ) = OutlinedTextField(
                value, onChange, modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true, shape = RoundedCornerShape(16.dp),
                keyboardOptions = KeyboardOptions(keyboardType = type, imeAction = if (last) ImeAction.Done else ImeAction.Next),
                keyboardActions = KeyboardActions(onDone = { submit() })
            )
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (mode) {
                    TwoStepDialogMode.ConfirmEmail ->
                        plain(code, ExSettings.codeSentTo(info.email_unconfirmed_pattern.orEmpty()), first, KeyboardType.Number, last = true) { code = it.filter(Char::isDigit).take(8) }
                    TwoStepDialogMode.Enable -> Unit
                    TwoStepDialogMode.Disable -> {
                        Text(ExSettings.whenOffNewDevicesCanLog, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                        SecretField(old, { old = it }, ExSettings.currentTwoStepPassword, first, onDone = ::submit)
                    }
                    else -> SecretField(old, { old = it }, ExSettings.currentTwoStepPassword, first)
                }
                if (mode == TwoStepDialogMode.Enable || mode == TwoStepDialogMode.Change) {
                    SecretField(new, { new = it }, ExSettings.newPassword, if (mode == TwoStepDialogMode.Enable) first else Modifier)
                    SecretField(again, { again = it }, ExSettings.reEnterNewPassword)
                    plain(hint, ExSettings.passwordHintOptional, last = mode == TwoStepDialogMode.Change) { hint = it.take(64) }
                }
                if (mode == TwoStepDialogMode.Enable || mode == TwoStepDialogMode.Email) {
                    plain(email, if (mode == TwoStepDialogMode.Enable) ExSettings.recoveryEmailOptional else ExSettings.recoveryEmail, type = KeyboardType.Email, last = true) { email = it.trim() }
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            val off = mode == TwoStepDialogMode.Disable
            TextButton(
                ::submit, enabled = !busy,
                colors = if (off) ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error) else ButtonDefaults.textButtonColors()
            ) {
                Text(when {
                    busy -> ExSettings.submitting
                    mode == TwoStepDialogMode.Enable -> ExSettings.enable
                    off -> ExSettings.turnOffTwoStepVerification
                    mode == TwoStepDialogMode.ConfirmEmail -> ExSettings.confirmEmail
                    else -> Ex.save
                })
            }
        },
        dismissButton = { TextButton(leave, enabled = !busy) { Text(Ex.cancel) } }
    )
}
