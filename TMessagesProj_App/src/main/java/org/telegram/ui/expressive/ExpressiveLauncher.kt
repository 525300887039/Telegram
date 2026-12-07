package org.telegram.ui.expressive

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.widget.Toast
import org.telegram.messenger.AndroidUtilities

/**
 * Crash-loop circuit breaker: if Expressive home fails to survive 5 seconds twice in a row,
 * resets standalone Expressive UI preferences so startup stays recoverable.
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

/** P2-A5: the preferences file ExpressiveRoot actually uses (and the crash guard resets). */
internal const val EXPRESSIVE_UI_PREFS_NAME = "expressive_debug_study"

object ExpressiveLauncher {
    internal fun shouldOpen(activated: Boolean, locked: Boolean, isTop: Boolean, visited: Boolean) =
        activated && !locked && isTop && !visited

    internal fun guardFor(context: Context): ExpressiveCrashGuard = ExpressiveCrashGuard(
        prefs = context.getSharedPreferences(ExpressiveCrashGuard.PREFS_NAME, Context.MODE_PRIVATE),
        onTripCircuitBreaker = {
            context.getSharedPreferences(EXPRESSIVE_UI_PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
            AndroidUtilities.runOnUIThread {
                Toast.makeText(
                    context.applicationContext,
                    "检测到界面状态异常，已自动重置 Expressive 视图偏好",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    )
}
