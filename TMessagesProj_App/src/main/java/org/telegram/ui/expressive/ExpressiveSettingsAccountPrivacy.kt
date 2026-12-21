package org.telegram.ui.expressive

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account
import java.nio.charset.StandardCharsets

@Composable
internal fun ExpressiveNotificationsSettingsScreen(accountSlot: Int) {
    val context = LocalContext.current
    val notifRequester = LocalNotificationPermissionRequester.current
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var resetting by remember { mutableStateOf(false) }
    var confirmResetOpen by remember { mutableStateOf(false) }
    var statusMessage by remember(accountSlot) { mutableStateOf<String?>(null) }
    var backgroundError by remember(accountSlot) { mutableStateOf<String?>(null) }
    var contactJoinedError by remember(accountSlot) { mutableStateOf<String?>(null) }

    val nc = remember(accountSlot, revision) { NotificationsController.getInstance(accountSlot) }
    val prefs = remember(accountSlot, revision) { MessagesController.getNotificationsSettings(accountSlot) }
    val globalNotifyPrefs = remember(revision) { MessagesController.getGlobalNotificationsSettings() }

    // P1-9: re-read system permission / battery state whenever the user returns from system settings.
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, accountSlot) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) revision++
        }
        val center = NotificationCenter.getInstance(accountSlot)
        val delegate = NotificationCenter.NotificationCenterDelegate { _, _, _ -> revision++ }
        lifecycleOwner.lifecycle.addObserver(observer)
        center.addObserver(delegate, NotificationCenter.notificationsSettingsUpdated)
        center.addObserver(delegate, NotificationCenter.didUpdateConnectionState)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            center.removeObserver(delegate, NotificationCenter.notificationsSettingsUpdated)
            center.removeObserver(delegate, NotificationCenter.didUpdateConnectionState)
        }
    }
    val notificationsAllowed = remember(revision) { hasPostNotificationsPermission(context) }
    val fullScreenIntentAllowed = remember(revision) {
        if (Build.VERSION.SDK_INT < 34) true
        else runCatching {
            context.getSystemService(android.app.NotificationManager::class.java)?.canUseFullScreenIntent() ?: true
        }.getOrDefault(true)
    }
    val pushProvider = remember(revision) {
        runCatching { ApplicationLoader.getPushProvider() }.getOrNull()
    }
    val pushProviderAvailable = remember(revision) {
        pushProvider?.let { runCatching { it.hasServices() }.getOrDefault(false) } ?: false
    }
    val pushProviderName = remember(revision) {
        pushProvider?.let { runCatching { it.getLogTitle() }.getOrDefault("系统推送") } ?: "系统推送"
    }
    val pushTokenPresent = remember(revision) {
        !SharedConfig.pushString.isNullOrBlank() && pushProvider?.getPushType() == SharedConfig.pushType
    }
    val pushRegistered = remember(accountSlot, revision) { UserConfig.getInstance(accountSlot).isRegisteredForPush }
    val registeringForPush = remember(accountSlot, revision) { MessagesController.getInstance(accountSlot).registeringForPush }
    val pushConnectionEnabled = remember(accountSlot, revision) {
        runCatching { ConnectionsManager.getInstance(accountSlot).isPushConnectionEnabled() }.getOrDefault(false)
    }
    val backgroundRestricted = remember(revision) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) false
        else runCatching {
            context.getSystemService(android.app.ActivityManager::class.java)?.isBackgroundRestricted ?: false
        }.getOrDefault(false)
    }
    val keepAliveOn = remember(accountSlot, revision) { ApplicationLoader.isPushServiceEnabled() }
    fun changeBackgroundSetting(key: String, enabled: Boolean) {
        val before = globalNotifyPrefs.all[key] as? Boolean
        val saved = globalNotifyPrefs.edit().putBoolean(key, enabled).commit()
        if (!saved) {
            val restore = globalNotifyPrefs.edit()
            if (before == null) restore.remove(key) else restore.putBoolean(key, before)
            restore.apply()
        }
        backgroundError = when {
            !saved -> "后台设置保存失败，请重试。"
            runCatching {
                if (key == "pushService") ApplicationLoader.startPushService() else ConnectionsManager.refreshPushConnections()
            }.isFailure -> "配置已保存，当前未能应用。请重启应用后核对。"
            else -> null
        }
        revision++
    }
    val ignoringBatteryOptimizations = remember(revision) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) true
        else runCatching {
            val pm = context.getSystemService(PowerManager::class.java)
            pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
        }.getOrDefault(true)
    }

    val privateOn = remember(accountSlot, revision) { nc.isGlobalNotificationsEnabled(NotificationsController.TYPE_PRIVATE) }
    val groupOn = remember(accountSlot, revision) { nc.isGlobalNotificationsEnabled(NotificationsController.TYPE_GROUP) }
    val channelOn = remember(accountSlot, revision) { nc.isGlobalNotificationsEnabled(NotificationsController.TYPE_CHANNEL) }
    val reactionsOn = remember(accountSlot, revision) {
        prefs.getBoolean("EnableReactionsMessages", true) || prefs.getBoolean("EnableReactionsStories", true)
    }

    val inAppSound = remember(accountSlot, revision) { prefs.getBoolean("EnableInAppSounds", true) }
    val inAppVibrate = remember(accountSlot, revision) { prefs.getBoolean("EnableInAppVibrate", true) }
    val inAppPopup = remember(accountSlot, revision) { prefs.getBoolean("EnableInAppPopup", true) }
    val inChatSound = remember(accountSlot, revision) { prefs.getBoolean("EnableInChatSound", true) }
    val badgeNumber = remember(accountSlot, revision) { nc.showBadgeNumber }
    val contactJoined = remember(accountSlot, revision) { prefs.getBoolean("EnableContactJoined", true) }
    val pinnedMessages = remember(accountSlot, revision) { prefs.getBoolean("PinnedMessages", true) }

    fun toggleGlobalType(type: Int, currentlyOn: Boolean) {
        nc.setGlobalNotificationsEnabled(type, if (!currentlyOn) 0 else Int.MAX_VALUE)
        revision++
    }

    fun toggleBooleanPref(key: String, newValue: Boolean, after: (() -> Unit)? = null) {
        prefs.edit().putBoolean(key, newValue).apply()
        after?.invoke()
        revision++
    }

    /** The server sends these messages, or does not. The switch goes back if it did not take the change. */
    fun setContactJoined(want: Boolean) {
        fun show(on: Boolean) = toggleBooleanPref("EnableContactJoined", on) { MessagesController.getInstance(accountSlot).enableJoined = on }
        show(want)
        contactJoinedError = null
        ConnectionsManager.getInstance(accountSlot).sendRequest(TL_account.setContactSignUpNotification().apply { silent = !want }) { _, error ->
            if (error != null) AndroidUtilities.runOnUIThread {
                if (prefs.getBoolean("EnableContactJoined", true) == want) show(!want)
                contactJoinedError = formatExpressiveRpcError(ExpressiveRpcException(error.code, error.text.orEmpty()), "设置失败，请重试")
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item("notify-system-channel") {
            SettingsCard("系统通知权限与推送通道") {
                val permSummary = if (notificationsAllowed) {
                    "系统允许显示应用通知。实际投递还取决于推送通道、账号注册和后台限制。"
                } else {
                    "当前系统未开启应用通知权限，新消息与来电提醒将被系统拦截。"
                }
                Text(
                    permSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (notificationsAllowed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                )
                if (!notificationsAllowed) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && notifRequester != null) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        notifRequester()
                                        revision++
                                    }
                                },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.weight(1f).heightIn(min = 42.dp)
                            ) { Text("立即授权") }
                        }
                        FilledTonalButton(
                            onClick = {
                                val intent = Intent().apply {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                        action = Settings.ACTION_APP_NOTIFICATION_SETTINGS
                                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                    } else {
                                        action = Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                                        data = Uri.fromParts("package", context.packageName, null)
                                    }
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                runCatching { context.startActivity(intent) }
                            },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 42.dp)
                        ) { Text("系统通知设置") }
                    }
                }
                HorizontalDivider()
                val tokenState = when {
                    SharedConfig.pushStringStatus.contains("FAILED", ignoreCase = true) -> "获取失败"
                    pushTokenPresent -> "已获取"
                    !pushProviderAvailable -> "未获取"
                    else -> "等待获取"
                }
                val accountState = when {
                    registeringForPush -> "正在注册"
                    pushTokenPresent && pushRegistered -> "已注册"
                    else -> "尚未确认注册"
                }
                Text("推送通道状态", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("$pushProviderName " + if (pushProviderAvailable) "可用" else "不可用", style = MaterialTheme.typography.bodyMedium)
                Text("设备令牌$tokenState，当前账号$accountState", style = MaterialTheme.typography.bodySmall)
                Text(
                    "实际送达和延迟需通过收信测试确认。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SettingsSwitchRow(
                    title = "后台保活服务",
                    subtitle = "为本机所有账号请求运行后台服务，系统可能限制它的运行时间。",
                    checked = keepAliveOn,
                    onCheckedChange = { changeBackgroundSetting("pushService", it) }
                )
                SettingsSwitchRow(
                    title = "后台网络连接",
                    subtitle = "为本机所有账号保持 Telegram 后台连接，可能增加耗电。",
                    checked = pushConnectionEnabled,
                    onCheckedChange = { changeBackgroundSetting("pushConnection", it) }
                )
                backgroundError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                if (!fullScreenIntentAllowed) {
                    HorizontalDivider()
                    Text(
                        "Android 14+ 已限制全屏来电通知：锁屏时来电可能只显示为普通通知。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    FilledTonalButton(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT").apply {
                                    data = Uri.parse("package:${context.packageName}")
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                })
                            }
                            revision++
                        },
                        shape = RoundedCornerShape(14.dp)
                    ) { Text("允许全屏来电通知") }
                }
                if (backgroundRestricted) {
                    HorizontalDivider()
                    Text(
                        "系统已对本应用启用后台限制，后台任务和保活服务可能无法运行。请在系统应用设置中解除。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    FilledTonalButton(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.fromParts("package", context.packageName, null)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                })
                            }
                            revision++
                        },
                        shape = RoundedCornerShape(14.dp)
                    ) { Text("打开应用后台设置") }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    HorizontalDivider()
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("电池优化白名单", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                if (ignoringBatteryOptimizations) "已加入电池优化白名单"
                                else "未加入电池优化白名单，省电模式下通知可能延迟",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (!ignoringBatteryOptimizations) {
                            FilledTonalButton(
                                onClick = {
                                    val opened = runCatching {
                                        val reqPerm = "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"
                                        if (context.packageManager.checkPermission(reqPerm, context.packageName) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                            context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                                data = Uri.parse("package:${context.packageName}")
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            })
                                            true
                                        } else false
                                    }.getOrDefault(false)
                                    if (!opened) {
                                        runCatching {
                                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            })
                                        }.onFailure {
                                            runCatching {
                                                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                                    data = Uri.fromParts("package", context.packageName, null)
                                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                })
                                            }
                                        }
                                    }
                                    revision++
                                },
                                shape = RoundedCornerShape(14.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) { Text("去设置") }
                        }
                    }
                }
            }
        }

        item("notify-global") {
            SettingsCard("全局消息通知") {
                SettingsSwitchRow(
                    title = "私聊消息通知",
                    subtitle = "开启或暂停所有私聊的新消息提醒",
                    checked = privateOn,
                    onCheckedChange = { toggleGlobalType(NotificationsController.TYPE_PRIVATE, privateOn) }
                )
                HorizontalDivider()
                SettingsSwitchRow(
                    title = "群组消息通知",
                    subtitle = "开启或暂停所有群组的新消息提醒",
                    checked = groupOn,
                    onCheckedChange = { toggleGlobalType(NotificationsController.TYPE_GROUP, groupOn) }
                )
                HorizontalDivider()
                SettingsSwitchRow(
                    title = "频道消息通知",
                    subtitle = "开启或暂停所有关注频道的推送提醒",
                    checked = channelOn,
                    onCheckedChange = { toggleGlobalType(NotificationsController.TYPE_CHANNEL, channelOn) }
                )
                HorizontalDivider()
                SettingsSwitchRow(
                    title = "表情回应通知",
                    subtitle = "当他人对你的消息作出表情回应时提醒",
                    checked = reactionsOn,
                    onCheckedChange = { want ->
                        prefs.edit()
                            .putBoolean("EnableReactionsMessages", want)
                            .putBoolean("EnableReactionsStories", want)
                            .apply()
                        nc.updateServerNotificationsSettings(NotificationsController.TYPE_REACTIONS_MESSAGES)
                        nc.deleteNotificationChannelGlobal(NotificationsController.TYPE_REACTIONS_MESSAGES)
                        revision++
                    }
                )
            }
        }

        item("notify-inapp") {
            SettingsCard("应用内提醒与角标") {
                SettingsSwitchRow(
                    title = "应用内提示音",
                    subtitle = "在前台使用时播放收到消息的提示音",
                    checked = inAppSound,
                    onCheckedChange = { toggleBooleanPref("EnableInAppSounds", it) }
                )
                HorizontalDivider()
                SettingsSwitchRow(
                    title = "应用内振动",
                    subtitle = "在前台收到消息时触发触觉振动",
                    checked = inAppVibrate,
                    onCheckedChange = { toggleBooleanPref("EnableInAppVibrate", it) }
                )
                HorizontalDivider()
                SettingsSwitchRow(
                    title = "应用内横幅",
                    subtitle = "使用应用时，其他聊天的新消息在屏幕上方弹出",
                    checked = inAppPopup,
                    onCheckedChange = { toggleBooleanPref("EnableInAppPopup", it) }
                )
                HorizontalDivider()
                SettingsSwitchRow(
                    title = "聊天内提示音",
                    subtitle = "停留在当前会话界面时播放轻量提示音",
                    checked = inChatSound,
                    onCheckedChange = { want ->
                        toggleBooleanPref("EnableInChatSound", want) {
                            nc.setInChatSoundEnabled(want)
                        }
                    }
                )
                HorizontalDivider()
                SettingsSwitchRow(
                    title = "桌面图标未读角标",
                    subtitle = "在桌面应用图标上显示未读会话数量",
                    checked = badgeNumber,
                    onCheckedChange = { want ->
                        nc.showBadgeNumber = want
                        prefs.edit().putBoolean("badgeNumber", want).apply()
                        nc.updateBadge()
                        revision++
                    }
                )
                HorizontalDivider()
                SettingsSwitchRow(
                    title = "联系人加入 Telegram 提醒",
                    subtitle = contactJoinedError ?: "通讯录好友新注册 Telegram 时接收通知",
                    checked = contactJoined,
                    onCheckedChange = ::setContactJoined
                )
                HorizontalDivider()
                SettingsSwitchRow(
                    title = "置顶消息提醒",
                    subtitle = "群组或频道置顶重要消息时发送通知",
                    checked = pinnedMessages,
                    onCheckedChange = { toggleBooleanPref("PinnedMessages", it) }
                )
            }
        }

        item("notify-reset") {
            SettingsCard("重置") {
                statusMessage?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                OutlinedButton(
                    onClick = { confirmResetOpen = true },
                    enabled = !resetting,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)
                ) {
                    Text(
                        if (resetting) "正在重置通知设置…" else "重置所有通知设置",
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }

    if (confirmResetOpen) {
        AlertDialog(
            onDismissRequest = { confirmResetOpen = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text("重置所有通知设置") },
            text = { Text("将重置当前账号的通知设置和静音例外，保留本机后台服务与网络连接配置。是否继续？") },
            confirmButton = {
                TextButton(onClick = {
                    confirmResetOpen = false
                    resetting = true
                    statusMessage = null
                    scope.launch {
                        runCatching {
                            sendExpressiveRpc(accountSlot, TL_account.resetNotifySettings())
                        }.onSuccess {
                            MessagesController.getInstance(accountSlot).enableJoined = true
                            MessagesController.resetNotificationSettings(accountSlot, prefs).apply()
                            MessagesStorage.getInstance(accountSlot).updateMutedDialogsFiltersCounters()
                            revision++
                            statusMessage = "已重置全部通知设置"
                        }.onFailure { err ->
                            statusMessage = formatExpressiveRpcError(err, "重置失败")
                        }
                        resetting = false
                    }
                }) { Text("重置", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmResetOpen = false }) { Text(Ex.cancel) }
            }
        )
    }
}

@Composable
internal fun ExpressiveSessionsSettingsScreen(accountSlot: Int) {
    val scope = rememberCoroutineScope()
    var sessions by remember(accountSlot) { mutableStateOf<List<TLRPC.TL_authorization>>(emptyList()) }
    var loading by remember(accountSlot) { mutableStateOf(true) }
    var busyHash by remember(accountSlot) { mutableStateOf<Long?>(null) }
    var resettingAll by remember(accountSlot) { mutableStateOf(false) }
    var error by remember(accountSlot) { mutableStateOf<String?>(null) }
    var confirmSingle by remember { mutableStateOf<TLRPC.TL_authorization?>(null) }
    var confirmTerminateAll by remember { mutableStateOf(false) }
    var scannerOpen by remember { mutableStateOf(false) }
    var scannedToken by remember { mutableStateOf<ByteArray?>(null) }
    val pendingLogins = MessagesController.getInstance(accountSlot).unconfirmedAuthController

    fun loadSessions() {
        loading = true
        error = null
        scope.launch {
            runCatching {
                val res = sendExpressiveRpc(accountSlot, TL_account.getAuthorizations()) as TL_account.authorizations
                res.authorizations.toList()
            }.onSuccess { list ->
                sessions = list
            }.onFailure { err ->
                error = formatExpressiveRpcError(err, "加载设备会话失败")
            }
            loading = false
        }
    }

    fun confirmMine(auth: TLRPC.TL_authorization) {
        busyHash = auth.hash
        error = null
        scope.launch {
            runCatching {
                confirmLogin(accountSlot, auth.hash)
            }.onSuccess {
                loadSessions()
            }.onFailure { err ->
                error = formatExpressiveRpcError(err, "确认登录失败")
            }
            busyHash = null
        }
    }

    LaunchedEffect(accountSlot) {
        loadSessions()
    }

    // P2-B1: scan a desktop / web login QR and authorize it (auth.acceptLoginToken).
    if (scannerOpen) {
        QrScannerDialog(
            onResult = { text ->
                scannerOpen = false
                val token = parseLoginTokenFromQr(text)
                if (token != null) scannedToken = token else error = "这不是 Telegram 登录二维码。"
            },
            onDismiss = { scannerOpen = false }
        )
    }
    scannedToken?.let { token ->
        LoginTokenConfirmDialog(accountSlot, token) {
            scannedToken = null
            loadSessions()
        }
    }

    val currentSession = remember(sessions) {
        sessions.firstOrNull { (it.flags and 1) != 0 || it.hash == 0L }
    }
    val otherSessions = remember(sessions, currentSession) {
        sessions.filter { it !== currentSession }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item("sessions-link-desktop") {
            Button(
                onClick = { scannerOpen = true },
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
            ) { Text("关联桌面端 / 网页端（扫描二维码）") }
        }
        item("sessions-header") {
            SettingsCard("在线设备与登录会话") {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (loading) "正在获取登录设备…" else "共 ${sessions.size} 台已登录设备",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    TextButton(onClick = { if (!loading) loadSessions() }) {
                        Text("刷新")
                    }
                }
                if (loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (otherSessions.isNotEmpty()) {
                    OutlinedButton(
                        onClick = { confirmTerminateAll = true },
                        enabled = !resettingAll && busyHash == null,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
                    ) {
                        Text(
                            if (resettingAll) "正在断开其他设备…" else "终止所有其他设备（${otherSessions.size} 台）",
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        currentSession?.let { cur ->
            item("session-current") {
                SessionCard(
                    title = "当前设备",
                    auth = cur,
                    isCurrent = true,
                    busy = false,
                    onTerminate = {}
                )
            }
        }

        if (otherSessions.isNotEmpty()) {
            item("session-others") {
                SettingsCard("其他活跃设备") {
                    otherSessions.forEachIndexed { idx, auth ->
                        if (idx > 0) HorizontalDivider()
                        SessionRow(
                            auth = auth,
                            isCurrent = false,
                            busy = busyHash == auth.hash,
                            onConfirm = { confirmMine(auth) },
                            onTerminate = { confirmSingle = auth }
                        )
                    }
                }
            }
        } else if (!loading && error == null) {
            item("session-only-this") {
                SettingsCard("其他活跃设备") {
                    Text(
                        "当前没有其他已登录的 Telegram 设备。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }

    confirmSingle?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmSingle = null },
            shape = RoundedCornerShape(24.dp),
            title = { Text("终止设备会话") },
            text = { Text("确认退出设备「${target.device_model.orEmpty().ifBlank { target.app_name.orEmpty() }}」的登录状态？") },
            confirmButton = {
                TextButton(onClick = {
                    val victim = target
                    confirmSingle = null
                    busyHash = victim.hash
                    error = null
                    scope.launch {
                        runCatching {
                            val req = TL_account.resetAuthorization().apply { hash = victim.hash }
                            sendExpressiveRpc(accountSlot, req)
                        }.onSuccess {
                            sessions = sessions.filter { it.hash != victim.hash }
                            pendingLogins.forget(victim.hash)
                        }.onFailure { err ->
                            error = formatExpressiveRpcError(err, "终止会话失败")
                        }
                        busyHash = null
                    }
                }) { Text("终止", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmSingle = null }) { Text(Ex.cancel) }
            }
        )
    }

    if (confirmTerminateAll) {
        AlertDialog(
            onDismissRequest = { confirmTerminateAll = false },
            shape = RoundedCornerShape(24.dp),
            title = { Text("终止所有其他设备") },
            text = { Text("除当前设备外的所有电脑、网页与其他手机客户端都将被立即退出登录。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmTerminateAll = false
                    resettingAll = true
                    error = null
                    scope.launch {
                        runCatching {
                            sendExpressiveRpc(accountSlot, TLRPC.TL_auth_resetAuthorizations())
                        }.onSuccess {
                            pendingLogins.auths.filter { !it.bot }.forEach { pendingLogins.forget(it.hash) }
                            loadSessions()
                        }.onFailure { err ->
                            error = formatExpressiveRpcError(err, "批量终止会话失败")
                        }
                        resettingAll = false
                    }
                }) { Text("全部终止", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmTerminateAll = false }) { Text(Ex.cancel) }
            }
        )
    }
}

@Composable
private fun SessionCard(
    title: String,
    auth: TLRPC.TL_authorization,
    isCurrent: Boolean,
    busy: Boolean,
    onTerminate: () -> Unit
) {
    SettingsCard(title) {
        SessionRow(auth = auth, isCurrent = isCurrent, busy = busy, onTerminate = onTerminate)
    }
}

@Composable
private fun SessionRow(
    auth: TLRPC.TL_authorization,
    isCurrent: Boolean,
    busy: Boolean,
    onConfirm: (() -> Unit)? = null,
    onTerminate: () -> Unit
) {
    val activeStr = remember(auth.date_active) {
        runCatching { LocaleController.formatDateTime(auth.date_active.toLong(), true) }.getOrDefault("")
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val device = listOfNotNull(
                auth.device_model?.takeIf { it.isNotBlank() },
                auth.app_name?.takeIf { it.isNotBlank() }?.let { app ->
                    val ver = auth.app_version?.takeIf { it.isNotBlank() }.orEmpty()
                    if (ver.isNotEmpty()) "$app $ver" else app
                }
            ).joinToString(" · ").ifBlank { "未知设备" }
            Text(device, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val platformLine = listOfNotNull(
                auth.platform?.takeIf { it.isNotBlank() },
                auth.system_version?.takeIf { it.isNotBlank() }
            ).joinToString(" ")
            if (platformLine.isNotBlank()) {
                Text(platformLine, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val locationLine = listOfNotNull(
                auth.country?.takeIf { it.isNotBlank() },
                auth.region?.takeIf { it.isNotBlank() },
                auth.ip?.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            if (locationLine.isNotBlank()) {
                Text(locationLine, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (activeStr.isNotBlank()) {
                Text(
                    if (isCurrent) "在线 · $activeStr" else "最近活跃 · $activeStr",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (auth.unconfirmed && onConfirm != null) {
                Text(
                    "新登录，等待你确认。如果不是你本人操作，请立即终止。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                TextButton(enabled = !busy, onClick = onConfirm, contentPadding = PaddingValues(0.dp)) { Text("是我本人") }
            }
        }
        if (!isCurrent) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                TextButton(onClick = onTerminate) {
                    Text("终止", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

private enum class PrivacyLevel(val label: String) {
    Everybody("所有人"),
    Contacts("仅联系人"),
    Nobody("没有人")
}

private data class PrivacySettingItem(
    val rulesType: Int,
    val title: String,
    val keyFactory: () -> TLRPC.InputPrivacyKey
)

private val CORE_PRIVACY_ITEMS = listOf(
    PrivacySettingItem(ContactsController.PRIVACY_RULES_TYPE_PHONE, "手机号可见性") { TLRPC.TL_inputPrivacyKeyPhoneNumber() },
    PrivacySettingItem(ContactsController.PRIVACY_RULES_TYPE_LASTSEEN, "上次上线与在线状态") { TLRPC.TL_inputPrivacyKeyStatusTimestamp() },
    PrivacySettingItem(ContactsController.PRIVACY_RULES_TYPE_PHOTO, "个人头像") { TLRPC.TL_inputPrivacyKeyProfilePhoto() },
    PrivacySettingItem(ContactsController.PRIVACY_RULES_TYPE_FORWARDS, "转发消息链接") { TLRPC.TL_inputPrivacyKeyForwards() },
    PrivacySettingItem(ContactsController.PRIVACY_RULES_TYPE_CALLS, "语音与视频通话") { TLRPC.TL_inputPrivacyKeyPhoneCall() },
    PrivacySettingItem(ContactsController.PRIVACY_RULES_TYPE_INVITE, "拉入群组与频道") { TLRPC.TL_inputPrivacyKeyChatInvite() }
)

/** P0-11: null while the rules are not loaded yet (never render "Nobody" for unknown rules). */
private fun parsePrivacyLevel(rules: List<TLRPC.PrivacyRule>?): PrivacyLevel? {
    if (rules == null) return null
    rules.forEach { rule ->
        when (rule) {
            is TLRPC.TL_privacyValueAllowAll -> return PrivacyLevel.Everybody
            is TLRPC.TL_privacyValueAllowContacts -> return PrivacyLevel.Contacts
            is TLRPC.TL_privacyValueDisallowAll -> return PrivacyLevel.Nobody
        }
    }
    return PrivacyLevel.Nobody
}

/** User ids of allow/deny exception rules that the [isKnown] resolver cannot map to a TLRPC.User. */
internal fun findUnresolvedPrivacyUserIds(rules: List<TLRPC.PrivacyRule>?, isKnown: (Long) -> Boolean): List<Long> =
    rules.orEmpty().flatMap { rule ->
        when (rule) {
            is TLRPC.TL_privacyValueAllowUsers -> rule.users
            is TLRPC.TL_privacyValueDisallowUsers -> rule.users
            else -> emptyList()
        }
    }.distinct().filterNot(isKnown)

/**
 * P0-11: resolves exception users missing from memory via the local database before building the rule
 * set; aborts instead of silently dropping "always allow / never allow" users.
 */
private suspend fun buildPrivacyInputRulesSafely(
    accountSlot: Int,
    existingRules: List<TLRPC.PrivacyRule>?,
    target: PrivacyLevel,
    controller: MessagesController
): ArrayList<TLRPC.InputPrivacyRule> {
    val missing = findUnresolvedPrivacyUserIds(existingRules) { uid ->
        controller.getUser(uid)?.let { controller.getInputUser(it) !is TLRPC.TL_inputUserEmpty } == true
    }
    if (missing.isNotEmpty()) {
        val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { MessagesStorage.getInstance(accountSlot).getUsers(ArrayList(missing)) }.getOrDefault(arrayListOf())
        }
        loaded.forEach { controller.putUser(it, true) }
        val stillMissing = findUnresolvedPrivacyUserIds(existingRules) { uid ->
            controller.getUser(uid)?.let { controller.getInputUser(it) !is TLRPC.TL_inputUserEmpty } == true
        }
        check(stillMissing.isEmpty()) {
            "有 ${stillMissing.size} 个例外用户资料尚未加载，已取消提交以免清空「总是允许 / 从不允许」名单，请刷新后重试。"
        }
    }
    return buildPrivacyInputRules(existingRules, target, controller)
}

private fun buildPrivacyInputRules(
    existingRules: List<TLRPC.PrivacyRule>?,
    target: PrivacyLevel,
    controller: MessagesController
): ArrayList<TLRPC.InputPrivacyRule> {
    val out = ArrayList<TLRPC.InputPrivacyRule>()
    existingRules.orEmpty().forEach { rule ->
        when (rule) {
            is TLRPC.TL_privacyValueAllowUsers -> if (target != PrivacyLevel.Everybody && rule.users.isNotEmpty()) {
                val r = TLRPC.TL_inputPrivacyValueAllowUsers()
                rule.users.forEach { uid ->
                    controller.getUser(uid)?.let { u ->
                        val inputUser = controller.getInputUser(u)
                        if (inputUser !is TLRPC.TL_inputUserEmpty) r.users.add(inputUser)
                    }
                }
                if (r.users.isNotEmpty()) out.add(r)
            }
            is TLRPC.TL_privacyValueAllowChatParticipants -> if (target != PrivacyLevel.Everybody && rule.chats.isNotEmpty()) {
                val r = TLRPC.TL_inputPrivacyValueAllowChatParticipants()
                r.chats.addAll(rule.chats)
                out.add(r)
            }
            is TLRPC.TL_privacyValueDisallowUsers -> if (target != PrivacyLevel.Nobody && rule.users.isNotEmpty()) {
                val r = TLRPC.TL_inputPrivacyValueDisallowUsers()
                rule.users.forEach { uid ->
                    controller.getUser(uid)?.let { u ->
                        val inputUser = controller.getInputUser(u)
                        if (inputUser !is TLRPC.TL_inputUserEmpty) r.users.add(inputUser)
                    }
                }
                if (r.users.isNotEmpty()) out.add(r)
            }
            is TLRPC.TL_privacyValueDisallowChatParticipants -> if (target != PrivacyLevel.Nobody && rule.chats.isNotEmpty()) {
                val r = TLRPC.TL_inputPrivacyValueDisallowChatParticipants()
                r.chats.addAll(rule.chats)
                out.add(r)
            }
        }
    }
    out.add(
        when (target) {
            PrivacyLevel.Everybody -> TLRPC.TL_inputPrivacyValueAllowAll()
            PrivacyLevel.Contacts -> TLRPC.TL_inputPrivacyValueAllowContacts()
            PrivacyLevel.Nobody -> TLRPC.TL_inputPrivacyValueDisallowAll()
        }
    )
    return out
}

private fun saveNewPasscode(accountSlot: Int, passcodeType: Int, rawSecret: String) {
    val salt = ByteArray(16)
    Utilities.random.nextBytes(salt)
    val passcodeBytes = rawSecret.toByteArray(StandardCharsets.UTF_8)
    val bytes = ByteArray(32 + passcodeBytes.size)
    System.arraycopy(salt, 0, bytes, 0, 16)
    System.arraycopy(passcodeBytes, 0, bytes, 16, passcodeBytes.size)
    System.arraycopy(salt, 0, bytes, passcodeBytes.size + 16, 16)
    SharedConfig.passcodeSalt = salt
    SharedConfig.passcodeHash = Utilities.bytesToHex(Utilities.computeSHA256(bytes, 0, bytes.size.toLong()))
    SharedConfig.passcodeType = passcodeType
    SharedConfig.allowScreenCapture = false
    SharedConfig.badPasscodeTries = 0
    SharedConfig.passcodeRetryInMs = 0
    SharedConfig.saveConfig()
    ExpressiveSecureState.bump()
    MediaDataController.getInstance(accountSlot).buildShortcuts()
    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.didSetPasscode)
}

private sealed interface PasscodeModal {
    data object Enable : PasscodeModal
    data object VerifyChange : PasscodeModal
    data object SetNewAfterVerify : PasscodeModal
    data object VerifyDisable : PasscodeModal
}

/** What follows the rows of the block list. The server hands it out in pages. */
internal enum class BlockedListFooter { None, Empty, Loading, Retry, LoadMore }

/** [total] is negative until the server has answered once. */
internal fun blockedListFooter(shown: Int, total: Int, endReached: Boolean, loading: Boolean): BlockedListFooter = when {
    shown > 0 && total >= 0 && (endReached || shown >= total) -> BlockedListFooter.None
    loading -> BlockedListFooter.Loading
    total < 0 -> BlockedListFooter.Retry
    shown == 0 && (endReached || total == 0) -> BlockedListFooter.Empty
    else -> BlockedListFooter.LoadMore
}

@Composable
internal fun ExpressivePrivacySettingsScreen(
    accountSlot: Int,
    onPasscodeChanged: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var savingRuleType by remember { mutableStateOf<Int?>(null) }
    val blockOwner = remember(accountSlot) {
        UserConfig.getInstance(accountSlot).let { DialogAccount(accountSlot, it.clientUserId, it.loginTime) }
    }
    val blockGeneration = remember(accountSlot) { MessagesController.getInstance(accountSlot).permissionLoginGeneration }
    var unblockingId by remember(accountSlot) { mutableStateOf<Long?>(null) }
    var unblockError by remember(accountSlot) { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var passcodeModal by remember { mutableStateOf<PasscodeModal?>(null) }

    DisposableEffect(accountSlot) {
        ContactsController.getInstance(accountSlot).loadPrivacySettings(false)
        MessagesController.getInstance(accountSlot).getBlockedPeers(true)
        revision++
        val accCenter = NotificationCenter.getInstance(accountSlot)
        val global = NotificationCenter.getGlobalInstance()
        val obs = NotificationCenter.NotificationCenterDelegate { _, _, _ -> revision++ }
        accCenter.addObserver(obs, NotificationCenter.privacyRulesUpdated)
        accCenter.addObserver(obs, NotificationCenter.blockedUsersDidLoad)
        global.addObserver(obs, NotificationCenter.didSetPasscode)
        onDispose {
            accCenter.removeObserver(obs, NotificationCenter.privacyRulesUpdated)
            accCenter.removeObserver(obs, NotificationCenter.blockedUsersDidLoad)
            global.removeObserver(obs, NotificationCenter.didSetPasscode)
        }
    }

    val hasPasscode = remember(revision) { SharedConfig.passcodeHash.isNotEmpty() }
    val useBiometric = remember(revision) { SharedConfig.useFingerprintLock }
    val allowScreenCapture = remember(revision) { SharedConfig.allowScreenCapture }
    val autoLockIn = remember(revision) { SharedConfig.autoLockIn }
    val contactsController = remember(accountSlot, revision) { ContactsController.getInstance(accountSlot) }
    val messagesController = remember(accountSlot, revision) { MessagesController.getInstance(accountSlot) }

    val blockedIds = remember(accountSlot, revision) {
        val arr = messagesController.blockePeers
        val out = ArrayList<Long>(arr.size())
        for (i in 0 until arr.size()) {
            out.add(arr.keyAt(i))
        }
        out
    }
    val blockedTotal = messagesController.totalBlockedCount
    val blockedFooter = blockedListFooter(blockedIds.size, blockedTotal, messagesController.blockedEndReached, messagesController.loadingBlockedPeers)
    var blockedAskedAt by remember(accountSlot) { mutableIntStateOf(-1) }
    fun loadBlocked() {
        messagesController.getBlockedPeers(messagesController.totalBlockedCount < 0)
        revision++
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item("privacy-passcode") {
            SettingsCard("应用密码锁") {
                Text(
                    if (hasPasscode) {
                        val modeLabel = if (SharedConfig.passcodeType == SharedConfig.PASSCODE_TYPE_PIN) "4 位 PIN 码" else "自定义密码"
                        "已开启（$modeLabel）"
                    } else {
                        "未开启应用锁。开启后支持 PIN、密码及系统生物识别保护。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!hasPasscode) {
                    Button(
                        onClick = { passcodeModal = PasscodeModal.Enable },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)
                    ) { Text("开启密码锁") }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { passcodeModal = PasscodeModal.VerifyChange },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 42.dp)
                        ) { Text("修改密码") }
                        OutlinedButton(
                            onClick = { passcodeModal = PasscodeModal.VerifyDisable },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 42.dp)
                        ) { Text("关闭密码锁", color = MaterialTheme.colorScheme.error) }
                    }
                    FilledTonalButton(
                        onClick = {
                            SharedConfig.appLocked = true
                            SharedConfig.saveConfig()
                            onPasscodeChanged()
                        },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)
                    ) { Text("立即锁定应用") }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        SettingsSwitchRow(
                            title = "使用生物识别解锁",
                            subtitle = "允许使用指纹或系统面容快速解锁",
                            checked = useBiometric,
                            onCheckedChange = { want ->
                                SharedConfig.useFingerprintLock = want
                                SharedConfig.saveConfig()
                                revision++
                            }
                        )
                    }
                    SettingsSwitchRow(
                        title = "允许截屏与最近任务预览",
                        subtitle = "关闭时将在应用及最近任务缩略图中屏蔽截屏内容",
                        checked = allowScreenCapture,
                        onCheckedChange = { want ->
                            SharedConfig.allowScreenCapture = want
                            SharedConfig.saveConfig()
                            ExpressiveSecureState.bump()
                            revision++
                        }
                    )
                    Text("自动锁定时间", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            0 to "关闭",
                            60 to "1 分钟",
                            300 to "5 分钟",
                            3600 to "1 小时",
                            18000 to "5 小时"
                        ).forEach { (sec, label) ->
                            FilterChip(
                                selected = autoLockIn == sec,
                                onClick = {
                                    SharedConfig.autoLockIn = sec
                                    SharedConfig.saveConfig()
                                    revision++
                                },
                                label = { Text(label) },
                                shape = RoundedCornerShape(14.dp)
                            )
                        }
                    }
                }
            }
        }

        item("privacy-two-step") {
            TwoStepPasswordCard(accountSlot)
        }

        item("privacy-extras") {
            PrivacyExtrasCard(accountSlot)
        }

        item("privacy-rules") {
            SettingsCard("隐私可见性") {
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                CORE_PRIVACY_ITEMS.forEachIndexed { idx, item ->
                    if (idx > 0) HorizontalDivider()
                    val existingRules = contactsController.getPrivacyRules(item.rulesType)
                    val level = parsePrivacyLevel(existingRules)
                    val savingThis = savingRuleType == item.rulesType || level == null
                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(item.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            if (savingThis) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PrivacyLevel.entries.forEach { option ->
                                FilterChip(
                                    selected = level == option,
                                    enabled = savingRuleType == null && level != null,
                                    onClick = {
                                        if (level == option) return@FilterChip
                                        savingRuleType = item.rulesType
                                        error = null
                                        scope.launch {
                                            runCatching {
                                                val req = TL_account.setPrivacy().apply {
                                                    key = item.keyFactory()
                                                    rules = buildPrivacyInputRulesSafely(accountSlot, existingRules, option, messagesController)
                                                }
                                                val res = sendExpressiveRpc(accountSlot, req) as TL_account.privacyRules
                                                messagesController.putUsers(res.users, false)
                                                messagesController.putChats(res.chats, false)
                                                contactsController.setPrivacyRules(res.rules, item.rulesType)
                                            }.onSuccess {
                                                revision++
                                            }.onFailure { err ->
                                                error = formatExpressiveRpcError(err, "更新「${item.title}」失败")
                                            }
                                            savingRuleType = null
                                        }
                                    },
                                    label = { Text(option.label, style = MaterialTheme.typography.labelMedium) },
                                    shape = RoundedCornerShape(14.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        item("privacy-blocked") {
            SettingsCard(if (blockedTotal < 0 && blockedIds.isEmpty()) "黑名单管理" else "黑名单管理（${maxOf(blockedTotal, blockedIds.size)}）") {
                Text(
                    if (blockedFooter == BlockedListFooter.Empty) "黑名单为空。" else "被屏蔽的用户无法联系你，也看不到你的上线时间。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                unblockError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        }
        items(blockedIds, key = { "blocked-$it" }) { peerId ->
            val user = if (peerId > 0) messagesController.getUser(peerId) else null
            val chat = if (peerId < 0) messagesController.getChat(-peerId) else null
            val peerObj = user ?: chat
            val name = DialogObject.getDialogTitle(peerObj).ifBlank { "用户 $peerId" }
            val kind = when {
                peerId > 0 -> PeerKind.User
                chat != null && ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
                else -> PeerKind.Group
            }
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    ExpressiveAvatar(name, peerId, kind, localAvatarFile(accountSlot, peerObj), size = 38.dp)
                    Text(name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(
                        enabled = unblockingId == null,
                        onClick = {
                            val target = PermissionTarget(ChatKey(blockOwner, peerId), blockGeneration)
                            unblockingId = peerId
                            unblockError = null
                            scope.launch {
                                try {
                                    unblockAndVerifyPeer(target)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    unblockError = failure.message ?: "解除屏蔽结果尚未确认，请刷新后重试。"
                                    if (target.isCurrent()) messagesController.getBlockedPeers(true)
                                } finally {
                                    unblockingId = null
                                    revision++
                                }
                            }
                        }
                    ) {
                        Text(if (unblockingId == peerId) "处理中…" else "解除屏蔽")
                    }
                }
            }
        }
        if (blockedFooter != BlockedListFooter.None && blockedFooter != BlockedListFooter.Empty) item("privacy-blocked-footer") {
            if (blockedFooter == BlockedListFooter.LoadMore) LaunchedEffect(blockedIds.size) {
                // Scrolling here loads the next page, once per list size: after a failure the button is the way on.
                if (blockedAskedAt != blockedIds.size) {
                    blockedAskedAt = blockedIds.size
                    loadBlocked()
                }
            }
            FilledTonalButton(
                onClick = { loadBlocked() },
                enabled = blockedFooter != BlockedListFooter.Loading,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)
            ) {
                Text(when (blockedFooter) {
                    BlockedListFooter.Loading -> "正在读取…"
                    BlockedListFooter.Retry -> "读取失败，点按重试"
                    else -> "加载更多"
                })
            }
        }
    }

    passcodeModal?.let { modal ->
        PasscodeConfigDialog(
            modal = modal,
            onDismiss = { passcodeModal = null },
            onNext = { next ->
                if (next != null) {
                    passcodeModal = next
                } else {
                    passcodeModal = null
                    revision++
                    onPasscodeChanged()
                }
            },
            accountSlot = accountSlot
        )
    }
}

@Composable
private fun PasscodeConfigDialog(
    modal: PasscodeModal,
    accountSlot: Int,
    onDismiss: () -> Unit,
    onNext: (PasscodeModal?) -> Unit
) {
    val isVerify = modal == PasscodeModal.VerifyChange || modal == PasscodeModal.VerifyDisable
    var selectedType by remember(modal) { mutableIntStateOf(SharedConfig.PASSCODE_TYPE_PIN) }
    var firstInput by remember(modal) { mutableStateOf("") }
    var confirmInput by remember(modal) { mutableStateOf("") }
    var error by remember(modal) { mutableStateOf<String?>(null) }

    val effectiveType = if (isVerify) SharedConfig.passcodeType else selectedType
    val isPin = effectiveType == SharedConfig.PASSCODE_TYPE_PIN

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                when (modal) {
                    PasscodeModal.Enable -> "开启应用密码锁"
                    PasscodeModal.VerifyChange -> "验证当前密码"
                    PasscodeModal.SetNewAfterVerify -> "设置新密码"
                    PasscodeModal.VerifyDisable -> "关闭应用密码锁"
                }
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!isVerify) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = selectedType == SharedConfig.PASSCODE_TYPE_PIN,
                            onClick = { selectedType = SharedConfig.PASSCODE_TYPE_PIN; firstInput = ""; confirmInput = ""; error = null },
                            label = { Text("4 位 PIN 码") },
                            shape = RoundedCornerShape(14.dp)
                        )
                        FilterChip(
                            selected = selectedType == SharedConfig.PASSCODE_TYPE_PASSWORD,
                            onClick = { selectedType = SharedConfig.PASSCODE_TYPE_PASSWORD; firstInput = ""; confirmInput = ""; error = null },
                            label = { Text("自定义密码") },
                            shape = RoundedCornerShape(14.dp)
                        )
                    }
                }
                OutlinedTextField(
                    value = firstInput,
                    onValueChange = { raw ->
                        firstInput = if (isPin) raw.filter(Char::isDigit).take(4) else raw.take(64)
                        error = null
                    },
                    label = { Text(if (isVerify) "当前${if (isPin) " PIN 码" else "密码"}" else "输入${if (isPin) " 4 位 PIN 码" else "新密码"}") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = if (isPin) KeyboardType.NumberPassword else KeyboardType.Password),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                if (!isVerify) {
                    OutlinedTextField(
                        value = confirmInput,
                        onValueChange = { raw ->
                            confirmInput = if (isPin) raw.filter(Char::isDigit).take(4) else raw.take(64)
                            error = null
                        },
                        label = { Text("再次输入确认") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = if (isPin) KeyboardType.NumberPassword else KeyboardType.Password),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                // P2-A6: verification shares the lock screen's brute-force limiter.
                val retrySec = currentPasscodeRetrySeconds()
                if ((modal == PasscodeModal.VerifyChange || modal == PasscodeModal.VerifyDisable) && retrySec > 0) {
                    error = "尝试次数过多，请在 $retrySec 秒后重试。"
                    return@TextButton
                }
                when (modal) {
                    PasscodeModal.VerifyChange -> {
                        if (SharedConfig.checkPasscode(firstInput)) {
                            SharedConfig.badPasscodeTries = 0
                            SharedConfig.saveConfig()
                            onNext(PasscodeModal.SetNewAfterVerify)
                        } else {
                            SharedConfig.increaseBadPasscodeTries()
                            error = "当前密码错误，请重试。"
                        }
                    }
                    PasscodeModal.VerifyDisable -> {
                        if (SharedConfig.checkPasscode(firstInput)) {
                            SharedConfig.passcodeHash = ""
                            SharedConfig.passcodeSalt = byteArrayOf()
                            SharedConfig.appLocked = false
                            SharedConfig.isWaitingForPasscodeEnter = false
                            SharedConfig.badPasscodeTries = 0
                            SharedConfig.passcodeRetryInMs = 0
                            SharedConfig.saveConfig()
                            MediaDataController.getInstance(accountSlot).buildShortcuts()
                            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.didSetPasscode)
                            onNext(null)
                        } else {
                            SharedConfig.increaseBadPasscodeTries()
                            error = "当前密码错误，请重试。"
                        }
                    }
                    PasscodeModal.Enable, PasscodeModal.SetNewAfterVerify -> {
                        if (isPin && firstInput.length != 4) {
                            error = "请输入 4 位数字 PIN 码。"
                            return@TextButton
                        }
                        if (!isPin && firstInput.isEmpty()) {
                            error = "密码不能为空。"
                            return@TextButton
                        }
                        if (firstInput != confirmInput) {
                            error = "两次输入的密码不一致。"
                            return@TextButton
                        }
                        saveNewPasscode(accountSlot, selectedType, firstInput)
                        onNext(null)
                    }
                }
            }) { Text(if (modal == PasscodeModal.VerifyDisable) "关闭密码锁" else if (isVerify) "下一步" else "保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(Ex.cancel) }
        }
    )
}
