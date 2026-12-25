package org.telegram.ui.expressive

import android.os.Build
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import org.telegram.messenger.SharedConfig

/** How the app looks, how its chats behave, and what this device keeps of messages that are gone. */
@Composable
internal fun ExpressiveChatSettingsScreen(
    accountSlot: Int,
    onOpenAdFilter: () -> Unit,
    themeMode: ExpressiveThemeMode,
    onThemeMode: (ExpressiveThemeMode) -> Unit,
    dynamicColor: Boolean,
    onDynamicColor: (Boolean) -> Unit
) = SettingsPage {
    ChoiceLine("主题") { ExpressiveThemeMode.entries.forEach { mode -> ChoiceChip(mode.label, themeMode == mode) { onThemeMode(mode) } } }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) SwitchLine("跟随系统壁纸配色", dynamicColor, onChange = onDynamicColor)
    AppearanceLines()
    val prefs = rememberExpressivePreferences()
    SwitchLine("发送前二次确认", prefs.confirmBeforeSend) { writeExpressiveConfirmBeforeSend(it) }
    SwitchLine("自动标为已读", prefs.autoMarkRead, about = "包括看过的 @ 和回应") { writeExpressiveAutoMarkRead(it) }
    SettingsHeading("消息过滤")
    AdFilterSettingsLine(accountSlot, onOpenAdFilter)
    SettingsHeading("撤回和受保护的消息")
    KeptMessagesLines()
}

@Composable
private fun KeptMessagesLines() {
    var keepDeleted by remember { mutableStateOf(SharedConfig.antiDeleteEnabled) }
    SwitchLine("防撤回（保留已删消息）", keepDeleted, about = "只在本机保留") { SharedConfig.setAntiDeleteEnabled(it); keepDeleted = it }
    var keepMedia by remember { mutableStateOf(SharedConfig.keepDeletedMediaEnabled) }
    SwitchLine("保留被删媒体文件", keepMedia && keepDeleted, enabled = keepDeleted) { SharedConfig.setKeepDeletedMediaEnabled(it); keepMedia = it }
    var viewAgain by remember { mutableStateOf(SharedConfig.repeatViewOnceEnabled) }
    SwitchLine("阅后即焚重复查看", viewAgain) { SharedConfig.setRepeatViewOnceEnabled(it); viewAgain = it }
    KeepArchiveLine()
    var copy by remember { mutableStateOf(SharedConfig.protectedContentCopySaveEnabled) }
    SwitchLine("受保护内容允许复制保存", copy) { SharedConfig.setProtectedContentCopySaveEnabled(it); copy = it }
    var send by remember { mutableStateOf(SharedConfig.protectedContentSendCopyEnabled) }
    SwitchLine("受保护内容允许转发副本", send, about = "作为新消息发出") { SharedConfig.setProtectedContentSendCopyEnabled(it); send = it }
    var capture by remember { mutableStateOf(SharedConfig.disableFlagSecureEnabled) }
    SwitchLine("允许在受保护页面截屏", capture) { SharedConfig.setDisableFlagSecureEnabled(it); ExpressiveSecureState.bump(); capture = it }
}

/** For how many days what was deleted stays here. 0 is for ever. */
@Composable
private fun KeepArchiveLine() {
    fun label(days: Int) = if (days == 0) "永久" else "$days 天"
    fun reach(days: Int) = if (days == 0) Int.MAX_VALUE else days
    var kept by remember { mutableIntStateOf(SharedConfig.localArchiveRetentionDays) }
    var asked by remember { mutableStateOf<Int?>(null) }
    fun keep(days: Int) { SharedConfig.setLocalArchiveRetentionDays(days); kept = days }
    // What is older goes at once, and nothing brings it back.
    MenuLine("以上消息在本机保留", listOf(7, 30, 90, 0), kept, ::label) { if (reach(it) < reach(kept)) asked = it else keep(it) }
    asked?.let { days ->
        AskDialog("只保留 ${label(days)}？", "清除更早的", onAction = { asked = null; keep(days) }, onDismiss = { asked = null }, dangerous = true) {
            Text("本机留下的已删除消息里，超过 ${label(days)}的会马上清除，无法恢复。")
        }
    }
}
