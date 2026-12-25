package org.telegram.debug

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.*
import org.telegram.messenger.CacheByChatsController
import org.telegram.messenger.DownloadController
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.NotificationsController
import org.telegram.messenger.SharedConfig
import org.telegram.ui.expressive.*

/**
 * Settings and login: a choice acts at once, files go only after a question, and nothing that was typed is lost. Nobody is
 * signed in, and what is changed here is put back.
 */
internal fun ReadOnlyDialogsCheck.checkSettingsPages(activity: Activity) {
    page(activity, "home", "关于") {
        ExpressiveSettingsScreen(
            listOf(SettingsAccountInfo(0, 701L, "测试账号一", "+86 13800138000", active = true), SettingsAccountInfo(1, 702L, "测试账号二", username = "@tester2")),
            onOpen = {}, onSwitchAccount = {}, onAddAccount = {}, onLogout = {}
        )
    }
    checkChatChoices(activity)
    checkNotificationChoices(activity)
    checkFilesAndDownloads(activity)
    checkLanguagePage(activity)
    checkFolderEditor(activity)
    checkPasscodeTyped(activity)
    checkLoginPage(activity)
    checkScannerFits(activity)
}

private fun Activity.shotSize() = if (resources.configuration.screenWidthDp < 600) "phone" else "tablet"

private fun ReadOnlyDialogsCheck.page(activity: Activity, name: String, shows: String, content: @Composable ColumnScope.() -> Unit) {
    show(activity, content)
    await("the page: $name") { has(shows) }
    SystemClock.sleep(300)
    settle()
    keepShot("settings-$name-${activity.shotSize()}")
}

/** Scrolls on until [text] is there. */
internal fun ReadOnlyDialogsCheck.reach(text: String) {
    repeat(10) {
        if (has(text)) return
        nodes().firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        settle()
    }
    check(has(text)) { "Cannot find $text" }
}

private fun ReadOnlyDialogsCheck.box(text: String) = Rect().also { nodes().first { node -> node.text?.toString() == text }.getBoundsInScreen(it) }

private fun ReadOnlyDialogsCheck.checkChatChoices(activity: Activity) {
    var theme by mutableStateOf(ExpressiveThemeMode.System)
    var filtering by mutableStateOf(false)
    page(activity, "chat", "主题") {
        if (filtering) ExpressiveAdFilterSettingsScreen(0)
        else ExpressiveChatSettingsScreen(0, { filtering = true }, theme, { theme = it }, true, {})
    }
    tap(ExpressiveThemeMode.Dark.label)
    await("another theme is chosen") { theme == ExpressiveThemeMode.Dark }
    /** Taps the switch called [title], sees that [value] follows, and puts it back. */
    fun turns(title: String, value: () -> Boolean, put: (Boolean) -> Unit) {
        val before = value()
        reach(title)
        try {
            tap(title)
            await("the switch acts at once: $title") { value() != before }
        } finally { runOnMainSync { put(before) } }
    }
    turns("发送前二次确认", ::readExpressiveConfirmBeforeSend) { writeExpressiveConfirmBeforeSend(it) }
    reach(SettingsSubSection.AdFilter.title)
    tap(SettingsSubSection.AdFilter.title)
    await("chat settings open the local filter") { has("启用广告过滤") && has("拦截广告消息通知") }
    reach("添加规则")
    tap("添加规则")
    await("a new rule starts as a global keyword") { has("所有会话") && has("关键词") }
    tap("取消")
    runOnMainSync { filtering = false }
    await("chat settings are back") { has("主题") }
    turns("防撤回（保留已删消息）", { SharedConfig.antiDeleteEnabled }) { SharedConfig.setAntiDeleteEnabled(it) }
    turns("阅后即焚重复查看", { SharedConfig.repeatViewOnceEnabled }) { SharedConfig.setRepeatViewOnceEnabled(it) }
}

private fun ReadOnlyDialogsCheck.checkNotificationChoices(activity: Activity) {
    val controller = NotificationsController.getInstance(0)
    val prefs = MessagesController.getNotificationsSettings(0)
    val kinds = listOf(NotificationsController.TYPE_PRIVATE, NotificationsController.TYPE_GROUP, NotificationsController.TYPE_CHANNEL)
    fun on() = kinds.map { controller.isGlobalNotificationsEnabled(it) }
    val before = on()
    val reactions = listOf("EnableReactionsMessages", "EnableReactionsStories").associateWith { prefs.getBoolean(it, true) }
    page(activity, "notifications", "消息通知") { ExpressiveNotificationsSettingsScreen(0) }
    if (before.none { it }) return // The switch would turn them on, which is not what is checked here.
    try {
        tap("消息通知")
        await("one switch turns all of them off") { on().none { it } }
        tap("消息通知")
        await("they come back as they were") { on() == before }
    } finally {
        runOnMainSync {
            kinds.zip(before).forEach { (kind, on) -> controller.setGlobalNotificationsEnabled(kind, if (on) 0 else Int.MAX_VALUE) }
            prefs.edit().apply { reactions.forEach { (key, on) -> putBoolean(key, on) } }.remove("expressive_kinds_before_off").apply()
        }
    }
}

private fun ReadOnlyDialogsCheck.checkFilesAndDownloads(activity: Activity) {
    val downloads = DownloadController.getInstance(0)
    val before = DownloadNetwork.entries.associateWith { it.preset(downloads).enabled }
    val cache = MessagesController.getInstance(0).cacheByChatsController
    val kept = cache.getKeepMedia(CacheByChatsController.KEEP_MEDIA_TYPE_USER)
    page(activity, "data", "缓存") { ExpressiveDataStorageScreen(0, onOpenProxy = {}) }
    await("the cache is counted") { has("清理") || has("重试") }
    if (kept != CacheByChatsController.KEEP_MEDIA_ONE_DAY) {
        reach("私聊")
        tap("私聊")
        await("how long to keep them") { has("1 天") }
        tap("1 天")
        await("asked before files go") { has("清除更早的") }
        keepShot("settings-keep-less-${activity.shotSize()}")
        tap("取消")
        check(cache.getKeepMedia(CacheByChatsController.KEEP_MEDIA_TYPE_USER) == kept) { "Less is kept although nobody agreed" }
    }
    fun shown(network: DownloadNetwork) = network.preset(downloads).run { enabled && isEnabled() }
    try {
        DownloadNetwork.entries.forEach { network ->
            reach(network.label)
            if (shown(network)) tap(network.label)
        }
        await("nothing comes by itself on any network") { DownloadNetwork.entries.none(::shown) && !ChatAutoDownloadCoordinator.currentPolicy(0).enabled }
        DownloadNetwork.entries.forEach { reach(it.label); tap(it.label) }
        await("files come by themselves again") { ChatAutoDownloadCoordinator.currentPolicy(0).enabled }
    } finally { runOnMainSync { before.forEach { (network, on) -> network.turn(0, on) } } }
    val boost = SharedConfig.downloadSpeedBoostMode
    try {
        reach("下载加速")
        tap("下载加速")
        await("how much faster") { has("极速") }
        tap("极速")
        await("downloads are faster") { SharedConfig.downloadSpeedBoostMode == SharedConfig.DOWNLOAD_SPEED_BOOST_EXTREME }
    } finally { runOnMainSync { SharedConfig.setDownloadSpeedBoostMode(boost) } }
}

private fun ReadOnlyDialogsCheck.checkLanguagePage(activity: Activity) {
    page(activity, "language", "English") { ExpressiveLanguageSettingsScreen(0) {} }
    if (LocaleController.usesBundledChinese()) {
        val chosen = Rect().also { nodes().first { node -> node.contentDescription?.toString() == "当前语言" }.getBoundsInScreen(it) }
        val near = (36 * activity.resources.displayMetrics.density).toInt()
        check(kotlin.math.abs(chosen.centerY() - box("简体中文").centerY()) < near) { "The page is in Chinese, but the check is elsewhere" }
        check(box("简体中文").top < box("English").top) { "Chinese is not at the top" }
    }
    search("没有这样的语言")
    await("nothing found") { has("没有找到这种语言。") }
}

private fun ReadOnlyDialogsCheck.checkFolderEditor(activity: Activity) {
    val controller = MessagesController.getInstance(0)
    val folder = MessagesController.DialogFilter().apply { id = 71; name = "工作"; order = 71; flags = MessagesController.DIALOG_FILTER_FLAG_GROUPS; alwaysShow.add(5L) }
    try {
        runOnMainSync { controller.dialogFilters.add(folder) }
        page(activity, "folders", "工作") { ExpressiveFoldersSettingsScreen(0) }
        tap("工作")
        await("the folder is open") { has("编辑文件夹") }
        keepShot("settings-folder-${activity.shotSize()}")
        search("同事")
        // The first one can only close the keyboard.
        repeat(2) { if (!has("放弃修改？")) { uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); settle() } }
        await("asked before the name is lost") { has("放弃修改？") }
        tap("取消")
        await("the name is still there") { !has("放弃修改？") && searchText() == "同事" }
        tap("总是包含")
        await("the chats to choose from") { has("用户 5") }
        keepShot("settings-folder-chats-${activity.shotSize()}")
        tap("用户 5")
        tap("完成")
        await("back in the folder") { has("编辑文件夹") }
        reach("总是排除")
        check(nodes().count { it.text?.toString() == "选择" } == 2) { "Somebody is still chosen" }
        tap("取消")
        await("asked once more") { has("放弃修改？") }
        tap("放弃")
        await("the folder is closed") { !has("编辑文件夹") }
        check(5L in folder.alwaysShow && folder.name == "工作") { "It changed without being saved" }
    } finally { runOnMainSync { controller.dialogFilters.remove(folder) } }
}

private fun ReadOnlyDialogsCheck.checkPasscodeTyped(activity: Activity) {
    if (SharedConfig.passcodeHash.isNotEmpty()) return // Somebody uses the app with a passcode of their own.
    val capture = SharedConfig.allowScreenCapture
    var opened = false
    /** Not search(): the field is empty again as soon as the digits were tried. */
    fun type(digits: String) {
        nodes().first { it.className == "android.widget.EditText" }.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, digits) }
        )
        settle()
    }
    try {
        runOnMainSync { saveNewPasscode(0, SharedConfig.PASSCODE_TYPE_PIN, "1234") }
        page(activity, "locked", "应用已锁定") { ExpressivePasscodeGate { opened = true } }
        type("4321")
        await("a wrong one is said to be wrong") { has("密码错误，请重试") }
        check(!opened) { "A wrong passcode opens the app" }
        type("1234")
        await("the last digit opens the app") { opened }
    } finally {
        runOnMainSync {
            SharedConfig.passcodeHash = ""
            SharedConfig.passcodeSalt = byteArrayOf()
            SharedConfig.appLocked = false
            SharedConfig.isWaitingForPasscodeEnter = false
            SharedConfig.badPasscodeTries = 0
            SharedConfig.passcodeRetryInMs = 0
            SharedConfig.allowScreenCapture = capture
            SharedConfig.saveConfig()
            ExpressiveSecureState.bump()
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.didSetPasscode)
        }
    }
}

private fun ReadOnlyDialogsCheck.checkLoginPage(activity: Activity) {
    page(activity, "login", "获取验证码") { ExpressiveAuthScreen(accountSlot = 1, canCancel = true) {} }
    check(nodes().count { it.className == "android.widget.EditText" } == 1) { "The number is asked for in more than one part" }
    check(searchText().let { it.isEmpty() || it.matches(Regex("\\d+ ")) }) { "The number does not start with the code of the country: ${searchText()}" }
}

private fun ReadOnlyDialogsCheck.checkScannerFits(activity: Activity) {
    page(activity, "scanner", "扫描登录二维码") { QrScannerDialog({}, {}) }
    val cancel = box("取消")
    check(cancel.height() > 0 && cancel.bottom <= activity.window.decorView.height) { "The buttons are out of view: $cancel" }
}
