package org.telegram.ui.expressive

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.widget.Toast
import org.telegram.messenger.AndroidUtilities

/**
 * Crash-loop circuit breaker: if Expressive home crashes in its first 5 seconds twice in a row,
 * resets standalone Expressive UI preferences so startup stays recoverable. A launch that the user
 * or the system cut short is not a crash.
 */
internal class ExpressiveCrashGuard(
    private val prefs: SharedPreferences,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val crashedSince: (Long) -> Boolean = { true },
    private val onTripCircuitBreaker: () -> Unit = {}
) {
    fun beginLaunch(): Boolean {
        val pending = prefs.getLong(KEY_PENDING_TS, 0L)
        var crashes = prefs.getInt(KEY_CRASH_COUNT, 0)
        if (pending > 0L && crashedSince(pending)) {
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

/** P2-A5: the preferences file ExpressiveRoot actually uses (and the crash guard resets). */
internal const val EXPRESSIVE_UI_PREFS_NAME = "expressive_debug_study"

object ExpressiveLauncher {
    internal fun shouldOpen(activated: Boolean, locked: Boolean, isTop: Boolean, visited: Boolean) =
        activated && !locked && isTop && !visited

    internal fun guardFor(context: Context): ExpressiveCrashGuard = ExpressiveCrashGuard(
        prefs = context.getSharedPreferences(ExpressiveCrashGuard.PREFS_NAME, Context.MODE_PRIVATE),
        crashedSince = { crashedSince(context, it) },
        onTripCircuitBreaker = {
            context.getSharedPreferences(EXPRESSIVE_UI_PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
            AndroidUtilities.runOnUIThread {
                Toast.makeText(
                    context.applicationContext,
                    ExCommon.detectedAbnormalUiStateExpressiveView,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    )

    /** Whether the app crashed or froze after [since], going by the system's record of how it ended. */
    private fun crashedSince(context: Context, since: Long): Boolean {
        // There is no such record before Android 11, so any launch that was cut short counts there.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
        return context.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(context.packageName, 0, 0)
            .any { it.timestamp >= since && isCrashExit(it.reason) }
    }
}

/** Tells a crash or a freeze from being swiped away, force-stopped, updated or reclaimed. */
internal fun isCrashExit(reason: Int): Boolean = when (reason) {
    ApplicationExitInfo.REASON_CRASH,
    ApplicationExitInfo.REASON_CRASH_NATIVE,
    ApplicationExitInfo.REASON_ANR,
    // Debug builds end a crash with System.exit, see FileLog.fatal.
    ApplicationExitInfo.REASON_EXIT_SELF -> true
    else -> false
}
