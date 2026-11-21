package org.telegram.debug

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.IntroActivity
import org.telegram.ui.LoginActivity
import org.telegram.ui.LaunchActivity
import org.telegram.ui.MainTabsActivity
import java.io.File

/** No UserConfig identities are installed; only the routing inputs are synthetic. */
internal fun ReadOnlyDialogsCheck.checkLauncherNavigation() {
    fun report(text: String) = sendStatus(0, Bundle().apply { putString("stream", "Navigation: $text\n") })
    fun capture(name: String) {
        settle()
        android.os.SystemClock.sleep(300)
        uiAutomation.takeScreenshot()?.let { bitmap ->
            val image = bitmap.copy(Bitmap.Config.ARGB_8888, true)
            if (name == "signed-out") {
                // Preserve an existing login attempt on-device; redact account details in exported evidence.
                val canvas = android.graphics.Canvas(image)
                val paint = android.graphics.Paint().apply { color = android.graphics.Color.WHITE }
                canvas.drawRect(0f, image.height * .16f, image.width.toFloat(), image.height * .95f, paint)
                paint.color = android.graphics.Color.BLACK; paint.textSize = 14f
                canvas.drawText("Login screen (account details redacted)", 8f, image.height * .45f, paint)
            }
            File(targetContext.filesDir, "navigation-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
    android.os.ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand(
        "am start -n ${targetContext.packageName}/org.telegram.ui.LaunchActivity -a android.intent.action.MAIN -c android.intent.category.LAUNCHER"
    )).use { it.readBytes() }
    fun top(): BaseFragment? {
        var fragment: BaseFragment? = null
        runOnMainSync { fragment = runCatching { LaunchActivity.getLastFragment() }.getOrNull() }
        return fragment
    }
    await("signed-out launcher keeps login") { top() is IntroActivity || top() is LoginActivity }
    settle()
    runOnMainSync {
        val drawable = targetContext.resources.getDrawable(org.telegram.messenger.R.drawable.compose_panel_shadow)
        check(drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0)
    }
    check(!has("原版功能") && !has("林晓"))
    capture("signed-out")
    report("actual MAIN/LAUNCHER signed-out startup retains Intro/Login, no demo")
    fun warmLaunch(action: String) {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand(
            "am start -n ${targetContext.packageName}/org.telegram.ui.LaunchActivity -a $action -c android.intent.category.LAUNCHER"
        )).use { it.readBytes() }
        settle()
    }
    warmLaunch(Intent.ACTION_VIEW)
    await("VIEW navigation policy") { !LaunchActivity.isExpressiveHomeAllowed(top()) }
    warmLaunch(Intent.ACTION_MAIN)
    await("MAIN navigation policy") { LaunchActivity.isExpressiveHomeAllowed(top()) }
    report("external VIEW intent blocks automatic home; ordinary launcher re-enables it (no real deeplink target)")
    for (activated in listOf(false, true)) for (locked in listOf(false, true))
        for (top in listOf(false, true)) for (visited in listOf(false, true)) {
            check(ExpressiveLauncher.shouldOpen(activated, locked, top, visited) == (activated && !locked && top && !visited))
        }
    val root = checkNotNull(top())
    var count = 0
    runOnMainSync {
        count = root.parentLayout.fragmentStack.size
        check(!ExpressiveLauncher.presentHome(root, false, false, false))
        check(!ExpressiveLauncher.presentHome(root, true, true, false))
        check(!ExpressiveLauncher.presentHome(root, true, false, true))
        check(root.parentLayout.fragmentStack.size == count)
        check(ExpressiveLauncher.presentHome(root, true, false, false))
        check(!ExpressiveLauncher.presentHome(root, true, false, false))
    }
    await("synthetic activated destination defaults real list") { has("原版功能") && has("尚未登录账号，无法显示真实会话") }
    check(!has("林晓") && !has("演示") && !has("本地测试数据"))
    check(root.parentLayout.fragmentStack.size == count + 1)
    capture("home")
    report("synthetic activated/locked/visited routing inputs; actual stack deduplicated and home defaults real source")
    tap("原版功能")
    await("native functions available") { LaunchActivity.getLastFragment() is MainTabsActivity }
    await("native open animation finished") { !root.parentLayout.isTransitionAnimationInProgress }
    await("native view drawn") { !has("原版功能") }
    capture("native")
    runOnMainSync { root.parentLayout.closeLastFragment(false) }
    try {
        await("native back returns new home") { LaunchActivity.getLastFragment() is ExpressiveDebugFragment && has("原版功能") }
    } catch (failure: Exception) {
        capture("return-failure")
        report("return failure stack=" + root.parentLayout.fragmentStack.map { it.javaClass.simpleName } + "; nodes=" + nodes().mapNotNull { it.text }.joinToString(" | "))
        throw failure
    }
    settle()
    check(root.parentLayout.fragmentStack.size == count + 1)
    tap("原版功能")
    await("native reopened") { LaunchActivity.getLastFragment() is MainTabsActivity }
    settle()
    await("second native open animation finished") { !root.parentLayout.isTransitionAnimationInProgress }
    runOnMainSync { check(ExpressiveLauncher.presentHome(LaunchActivity.getLastFragment(), true, false, false)) }
    await("synthetic launcher reuses existing home") { LaunchActivity.getLastFragment() is ExpressiveDebugFragment }
    check(root.parentLayout.fragmentStack.size == count + 1)
    // A restored/deeplink destination above native home must win over automatic routing.
    runOnMainSync {
        check(!ExpressiveLauncher.presentHome(root, true, false, false))
        root.parentLayout.closeLastFragment(false)
    }
    await("test removes synthetic route") { LaunchActivity.getLastFragment() === root }
    check(root.parentLayout.fragmentStack.size == count)
    report("native navigation and back preserve new home; upper destination blocks routing; login/passcode/account-switch end-to-end NOT tested")
}
