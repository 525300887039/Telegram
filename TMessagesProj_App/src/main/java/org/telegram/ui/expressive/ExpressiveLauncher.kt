package org.telegram.ui.expressive

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import android.widget.Toast
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ChatObject
import org.telegram.messenger.DialogObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.SharedConfig
import org.telegram.messenger.UserConfig
import org.telegram.ui.ActionBar.INavigationLayout
import org.telegram.ui.LaunchActivity
import org.telegram.ui.MainTabsActivity
import java.util.WeakHashMap

/**
 * Crash-loop circuit breaker: if Expressive home fails to survive 5 seconds twice in a row,
 * automatically disables SharedConfig.expressiveUiEnabled so the user is never locked out.
 */
internal class ExpressiveCrashGuard(
    private val prefs: SharedPreferences,
    private val nowMillis: () -> Long = { SystemClock.elapsedRealtime() },
    private val onTripCircuitBreaker: () -> Unit = {}
) {
    fun beginLaunch(): Boolean {
        val pending = prefs.getLong(KEY_PENDING_TS, 0L)
        var crashes = prefs.getInt(KEY_CRASH_COUNT, 0)
        if (pending > 0L) {
            crashes += 1
            if (crashes >= MAX_CONSECUTIVE_CRASHES) {
                prefs.edit().putLong(KEY_PENDING_TS, 0L).putInt(KEY_CRASH_COUNT, 0).commit()
                onTripCircuitBreaker()
                return false
            }
        }
        prefs.edit().putLong(KEY_PENDING_TS, nowMillis().coerceAtLeast(1L)).putInt(KEY_CRASH_COUNT, crashes).commit()
        return true
    }

    fun markHealthy() {
        prefs.edit().putLong(KEY_PENDING_TS, 0L).putInt(KEY_CRASH_COUNT, 0).apply()
    }

    fun crashCount(): Int = prefs.getInt(KEY_CRASH_COUNT, 0)

    companion object {
        internal const val PREFS_NAME = "expressive_guard"
        private const val KEY_PENDING_TS = "pending_launch_ts"
        private const val KEY_CRASH_COUNT = "consecutive_crash_count"
        internal const val HEALTHY_SURVIVAL_MS = 5_000L
        internal const val MAX_CONSECUTIVE_CRASHES = 2
    }
}

/** One automatic visit per native home. Native navigation remains underneath and explicitly reachable. */
object ExpressiveLauncher {
    private val visited = WeakHashMap<MainTabsActivity, Boolean>()

    internal fun shouldOpen(activated: Boolean, locked: Boolean, isTop: Boolean, visited: Boolean) =
        activated && !locked && isTop && !visited

    internal fun guardFor(context: Context): ExpressiveCrashGuard = ExpressiveCrashGuard(
        prefs = context.getSharedPreferences(ExpressiveCrashGuard.PREFS_NAME, Context.MODE_PRIVATE),
        onTripCircuitBreaker = {
            context.getSharedPreferences("expressive_study", Context.MODE_PRIVATE).edit().clear().apply()
            AndroidUtilities.runOnUIThread {
                Toast.makeText(
                    context.applicationContext,
                    "检测到界面状态异常，已自动重置 Expressive 视图偏好",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    )

    @JvmStatic fun onHomeResumed(home: MainTabsActivity, fromLauncher: Boolean) {
        if (!SharedConfig.expressiveUiEnabled) return
        if (fromLauncher) visited.remove(home)
        // Defer until handleIntent and login's stack replacement have finished. Never cover their destination.
        fun openWhenSettled() {
            if (!SharedConfig.expressiveUiEnabled) return
            val layout = home.parentLayout ?: return
            if (!shouldOpen(UserConfig.getInstance(home.currentAccount).isClientActivated,
                    SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter || AndroidUtilities.needShowPasscode(true),
                    LaunchActivity.isExpressiveHomeAllowed(home), visited[home] == true)) return
            if (layout.isTransitionAnimationInProgress) {
                AndroidUtilities.runOnUIThread({ openWhenSettled() }, 100)
                return
            }
            val context = home.parentActivity ?: return
            if (!guardFor(context).beginLaunch()) return
            if (presentHome(home, true, false, false)) visited[home] = true
        }
        AndroidUtilities.runOnUIThread({ openWhenSettled() }, 1)
    }

    internal fun presentHome(home: org.telegram.ui.ActionBar.BaseFragment, activated: Boolean, locked: Boolean, visited: Boolean): Boolean {
        if (!shouldOpen(activated, locked, LaunchActivity.isExpressiveHomeAllowed(home), visited)) return false
        val layout = home.parentLayout ?: return false
        val existing = layout.fragmentStack.lastOrNull { it is ExpressiveHomeFragment && it.launcherHome }
        if (existing != null) {
            repeat(layout.fragmentStack.size - layout.fragmentStack.indexOf(existing) - 1) { layout.closeLastFragment(false) }
            return layout.lastFragment === existing
        }
        val opened = layout.presentFragment(INavigationLayout.NavigationParams(ExpressiveHomeFragment(true))
            .setNoAnimation(true).setCheckPresentFromDelegate(false))
        if (opened) (layout.view?.parent as? android.view.View)?.requestLayout()
        return opened
    }

    private fun canRouteIntent(layout: INavigationLayout?, accountSlot: Int): Boolean {
        if (layout == null || !SharedConfig.expressiveUiEnabled) return false
        if (SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter || AndroidUtilities.needShowPasscode(true)) return false
        if (accountSlot != UserConfig.selectedAccount) return false
        val userConfig = UserConfig.getInstance(accountSlot)
        return userConfig.currentUser != null && userConfig.isClientActivated
    }

    private fun routeIntoHome(
        layout: INavigationLayout,
        configure: (ExpressiveHomeFragment) -> Unit
    ): Boolean {
        val stack = layout.fragmentStack ?: return false
        val existing = stack.lastOrNull { it is ExpressiveHomeFragment && it.launcherHome } as? ExpressiveHomeFragment
        if (existing != null) {
            val targetIdx = stack.indexOf(existing)
            repeat(stack.size - targetIdx - 1) { layout.closeLastFragment(false) }
            configure(existing)
            (layout.view?.parent as? android.view.View)?.requestLayout()
            return true
        }
        val context = layout.parentActivity ?: return false
        if (!guardFor(context).beginLaunch()) return false
        val created = ExpressiveHomeFragment(true).apply(configure)
        val opened = layout.presentFragment(
            INavigationLayout.NavigationParams(created).setNoAnimation(true).setCheckPresentFromDelegate(false)
        )
        if (opened) (layout.view?.parent as? android.view.View)?.requestLayout()
        return opened
    }

    /**
     * Deep-links notification clicks, t.me links, and completed ACTION_SEND shares straight into
     * ExpressiveHomeFragment when Expressive UI is enabled, unlocked, and the peer is supported.
     * Returns false to fall back cleanly to legacy ChatActivity.
     */
    @JvmStatic
    fun openChatFromIntent(
        layout: INavigationLayout?,
        accountSlot: Int,
        dialogId: Long,
        anchorMessageId: Int,
        topicId: Long
    ): Boolean {
        if (!canRouteIntent(layout, accountSlot) || layout == null) return false
        if (dialogId == 0L || topicId != 0L) return false
        if (DialogObject.isEncryptedDialog(dialogId)) return false
        if (!DialogObject.isUserDialog(dialogId) && !DialogObject.isChatDialog(dialogId)) return false
        val userConfig = UserConfig.getInstance(accountSlot)
        val currentUser = userConfig.currentUser ?: return false

        val controller = MessagesController.getInstance(accountSlot)
        val peerObj = if (dialogId > 0) controller.getUser(dialogId) else controller.getChat(-dialogId)
        if (peerObj == null && dialogId != currentUser.id) return false

        val kind = when {
            dialogId == currentUser.id -> PeerKind.Self
            dialogId > 0 -> PeerKind.User
            peerObj is org.telegram.tgnet.TLRPC.Chat && ChatObject.isChannelAndNotMegaGroup(peerObj) -> PeerKind.Channel
            else -> PeerKind.Group
        }
        val title = if (kind == PeerKind.Self) "收藏消息"
        else DialogObject.getDialogTitle(peerObj).ifBlank { if (dialogId > 0) "用户 $dialogId" else "会话 ${-dialogId}" }
        val avatar = if (kind == PeerKind.Self) null else localAvatarFile(accountSlot, peerObj)
        val account = DialogAccount(accountSlot, currentUser.id, userConfig.loginTime)
        val selection = ChatSelection(account, dialogId, title, kind, avatar, initialAnchorId = anchorMessageId)

        return routeIntoHome(layout) { it.openExternalChat(selection, anchorMessageId) }
    }

    /** Routes external ACTION_SEND / ACTION_SEND_MULTIPLE intents directly to Compose ExpressiveShareSheet. */
    @JvmStatic
    fun openShareFromIntent(
        layout: INavigationLayout?,
        accountSlot: Int,
        intent: Intent?
    ): Boolean {
        if (!canRouteIntent(layout, accountSlot) || layout == null) return false
        val pending = extractPendingShare(intent) ?: return false
        return routeIntoHome(layout) { it.openExternalShare(pending) }
    }
}
