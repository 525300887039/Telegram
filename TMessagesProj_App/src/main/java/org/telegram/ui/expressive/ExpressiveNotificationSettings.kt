package org.telegram.ui.expressive

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.tl.TL_account

private const val KEEP_ALIVE = "pushService"
private const val BACKGROUND_CONNECTION = "pushConnection"
private const val KINDS_BEFORE = "expressive_kinds_before_off"

/** What there is news of, each kind with a switch of its own. */
internal enum class NotifyKind(val label: String) {
    Private(ExSettings.privateChats), Groups(ExSettings.group), Channels(ExSettings.channel), Reactions(ExSettings.reactionsToMyMessages)
}

/** What the switch over all kinds turns on: those that were on before it turned them off, or all of them. */
internal fun notifyKindsToRestore(before: Set<String>?): List<NotifyKind> =
    NotifyKind.entries.filter { it.name in before.orEmpty() }.ifEmpty { NotifyKind.entries }

/** Why there may be no news once the app is left. */
internal enum class NotifyTrouble(val text: String) {
    NotAllowed(ExSettings.systemNotificationsAreDisabledYouWon),
    Restricted(ExSettings.youMayMissNewMessagesWhen),
    NoPush(ExSettings.youMayMissNewMessagesWhen)
}

/** The first thing to put right. Without it the others would not help. */
internal fun notifyTrouble(allowed: Boolean, restricted: Boolean, push: Boolean, keptAlive: Boolean): NotifyTrouble? = when {
    !allowed -> NotifyTrouble.NotAllowed
    restricted -> NotifyTrouble.Restricted
    !push && !keptAlive -> NotifyTrouble.NoPush
    else -> null
}

/** What the system and the push service let through at the moment. */
private class NotifyReach(context: Context, slot: Int) {
    private val push = runCatching { ApplicationLoader.getPushProvider() }.getOrNull()
    private val pushAvailable = runCatching { push?.hasServices() == true }.getOrDefault(false)
    private val hasToken = !SharedConfig.pushString.isNullOrBlank() && push?.getPushType() == SharedConfig.pushType
    private val registering = MessagesController.getInstance(slot).registeringForPush
    private val registered = UserConfig.getInstance(slot).isRegisteredForPush

    val restricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && context.getSystemService(ActivityManager::class.java).isBackgroundRestricted
    val batterySaved = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
        !context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    val fullScreenCalls = Build.VERSION.SDK_INT < 34 || context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()
    val keepAlive = ApplicationLoader.isPushServiceEnabled()
    val connected = ConnectionsManager.getInstance(slot).isPushConnectionEnabled
    val trouble = notifyTrouble(
        allowed = hasPostNotificationsPermission(context), restricted = restricted,
        push = pushAvailable && hasToken && (registered || registering), keptAlive = keepAlive && connected && !batterySaved
    )
    val pushState: String = listOfNotNull(
        ExSettings.unavailable(push?.logTitle ?: ExSettings.systemPush).takeIf { !pushAvailable },
        when {
            SharedConfig.pushStringStatus.contains("FAILED", ignoreCase = true) -> ExSettings.failedToObtainDeviceToken
            !hasToken -> ExSettings.deviceTokenNotObtained
            else -> null
        },
        when {
            registering -> ExSettings.accountIsRegistering
            hasToken && registered -> null
            else -> ExSettings.accountRegistrationIsnTConfirmedYet
        }
    ).joinToString("，").ifEmpty { ExSettings.normal }
}

/** Saves for all accounts what goes on in the background, and begins or ends it. Says what went wrong with that. */
private fun saveBackgroundSetting(key: String, on: Boolean): ActionNote? {
    val prefs = MessagesController.getGlobalNotificationsSettings()
    val before = prefs.all[key] as? Boolean
    if (!prefs.edit().putBoolean(key, on).commit()) {
        prefs.edit().run { if (before == null) remove(key) else putBoolean(key, before) }.apply()
        return ActionNote(ExSettings.failedToSaveBackgroundSettingsPlease, failed = true)
    }
    val begun = runCatching { if (key == KEEP_ALIVE) ApplicationLoader.startPushService() else ConnectionsManager.refreshPushConnections() }
    return if (begun.isFailure) ActionNote(ExSettings.savedRestartTheAppToTake, failed = true) else null
}

private fun isNotified(slot: Int, kind: NotifyKind): Boolean = when (kind) {
    NotifyKind.Private -> NotificationsController.getInstance(slot).isGlobalNotificationsEnabled(NotificationsController.TYPE_PRIVATE)
    NotifyKind.Groups -> NotificationsController.getInstance(slot).isGlobalNotificationsEnabled(NotificationsController.TYPE_GROUP)
    NotifyKind.Channels -> NotificationsController.getInstance(slot).isGlobalNotificationsEnabled(NotificationsController.TYPE_CHANNEL)
    NotifyKind.Reactions -> MessagesController.getNotificationsSettings(slot).run { getBoolean("EnableReactionsMessages", true) || getBoolean("EnableReactionsStories", true) }
}

private fun setNotified(slot: Int, kind: NotifyKind, on: Boolean) {
    val controller = NotificationsController.getInstance(slot)
    val until = if (on) 0 else Int.MAX_VALUE
    when (kind) {
        NotifyKind.Private -> controller.setGlobalNotificationsEnabled(NotificationsController.TYPE_PRIVATE, until)
        NotifyKind.Groups -> controller.setGlobalNotificationsEnabled(NotificationsController.TYPE_GROUP, until)
        NotifyKind.Channels -> controller.setGlobalNotificationsEnabled(NotificationsController.TYPE_CHANNEL, until)
        NotifyKind.Reactions -> {
            MessagesController.getNotificationsSettings(slot).edit().putBoolean("EnableReactionsMessages", on).putBoolean("EnableReactionsStories", on).apply()
            controller.updateServerNotificationsSettings(NotificationsController.TYPE_REACTIONS_MESSAGES)
            controller.deleteNotificationChannelGlobal(NotificationsController.TYPE_REACTIONS_MESSAGES)
        }
    }
}

/** The server sends these messages, or does not. The switch goes back if it did not take the change. */
private fun setContactJoined(slot: Int, want: Boolean, onChange: (ActionNote?) -> Unit) {
    val prefs = MessagesController.getNotificationsSettings(slot)
    fun save(on: Boolean) {
        prefs.edit().putBoolean("EnableContactJoined", on).apply()
        MessagesController.getInstance(slot).enableJoined = on
    }
    save(want)
    onChange(null)
    ConnectionsManager.getInstance(slot).sendRequest(TL_account.setContactSignUpNotification().apply { silent = !want }) { _, error ->
        if (error != null) AndroidUtilities.runOnUIThread {
            if (prefs.getBoolean("EnableContactJoined", true) == want) save(!want)
            onChange(ActionNote(failureText(ExpressiveRpcException(error.code, error.text.orEmpty()), ExSettings.couldnTSaveSetting), failed = true))
        }
    }
}

/** Opens the first of these pages of the system that this device has. */
private fun Context.openSystemPage(vararg pages: Intent) {
    pages.firstOrNull { page -> runCatching { startActivity(page.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess }
}

private fun Context.appPage() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))

private fun Context.openNotificationPage() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) openSystemPage(appPage())
    else openSystemPage(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName), appPage())
}

/** From Android 12 on the page of the app has this. Before, there is only a list of all apps for it. */
private fun Context.openBatteryPage() {
    if (Build.VERSION.SDK_INT in Build.VERSION_CODES.M until Build.VERSION_CODES.S) openSystemPage(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), appPage())
    else openSystemPage(appPage())
}

@Composable
internal fun ExpressiveNotificationsSettingsScreen(accountSlot: Int) {
    val context = LocalContext.current
    // Nothing of what this page shows tells of a change by itself. Each time that there may be one, all of it is read again.
    var changes by remember { mutableIntStateOf(0) }
    val note = remember(accountSlot) { mutableStateOf<ActionNote?>(null) }
    fun changed(news: ActionNote?) { note.value = news; changes++ }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, accountSlot) {
        val back = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) changes++ }
        val center = NotificationCenter.getInstance(accountSlot)
        val delegate = NotificationCenter.NotificationCenterDelegate { _, _, _ -> changes++ }
        lifecycle.addObserver(back)
        center.addObserver(delegate, NotificationCenter.notificationsSettingsUpdated)
        center.addObserver(delegate, NotificationCenter.didUpdateConnectionState)
        onDispose {
            lifecycle.removeObserver(back)
            center.removeObserver(delegate, NotificationCenter.notificationsSettingsUpdated)
            center.removeObserver(delegate, NotificationCenter.didUpdateConnectionState)
        }
    }
    val reach = remember(accountSlot, changes) { NotifyReach(context, accountSlot) }
    SettingsPage({ ActionNoteLine(note) }) {
        reach.trouble?.let { TroubleLine(it, reach.batterySaved, ::changed) }
        NotifyKindLines(accountSlot, changes, ::changed)
        SettingsHeading(ExSettings.whileUsingTheApp)
        PrefLine(ExSettings.notificationSound, accountSlot, "EnableInAppSounds", changes, ::changed)
        PrefLine(ExSettings.vibrate, accountSlot, "EnableInAppVibrate", changes, ::changed)
        PrefLine(ExSettings.showNewMessagesFromOtherChats, accountSlot, "EnableInAppPopup", changes, ::changed)
        PrefLine(ExSettings.inChatSound, accountSlot, "EnableInChatSound", changes, ::changed) { NotificationsController.getInstance(accountSlot).setInChatSoundEnabled(it) }
        HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        ResetLine(accountSlot, ::changed)
        DiagnosisLines(reach, ::changed)
    }
}

/** What is wrong, and the way to put it right. */
@Composable
private fun TroubleLine(trouble: NotifyTrouble, batterySaved: Boolean, onChange: (ActionNote?) -> Unit) {
    val context = LocalContext.current
    val askSystem = LocalNotificationPermissionRequester.current
    val scope = rememberCoroutineScope()
    fun putRight() {
        when (trouble) {
            NotifyTrouble.NotAllowed -> scope.launch {
                fun asksAgain() = (context as? Activity)?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.POST_NOTIFICATIONS) } == true
                val asked = asksAgain()
                // After it was refused twice the system does not ask any more. Then only its settings help.
                if (askSystem?.invoke() != true && !asked && !asksAgain()) context.openNotificationPage()
                onChange(null)
            }
            NotifyTrouble.Restricted -> context.openSystemPage(context.appPage())
            NotifyTrouble.NoPush -> {
                onChange(saveBackgroundSetting(KEEP_ALIVE, true) ?: saveBackgroundSetting(BACKGROUND_CONNECTION, true))
                if (batterySaved) context.openBatteryPage()
            }
        }
    }
    Surface(Modifier.fillMaxWidth().padding(bottom = 4.dp), RoundedCornerShape(14.dp), MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(trouble.text, Modifier.weight(1f).padding(vertical = 12.dp), style = MaterialTheme.typography.bodyMedium)
            TextButton(::putRight) { Text(Ex.open) }
        }
    }
}

@Composable
private fun NotifyKindLines(slot: Int, changes: Int, onChange: (ActionNote?) -> Unit) {
    val prefs = remember(slot) { MessagesController.getNotificationsSettings(slot) }
    val on = remember(slot, changes) { NotifyKind.entries.filter { isNotified(slot, it) } }
    SwitchLine(ExSettings.messageNotifications, on.isNotEmpty()) { want ->
        if (want) {
            notifyKindsToRestore(prefs.getStringSet(KINDS_BEFORE, null)).forEach { setNotified(slot, it, true) }
            prefs.edit().remove(KINDS_BEFORE).apply()
        } else {
            prefs.edit().putStringSet(KINDS_BEFORE, on.mapTo(HashSet()) { it.name }).apply()
            on.forEach { setNotified(slot, it, false) }
        }
        onChange(null)
    }
    Column(Modifier.padding(start = 16.dp)) {
        NotifyKind.entries.forEach { kind -> SwitchLine(kind.label, kind in on) { setNotified(slot, kind, it); onChange(null) } }
        PrefLine(ExGroup.pin, slot, "PinnedMessages", changes, onChange)
        SwitchLine(ExSettings.contactJoinedTelegram, remember(slot, changes) { prefs.getBoolean("EnableContactJoined", true) }) { setContactJoined(slot, it, onChange) }
    }
    SwitchLine(ExSettings.appIconUnreadBadge, remember(slot, changes) { NotificationsController.getInstance(slot).showBadgeNumber }) { want ->
        prefs.edit().putBoolean("badgeNumber", want).apply()
        NotificationsController.getInstance(slot).run { showBadgeNumber = want; updateBadge() }
        onChange(null)
    }
}

@Composable
private fun PrefLine(title: String, slot: Int, key: String, changes: Int, onChange: (ActionNote?) -> Unit, after: (Boolean) -> Unit = {}) {
    val prefs = remember(slot) { MessagesController.getNotificationsSettings(slot) }
    SwitchLine(title, remember(slot, key, changes) { prefs.getBoolean(key, true) }) { want ->
        prefs.edit().putBoolean(key, want).apply()
        after(want)
        onChange(null)
    }
}

@Composable
private fun ResetLine(slot: Int, onChange: (ActionNote?) -> Unit) {
    val scope = rememberCoroutineScope()
    var asking by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    SettingsLine(if (busy) ExSettings.resetting else ExSettings.resetAllNotificationSettings, tint = MaterialTheme.colorScheme.error, enabled = !busy) { asking = true }
    if (asking) AskDialog(ExSettings.resetAllNotificationSettings2, Ex.reset, onAction = {
        asking = false
        busy = true
        scope.launch {
            runCatching { sendExpressiveRpc(slot, TL_account.resetNotifySettings()) }.onSuccess {
                MessagesController.getInstance(slot).enableJoined = true
                MessagesController.resetNotificationSettings(slot, MessagesController.getNotificationsSettings(slot)).apply()
                MessagesStorage.getInstance(slot).updateMutedDialogsFiltersCounters()
                onChange(ActionNote(ExSettings.notificationSettingsResetToDefaults))
            }.onFailure { onChange(ActionNote(failureText(it, ExSettings.resetFailed), failed = true)) }
            busy = false
        }
    }, onDismiss = { asking = false }, dangerous = true) { Text(ExSettings.notificationSettingsAndPerChatMutes) }
}

/** What only counts when news does not come. */
@Composable
private fun DiagnosisLines(reach: NotifyReach, onChange: (ActionNote?) -> Unit) {
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf(false) }
    SettingsLine(ExSettings.diagnostics, end = {
        Icon(if (open) ExpressiveIcons.ArrowUp else ExpressiveIcons.ArrowDown, if (open) ExSettings.collapse else ExSettings.expand, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }) { open = !open }
    if (!open) return
    SettingsLine(ExSettings.pushChannelStatus, about = reach.pushState)
    SwitchLine(ExSettings.backgroundKeepAliveService, reach.keepAlive, about = ExSettings.appliesToAllAccountsSystemMay) { onChange(saveBackgroundSetting(KEEP_ALIVE, it)) }
    SwitchLine(ExSettings.backgroundNetworkConnection, reach.connected, about = ExSettings.appliesToAllAccountsMayIncrease) { onChange(saveBackgroundSetting(BACKGROUND_CONNECTION, it)) }
    if (reach.batterySaved) SettingsLine(ExSettings.batteryOptimization, about = ExSettings.systemMayDelayNotificationsToSave, value = ExSettings.openSettings) { context.openBatteryPage() }
    if (reach.restricted) SettingsLine(ExSettings.backgroundRunning, about = ExSettings.restrictedBySystemNotificationsMayBe, value = ExSettings.openSettings) { context.openSystemPage(context.appPage()) }
    if (!reach.fullScreenCalls) SettingsLine(ExSettings.fullscreenIncomingCalls, about = ExSettings.systemPermissionDeniedCallsOnLock, value = ExSettings.openSettings) {
        context.openSystemPage(Intent("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT", Uri.fromParts("package", context.packageName, null)), context.appPage())
    }
}
