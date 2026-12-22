package org.telegram.ui.expressive

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.telegram.messenger.*
import java.io.File

internal enum class ExpressiveThemeMode(val label: String) {
    System("跟随系统"),
    Light("浅色"),
    Dark("深色")
}

internal data class SettingsAccountInfo(
    val slot: Int,
    val userId: Long,
    val name: String,
    val phone: String = "",
    val username: String = "",
    val about: String = "",
    val avatarFile: File? = null,
    val active: Boolean = false
)

internal data class ExpressiveSettingsState(
    val accounts: List<SettingsAccountInfo> = emptyList(),
    val themeMode: ExpressiveThemeMode = ExpressiveThemeMode.System,
    val dynamicColor: Boolean = true,
    val showDynamicColorOption: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
    val adFreeEnabled: Boolean = false,
    val downloadSpeedBoostMode: Int = SharedConfig.DOWNLOAD_SPEED_BOOST_NONE,
    val antiDeleteEnabled: Boolean = false,
    val keepDeletedMediaEnabled: Boolean = false,
    val repeatViewOnceEnabled: Boolean = false,
    val protectedContentCopySaveEnabled: Boolean = false,
    val protectedContentSendCopyEnabled: Boolean = false,
    val disableFlagSecureEnabled: Boolean = false,
    val localArchiveRetentionDays: Int = 30,
    val confirmBeforeSend: Boolean = EXPRESSIVE_DEFAULT_CONFIRM_BEFORE_SEND,
    val autoDownloadMedia: Boolean = EXPRESSIVE_DEFAULT_AUTO_DOWNLOAD,
    val autoMarkRead: Boolean = EXPRESSIVE_DEFAULT_AUTO_MARK_READ
)

internal class ExpressiveSettingsCallbacks(
    val onSwitchAccount: (Int) -> Unit = {},
    val onAddAccount: () -> Unit = {},
    val onSetThemeMode: (ExpressiveThemeMode) -> Unit = {},
    val onSetDynamicColor: (Boolean) -> Unit = {},
    val onSetAdFree: (Boolean) -> Unit = {},
    val onSetDownloadBoost: (Int) -> Unit = {},
    val onSetAntiDelete: (Boolean) -> Unit = {},
    val onSetKeepDeletedMedia: (Boolean) -> Unit = {},
    val onSetRepeatViewOnce: (Boolean) -> Unit = {},
    val onSetProtectedCopySave: (Boolean) -> Unit = {},
    val onSetProtectedSendCopy: (Boolean) -> Unit = {},
    val onSetDisableFlagSecure: (Boolean) -> Unit = {},
    val onSetArchiveRetentionDays: (Int) -> Unit = {},
    val onSetConfirmBeforeSend: (Boolean) -> Unit = {},
    val onSetAutoDownloadMedia: (Boolean) -> Unit = {},
    val onSetAutoMarkRead: (Boolean) -> Unit = {},
    val onOpenNativeSetting: (String) -> Unit = {},
    val onEditProfile: () -> Unit = {},
    val onLogoutAccount: (Int) -> Unit = {}
)

internal fun readNativeSettingsAccounts(): List<SettingsAccountInfo> {
    val activeSlot = UserConfig.selectedAccount
    return (0 until UserConfig.MAX_ACCOUNT_COUNT).mapNotNull { slot ->
        val config = UserConfig.getInstance(slot)
        val user = config.currentUser ?: return@mapNotNull null
        val controller = MessagesController.getInstance(slot)
        val full = controller.getUserFull(user.id)
        val username = UserObject.getPublicUsername(user)?.let { "@$it" }.orEmpty()
        val displayName = ContactsController.formatName(user.first_name, user.last_name).trim()
            .ifBlank { username.ifEmpty { "账号 ${slot + 1}" } }
        SettingsAccountInfo(
            slot = slot,
            userId = user.id,
            name = displayName,
            phone = user.phone?.takeIf { it.isNotBlank() }?.let { "+$it" }.orEmpty(),
            username = username,
            about = full?.about.orEmpty(),
            avatarFile = localAvatarFile(slot, user),
            active = slot == activeSlot
        )
    }
}

internal fun readNativeSettingsState(themeMode: ExpressiveThemeMode, dynamicColor: Boolean): ExpressiveSettingsState =
    ExpressiveSettingsState(
        accounts = readNativeSettingsAccounts(),
        themeMode = themeMode,
        dynamicColor = dynamicColor,
        showDynamicColorOption = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
        adFreeEnabled = SharedConfig.adFreeEnabled,
        downloadSpeedBoostMode = SharedConfig.downloadSpeedBoostMode,
        antiDeleteEnabled = SharedConfig.antiDeleteEnabled,
        keepDeletedMediaEnabled = SharedConfig.keepDeletedMediaEnabled,
        repeatViewOnceEnabled = SharedConfig.repeatViewOnceEnabled,
        protectedContentCopySaveEnabled = SharedConfig.protectedContentCopySaveEnabled,
        protectedContentSendCopyEnabled = SharedConfig.protectedContentSendCopyEnabled,
        disableFlagSecureEnabled = SharedConfig.disableFlagSecureEnabled,
        localArchiveRetentionDays = SharedConfig.localArchiveRetentionDays,
        confirmBeforeSend = readExpressiveConfirmBeforeSend(),
        autoDownloadMedia = readExpressiveAutoDownload(),
        autoMarkRead = readExpressiveAutoMarkRead()
    )

@Composable
internal fun ExpressiveSettingsScreen(
    state: ExpressiveSettingsState,
    callbacks: ExpressiveSettingsCallbacks,
    /** Hoisted by the caller so the scroll position survives opening a settings sub-page and coming back. */
    listState: LazyListState = rememberLazyListState()
) {
    var privacyExpanded by remember { mutableStateOf(false) }
    var logoutConfirmSlot by remember { mutableStateOf<Int?>(null) }
    val activeAccount = state.accounts.firstOrNull { it.active } ?: state.accounts.firstOrNull()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 1. Current account & multi-account card
        item("settings-account") {
            SettingsCard(null) {
                if (activeAccount != null) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        ExpressiveAvatar(activeAccount.name, activeAccount.userId, PeerKind.User, activeAccount.avatarFile, size = 52.dp)
                        Column(Modifier.weight(1f)) {
                            Text(activeAccount.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            val sub = listOf(activeAccount.phone, activeAccount.username).filter { it.isNotBlank() }.joinToString(" · ")
                            if (sub.isNotBlank()) {
                                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (activeAccount.about.isNotBlank()) {
                                Text(activeAccount.about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        TextButton(onClick = callbacks.onEditProfile) { Text("编辑资料") }
                    }
                    state.accounts.filterNot { it.active }.forEach { acc ->
                        Row(
                            Modifier.fillMaxWidth().clickable(onClickLabel = "切换到此账号") { callbacks.onSwitchAccount(acc.slot) }.heightIn(min = 48.dp).padding(start = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(21.dp)
                        ) {
                            ExpressiveAvatar(acc.name, acc.userId, PeerKind.User, acc.avatarFile, size = 34.dp, account = acc.slot)
                            Text(acc.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(acc.phone, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                } else {
                    Text("尚未登录 Telegram 账号", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val canAddAccount = remember(state) { findAvailableAuthSlot() != null }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = callbacks.onAddAccount,
                        enabled = canAddAccount,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp)
                    ) { Text(if (canAddAccount) "添加账号" else "账号已满（${UserConfig.MAX_ACCOUNT_COUNT}）") }
                    if (activeAccount != null) {
                        OutlinedButton(
                            onClick = { logoutConfirmSlot = activeAccount.slot },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(16.dp)
                        ) { Text("退出当前账号", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }

        // 2. Expressive UI preferences card
        item("settings-expressive") {
            SettingsCard(Ex.settingsAppearance) {
                SettingsChoices("主题") {
                    ExpressiveThemeMode.entries.forEach { mode ->
                        FilterChip(
                            selected = state.themeMode == mode,
                            onClick = { callbacks.onSetThemeMode(mode) },
                            label = { Text(mode.label) },
                            leadingIcon = if (state.themeMode == mode) ({ Icon(ExpressiveIcons.Check, null, Modifier.size(16.dp)) }) else null,
                            shape = RoundedCornerShape(14.dp)
                        )
                    }
                }
                if (state.showDynamicColorOption) {
                    SettingsSwitchRow(
                        title = "跟随系统壁纸配色",
                        checked = state.dynamicColor,
                        onCheckedChange = callbacks.onSetDynamicColor
                    )
                }
                AppearanceExtrasSection()
            }
        }

        // 2b. Expressive daily chat & media experience card
        item("settings-chat-media-ux") {
            SettingsCard(Ex.settingsChatMedia) {
                SettingsSwitchRow(
                    title = "发送前二次确认",
                    checked = state.confirmBeforeSend,
                    onCheckedChange = callbacks.onSetConfirmBeforeSend
                )
                SettingsSwitchRow(
                    title = "自动下载看到的图片、头像、贴纸和 GIF",
                    checked = state.autoDownloadMedia,
                    onCheckedChange = callbacks.onSetAutoDownloadMedia
                )
                SettingsSwitchRow(
                    title = "自动标为已读",
                    subtitle = "包括看过的 @ 和回应",
                    checked = state.autoMarkRead,
                    onCheckedChange = callbacks.onSetAutoMarkRead
                )
            }
        }

        // 3. Fork Enhancements Card (SharedConfig)
        item("settings-enhancements") {
            SettingsCard("增强功能") {
                SettingsSwitchRow(
                    title = "去广告模式",
                    subtitle = "不显示频道推广和视频广告",
                    checked = state.adFreeEnabled,
                    onCheckedChange = callbacks.onSetAdFree
                )
                SettingsChoices("下载加速") {
                    listOf(
                        SharedConfig.DOWNLOAD_SPEED_BOOST_NONE to "关闭",
                        SharedConfig.DOWNLOAD_SPEED_BOOST_AVERAGE to "均衡",
                        SharedConfig.DOWNLOAD_SPEED_BOOST_EXTREME to "极速"
                    ).forEach { (mode, label) ->
                        FilterChip(
                            selected = state.downloadSpeedBoostMode == mode,
                            onClick = { callbacks.onSetDownloadBoost(mode) },
                            label = { Text(label) },
                            leadingIcon = if (state.downloadSpeedBoostMode == mode) ({ Icon(ExpressiveIcons.Check, null, Modifier.size(16.dp)) }) else null,
                            shape = RoundedCornerShape(14.dp)
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth().clickable(onClickLabel = if (privacyExpanded) "收起" else "展开") { privacyExpanded = !privacyExpanded }.heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("隐私控制面板", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text("防撤回、阅后即焚、受保护内容", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(ExpressiveIcons.ArrowDown, null, Modifier.size(20.dp).rotate(if (privacyExpanded) 180f else 0f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (privacyExpanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        SettingsSwitchRow("防撤回（保留已删消息）", "只在本机保留", state.antiDeleteEnabled, callbacks.onSetAntiDelete)
                        SettingsSwitchRow("保留被删媒体文件", "需要先开启防撤回", state.keepDeletedMediaEnabled, callbacks.onSetKeepDeletedMedia)
                        SettingsSwitchRow("阅后即焚重复查看", "", state.repeatViewOnceEnabled, callbacks.onSetRepeatViewOnce)
                        SettingsSwitchRow("受保护内容允许复制保存", "", state.protectedContentCopySaveEnabled, callbacks.onSetProtectedCopySave)
                        SettingsSwitchRow("受保护内容允许转发副本", "作为新消息发出", state.protectedContentSendCopyEnabled, callbacks.onSetProtectedSendCopy)
                        SettingsSwitchRow("允许在受保护页面截屏", "", state.disableFlagSecureEnabled, callbacks.onSetDisableFlagSecure)
                        SettingsChoices("本机保留多久") {
                            listOf(7 to "7 天", 30 to "30 天", 90 to "90 天", 0 to "永久").forEach { (days, label) ->
                                FilterChip(
                                    selected = state.localArchiveRetentionDays == days,
                                    onClick = { callbacks.onSetArchiveRetentionDays(days) },
                                    label = { Text(label) },
                                    shape = RoundedCornerShape(14.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // 4. Native Telegram System Settings Bridge Card
        item("settings-native-bridge") {
            SettingsCard(null) {
                listOf(
                    "notifications" to "通知与声音",
                    "privacy" to "隐私与安全",
                    "data" to "数据与存储",
                    "sessions" to "设备与登录会话",
                    "folders" to "对话文件夹",
                    "proxy" to "代理设置",
                    "language" to "语言"
                ).forEach { (key, title) ->
                    Box(Modifier.fillMaxWidth().clickable { callbacks.onOpenNativeSetting(key) }.heightIn(min = 44.dp), contentAlignment = Alignment.CenterStart) {
                        Text(title, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }

    logoutConfirmSlot?.let { targetSlot ->
        AlertDialog(
            onDismissRequest = { logoutConfirmSlot = null },
            shape = RoundedCornerShape(24.dp),
            title = { Text("退出登录", color = MaterialTheme.colorScheme.error) },
            text = { Text("退出当前账号将清除本机登录凭据与该账号本地草稿。如开启了两步验证密码，重新登录时需验证。确定要继续吗？") },
            confirmButton = {
                TextButton(onClick = {
                    logoutConfirmSlot = null
                    callbacks.onLogoutAccount(targetSlot)
                }) { Text("确认退出", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { logoutConfirmSlot = null }) { Text(Ex.cancel) }
            }
        )
    }
}

/** A card of settings. It needs no title where what is in it says enough. */
@Composable
internal fun SettingsCard(title: String?, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

/** A choice between a few things: what it is about, and beside it the things. */
@Composable
internal fun SettingsChoices(label: String, choices: @Composable FlowRowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.widthIn(min = 60.dp, max = 96.dp), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), content = choices)
    }
}

@Composable
internal fun SettingsSwitchRow(
    title: String,
    subtitle: String = "",
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            if (subtitle.isNotBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
