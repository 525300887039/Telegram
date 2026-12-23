package org.telegram.ui.expressive

import android.content.Context
import android.telephony.TelephonyManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.PhoneFormat.PhoneFormat
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account

internal sealed interface ExpressiveAuthStep {
    data object Phone : ExpressiveAuthStep
    data class Code(
        val phoneFormatted: String,
        val phoneCodeHash: String,
        val deliveryHint: String,
        val codeLength: Int,
        /** How many digits the server says the code has: once there are as many, it is sent. 0 if it does not say. */
        val statedLength: Int = 0,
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
): TLObject = sendExpressiveRpc(accountSlot, request, flags)

/** Auth flows use the shared RPC bridge and its error type; only the default flags differ. */
internal typealias AuthRpcException = ExpressiveRpcException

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
    val raw = (error as? AuthRpcException)?.rpcText ?: return failureText(error, "登录请求没有成功")
    return when {
        raw.contains("PHONE_NUMBER_INVALID") -> "手机号格式无效，请检查国家区号与号码。"
        // A code from a letter is refused by another name than one from a text message.
        raw.contains("CODE_INVALID") -> "验证码不正确，请重新输入。"
        raw.contains("CODE_EXPIRED") || raw.contains("EMAIL_VERIFY_EXPIRED") -> "验证码已过期，请重新获取。"
        raw.contains("PASSWORD_HASH_INVALID") -> "两步验证密码错误，请重试。"
        raw.contains("API_ID_PUBLISHED_FLOOD") -> "当前构建使用了公开 APP_ID，请在 local.properties 配置个人 TELEGRAM_API_ID / HASH。"
        waitAskedFor(raw) != null -> tooOftenText(waitAskedFor(raw)!!)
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

/** How many digits the code has, where the server says so. Otherwise 0. */
internal fun statedCodeLength(type: TLRPC.auth_SentCodeType?): Int = when (type) {
    is TLRPC.TL_auth_sentCodeTypeApp, is TLRPC.TL_auth_sentCodeTypeSms, is TLRPC.TL_auth_sentCodeTypeCall, is TLRPC.TL_auth_sentCodeTypeEmailCode,
    is TLRPC.TL_auth_sentCodeTypeFragmentSms, is TLRPC.TL_auth_sentCodeTypeFirebaseSms, is TLRPC.TL_auth_sentCodeTypeMissedCall -> type.length.coerceAtLeast(0)
    else -> 0
}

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
    // Nothing else tells the network layer that this account is in use. After ten seconds it would put the
    // connection to sleep, and then the QR code is no longer renewed and a scan goes unnoticed.
    LifecycleResumeEffect(accountSlot) {
        ConnectionsManager.getInstance(accountSlot).setAppPaused(false, false)
        onPauseOrDispose { ConnectionsManager.getInstance(accountSlot).setAppPaused(true, false) }
    }
    val scope = rememberCoroutineScope()
    var step by remember(accountSlot) { mutableStateOf<ExpressiveAuthStep>(ExpressiveAuthStep.Phone) }
    var phone by rememberSaveable(accountSlot, stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    var codeInput by remember(accountSlot) { mutableStateOf("") }
    /** Counts the codes that were wrong. After each the field is empty and ready for the next one. */
    var wrongCodes by remember(accountSlot) { mutableIntStateOf(0) }
    var passwordInput by remember(accountSlot) { mutableStateOf("") }
    var passwordRecoveryOpen by remember(accountSlot) { mutableStateOf(false) }
    var busy by remember(accountSlot) { mutableStateOf(false) }
    var error by remember(accountSlot) { mutableStateOf<String?>(null) }
    var statusNote by remember(accountSlot) { mutableStateOf<String?>(null) }
    var qrMode by remember(accountSlot) { mutableStateOf(false) }
    var proxyDialogOpen by remember { mutableStateOf(false) }
    var proxyEnabled by remember { mutableStateOf(SharedConfig.isProxyEnabled()) }
    OnBack(enabled = qrMode) { qrMode = false }

    LaunchedEffect(accountSlot) {
        if (phone.text.isNotEmpty()) return@LaunchedEffect
        val code = withContext(Dispatchers.IO) { dialCodeHere() }
        if (phone.text.isEmpty() && code.isNotEmpty()) phone = "$code ".let { TextFieldValue(it, TextRange(it.length)) }
    }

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

    fun requestCode() {
        if (busy) return
        val digits = phone.text.filter(Char::isDigit)
        if (digits.length < MIN_PHONE_DIGITS) {
            error = "请输入完整区号与手机号码。"
            return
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
                                statedLength = statedCodeLength(sent.type),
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
    }

    fun resendCode(current: ExpressiveAuthStep.Code) {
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
                val setup = isEmailSetupRequiredSentCode(sent.type)
                if (setup) error = hint
                step = current.copy(
                    phoneCodeHash = sent.phone_code_hash.orEmpty(),
                    deliveryHint = hint,
                    codeLength = len,
                    statedLength = statedCodeLength(sent.type),
                    viaEmail = isEmailSentCode(sent),
                    alphanumeric = isAlphanumericSentCode(sent.type),
                    emailSetupRequired = setup
                )
                codeInput = ""
                statusNote = if (setup) null else "已重新发送验证码"
            }.onFailure { error = formatAuthError(it) }
            busy = false
        }
    }

    fun signIn(current: ExpressiveAuthStep.Code) {
        if (busy) return
        val code = codeInput.trim()
        if (code.length < minCodeLength(current)) {
            error = "请输入收到的验证码。"
            return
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
                        if (codeRefused(err)) {
                            codeInput = ""
                            wrongCodes++
                        }
                    }
                }
            busy = false
        }
    }

    fun checkPassword(current: ExpressiveAuthStep.Password) {
        if (busy) return
        val pwdText = passwordInput
        if (pwdText.isEmpty()) {
            error = "请输入两步验证密码。"
            return
        }
        busy = true; error = null
        scope.launch {
            runCatching {
                suspend fun submitWith(info: TL_account.Password): TLRPC.TL_auth_authorization {
                    val algo = info.current_algo as? TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow
                        ?: error("不支持的密码加密算法")
                    val srp = withContext(Dispatchers.Default) {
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
    }

    fun signUp(current: ExpressiveAuthStep.SignUp, first: String, last: String) {
        if (busy) return
        if (first.isEmpty()) {
            error = "请输入名字。"
            return
        }
        busy = true; error = null
        scope.launch {
            val req = TLRPC.TL_auth_signUp().apply {
                phone_number = current.phoneFormatted
                phone_code_hash = current.phoneCodeHash
                first_name = first
                last_name = last
            }
            runCatching { sendAuthRpc(accountSlot, req) as TLRPC.TL_auth_authorization }
                .onSuccess { auth ->
                    activateExpressiveAccount(accountSlot, auth, afterSignup = true)
                    onAuthenticated(accountSlot)
                }
                .onFailure { error = formatAuthError(it) }
            busy = false
        }
    }

    fun otherNumber() {
        step = ExpressiveAuthStep.Phone
        error = null
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        // A little above the middle, where the eye looks first. The keyboard takes the lower half.
        Box(Modifier.fillMaxSize().systemBarsPadding().imePadding(), BiasAlignment(0f, -0.3f)) {
            Column(
                Modifier.widthIn(max = 400.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
                Arrangement.spacedBy(12.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when (step) {
                            is ExpressiveAuthStep.Phone -> if (canCancel) "添加账号" else "登录 Telegram"
                            is ExpressiveAuthStep.Code -> "输入验证码"
                            is ExpressiveAuthStep.Password -> "两步验证密码"
                            is ExpressiveAuthStep.SignUp -> "填写你的名字"
                        },
                        Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall
                    )
                    if (canCancel) TextButton(onCancel, enabled = !busy) { Text(Ex.cancel) }
                }
                val news: @Composable () -> Unit = { AuthNews(error, statusNote) }
                when (val current = step) {
                    is ExpressiveAuthStep.Phone -> {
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
                            news()
                        } else PhoneField(phone, busy, news, { phone = it; error = null }, ::requestCode)
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                            TextButton({ qrMode = !qrMode; error = null }, enabled = !busy) { Text(if (qrMode) "用手机号登录" else "扫码登录") }
                            TextButton({ proxyDialogOpen = true }) { Text(if (proxyEnabled) "代理（已启用）" else "代理") }
                        }
                    }
                    is ExpressiveAuthStep.Code -> CodeFields(
                        current, codeInput, wrongCodes, busy, news,
                        onCode = { raw ->
                            if (busy) return@CodeFields
                            val typed = if (current.alphanumeric) raw.take(64) else raw.filter(Char::isDigit).take(8)
                            val complete = !current.alphanumeric && current.statedLength > 0 && typed.length == current.statedLength && typed != codeInput
                            codeInput = typed
                            error = null
                            if (complete) signIn(current)
                        },
                        onSubmit = { signIn(current) }, onResend = { resendCode(current) }, onOtherNumber = ::otherNumber
                    )
                    is ExpressiveAuthStep.Password -> PasswordField(
                        current.passwordInfo, passwordInput, busy, news, { if (!busy) { passwordInput = it; error = null } },
                        onSubmit = { checkPassword(current) }, onBack = ::otherNumber, onForgot = { passwordRecoveryOpen = true }
                    )
                    is ExpressiveAuthStep.SignUp -> NameFields(busy, news) { first, last -> signUp(current, first, last) }
                }
            }
        }
    }

    if (passwordRecoveryOpen) PasswordRecoveryDialog(
        rpc = { req -> sendAuthRpc(accountSlot, req) },
        rpcErrorText = { (it as? AuthRpcException)?.rpcText },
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
    if (proxyDialogOpen) ExpressiveQuickProxyDialog(onDismiss = { proxyDialogOpen = false }) { enabled ->
        proxyEnabled = enabled
        proxyDialogOpen = false
    }
}

/** What went wrong with the last step, or what came of it. */
@Composable
private fun AuthNews(error: String?, note: String?) {
    if (error != null) Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.errorContainer) {
        Text(
            error, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer
        )
    } else if (note != null) Text(note, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun AuthButton(label: String, enabled: Boolean, onClick: () -> Unit) = Button(
    onClick, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = enabled, shape = RoundedCornerShape(16.dp)
) { Text(label) }

/** The number with the code of the country first, as it is dialled from abroad. */
@Composable
private fun PhoneField(phone: TextFieldValue, busy: Boolean, news: @Composable () -> Unit, onChange: (TextFieldValue) -> Unit, onSubmit: () -> Unit) {
    OutlinedTextField(
        phone, { typed ->
            val text = phoneTyped(typed.text)
            // A pasted number can bring what does not belong here. What is left stands in full, and typing goes on after it.
            if (!busy) onChange(if (text == typed.text) typed else TextFieldValue(text, TextRange(text.length)))
        },
        Modifier.fillMaxWidth().focusRequester(rememberTypingFocus()), label = { Text("手机号") }, prefix = { Text("+") }, singleLine = true,
        shape = RoundedCornerShape(16.dp), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onSubmit() })
    )
    news()
    AuthButton(if (busy) "正在发送验证码…" else "获取验证码", enabled = !busy && phone.text.count(Char::isDigit) >= MIN_PHONE_DIGITS, onSubmit)
}

@Composable
private fun CodeFields(
    step: ExpressiveAuthStep.Code, code: String, wrongCodes: Int, busy: Boolean, news: @Composable () -> Unit,
    onCode: (String) -> Unit, onSubmit: () -> Unit, onResend: () -> Unit, onOtherNumber: () -> Unit
) {
    Text("+${step.phoneFormatted} · ${step.deliveryHint}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (!step.emailSetupRequired) OutlinedTextField(
        code, onCode, Modifier.fillMaxWidth().focusRequester(rememberTypingFocus(step.phoneCodeHash, wrongCodes)),
        label = { Text(if (step.alphanumeric) "短信单词或短语" else "${step.codeLength} 位验证码") }, singleLine = true, shape = RoundedCornerShape(16.dp),
        keyboardOptions = KeyboardOptions(keyboardType = if (step.alphanumeric) KeyboardType.Text else KeyboardType.Number, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onSubmit() })
    )
    news()
    if (!step.emailSetupRequired) AuthButton(if (busy) "验证中…" else "登录", enabled = !busy && code.trim().length >= minCodeLength(step), onSubmit)
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        TextButton(onResend, enabled = !busy) { Text("重新发送") }
        TextButton(onOtherNumber, enabled = !busy) { Text("换手机号") }
    }
}

@Composable
private fun PasswordField(
    info: TL_account.Password, password: String, busy: Boolean, news: @Composable () -> Unit,
    onPassword: (String) -> Unit, onSubmit: () -> Unit, onBack: () -> Unit, onForgot: () -> Unit
) {
    var visible by remember { mutableStateOf(false) }
    info.hint?.takeIf { it.isNotBlank() }?.let { Text("提示：$it", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    OutlinedTextField(
        password, onPassword, Modifier.fillMaxWidth().focusRequester(rememberTypingFocus()), label = { Text("密码") }, singleLine = true, shape = RoundedCornerShape(16.dp),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = { TextButton({ visible = !visible }) { Text(if (visible) "隐藏" else "显示", style = MaterialTheme.typography.labelSmall) } },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { onSubmit() })
    )
    news()
    AuthButton(if (busy) "校验中…" else "登录", enabled = !busy && password.isNotEmpty(), onSubmit)
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        TextButton(onBack, enabled = !busy) { Text(Ex.back) }
        if (info.has_recovery) TextButton(onForgot, enabled = !busy) { Text("忘记密码") }
    }
}

@Composable
private fun NameFields(busy: Boolean, news: @Composable () -> Unit, onSubmit: (String, String) -> Unit) {
    var first by rememberSaveable { mutableStateOf("") }
    var last by rememberSaveable { mutableStateOf("") }
    fun submit() = onSubmit(first.trim(), last.trim())
    OutlinedTextField(
        first, { first = it.take(64) }, Modifier.fillMaxWidth().focusRequester(rememberTypingFocus()), label = { Text("名字（必填）") }, singleLine = true, shape = RoundedCornerShape(16.dp),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
    )
    OutlinedTextField(
        last, { last = it.take(64) }, Modifier.fillMaxWidth(), label = { Text("姓氏（可选）") }, singleLine = true, shape = RoundedCornerShape(16.dp),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { submit() })
    )
    news()
    AuthButton(if (busy) "注册中…" else "完成注册并登录", enabled = !busy && first.isNotBlank(), ::submit)
}

private const val MIN_PHONE_DIGITS = 6

/** What was typed or pasted as a number. The "+" stands before the field, and with a pasted one goes what is before it. */
internal fun phoneTyped(raw: String): String = raw.substringAfterLast('+').filter { it.isDigit() || it == ' ' }.trimStart().removePrefix("00").take(20)

/** Whether the server says that this code is of no use. After anything else, such as a lost connection, it can be sent once more. */
internal fun codeRefused(error: Throwable): Boolean =
    (error as? AuthRpcException)?.rpcText.orEmpty().let { "CODE_INVALID" in it || "CODE_EXPIRED" in it || "CODE_EMPTY" in it || "EMAIL_VERIFY_EXPIRED" in it }

private fun minCodeLength(step: ExpressiveAuthStep.Code): Int = if (step.alphanumeric) 1 else minOf(4, step.codeLength)

/** The code of the country whose card is in the phone, or whose the system is, or nothing. */
private fun dialCodeHere(): String {
    val phone = ApplicationLoader.applicationContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    val country = listOf(phone?.simCountryIso, phone?.networkCountryIso, LocaleController.getInstance().systemDefaultLocale?.country).firstOrNull { !it.isNullOrBlank() }
    return country?.let { PhoneFormat.getInstance().callingCodeForCountryCode(it) }.orEmpty()
}


@Composable
private fun ExpressiveQuickProxyDialog(onDismiss: () -> Unit, onApplied: (Boolean) -> Unit) {
    val existing = SharedConfig.currentProxy
    val before = remember {
        listOf(existing?.address?.takeIf { it.isNotBlank() } ?: "127.0.0.1", (existing?.port ?: 7890).toString(), existing?.username.orEmpty(), existing?.password.orEmpty())
    }
    var host by rememberSaveable { mutableStateOf(before[0]) }
    var port by rememberSaveable { mutableStateOf(before[1]) }
    var username by rememberSaveable { mutableStateOf(before[2]) }
    var password by rememberSaveable { mutableStateOf(before[3]) }
    val leave = askingToLeave(listOf(host, port, username, password) != before, onDismiss)

    AlertDialog(
        onDismissRequest = leave,
        title = { Text("代理（SOCKS5）") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(host, { host = it.trim() }, label = { Text("服务器地址") }, singleLine = true, shape = RoundedCornerShape(16.dp))
                OutlinedTextField(
                    port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("端口") }, singleLine = true, shape = RoundedCornerShape(16.dp),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
                OutlinedTextField(username, { username = it }, label = { Text("用户名（可选）") }, singleLine = true, shape = RoundedCornerShape(16.dp))
                OutlinedTextField(
                    password, { password = it }, label = { Text("密码（可选）") }, singleLine = true, shape = RoundedCornerShape(16.dp),
                    visualTransformation = PasswordVisualTransformation()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val p = port.toIntOrNull()?.coerceIn(1, 65535) ?: 7890
                val cleanHost = host.trim()
                if (cleanHost.isNotEmpty()) {
                    val info = SharedConfig.addProxy(newProxyInfo(cleanHost, p, username, password, ""))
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
                    ConnectionsManager.setProxySettings(true, info.settings)
                    onApplied(true)
                }
            }) { Text("启用代理") }
        },
        dismissButton = {
            Row {
                if (SharedConfig.isProxyEnabled()) {
                    TextButton(onClick = {
                        MessagesController.getGlobalMainSettings().edit().putBoolean("proxy_enabled", false).apply()
                        ConnectionsManager.setProxySettings(false, org.telegram.utils.proxy.ProxySettings.EMPTY)
                        onApplied(false)
                    }) { Text("关闭代理") }
                }
                TextButton(onClick = leave) { Text(Ex.cancel) }
            }
        }
    )
}
