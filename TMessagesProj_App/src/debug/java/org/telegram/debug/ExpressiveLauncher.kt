package org.telegram.debug

import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.SharedConfig
import org.telegram.messenger.UserConfig
import org.telegram.ui.ActionBar.INavigationLayout
import org.telegram.ui.LaunchActivity
import org.telegram.ui.MainTabsActivity
import java.util.WeakHashMap

/** One automatic visit per native home. Native navigation remains underneath and explicitly reachable. */
object ExpressiveLauncher {
    private val visited = WeakHashMap<MainTabsActivity, Boolean>()

    internal fun shouldOpen(activated: Boolean, locked: Boolean, isTop: Boolean, visited: Boolean) =
        activated && !locked && isTop && !visited

    @JvmStatic fun onHomeResumed(home: MainTabsActivity, fromLauncher: Boolean) {
        if (fromLauncher) visited.remove(home)
        // Defer until handleIntent and login's stack replacement have finished. Never cover their destination.
        fun openWhenSettled() {
            val layout = home.parentLayout ?: return
            if (!shouldOpen(UserConfig.getInstance(home.currentAccount).isClientActivated,
                    SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter || AndroidUtilities.needShowPasscode(true),
                    LaunchActivity.isExpressiveHomeAllowed(home), visited[home] == true)) return
            if (layout.isTransitionAnimationInProgress) {
                AndroidUtilities.runOnUIThread({ openWhenSettled() }, 100)
                return
            }
            if (presentHome(home, true, false, false)) visited[home] = true
        }
        AndroidUtilities.runOnUIThread({ openWhenSettled() }, 1)
    }

    internal fun presentHome(home: org.telegram.ui.ActionBar.BaseFragment, activated: Boolean, locked: Boolean, visited: Boolean): Boolean {
        if (!shouldOpen(activated, locked, LaunchActivity.isExpressiveHomeAllowed(home), visited)) return false
        val layout = home.parentLayout ?: return false
        val existing = layout.fragmentStack.lastOrNull { it is ExpressiveDebugFragment && it.launcherHome }
        if (existing != null) {
            repeat(layout.fragmentStack.size - layout.fragmentStack.indexOf(existing) - 1) { layout.closeLastFragment(false) }
            return layout.lastFragment === existing
        }
        return layout.presentFragment(INavigationLayout.NavigationParams(ExpressiveDebugFragment(true))
            .setNoAnimation(true).setCheckPresentFromDelegate(false))
    }

    internal fun openNative(from: ExpressiveDebugFragment) {
        val native = MainTabsActivity()
        visited[native] = true
        from.parentLayout?.presentFragment(INavigationLayout.NavigationParams(native).setCheckPresentFromDelegate(false))
    }
}
