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
    ChoiceLine(ExSettings.theme) { ExpressiveThemeMode.entries.forEach { mode -> ChoiceChip(mode.label, themeMode == mode) { onThemeMode(mode) } } }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) SwitchLine(ExSettings.followSystemWallpaperColors, dynamicColor, onChange = onDynamicColor)
    AppearanceLines()
    val prefs = rememberExpressivePreferences()
    SwitchLine(ExSettings.confirmBeforeSending, prefs.confirmBeforeSend) { writeExpressiveConfirmBeforeSend(it) }
    SwitchLine(ExSettings.autoMarkAsRead, prefs.autoMarkRead, about = ExSettings.includingViewedMentionsAndReactions) { writeExpressiveAutoMarkRead(it) }
    SettingsHeading(ExSettings.messageFilter)
    AdFilterSettingsLine(accountSlot, onOpenAdFilter)
    SettingsHeading(ExSettings.deletedProtectedMessages)
    KeptMessagesLines()
}

@Composable
private fun KeptMessagesLines() {
    var keepDeleted by remember { mutableStateOf(SharedConfig.antiDeleteEnabled) }
    SwitchLine(ExSettings.antiDeleteKeepDeletedMessages, keepDeleted, about = ExSettings.keepLocallyOnly) { SharedConfig.setAntiDeleteEnabled(it); keepDeleted = it }
    var keepMedia by remember { mutableStateOf(SharedConfig.keepDeletedMediaEnabled) }
    SwitchLine(ExSettings.keepDeletedMediaFiles, keepMedia && keepDeleted, enabled = keepDeleted) { SharedConfig.setKeepDeletedMediaEnabled(it); keepMedia = it }
    var viewAgain by remember { mutableStateOf(SharedConfig.repeatViewOnceEnabled) }
    SwitchLine(ExSettings.replayViewOnceMedia, viewAgain) { SharedConfig.setRepeatViewOnceEnabled(it); viewAgain = it }
    KeepArchiveLine()
    var copy by remember { mutableStateOf(SharedConfig.protectedContentCopySaveEnabled) }
    SwitchLine(ExSettings.allowCopyingSavingProtectedContent, copy) { SharedConfig.setProtectedContentCopySaveEnabled(it); copy = it }
    var send by remember { mutableStateOf(SharedConfig.protectedContentSendCopyEnabled) }
    SwitchLine(ExSettings.allowForwardingCopiesOfProtectedContent, send, about = ExSettings.sendAsNewMessage) { SharedConfig.setProtectedContentSendCopyEnabled(it); send = it }
    var capture by remember { mutableStateOf(SharedConfig.disableFlagSecureEnabled) }
    SwitchLine(ExSettings.allowScreenshotsOnProtectedScreens, capture) { SharedConfig.setDisableFlagSecureEnabled(it); ExpressiveSecureState.bump(); capture = it }
}

/** For how many days what was deleted stays here. 0 is for ever. */
@Composable
private fun KeepArchiveLine() {
    fun label(days: Int) = if (days == 0) ExSettings.forever else ExSettings.days(days)
    fun reach(days: Int) = if (days == 0) Int.MAX_VALUE else days
    var kept by remember { mutableIntStateOf(SharedConfig.localArchiveRetentionDays) }
    var asked by remember { mutableStateOf<Int?>(null) }
    fun keep(days: Int) { SharedConfig.setLocalArchiveRetentionDays(days); kept = days }
    // What is older goes at once, and nothing brings it back.
    MenuLine(ExSettings.messagesAboveAreKeptLocally, listOf(7, 30, 90, 0), kept, ::label) { if (reach(it) < reach(kept)) asked = it else keep(it) }
    asked?.let { days ->
        AskDialog(ExSettings.keepOnly(label(days)), ExSettings.clearOlder, onAction = { asked = null; keep(days) }, onDismiss = { asked = null }, dangerous = true) {
            Text(ExSettings.locallyKeptDeletedMessagesOlderThan(label(days)))
        }
    }
}
