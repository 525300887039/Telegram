package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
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

private enum class TwoStepDialogMode {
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
    newPwd.isBlank() -> "新密码不能为空。"
    newPwd != confirmPwd -> "两次输入的新密码不一致。"
    hint.trim() == newPwd.trim() -> "密码提示不能与密码本身相同。"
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
        ?: error("不支持的当前 2FA 校验算法。")
    return withContext(Dispatchers.Default) {
        val x = SRPHelper.getX(oldPassword.toByteArray(StandardCharsets.UTF_8), algo)
        SRPHelper.startCheck(x, info.srp_id, info.srp_B, algo)
            ?: error("无法初始化两步验证密钥。")
    }
}

@Composable
internal fun TwoStepPasswordCard(accountSlot: Int) {
    val scope = rememberCoroutineScope()
    var loading by remember(accountSlot) { mutableStateOf(true) }
    var pwdInfo by remember(accountSlot) { mutableStateOf<TL_account.Password?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var modalMode by remember { mutableStateOf<TwoStepDialogMode?>(null) }
    var busy by remember { mutableStateOf(false) }

    var oldPwdInput by remember { mutableStateOf("") }
    var newPwdInput by remember { mutableStateOf("") }
    var confirmPwdInput by remember { mutableStateOf("") }
    var hintInput by remember { mutableStateOf("") }
    var emailInput by remember { mutableStateOf("") }
    var emailCodeInput by remember { mutableStateOf("") }
    var dialogError by remember { mutableStateOf<String?>(null) }
    var recoveryOpen by remember { mutableStateOf(false) }

    fun resetDialogInputs() {
        oldPwdInput = ""
        newPwdInput = ""
        confirmPwdInput = ""
        hintInput = ""
        emailInput = ""
        emailCodeInput = ""
        dialogError = null
    }

    fun reloadInfo() {
        loading = true
        error = null
        scope.launch {
            runCatching {
                sendExpressiveRpc(accountSlot, TL_account.getPassword()) as TL_account.Password
            }.onSuccess { info ->
                pwdInfo = info
            }.onFailure { err ->
                error = formatExpressiveRpcError(err, "加载云端二步验证状态失败")
            }
            loading = false
        }
    }

    LaunchedEffect(accountSlot) {
        reloadInfo()
    }

    SettingsCard("云端两步验证密码（2FA）") {
        val info = pwdInfo
        when {
            loading -> {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text("正在查询云端两步验证状态…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            info == null -> {
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                FilledTonalButton(onClick = { reloadInfo() }, shape = RoundedCornerShape(14.dp)) { Text(Ex.retry) }
            }
            else -> {
                Text(
                    if (info.has_password) {
                        buildString {
                            append("已开启两步验证密码")
                            if (!info.hint.isNullOrBlank()) append("（提示：${info.hint}）")
                            if (!info.email_unconfirmed_pattern.isNullOrBlank()) {
                                append("\n待确认恢复邮箱：${info.email_unconfirmed_pattern}")
                            }
                        }
                    } else {
                        "未开启云端两步验证密码。开启后，在新设备登录需额外验证此密码。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                feedback?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (!info.email_unconfirmed_pattern.isNullOrBlank()) {
                    FilledTonalButton(
                        onClick = { resetDialogInputs(); modalMode = TwoStepDialogMode.ConfirmEmail },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)
                    ) { Text("输入邮箱验证码完成绑定") }
                }
                if (!info.has_password) {
                    Button(
                        onClick = { resetDialogInputs(); modalMode = TwoStepDialogMode.Enable },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)
                    ) { Text("开启两步验证密码") }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { resetDialogInputs(); modalMode = TwoStepDialogMode.Change },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 42.dp)
                        ) { Text("修改密码") }
                        OutlinedButton(
                            onClick = { resetDialogInputs(); modalMode = TwoStepDialogMode.Disable },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 42.dp)
                        ) { Text("关闭密码", color = MaterialTheme.colorScheme.error) }
                    }
                    FilledTonalButton(
                        onClick = { resetDialogInputs(); modalMode = TwoStepDialogMode.Email },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)
                    ) { Text(if (info.has_recovery) "修改恢复邮箱" else "绑定恢复邮箱") }
                    if (info.has_recovery) {
                        TextButton(onClick = { recoveryOpen = true }) { Text("忘记密码？通过恢复邮箱重置") }
                    }
                }
            }
        }
    }

    val activeMode = modalMode
    if (activeMode != null) {
        AlertDialog(
            onDismissRequest = { if (!busy) modalMode = null },
            shape = RoundedCornerShape(24.dp),
            title = {
                Text(
                    when (activeMode) {
                        TwoStepDialogMode.Enable -> "开启两步验证密码"
                        TwoStepDialogMode.Change -> "修改两步验证密码"
                        TwoStepDialogMode.Disable -> "关闭两步验证密码"
                        TwoStepDialogMode.ConfirmEmail -> "确认恢复邮箱"
                        TwoStepDialogMode.Email -> "设置恢复邮箱"
                    },
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (activeMode == TwoStepDialogMode.ConfirmEmail) {
                        Text(
                            "请输入发送至 ${pwdInfo?.email_unconfirmed_pattern.orEmpty()} 的验证码。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = emailCodeInput,
                            onValueChange = { emailCodeInput = it.filter(Char::isDigit).take(8) },
                            label = { Text("邮箱验证码") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        if (activeMode == TwoStepDialogMode.Change || activeMode == TwoStepDialogMode.Disable || activeMode == TwoStepDialogMode.Email) {
                            OutlinedTextField(
                                value = oldPwdInput,
                                onValueChange = { oldPwdInput = it },
                                label = { Text("当前两步验证密码") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        if (activeMode == TwoStepDialogMode.Enable || activeMode == TwoStepDialogMode.Change) {
                            OutlinedTextField(
                                value = newPwdInput,
                                onValueChange = { newPwdInput = it },
                                label = { Text("新密码") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = confirmPwdInput,
                                onValueChange = { confirmPwdInput = it },
                                label = { Text("再次确认新密码") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = hintInput,
                                onValueChange = { hintInput = it.take(64) },
                                label = { Text("密码提示词（可选）") },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                            if (activeMode == TwoStepDialogMode.Enable) {
                                OutlinedTextField(
                                    value = emailInput,
                                    onValueChange = { emailInput = it.trim() },
                                    label = { Text("恢复邮箱（可选，留空跳过）") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        } else if (activeMode == TwoStepDialogMode.Email) {
                            OutlinedTextField(
                                value = emailInput,
                                onValueChange = { emailInput = it.trim() },
                                label = { Text("恢复邮箱") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            Text(
                                "关闭后，新设备仅通过验证码即可登录当前账号，请确认安全性。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    dialogError?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        dialogError = null
                        val info = pwdInfo ?: return@TextButton
                        if (activeMode == TwoStepDialogMode.ConfirmEmail) {
                            if (emailCodeInput.isBlank()) {
                                dialogError = "请输入邮箱验证码。"
                                return@TextButton
                            }
                            busy = true
                            scope.launch {
                                runCatching {
                                    sendExpressiveRpc(accountSlot, TL_account.confirmPasswordEmail().apply { code = emailCodeInput.trim() })
                                }.onSuccess {
                                    feedback = "恢复邮箱已确认，两步验证已生效。"
                                    modalMode = null
                                    reloadInfo()
                                }.onFailure { err ->
                                    dialogError = formatExpressiveRpcError(err, "邮箱验证失败")
                                }
                                busy = false
                            }
                            return@TextButton
                        }

                        if (activeMode == TwoStepDialogMode.Email && !android.util.Patterns.EMAIL_ADDRESS.matcher(emailInput).matches()) {
                            dialogError = "请输入有效的邮箱地址。"
                            return@TextButton
                        }
                        if ((activeMode == TwoStepDialogMode.Change || activeMode == TwoStepDialogMode.Disable || activeMode == TwoStepDialogMode.Email) && oldPwdInput.isEmpty()) {
                            dialogError = "请输入当前两步验证密码。"
                            return@TextButton
                        }
                        if (activeMode == TwoStepDialogMode.Enable || activeMode == TwoStepDialogMode.Change) {
                            validateTwoStepPasswordInput(newPwdInput, confirmPwdInput, hintInput)?.let { msg ->
                                dialogError = msg
                                return@TextButton
                            }
                        }

                        busy = true
                        scope.launch {
                            suspend fun submit(currentInfo: TL_account.Password): TL_account.Password? {
                                check(UserConfig.selectedAccount == accountSlot) { "当前账号已切换，请重试。" }
                                val checkPwd = computeCurrentPasswordCheck(currentInfo, oldPwdInput)
                                val settings = TL_account.passwordInputSettings().apply {
                                    if (activeMode == TwoStepDialogMode.Email) {
                                        flags = 2
                                        email = emailInput.trim()
                                    } else if (activeMode == TwoStepDialogMode.Disable) {
                                        flags = 1
                                        new_algo = TLRPC.TL_passwordKdfAlgoUnknown()
                                        new_password_hash = ByteArray(0)
                                        hint = ""
                                    } else {
                                        val baseAlgo = currentInfo.new_algo
                                            as? TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow
                                            ?: error("当前不支持服务器密码算法。")
                                        val saltedAlgo = buildSaltedKdfAlgo(
                                            baseAlgo,
                                            ByteArray(32).also { Utilities.random.nextBytes(it) }
                                        )
                                        val vBytes = withContext(Dispatchers.Default) {
                                            SRPHelper.getVBytes(newPwdInput.toByteArray(StandardCharsets.UTF_8), saltedAlgo)
                                        } ?: error("生成密码哈希失败。")
                                        flags = 1
                                        new_algo = saltedAlgo
                                        new_password_hash = vBytes
                                        hint = hintInput.trim()
                                        if (emailInput.isNotBlank()) {
                                            flags = flags or 2
                                            email = emailInput.trim()
                                        }
                                    }
                                }
                                val req = TL_account.updatePasswordSettings().apply {
                                    password = checkPwd
                                    new_settings = settings
                                }
                                sendExpressiveRpc(accountSlot, req)
                                return null
                            }

                            var result = runCatching { submit(info) }
                            val firstErr = (result.exceptionOrNull() as? ExpressiveRpcException)?.rpcText.orEmpty()
                            if (firstErr.contains("SRP_ID_INVALID")) {
                                result = runCatching {
                                    val fresh = sendExpressiveRpc(accountSlot, TL_account.getPassword()) as TL_account.Password
                                    pwdInfo = fresh
                                    submit(fresh)
                                }
                            }
                            result.onSuccess {
                                feedback = when (activeMode) {
                                    TwoStepDialogMode.Enable -> "两步验证密码已设置。"
                                    TwoStepDialogMode.Change -> "两步验证密码已修改。"
                                    TwoStepDialogMode.Disable -> "两步验证密码已关闭。"
                                    TwoStepDialogMode.ConfirmEmail -> "恢复邮箱已确认。"
                                    TwoStepDialogMode.Email -> "恢复邮箱已更新。"
                                }
                                modalMode = null
                                reloadInfo()
                            }.onFailure { err ->
                                val raw = (err as? ExpressiveRpcException)?.rpcText.orEmpty()
                                when {
                                    raw.contains("EMAIL_UNCONFIRMED") -> {
                                        modalMode = TwoStepDialogMode.ConfirmEmail
                                        emailCodeInput = ""
                                        dialogError = null
                                        reloadInfo()
                                    }
                                    raw.contains("PASSWORD_HASH_INVALID") -> dialogError = "当前两步验证密码不正确。"
                                    raw.contains("EMAIL_INVALID") -> dialogError = "恢复邮箱格式不正确。"
                                    else -> dialogError = formatExpressiveRpcError(err, "保存两步验证失败")
                                }
                            }
                            busy = false
                        }
                    }
                ) { Text(if (busy) "提交中…" else "确认") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { modalMode = null }) { Text(Ex.cancel) }
            }
        )
    }
    if (recoveryOpen) {
        PasswordRecoveryDialog(
            rpc = { req -> sendExpressiveRpc(accountSlot, req) },
            rpcErrorText = { (it as? ExpressiveRpcException)?.rpcText ?: it.message.orEmpty() },
            onRecovered = {
                recoveryOpen = false
                feedback = "已通过恢复邮箱重置，两步验证密码已移除。"
                reloadInfo()
            },
            onDismiss = { recoveryOpen = false }
        )
    }
}
