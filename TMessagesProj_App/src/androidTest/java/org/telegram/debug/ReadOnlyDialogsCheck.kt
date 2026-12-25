package org.telegram.debug

import org.telegram.ui.expressive.*
import org.telegram.messenger.checkNotificationRestart
import org.telegram.messenger.checkCacheRace
import org.telegram.messenger.checkForumStorage

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import org.telegram.messenger.ExpressiveHostBridge
import org.telegram.messenger.LocaleController
import org.telegram.messenger.UserConfig
import java.io.File

/** Platform instrumentation only; fixtures never enter UserConfig, storage or controllers. */
class ReadOnlyDialogsCheck : Instrumentation() {
    private var fixtureMounted = false
    private var layoutCheck: String? = null
    private var chatCheck: String? = null
    /** While working on something: only the parts of a suite that have this in their name. */
    internal var onlyParts: String? = null
    internal var skipVideoForEmulator = false
    /** MuMu's bundled IME never creates a TYPE_INPUT_METHOD window; opt-in skip of keyboard-geometry checks only. */
    internal var skipImeForEmulator = false
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        layoutCheck = arguments?.getString("layout"); chatCheck = arguments?.getString("chat")
        onlyParts = arguments?.getString("part")
        skipVideoForEmulator = arguments?.getString("video") == "known-api21-gldma-blocker"
        skipImeForEmulator = arguments?.getString("ime") == "known-mumu-no-keyboard-window"
        check(!skipVideoForEmulator || android.os.Build.VERSION.SDK_INT == 21)
        start()
    }
    override fun onStart() {
        val result = Bundle()
        val originalRtl = LocaleController.isRTL
        var resultCode = Activity.RESULT_OK
        try {
            runChecks()
            result.putString("stream", if (chatCheck != null)
                "PASS cached chat $chatCheck: isolated database/fixtures and local drafts. No authenticated-data or server-send validation.\n"
            else if (layoutCheck != null)
                "PASS 200% $layoutCheck layout: host navigation mirrored, composer visible above IME, long read-only names and unread badges contained. Synthetic direction/rows; screenshots require visual review.\n"
            else "PASS fixture UI: per-account query/filter/scroll, tab restore, stable row keys, unread updates, duplicate names, logout cleanup and slot reuse. No authenticated-data validation.\n")
        } catch (failure: Throwable) {
            if (fixtureMounted) {
                uiAutomation.takeScreenshot()?.let { image ->
                    File(targetContext.filesDir, "readonly-failure.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }
            resultCode = Activity.RESULT_CANCELED
            result.putString("stream", "FAIL ${failure.stackTraceToString()}\n")
        } finally {
            runOnMainSync { LocaleController.isRTL = originalRtl }
        }
        finish(resultCode, result)
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    private fun runChecks() {
        if (layoutCheck != null) sendStatus(0, Bundle().apply { putString("stream", "Layout: loading configuration\n") })
        runOnMainSync { for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) UserConfig.getInstance(a).loadConfig() }
        check((0 until UserConfig.MAX_ACCOUNT_COUNT).none { UserConfig.getInstance(it).isClientActivated }) {
            "Use a signed-out test device. This check refuses to replace a logged-in screen."
        }
        val selectedBefore = UserConfig.selectedAccount
        layoutCheck?.let { direction ->
            check(direction == "ltr" || direction == "rtl")
            check(targetContext.resources.configuration.fontScale == 2f) { "Set the test device font_scale to 2.0" }
        }
        if (layoutCheck != null) sendStatus(0, Bundle().apply { putString("stream", "Layout: starting host\n") })
        if (chatCheck == "notification-seed" || chatCheck == "notification-restore") {
            checkNotificationRestart(chatCheck == "notification-restore")
            check(UserConfig.selectedAccount == selectedBefore)
            return
        }
        if (chatCheck == "navigation") {
            checkLauncherNavigation()
            check(UserConfig.selectedAccount == selectedBefore)
            return
        }
        val activity = startActivitySync(Intent("org.telegram.messenger.DEBUG_EXPRESSIVE")
            .setClassName(targetContext.packageName, "org.telegram.ui.expressive.ExpressiveActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        await("debug page") { nodes().any { it.text?.toString() == "真实会话" } }
        tap("真实会话")
        await("actual signed-out source") { has("尚未登录账号，无法显示真实会话") }
        if (chatCheck != null) {
            fixtureMounted = true
            when (chatCheck) {
                "fixture", "restore" -> checkCachedChat(activity, chatCheck == "restore")
                "history" -> { checkHistoryRaces(); checkCachedExistence(); checkCachedHistory(activity) }
                "business" -> checkMediaBusiness(activity)
                "transfers" -> checkMediaTransfers(activity)
                "transfer-restore" -> checkMediaTransferRestore()
                "permissions" -> checkChatPermissions()
                "route-a" -> checkRouteA(activity)
                "daily" -> checkDailyExperience(activity)
                "forum" -> checkForumStorage()
                "compact-ops" -> checkCompactOperations(activity)
                "operations" -> { checkStoredForumEvidence(); checkDailyOperations(activity) }
                "offline" -> { checkOfflineDialogNames(activity); checkClearedCache() }
                "unread" -> checkUnreadJumps(activity)
                "photo-save" -> checkPhotoSaveFailures()
                "forward-photo" -> checkForwardPhoto()
                "cache-race" -> checkCacheRace()
                "reading-perf" -> checkReadingPerformance(activity)
                "screens" -> checkScreenCoverage(activity)
                "stability" -> checkStability(activity)
                "adaptive" -> checkAdaptivePerf(activity)
                "fixes" -> checkAuditFixes(activity)
                "reliability" -> checkDailyDriver(activity)
                "ad-filter" -> checkAdFilter(activity)
                else -> error("Unknown chat check")
            }
            check(UserConfig.selectedAccount == selectedBefore)
            return
        }
        if (layoutCheck != null) {
            // Initialize the host first, then open a fresh debug view with the synthetic direction.
            tap("关闭")
            await("study closed") { !has("真实会话") }
            runOnMainSync { LocaleController.isRTL = layoutCheck == "rtl" }
            android.os.ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand(
                "am start -n ${targetContext.packageName}/org.telegram.ui.expressive.ExpressiveActivity -a org.telegram.messenger.DEBUG_EXPRESSIVE"
            )).use { it.readBytes() }
            await("study reopened") { has("真实会话") }
            await("reopened host activity") {
                val current = ExpressiveHostBridge.getCurrentActivity()
                current != null && current !== activity && !current.isFinishing && !current.isDestroyed
            }
            val reopened = checkNotNull(ExpressiveHostBridge.getCurrentActivity()) { "Reopened host activity missing" }
            runLayoutChecks(reopened)
            check(UserConfig.selectedAccount == selectedBefore)
            return
        }

        val a = DialogAccount(0, 101)
        val b = DialogAccount(1, 202)
        var accounts by mutableStateOf(listOf(a, b))
        var visible by mutableStateOf(true)
        var slot by mutableStateOf(0)
        var rows by mutableStateOf(mapOf(
            a.key to List(100) { DialogRow(it.toLong(), "Alpha %03d".format(it), 1, false) },
            b.key to listOf(DialogRow(0, "Twin", 0, true), DialogRow(1, "Twin", 7, false), DialogRow(2, "Read", 0, false))
        ))
        var currentPosition: LazyListState? = null
        var renderedAccount: DialogAccount? = null
        fun point(): Pair<Any?, Int> {
            var value: Pair<Any?, Int> = null to 0
            runOnMainSync { currentPosition?.let { value = it.layoutInfo.visibleItemsInfo.firstOrNull()?.key to it.firstVisibleItemScrollOffset } }
            return value
        }
        fun stopped(): Boolean {
            var idle = false
            runOnMainSync { idle = currentPosition?.isScrollInProgress == false }
            return idle
        }
        runOnMainSync {
            val view = checkNotNull(composeView(activity.window.decorView))
            fixtureMounted = true
            view.setContent {
                MaterialExpressiveTheme {
                    Column(Modifier.fillMaxSize().systemBarsPadding()) {
                        ReadOnlyDialogAccounts(visible, accounts, slot) { selected ->
                            val position = rememberLazyListState()
                            SideEffect { currentPosition = position; renderedAccount = selected }
                            ReadOnlyDialogRows(rows[selected.key].orEmpty(), position)
                        }
                    }
                }
            }
        }
        await("initial fixture") { has("Alpha 000") }
        searchList(" aLpHa ")
        filterUnread()
        await("unread chip selected") { unreadSelected() }
        repeat(4) {
            val bounds = Rect().also { nodes().last { it.isScrollable }.getBoundsInScreen(it) }
            check(bounds.height() > 150) { "Expected the vertical dialog list: $bounds" }
            val down = SystemClock.uptimeMillis()
            for (step in 0..12) {
                val y = bounds.bottom - 32f - (bounds.height() - 64f) * step / 12f
                val action = if (step == 0) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_MOVE
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), y, 0)
                sendPointerSync(event)
                event.recycle()
                SystemClock.sleep(20)
            }
            // End a stationary drag so inertia cannot move the anchor between reading it and switching tabs.
            SystemClock.sleep(300)
            val up = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, bounds.exactCenterX(), bounds.top + 32f, 0)
            sendPointerSync(up)
            up.recycle()
            settle()
            await("scroll stopped") { stopped() }
        }
        val anchor = point()
        check(anchor.first is Long && (anchor.first as Long) > 0) { "List did not scroll: $anchor" }
        runOnMainSync { slot = 1 }
        await("second account") { has("Twin") }
        check(listQuery().isEmpty() && !unreadSelected()) { "Account state leaked" }
        check(nodes().count { it.text?.toString() == "Twin" } == 2) { "Duplicate names lost" }
        check(nodes().filter { it.text?.toString() == "Twin" }.none { it.isClickable || it.parent?.isClickable == true })
        filterUnread()
        await("unread filter") { !has("Read") && hasDescription("已标为未读") }
        runOnMainSync { rows = rows + (b.key to listOf(DialogRow(0, "Twin", 0, false), DialogRow(1, "Twin", 9, false))) }
        await("live fixture update") {
            nodes().count { it.text?.toString() == "Twin" } == 1 && hasDescription("9 条未读") && !hasDescription("已标为未读")
        }
        searchList("Twin")
        runOnMainSync { slot = 0 }
        await("account scroll restored to $anchor") { renderedAccount == a && point() == anchor }
        await("query/filter restored") { listQuery() == " aLpHa " && unreadSelected() }
        runOnMainSync { visible = false }
        await("tab hidden") { !has("仅未读") }
        runOnMainSync { visible = true }
        await("tab scroll restored") { has("仅未读") && point() == anchor }
        await("tab query/filter restored") { listQuery() == " aLpHa " && unreadSelected() }
        runOnMainSync { rows = rows + (a.key to (listOf(DialogRow(-1, "Alpha new", 2, false)) + rows.getValue(a.key))) }
        settle()
        await("insertion keeps viewport anchor") { point() == anchor }
        val screenshot = uiAutomation.takeScreenshot() ?: error("No screenshot")
        File(targetContext.filesDir, "readonly-fixture.png").outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) }

        // Removing an account while its tab is hidden must purge its saved UI state.
        runOnMainSync { visible = false; accounts = listOf(b) }
        await("hidden logout") { !has("仅未读") }
        settle()
        runOnMainSync { visible = true }
        await("fallback account") { has("Twin") }
        runOnMainSync { accounts = listOf(a, b) }
        await("same identity re-added cleanly") { has("Alpha new") }
        check(listQuery().isEmpty() && !unreadSelected()) { "Logged-out state restored" }
        runOnMainSync { slot = 1 }
        await("other account state retained") { has("Twin") && listQuery() == "Twin" && unreadSelected() }
        val replacement = DialogAccount(1, 303)
        runOnMainSync {
            rows = rows + (replacement.key to listOf(DialogRow(0, "Gamma", 0, false)))
            accounts = listOf(a, replacement)
        }
        await("slot replacement") { has("Gamma") }
        check(listQuery().isEmpty() && !unreadSelected() && !has("Twin")) { "Slot inherited previous user state" }
        runOnMainSync { accounts = emptyList() }
        await("all accounts logged out") { has("尚未登录账号，无法显示真实会话") }
        check(!has("Gamma") && !has("Twin"))
        check(UserConfig.selectedAccount == selectedBefore)
        check((0 until UserConfig.MAX_ACCOUNT_COUNT).none { UserConfig.getInstance(it).isClientActivated })
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class)
    private fun runLayoutChecks(activity: Activity) {
        val rtl = layoutCheck == "rtl"
        check(activity.resources.configuration.fontScale == 2f) { "Host reset fontScale to ${activity.resources.configuration.fontScale}" }
        uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val screen = Rect()
        runOnMainSync { activity.window.decorView.getWindowVisibleDisplayFrame(screen) }
        fun bounds(node: AccessibilityNodeInfo) = Rect().also { node.getBoundsInScreen(it) }
        fun textBounds(text: String) = nodes().filter { it.text?.toString() == text }.map { bounds(it) }.minBy { it.top }
        fun contained(rect: Rect) {
            runOnMainSync { activity.window.decorView.getWindowVisibleDisplayFrame(screen) }
            check(!rect.isEmpty && screen.contains(rect)) { "Outside screen $screen: $rect" }
        }
        fun shot(name: String) {
            val image = checkNotNull(uiAutomation.takeScreenshot())
            File(targetContext.filesDir, "layout-$layoutCheck-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            image.recycle()
        }
        tap("演示")
        await("demo row") { has("林晓") }
        fixtureMounted = true
        val close = textBounds("关闭")
        val title = textBounds("消息")
        val theme = textBounds(if (has("浅色")) "浅色" else "深色")
        listOf(close, title, theme).forEach { contained(it) }
        check(!Rect.intersects(close, title) && !Rect.intersects(theme, title)) { "Toolbar controls overlap" }
        check((close.centerX() > theme.centerX()) == rtl) { "Host did not follow Telegram RTL: flag=${LocaleController.isRTL}, close=$close, theme=$theme" }
        shot("list")
        tap("林晓")
        await("composer") { has("发送") }
        val field = nodes().first { it.className == "android.widget.EditText" }
        check(field.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        await("IME visible") { uiAutomation.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
        settle()
        val ime = uiAutomation.windows.first { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val keyboard = Rect().also { ime.getBoundsInScreen(it) }
        val input = bounds(nodes().first { it.className == "android.widget.EditText" })
        val send = textBounds("发送")
        contained(input); contained(send)
        check(input.bottom <= keyboard.top && send.bottom <= keyboard.top) { "Composer overlaps IME: $input / $send / $keyboard" }
        check((send.centerX() < input.centerX()) == rtl) { "Composer direction mismatch" }
        shot("keyboard")
        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("IME hidden") { uiAutomation.windows.none { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
        check(has("发送")) { "Back left chat instead of hiding the IME" }
        tapDescription("返回")
        await("back at list") { has("林晓") && !has("发送") }
        val longName = "项目讨论 العربية עברית · 很长的会话名称用于检查省略与未读徽标"
        runOnMainSync {
            checkNotNull(composeView(activity.window.decorView)).setContent {
                CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                    MaterialExpressiveTheme {
                        Column(Modifier.fillMaxSize().systemBarsPadding()) {
                            ReadOnlyDialogAccounts(true, listOf(DialogAccount(0, 101), DialogAccount(1, 202)), 0) {
                                ReadOnlyDialogRows(listOf(DialogRow(1, longName, 99999, false), DialogRow(2, "ידני · 手动未读", 0, true)))
                            }
                        }
                    }
                }
            }
        }
        await("mixed-script fixture") { has(longName) && hasDescription("99999 条未读") && hasDescription("已标为未读") }
        val name = textBounds(longName)
        val count = textBounds("99999")
        contained(name); contained(count)
        check(!Rect.intersects(name, count)) { "Unread badge overlaps name" }
        check((count.centerX() < name.centerX()) == rtl) { "Unread badge direction mismatch" }
        shot("readonly")
    }

    internal fun composeView(view: View): ComposeView? {
        if (view is ComposeView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) composeView(view.getChildAt(i))?.let { return it }
        return null
    }
    private var interactiveWindowsEnabled = false

    /**
     * Root of the app's top-most window. Some emulators (MuMu) never make a Compose AlertDialog the
     * accessibility "active window", so rootInActiveWindow alone would keep returning the screen below it.
     */
    private fun topAppRoot(): AccessibilityNodeInfo? {
        if (!interactiveWindowsEnabled) {
            interactiveWindowsEnabled = true
            runCatching {
                uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply {
                    flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                }
            }
        }
        val top = runCatching {
            uiAutomation.windows
                .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedByDescending { it.layer }
                .firstNotNullOfOrNull { w -> w.root?.takeIf { it.packageName?.toString() == targetContext.packageName } }
        }.getOrNull()
        return top ?: uiAutomation.rootInActiveWindow
    }

    internal fun nodes(): List<AccessibilityNodeInfo> = topAppRoot()?.let(::nodesOf).orEmpty()
    /** Those of every window of the app: the ends of a text that is chosen have windows of their own above the others. */
    internal fun allNodes(): List<AccessibilityNodeInfo> = uiAutomation.windows.mapNotNull { it.root }
        .filter { it.packageName?.toString() == targetContext.packageName }.flatMap(::nodesOf)
    private fun nodesOf(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo) {
            node.refresh()
            result.add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let { visit(it) }
        }
        visit(root)
        return result
    }
    internal fun has(text: String) = nodes().any { it.text?.toString() == text }
    internal fun hasDescription(text: String) = nodes().any { it.contentDescription?.toString() == text }
    /** Whether a window is open that says its [name] only to a screen reader. */
    internal fun hasPane(name: String) = nodes().any { AccessibilityNodeInfoCompat.wrap(it).paneTitle?.toString() == name }
    private fun firstAlpha() = nodes().firstOrNull { it.isVisibleToUser && it.text?.startsWith("Alpha ") == true }?.text?.toString()
    internal fun searchText() = nodes().first { it.className == "android.widget.EditText" }.text?.toString().orEmpty()
    /** What the chat list is searched for. Nothing while its search is closed. */
    internal fun listQuery() = nodes().firstOrNull { it.className == "android.widget.EditText" }?.text?.toString().orEmpty()
    internal fun filterUnread() { pullFilters(); tap("仅未读") }
    private fun unreadSelected(): Boolean {
        var node: AccessibilityNodeInfo? = nodes().firstOrNull { it.text?.toString() == "仅未读" }
        while (node != null) {
            node.refresh()
            if (node.isClickable || node.isCheckable) return node.isChecked || node.isSelected
            node = node.parent
        }
        return false
    }
    /** This node and what it is a part of. The system hands out parents as it last saw them, which can be the page before. */
    internal fun AccessibilityNodeInfo.andAround() = generateSequence(this) { node -> node.parent?.also { it.refresh() } }
    internal fun tap(text: String) {
        val node = nodes().first { it.text?.toString() == text }.andAround().firstOrNull { it.isClickable }
        check(node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { "Cannot tap $text" }
        settle()
    }
    internal fun tapDescription(text: String) {
        val node = nodes().first { it.contentDescription?.toString() == text }.andAround().firstOrNull { it.isClickable }
        check(node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { "Cannot tap description $text" }
        settle()
    }
    /** Runs what a screen reader offers for the part of the page that says [text], or for what that is a part of. */
    internal fun actOn(text: String, action: String) {
        val (node, found) = nodes().first { it.text?.toString() == text }.andAround()
            .firstNotNullOf { node -> node.actionList.firstOrNull { it.label?.toString() == action }?.let { node to it } }
        check(node.performAction(found.id)) { "Cannot run $action on $text" }
        settle()
    }
    internal fun search(text: String) {
        val node = nodes().first { it.className == "android.widget.EditText" }
        val setOk = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })
        check(setOk) { "ACTION_SET_TEXT failed" }
        settle()
        if (searchText() != text) {
            // On API 21, Compose multiline OutlinedTextField may need focus/click before ACTION_SET_TEXT propagates.
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            settle()
            var retryNode = nodes().first { it.className == "android.widget.EditText" }
            retryNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            })
            settle()
            if (searchText() != text) {
                retryNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                settle()
                retryNode = nodes().first { it.className == "android.widget.EditText" }
                retryNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                })
                settle()
            }
        }
        await("search text applied (want='$text', got='${searchText()}', enabled=${node.isEnabled}, focused=${node.isFocused})") { searchText() == text }
    }
    internal fun settle() {
        runOnMainSync {}
        // Let Compose apply pending state changes before the next interaction: wait for two frames,
        // otherwise a tap issued right after a state write can hit the previous composition (seen on MuMu).
        repeat(2) {
            val frame = java.util.concurrent.CountDownLatch(1)
            runOnMainSync { android.view.Choreographer.getInstance().postFrameCallback { frame.countDown() } }
            frame.await(2, java.util.concurrent.TimeUnit.SECONDS)
        }
        runOnMainSync {}
        uiAutomation.waitForIdle(500, 5000)
    }
    internal fun await(label: String, condition: () -> Boolean) {
        if (layoutCheck != null) sendStatus(0, Bundle().apply { putString("stream", "Layout: $label\n") })
        val deadline = SystemClock.uptimeMillis() + 8000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(100)
        }
        error("Timed out: $label" + if (fixtureMounted) "; first row=${firstAlpha()}, nodes=" + nodes().filter { it.isClickable || it.isCheckable }.map { "${it.text}/${it.className} checked=${it.isChecked} selected=${it.isSelected}" } else "")
    }
}
