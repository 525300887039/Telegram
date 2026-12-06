package org.telegram.debug

import org.telegram.ui.expressive.*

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
        runOnMainSync {
            fragment = runCatching {
                LaunchActivity.getLastFragment() ?: LaunchActivity.instance?.let { inst ->
                    val field = LaunchActivity::class.java.getDeclaredField("layersActionBarLayout").apply { isAccessible = true }
                    (field.get(inst) as? org.telegram.ui.ActionBar.INavigationLayout)?.lastFragment
                }
            }.getOrNull()
        }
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
    fun policyAllowed(): Boolean {
        val current = top()
        var allowed = false
        runOnMainSync {
            allowed = LaunchActivity.isExpressiveHomeAllowed(current) ||
                (org.telegram.messenger.AndroidUtilities.isTablet() && LaunchActivity.getLastFragment() == null && runCatching {
                    val f = LaunchActivity::class.java.getDeclaredField("expressiveHomeAllowed").apply { isAccessible = true }
                    f.getBoolean(LaunchActivity.instance)
                }.getOrDefault(false))
        }
        return allowed
    }
    warmLaunch(Intent.ACTION_VIEW)
    await("VIEW navigation policy") { !policyAllowed() }
    warmLaunch(Intent.ACTION_MAIN)
    await("MAIN navigation policy") { policyAllowed() }
    report("external VIEW intent blocks automatic home; ordinary launcher re-enables it (no real deeplink target)")
    for (activated in listOf(false, true)) for (locked in listOf(false, true))
        for (top in listOf(false, true)) for (visited in listOf(false, true)) {
            check(ExpressiveLauncher.shouldOpen(activated, locked, top, visited) == (activated && !locked && top && !visited))
        }
    var root = checkNotNull(top())
    val navLayout = checkNotNull(LaunchActivity.instance?.actionBarLayout ?: root.parentLayout)
    val tabletSignedOut = org.telegram.messenger.AndroidUtilities.isTablet() && root.parentLayout !== navLayout
    if (tabletSignedOut) {
        // On a signed-out tablet, IntroActivity lives in layersActionBarLayout; simulate the logged-in tablet layout
        // where the root home fragment lives in actionBarLayout with layersActionBarLayout empty.
        runOnMainSync {
            val layersField = LaunchActivity::class.java.getDeclaredField("layersActionBarLayout").apply { isAccessible = true }
            (layersField.get(LaunchActivity.instance) as? org.telegram.ui.ActionBar.INavigationLayout)?.let { layers ->
                layers.removeAllFragments()
                layers.view.visibility = android.view.View.GONE
            }
            val shadowField = LaunchActivity::class.java.getDeclaredField("shadowTablet").apply { isAccessible = true }
            (shadowField.get(LaunchActivity.instance) as? android.view.View)?.visibility = android.view.View.GONE
            val bgField = LaunchActivity::class.java.getDeclaredField("backgroundTablet").apply { isAccessible = true }
            (bgField.get(LaunchActivity.instance) as? android.view.View)?.visibility = android.view.View.GONE
            navLayout.view.visibility = android.view.View.VISIBLE
            val syntheticRoot = object : BaseFragment() {
                override fun createView(context: android.content.Context) = android.view.View(context).also { fragmentView = it }
            }
            navLayout.presentFragment(org.telegram.ui.ActionBar.INavigationLayout.NavigationParams(syntheticRoot)
                .setNoAnimation(true).setCheckPresentFromDelegate(false))
            root = syntheticRoot
        }
        settle()
    }
    var count = 0
    runOnMainSync {
        count = navLayout.fragmentStack.size
        check(!ExpressiveLauncher.presentHome(root, false, false, false))
        check(!ExpressiveLauncher.presentHome(root, true, true, false))
        check(!ExpressiveLauncher.presentHome(root, true, false, true))
        check(navLayout.fragmentStack.size == count)
        check(ExpressiveLauncher.presentHome(root, true, false, false))
        check(!ExpressiveLauncher.presentHome(root, true, false, false))
    }
    await("synthetic activated destination defaults real list; last=${LaunchActivity.getLastFragment()?.javaClass?.simpleName}, w=${navLayout.view.width}, vis=${navLayout.view.visibility}, texts=" + nodes().mapNotNull { it.text?.toString() }.take(12)) {
        has("原版功能") && has("尚未登录账号，无法显示真实会话")
    }
    check(!has("林晓") && !has("演示") && !has("本地测试数据"))
    check(navLayout.fragmentStack.size == count + 1)
    capture("home")
    report("synthetic activated/locked/visited routing inputs; actual stack deduplicated and home defaults real source")
    tap("原版功能")
    await("native functions available") { LaunchActivity.getLastFragment() is MainTabsActivity }
    await("native open animation finished") { !navLayout.isTransitionAnimationInProgress }
    await("native view drawn") { !has("原版功能") }
    capture("native")
    runOnMainSync { navLayout.closeLastFragment(false) }
    try {
        await("native back returns new home") { LaunchActivity.getLastFragment() is ExpressiveHomeFragment && has("原版功能") }
    } catch (failure: Exception) {
        capture("return-failure")
        report("return failure stack=" + navLayout.fragmentStack.map { it.javaClass.simpleName } + "; nodes=" + nodes().mapNotNull { it.text }.joinToString(" | "))
        throw failure
    }
    settle()
    check(navLayout.fragmentStack.size == count + 1)
    tap("原版功能")
    await("native reopened") { LaunchActivity.getLastFragment() is MainTabsActivity }
    settle()
    await("second native open animation finished") { !navLayout.isTransitionAnimationInProgress }
    runOnMainSync { check(ExpressiveLauncher.presentHome(LaunchActivity.getLastFragment(), true, false, false)) }
    await("synthetic launcher reuses existing home") { LaunchActivity.getLastFragment() is ExpressiveHomeFragment }
    check(navLayout.fragmentStack.size == count + 1)
    // A restored/deeplink destination above native home must win over automatic routing.
    runOnMainSync {
        check(!ExpressiveLauncher.presentHome(root, true, false, false))
        navLayout.closeLastFragment(false)
    }
    if (!tabletSignedOut) {
        await("test removes synthetic route") { LaunchActivity.getLastFragment() === root }
        check(navLayout.fragmentStack.size == count)
    }
    report("native navigation and back preserve new home; upper destination blocks routing; login/passcode/account-switch end-to-end NOT tested")
}
