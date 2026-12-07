package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal sealed interface ExpressiveAuthStep {
    data object Phone : ExpressiveAuthStep
    data class Code(
        val phoneFormatted: String,
        val phoneCodeHash: String,
        val deliveryHint: String,
        val codeLength: Int,
        /** P1-10: TL_auth_sentCodeTypeEmailCode → sign in with TL_emailVerificationCode. */
        val viaEmail: Boolean = false,
        val alphanumeric: Boolean = false,
        val emailSetupRequired: Boolean = false
    ) : ExpressiveAuthStep
    data class Password(
        val phoneFormatted: String,
        val passwordInfo: TL_account.Password
    ) : ExpressiveAuthStep
    data class SignUp(
        val phoneFormatted: String,
        val phoneCodeHash: String
    ) : ExpressiveAuthStep
}

/**
 * P0-7: returns a free account slot, or null when every slot is logged in. Never fall back to the
 * selected account — starting an auth flow there would cleanup() its live authorization key.
 */
internal fun findAvailableAuthSlot(): Int? = pickFreeAuthSlot(UserConfig.MAX_ACCOUNT_COUNT) { UserConfig.getInstance(it).isClientActivated }

internal fun pickFreeAuthSlot(maxSlots: Int, isActivated: (Int) -> Boolean): Int? =
    (0 until maxSlots).firstOrNull { !isActivated(it) }

/** True when the slot already holds a logged-in session that an auth flow must never reset. */
internal fun isAuthSlotOccupied(slot: Int): Boolean =
    UserConfig.isValidAccount(slot) && UserConfig.getInstance(slot).isClientActivated

internal suspend fun sendAuthRpc(
    accountSlot: Int,
    request: TLObject,
    flags: Int = ConnectionsManager.RequestFlagFailOnServerErrors or ConnectionsManager.RequestFlagWithoutLogin
): TLObject = suspendCancellableCoroutine { cont ->
    val manager = ConnectionsManager.getInstance(accountSlot)
    val reqId = manager.sendRequest(request, { response, error ->
        AndroidUtilities.runOnUIThread {
            if (!cont.isActive) return@runOnUIThread
            if (error != null) {
                cont.resumeWithException(AuthRpcException(error.code, error.text.orEmpty()))
            } else if (response == null) {
                cont.resumeWithException(AuthRpcException(-1, "EMPTY_RESPONSE"))
            } else {
                cont.resume(response)
            }
        }
    }, flags)
    cont.invokeOnCancellation { manager.cancelRequest(reqId, true) }
}

internal class AuthRpcException(val code: Int, val rpcText: String) : Exception(rpcText)

/** P1-10: PHONE_/NETWORK_/USER_/FILE_MIGRATE_X → X. */
internal fun parseAuthMigrateDc(rpcText: String): Int? {
    val prefixes = listOf("PHONE_MIGRATE_", "NETWORK_MIGRATE_", "USER_MIGRATE_")
    val prefix = prefixes.firstOrNull { rpcText.startsWith(it) } ?: return null
    return rpcText.removePrefix(prefix).toIntOrNull()?.takeIf { it > 0 }
}

/** Sends an auth request, following up to [maxHops] datacenter migrations. */
internal suspend fun sendAuthRpcWithMigrate(accountSlot: Int, maxHops: Int = 3, build: () -> TLObject): TLObject {
    var hops = 0
    while (true) {
        try {
            return sendAuthRpc(accountSlot, build())
        } catch (rpc: AuthRpcException) {
            val dc = parseAuthMigrateDc(rpc.rpcText)
            if (dc == null || hops >= maxHops) throw rpc
            hops++
            ConnectionsManager.native_moveDatacenter(accountSlot, dc)
        }
    }
}

internal fun formatAuthError(error: Throwable): String {
    val raw = (error as? AuthRpcException)?.rpcText ?: error.message.orEmpty()
    return when {
        raw.contains("PHONE_NUMBER_INVALID") -> "手机号格式无效，请检查国家区号与号码。"
        raw.contains("PHONE_CODE_INVALID") -> "验证码不正确，请重新输入。"
        raw.contains("PHONE_CODE_EXPIRED") -> "验证码已过期，请重新获取。"
        raw.contains("PASSWORD_HASH_INVALID") -> "两步验证密码错误，请重试。"
        raw.contains("API_ID_PUBLISHED_FLOOD") -> "当前构建使用了公开 APP_ID，请在 local.properties 配置个人 TELEGRAM_API_ID / HASH。"
        raw.startsWith("FLOOD_WAIT_") -> {
            val sec = raw.removePrefix("FLOOD_WAIT_").toIntOrNull() ?: 60
            "操作过于频繁，请在 ${sec} 秒后重试。"
        }
        raw.isBlank() -> "网络请求失败，请检查代理或网络连接。"
        else -> "登录请求失败：$raw"
    }
}

private fun describeCodeDelivery(sent: TLRPC.auth_SentCode): Pair<String, Int> = describeSentCodeType(sent.type)

/** P1-10: user-facing hint + code length for every auth.SentCodeType. */
internal fun describeSentCodeType(type: TLRPC.auth_SentCodeType?): Pair<String, Int> = when (val t = type) {
    is TLRPC.TL_auth_sentCodeTypeApp -> "验证码已发送至你另一台已登录的 Telegram 客户端" to t.length.coerceIn(4, 8)
    is TLRPC.TL_auth_sentCodeTypeSms -> "短信验证码已发送至你的手机" to t.length.coerceIn(4, 8)
    is TLRPC.TL_auth_sentCodeTypeCall -> "正在通过语音电话播报验证码" to t.length.coerceIn(4, 8)
    is TLRPC.TL_auth_sentCodeTypeEmailCode -> "验证码已发送至绑定邮箱 ${t.email_pattern.orEmpty()}" to t.length.coerceIn(4, 8)
    is TLRPC.TL_auth_sentCodeTypeFragmentSms -> "验证码已发送至 Fragment 匿名号码，请在 fragment.com 查看" to t.length.coerceIn(4, 8)
    is TLRPC.TL_auth_sentCodeTypeFirebaseSms -> "短信验证码已发送（如未收到，请点击「重新发送」切换通道）" to t.length.coerceIn(4, 8)
    is TLRPC.TL_auth_sentCodeTypeMissedCall -> "你将收到一通未接来电，请输入来电号码的最后 ${t.length} 位" to t.length.coerceIn(1, 8)
    is TLRPC.TL_auth_sentCodeTypeFlashCall -> "服务器选择了闪呼验证，本客户端不支持；请点击「重新发送」改用短信" to 5
    is TLRPC.TL_auth_sentCodeTypeSetUpEmailRequired -> "该账号需要先绑定登录邮箱，请在官方客户端完成邮箱设置后再登录" to 6
    is TLRPC.TL_auth_sentCodeTypeSmsWord, is TLRPC.TL_auth_sentCodeTypeSmsPhrase -> "短信已发送，请输入短信中的单词或短语" to 1
    else -> "请输入收到的登录验证码" to 5
}

internal fun isEmailSentCode(sent: TLRPC.auth_SentCode): Boolean = sent.type is TLRPC.TL_auth_sentCodeTypeEmailCode

internal fun isAlphanumericSentCode(type: TLRPC.auth_SentCodeType?): Boolean =
    type is TLRPC.TL_auth_sentCodeTypeSmsWord || type is TLRPC.TL_auth_sentCodeTypeSmsPhrase

internal fun isEmailSetupRequiredSentCode(type: TLRPC.auth_SentCodeType?): Boolean =
    type is TLRPC.TL_auth_sentCodeTypeSetUpEmailRequired

internal fun activateExpressiveAccount(accountSlot: Int, auth: TLRPC.TL_auth_authorization, afterSignup: Boolean = false) {
    val user = auth.user ?: return
    val controller = MessagesController.getInstance(accountSlot)
    val userConfig = UserConfig.getInstance(accountSlot)
    val storage = MessagesStorage.getInstance(accountSlot)
    val connections = ConnectionsManager.getInstance(accountSlot)

    controller.cleanup()
    connections.setUserId(user.id)
    userConfig.clearConfig()
    controller.cleanup()
    userConfig.syncContacts = true
    userConfig.setCurrentUser(user)
    userConfig.saveConfig(true)
    storage.cleanup(true)
    val users = ArrayList<TLRPC.User>(1).apply { add(user) }
    storage.putUsersAndChats(users, null, true, true)
    controller.putUser(user, false)
    ContactsController.getInstance(accountSlot).checkAppAccount()
    controller.checkPromoInfo(true)
    connections.updateDcSettings()
    controller.loadAppConfig()
    controller.loadWebBrowserConfig()
    controller.checkPeerColors(false)
    if (auth.future_auth_token != null) {
        runCatching { AuthTokensHelper.saveLogInToken(auth) }
    }
    if (afterSignup) {
        controller.putDialogsEndReachedAfterRegistration()
    }
    val previous = UserConfig.selectedAccount
    if (previous != accountSlot && UserConfig.isValidAccount(previous)) {
        runCatching { ConnectionsManager.getInstance(previous).setAppPaused(true, false) }
    }
    UserConfig.selectedAccount = accountSlot
    UserConfig.getInstance(accountSlot).saveConfig(false)
    // P1-10: selectedAccount is persisted in slot 0's config; resume this slot's connection and push.
    UserConfig.getInstance(0).saveConfig(false)
    if (!ApplicationLoader.mainInterfacePaused) connections.setAppPaused(false, false)
    if (SharedConfig.pushString.isNotEmpty()) {
        runCatching { controller.registerForPush(SharedConfig.pushType, SharedConfig.pushString) }
    }
    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.mainUserInfoChanged)
    NotificationCenter.getInstance(accountSlot).postNotificationName(NotificationCenter.mainUserInfoChanged)
    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.activeAccountChanged, accountSlot)
}

@Composable
internal fun ExpressiveAuthScreen(
    accountSlot: Int,
    canCancel: Boolean = false,
    onCancel: () -> Unit = {},
    onAuthenticated: (Int) -> Unit
) {
    if (isAuthSlotOccupied(accountSlot)) {
        // Defensive guard: never cleanup() an activated account's session from the login flow.
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("该账号槽位已登录，无法在此重新登录。", style = MaterialTheme.typography.titleMedium)
                Text(
                    "客户端最多支持 ${UserConfig.MAX_ACCOUNT_COUNT} 个账号；请先退出一个账号后再添加。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(onClick = { if (canCancel) onCancel() else onAuthenticated(accountSlot) }) { Text(Ex.back) }
            }
        }
        return
    }
    val scope = rememberCoroutineScope()
    var step by remember(accountSlot) { mutableStateOf<ExpressiveAuthStep>(ExpressiveAuthStep.Phone) }
    var dialCode by remember(accountSlot) { mutableStateOf("86") }
    var phoneInput by remember(accountSlot) { mutableStateOf("") }
    var codeInput by remember(accountSlot) { mutableStateOf("") }
    var passwordInput by remember(accountSlot) { mutableStateOf("") }
    var passwordVisible by remember(accountSlot) { mutableStateOf(false) }
    var passwordRecoveryOpen by remember(accountSlot) { mutableStateOf(false) }
    var firstNameInput by remember(accountSlot) { mutableStateOf("") }
    var lastNameInput by remember(accountSlot) { mutableStateOf("") }
    var busy by remember(accountSlot) { mutableStateOf(false) }
    var error by remember(accountSlot) { mutableStateOf<String?>(null) }
    var statusNote by remember(accountSlot) { mutableStateOf<String?>(null) }
    var qrMode by remember(accountSlot) { mutableStateOf(false) }
    var proxyDialogOpen by remember { mutableStateOf(false) }
    var proxyEnabled by remember { mutableStateOf(SharedConfig.isProxyEnabled()) }

    val quickDialCodes = remember { listOf("86" to "中国 +86", "1" to "美国 +1", "852" to "香港 +852", "886" to "台湾 +886", "81" to "日本 +81", "44" to "英国 +44") }

    suspend fun requestCodeWithMigrate(rawPhone: String): TLRPC.auth_SentCode {
        val manager = ConnectionsManager.getInstance(accountSlot)
        check(!isAuthSlotOccupied(accountSlot)) { "该账号槽位已登录，已取消以保护现有会话。" }
        manager.cleanup(false)
        fun buildReq() = TLRPC.TL_auth_sendCode().apply {
            api_id = BuildVars.APP_ID
            api_hash = BuildVars.APP_HASH
            phone_number = rawPhone
            settings = TLRPC.TL_codeSettings().apply {
                allow_flashcall = false
                allow_app_hash = false
                allow_missed_call = false
            }
        }
        return sendAuthRpcWithMigrate(accountSlot) { buildReq() } as TLRPC.auth_SentCode
    }

    suspend fun loadPasswordStep(phoneFormatted: String) {
        val pwd = sendAuthRpc(accountSlot, TL_account.getPassword()) as TL_account.Password
        step = ExpressiveAuthStep.Password(phoneFormatted, pwd)
        passwordInput = ""
        error = null
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(
            Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                tonalElevation = 2.dp,
                modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                                Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) {
                                    Icon(ExpressiveIcons.Chat, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(22.dp))
                                }
                            }
                            Column {
                                Text("Telegram Expressive", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                                Text(
                                    if (canCancel) "添加账号（槽位 ${accountSlot + 1}）" else "登录你的账号",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        if (canCancel) {
                            TextButton(onClick = onCancel, enabled = !busy) { Text(Ex.cancel) }
                        }
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (proxyEnabled) "代理状态：已启用" else "代理状态：直连 / 系统 VPN",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(
                            onClick = { proxyDialogOpen = true },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                        ) { Text("配置代理") }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    when (val current = step) {
                        is ExpressiveAuthStep.Phone -> {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(
                                    selected = !qrMode,
                                    onClick = { qrMode = false; error = null },
                                    enabled = !busy,
                                    label = { Text("手机号登录") },
                                    shape = RoundedCornerShape(14.dp)
                                )
                                FilterChip(
                                    selected = qrMode,
                                    onClick = { qrMode = true; error = null },
                                    enabled = !busy,
                                    label = { Text("二维码扫码登录") },
                                    shape = RoundedCornerShape(14.dp)
                                )
                            }
                            if (qrMode) {
                                ExpressiveQrAuthPanel(
                                    accountSlot = accountSlot,
                                    onAuthenticated = onAuthenticated,
                                    onRequire2faPassword = { pwd ->
                                        passwordInput = ""
                                        error = null
                                        step = ExpressiveAuthStep.Password("扫码登录", pwd)
                                    }
                                )
                            } else {
                            Text("输入手机号", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "验证码将优先发送到你其他已登录的 Telegram 客户端。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                quickDialCodes.forEach { (code, label) ->
                                    FilterChip(
                                        selected = dialCode == code,
                                        onClick = { dialCode = code },
                                        label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                                        shape = RoundedCornerShape(14.dp)
                                    )
                                }
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = dialCode,
                                    onValueChange = { dialCode = it.filter(Char::isDigit).take(4) },
                                    label = { Text("区号") },
                                    prefix = { Text("+") },
                                    singleLine = true,
                                    enabled = !busy,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    shape = RoundedCornerShape(18.dp),
                                    modifier = Modifier.width(104.dp)
                                )
                                OutlinedTextField(
                                    value = phoneInput,
                                    onValueChange = { phoneInput = it.filter { ch -> ch.isDigit() || ch == ' ' || ch == '-' }.take(20) },
                                    label = { Text("手机号码") },
                                    singleLine = true,
                                    enabled = !busy,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                                    shape = RoundedCornerShape(18.dp),
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Button(
                                onClick = {
                                    val digits = (dialCode + phoneInput).filter(Char::isDigit)
                                    if (digits.length < 6) {
                                        error = "请输入完整区号与手机号码。"
                                        return@Button
                                    }
                                    busy = true; error = null; statusNote = null
                                    scope.launch {
                                        runCatching { requestCodeWithMigrate(digits) }
                                            .onSuccess { sent ->
                                                if (sent is TLRPC.TL_auth_sentCodeSuccess && sent.authorization is TLRPC.TL_auth_authorization) {
                                                    activateExpressiveAccount(accountSlot, sent.authorization as TLRPC.TL_auth_authorization)
                                                    onAuthenticated(accountSlot)
                                                } else {
                                                    val (hint, len) = describeCodeDelivery(sent)
                                                    codeInput = ""
                                                    if (isEmailSetupRequiredSentCode(sent.type)) {
                                                        error = hint
                                                    } else {
                                                        step = ExpressiveAuthStep.Code(
                                                            phoneFormatted = digits,
                                                            phoneCodeHash = sent.phone_code_hash.orEmpty(),
                                                            deliveryHint = hint,
                                                            codeLength = len,
                                                            viaEmail = isEmailSentCode(sent),
                                                            alphanumeric = isAlphanumericSentCode(sent.type),
                                                            emailSetupRequired = false
                                                        )
                                                    }
                                                }
                                            }
                                            .onFailure { error = formatAuthError(it) }
                                        busy = false
                                    }
                                },
                                enabled = !busy && phoneInput.any(Char::isDigit),
                                shape = RoundedCornerShape(18.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            ) {
                                Text(if (busy) "正在发送验证码…" else "获取验证码")
                            }
                            }
                        }

                        is ExpressiveAuthStep.Code -> {
                            Text("输入验证码", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "+${current.phoneFormatted} · ${current.deliveryHint}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (!current.emailSetupRequired) {
                                OutlinedTextField(
                                    value = codeInput,
                                    onValueChange = { raw ->
                                        codeInput = if (current.alphanumeric) raw.take(64) else raw.filter(Char::isDigit).take(8)
                                    },
                                    label = { Text(if (current.alphanumeric) "短信单词或短语" else "${current.codeLength} 位验证码") },
                                    singleLine = true,
                                    enabled = !busy,
                                    keyboardOptions = KeyboardOptions(keyboardType = if (current.alphanumeric) KeyboardType.Text else KeyboardType.Number),
                                    shape = RoundedCornerShape(18.dp),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { step = ExpressiveAuthStep.Phone; error = null },
                                    enabled = !busy,
                                    shape = RoundedCornerShape(18.dp)
                                ) { Text("换手机号") }
                                TextButton(
                                    onClick = {
                                        busy = true; error = null
                                        scope.launch {
                                            runCatching {
                                                sendAuthRpcWithMigrate(accountSlot) {
                                                    TLRPC.TL_auth_resendCode().apply {
                                                        phone_number = current.phoneFormatted
                                                        phone_code_hash = current.phoneCodeHash
                                                    }
                                                } as TLRPC.auth_SentCode
                                            }.onSuccess { sent ->
                                                val (hint, len) = describeCodeDelivery(sent)
                                                if (isEmailSetupRequiredSentCode(sent.type)) {
                                                    error = hint
                                                }
                                                step = current.copy(
                                                    phoneCodeHash = sent.phone_code_hash.orEmpty(),
                                                    deliveryHint = hint,
                                                    codeLength = len,
                                                    viaEmail = isEmailSentCode(sent),
                                                    alphanumeric = isAlphanumericSentCode(sent.type),
                                                    emailSetupRequired = isEmailSetupRequiredSentCode(sent.type)
                                                )
                                                statusNote = if (isEmailSetupRequiredSentCode(sent.type)) null else "已重新发送验证码"
                                            }.onFailure { error = formatAuthError(it) }
                                            busy = false
                                        }
                                    },
                                    enabled = !busy
                                ) { Text("重新发送") }
                                Spacer(Modifier.weight(1f))
                                val minCodeLen = if (current.alphanumeric) 1 else minOf(4, current.codeLength)
                                if (!current.emailSetupRequired) {
                                    Button(
                                        onClick = {
                                            val code = codeInput.trim()
                                            if (code.length < minCodeLen) {
                                                error = "请输入收到的验证码。"
                                                return@Button
                                            }
                                        busy = true; error = null; statusNote = null
                                        scope.launch {
                                            fun buildSignIn() = TLRPC.TL_auth_signIn().apply {
                                                phone_number = current.phoneFormatted
                                                phone_code_hash = current.phoneCodeHash
                                                if (current.viaEmail) {
                                                    email_verification = TLRPC.TL_emailVerificationCode().apply { this.code = code }
                                                    flags = flags or 2
                                                } else {
                                                    phone_code = code
                                                    flags = flags or 1
                                                }
                                            }
                                            runCatching { sendAuthRpcWithMigrate(accountSlot) { buildSignIn() } }
                                                .onSuccess { res ->
                                                    when (res) {
                                                        is TLRPC.TL_auth_authorization -> {
                                                            activateExpressiveAccount(accountSlot, res)
                                                            onAuthenticated(accountSlot)
                                                        }
                                                        is TLRPC.TL_auth_authorizationSignUpRequired -> {
                                                            step = ExpressiveAuthStep.SignUp(current.phoneFormatted, current.phoneCodeHash)
                                                        }
                                                        else -> error = "收到未知登录响应，请重试。"
                                                    }
                                                }
                                                .onFailure { err ->
                                                    if (err is AuthRpcException && err.rpcText.contains("SESSION_PASSWORD_NEEDED")) {
                                                        runCatching { loadPasswordStep(current.phoneFormatted) }
                                                            .onFailure { error = formatAuthError(it) }
                                                    } else {
                                                        error = formatAuthError(err)
                                                    }
                                                }
                                            busy = false
                                        }
                                    },
                                    enabled = !busy && codeInput.trim().length >= minCodeLen,
                                    shape = RoundedCornerShape(18.dp)
                                ) { Text(if (busy) "验证中…" else "登录") }
                                }
                            }
                        }

                        is ExpressiveAuthStep.Password -> {
                            Text("两步验证密码", style = MaterialTheme.typography.titleMedium)
                            val hint = current.passwordInfo.hint?.takeIf { it.isNotBlank() }
                            Text(
                                if (hint != null) "账号已开启两步验证 · 密码提示：$hint" else "账号已开启两步验证，请输入云端密码。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedTextField(
                                value = passwordInput,
                                onValueChange = { passwordInput = it },
                                label = { Text("两步验证密码") },
                                singleLine = true,
                                enabled = !busy,
                                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    TextButton(onClick = { passwordVisible = !passwordVisible }) {
                                        Text(if (passwordVisible) "隐藏" else "显示", style = MaterialTheme.typography.labelSmall)
                                    }
                                },
                                shape = RoundedCornerShape(18.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                OutlinedButton(
                                    onClick = { step = ExpressiveAuthStep.Phone; error = null },
                                    enabled = !busy,
                                    shape = RoundedCornerShape(18.dp)
                                ) { Text(Ex.back) }
                                Button(
                                    onClick = {
                                        val pwdText = passwordInput
                                        if (pwdText.isEmpty()) {
                                            error = "请输入两步验证密码。"
                                            return@Button
                                        }
                                        busy = true; error = null
                                        scope.launch {
                                            runCatching {
                                                suspend fun submitWith(info: TL_account.Password): TLRPC.TL_auth_authorization {
                                                    val algo = info.current_algo as? TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow
                                                        ?: error("不支持的密码加密算法")
                                                    val srp = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                                                        val x = SRPHelper.getX(AndroidUtilities.getStringBytes(pwdText), algo)
                                                        SRPHelper.startCheck(x, info.srp_id, info.srp_B, algo)
                                                    } ?: throw AuthRpcException(400, "PASSWORD_HASH_INVALID")
                                                    val req = TLRPC.TL_auth_checkPassword().apply { password = srp }
                                                    return sendAuthRpc(accountSlot, req) as TLRPC.TL_auth_authorization
                                                }
                                                try {
                                                    submitWith(current.passwordInfo)
                                                } catch (rpc: AuthRpcException) {
                                                    if (rpc.rpcText == "SRP_ID_INVALID") {
                                                        val fresh = sendAuthRpc(accountSlot, TL_account.getPassword()) as TL_account.Password
                                                        step = current.copy(passwordInfo = fresh)
                                                        submitWith(fresh)
                                                    } else throw rpc
                                                }
                                            }.onSuccess { auth ->
                                                activateExpressiveAccount(accountSlot, auth)
                                                onAuthenticated(accountSlot)
                                            }.onFailure { error = formatAuthError(it) }
                                            busy = false
                                        }
                                    },
                                    enabled = !busy && passwordInput.isNotEmpty(),
                                    shape = RoundedCornerShape(18.dp)
                                ) { Text(if (busy) "校验中…" else "确认登录") }
                            }
                            if (current.passwordInfo.has_recovery) {
                                TextButton(enabled = !busy, onClick = { passwordRecoveryOpen = true }) { Text("忘记密码？通过恢复邮箱重置") }
                            }
                            if (passwordRecoveryOpen) {
                                PasswordRecoveryDialog(
                                    rpc = { req -> sendAuthRpc(accountSlot, req) },
                                    rpcErrorText = { (it as? AuthRpcException)?.rpcText ?: it.message.orEmpty() },
                                    onRecovered = { res ->
                                        passwordRecoveryOpen = false
                                        val auth = res as? TLRPC.TL_auth_authorization
                                        if (auth != null) {
                                            activateExpressiveAccount(accountSlot, auth)
                                            onAuthenticated(accountSlot)
                                        } else {
                                            error = "重置成功，请重新登录。"
                                        }
                                    },
                                    onDismiss = { passwordRecoveryOpen = false }
                                )
                            }
                        }

                        is ExpressiveAuthStep.SignUp -> {
                            Text("完善新账号资料", style = MaterialTheme.typography.titleMedium)
                            OutlinedTextField(
                                value = firstNameInput,
                                onValueChange = { firstNameInput = it.take(64) },
                                label = { Text("名字（必填）") },
                                singleLine = true,
                                enabled = !busy,
                                shape = RoundedCornerShape(18.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = lastNameInput,
                                onValueChange = { lastNameInput = it.take(64) },
                                label = { Text("姓氏（可选）") },
                                singleLine = true,
                                enabled = !busy,
                                shape = RoundedCornerShape(18.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(
                                onClick = {
                                    val first = firstNameInput.trim()
                                    if (first.isEmpty()) {
                                        error = "请输入名字。"
                                        return@Button
                                    }
                                    busy = true; error = null
                                    scope.launch {
                                        val req = TLRPC.TL_auth_signUp().apply {
                                            phone_number = current.phoneFormatted
                                            phone_code_hash = current.phoneCodeHash
                                            first_name = first
                                            last_name = lastNameInput.trim()
                                        }
                                        runCatching { sendAuthRpc(accountSlot, req) as TLRPC.TL_auth_authorization }
                                            .onSuccess { auth ->
                                                activateExpressiveAccount(accountSlot, auth, afterSignup = true)
                                                onAuthenticated(accountSlot)
                                            }
                                            .onFailure { error = formatAuthError(it) }
                                        busy = false
                                    }
                                },
                                enabled = !busy && firstNameInput.isNotBlank(),
                                shape = RoundedCornerShape(18.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            ) { Text(if (busy) "注册中…" else "完成注册并登录") }
                        }
                    }

                    statusNote?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    error?.let {
                        Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.errorContainer) {
                            Text(
                                it,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }
            }
        }
    }

    if (proxyDialogOpen) {
        ExpressiveQuickProxyDialog(
            onDismiss = { proxyDialogOpen = false },
            onApplied = { enabled ->
                proxyEnabled = enabled
                statusNote = if (enabled) "SOCKS5 代理已启用" else "已切回直连模式"
                proxyDialogOpen = false
            }
        )
    }
}

@Composable
private fun ExpressiveQuickProxyDialog(
    onDismiss: () -> Unit,
    onApplied: (Boolean) -> Unit
) {
    val existing = SharedConfig.currentProxy
    var host by remember { mutableStateOf(existing?.address?.takeIf { it.isNotBlank() } ?: "127.0.0.1") }
    var port by remember { mutableStateOf((existing?.port ?: 7890).toString()) }
    var username by remember { mutableStateOf(existing?.username.orEmpty()) }
    var password by remember { mutableStateOf(existing?.password.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("配置登录代理（SOCKS5）") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(host, { host = it.trim() }, label = { Text("服务器地址") }, singleLine = true, shape = RoundedCornerShape(14.dp))
                OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("端口") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), shape = RoundedCornerShape(14.dp))
                OutlinedTextField(username, { username = it }, label = { Text("用户名（可选）") }, singleLine = true, shape = RoundedCornerShape(14.dp))
                OutlinedTextField(password, { password = it }, label = { Text("密码（可选）") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), shape = RoundedCornerShape(14.dp))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val p = port.toIntOrNull()?.coerceIn(1, 65535) ?: 7890
                val cleanHost = host.trim()
                if (cleanHost.isNotEmpty()) {
                    val info = SharedConfig.addProxy(SharedConfig.ProxyInfo(cleanHost, p, username, password, ""))
                    SharedConfig.currentProxy = info
                    SharedConfig.saveProxyList()
                    val prefs = MessagesController.getGlobalMainSettings()
                    prefs.edit()
                        .putBoolean("proxy_enabled", true)
                        .putString("proxy_ip", info.address)
                        .putInt("proxy_port", info.port)
                        .putString("proxy_user", info.username)
                        .putString("proxy_pass", info.password)
                        .putString("proxy_secret", "")
                        .apply()
                    ConnectionsManager.setProxySettings(true, info.address, info.port, info.username, info.password, "")
                    onApplied(true)
                }
            }) { Text("启用代理") }
        },
        dismissButton = {
            Row {
                if (SharedConfig.isProxyEnabled()) {
                    TextButton(onClick = {
                        MessagesController.getGlobalMainSettings().edit().putBoolean("proxy_enabled", false).apply()
                        ConnectionsManager.setProxySettings(false, "", 0, "", "", "")
                        onApplied(false)
                    }) { Text("关闭代理") }
                }
                TextButton(onClick = onDismiss) { Text(Ex.cancel) }
            }
        }
    )
}
