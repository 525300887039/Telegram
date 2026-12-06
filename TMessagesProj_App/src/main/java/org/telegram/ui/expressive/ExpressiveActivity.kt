package org.telegram.ui.expressive

import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.view.WindowCompat
import androidx.fragment.app.FragmentActivity
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.SharedConfig
import org.telegram.messenger.UserConfig

/**
 * Pure standalone Compose Activity host (Phase A scaffold for Phase C Manifest cutover).
 * Zero dependency on LaunchActivity, MainTabsActivity, LoginActivity, or BaseFragment.
 */
class ExpressiveActivity : FragmentActivity() {
    private var passcodeLocked by mutableStateOf(false)
    private var accountRevision by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ApplicationLoader.postInitApplication()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 21) {
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = if (Build.VERSION.SDK_INT < 26) Color.BLACK else Color.TRANSPARENT
        }
        refreshLockState()

        val composeView = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val dark = isSystemInDarkTheme()
                ExpressiveTheme(dark = dark, dynamicColor = true) {
                    val locked = passcodeLocked
                    LaunchedEffect(locked) {
                        if (locked) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        else if (!SharedConfig.disableFlagSecureEnabled) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                    if (locked) {
                        ExpressivePasscodeGate(onUnlocked = { passcodeLocked = false })
                    } else {
                        val activated = remember(accountRevision) {
                            (0 until UserConfig.MAX_ACCOUNT_COUNT).any { UserConfig.getInstance(it).isClientActivated }
                        }
                        if (!activated) {
                            ExpressiveAuthScreen(
                                accountSlot = findAvailableAuthSlot(),
                                canCancel = false,
                                onAuthenticated = { accountRevision++ }
                            )
                        } else {
                            // Standalone host authenticated state; full root wiring completes in Phase C cutover.
                            ExpressiveAuthScreen(
                                accountSlot = findAvailableAuthSlot(),
                                canCancel = true,
                                onCancel = { finish() },
                                onAuthenticated = { accountRevision++ }
                            )
                        }
                    }
                }
            }
        }
        setContentView(composeView)
    }

    override fun onResume() {
        super.onResume()
        refreshLockState()
    }

    private fun refreshLockState() {
        passcodeLocked = isExpressivePasscodeLocked()
    }
}
