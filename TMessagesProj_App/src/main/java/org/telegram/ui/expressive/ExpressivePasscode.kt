package org.telegram.ui.expressive

import android.content.Context
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.SharedConfig

/** So many digits has a passcode of digits. */
internal const val PIN_LENGTH = 4

/**
 * P0-4: read-only by default. AndroidUtilities.needShowPasscode(true) consumes ForegroundDetector's
 * wasInBackground flag, so only the host activity's latch (evaluateAndLatchPasscodeLock) may pass reset=true.
 */
internal fun isExpressivePasscodeLocked(reset: Boolean = false): Boolean =
    SharedConfig.passcodeHash.isNotEmpty() &&
        (SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter || AndroidUtilities.needShowPasscode(reset))

/**
 * P0-4: remaining lockout seconds after too many bad passcodes. After a reboot elapsedRealtime restarts
 * below the stored base; the result is always clamped to [0, retryInMs] so it can never overflow.
 */
internal fun computePasscodeRetrySeconds(retryInMs: Long, lastUptimeMs: Long, nowUptimeMs: Long): Int {
    if (retryInMs <= 0L) return 0
    val left = if (nowUptimeMs < lastUptimeMs) retryInMs
    else (retryInMs - (nowUptimeMs - lastUptimeMs)).coerceIn(0L, retryInMs)
    return ((left + 999L) / 1000L).toInt()
}

/** Bumped whenever a FLAG_SECURE related preference changes so the host re-applies window flags. */
internal object ExpressiveSecureState {
    var revision by mutableIntStateOf(0)
    fun bump() { revision++ }
}

internal fun currentPasscodeRetrySeconds(): Int {
    val now = SystemClock.elapsedRealtime()
    if (SharedConfig.passcodeRetryInMs > 0 && now < SharedConfig.lastUptimeMillis) {
        // Device rebooted: restart the window from now instead of an overflowing negative delta.
        SharedConfig.lastUptimeMillis = now
        SharedConfig.saveConfig()
    }
    return computePasscodeRetrySeconds(SharedConfig.passcodeRetryInMs, SharedConfig.lastUptimeMillis, now)
}

/** Whether a face or a finger can open the app: it was allowed to, and the device knows one. */
private fun opensByBiometrics(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !SharedConfig.useFingerprintLock) return false
    // Before there was a way to ask, trying is the only way to know.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
    @Suppress("DEPRECATION")
    return context.getSystemService(android.hardware.biometrics.BiometricManager::class.java)?.canAuthenticate() == android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS
}

@Composable
internal fun ExpressivePasscodeGate(
    onUnlocked: () -> Unit
) {
    val context = LocalContext.current
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    /** For so many seconds nothing can be tried. */
    var wait by remember { mutableIntStateOf(currentPasscodeRetrySeconds()) }
    val pin = SharedConfig.passcodeType == SharedConfig.PASSCODE_TYPE_PIN
    val biometrics = remember { opensByBiometrics(context) }

    LaunchedEffect(wait > 0) {
        while (wait > 0) {
            delay(1000)
            wait = currentPasscodeRetrySeconds()
        }
    }

    fun unlockNow() {
        SharedConfig.appLocked = false
        SharedConfig.isWaitingForPasscodeEnter = false
        SharedConfig.badPasscodeTries = 0
        SharedConfig.passcodeRetryInMs = 0
        SharedConfig.saveConfig()
        onUnlocked()
    }

    fun triggerBiometric(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !biometrics) return
        runCatching {
            val prompt = android.hardware.biometrics.BiometricPrompt.Builder(ctx)
                .setTitle(ExSettings.unlockTelegramExpressive)
                .setSubtitle(ExSettings.verifyBiometricsToContinue)
                .setNegativeButton(ExSettings.usePassword, ctx.mainExecutor) { _, _ -> }
                .build()
            prompt.authenticate(
                CancellationSignal(),
                ctx.mainExecutor,
                object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult?) {
                        AndroidUtilities.runOnUIThread { unlockNow() }
                    }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        if (errorCode != android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED &&
                            errorCode != android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                        ) {
                            AndroidUtilities.runOnUIThread { error = errString?.toString() }
                        }
                    }
                }
            )
        }
    }

    LaunchedEffect(Unit) { if (wait == 0) triggerBiometric(context) }

    fun submit() {
        if (wait > 0 || input.length < if (pin) PIN_LENGTH else 1) return
        if (SharedConfig.checkPasscode(input)) return unlockNow()
        input = ""
        SharedConfig.increaseBadPasscodeTries()
        wait = currentPasscodeRetrySeconds()
        error = ExSettings.incorrectPasswordPleaseTryAgain
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize().systemBarsPadding().imePadding(), Alignment.Center) {
            Column(
                Modifier.widthIn(max = 360.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                Arrangement.spacedBy(14.dp), Alignment.CenterHorizontally
            ) {
                Icon(ExpressiveIcons.Shield, contentDescription = null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
                Text(ExSettings.appLocked, style = MaterialTheme.typography.titleLarge)
                SecretField(
                    input, { next ->
                        input = if (pin) next.filter(Char::isDigit).take(PIN_LENGTH) else next.take(64)
                        error = null
                        if (pin && input.length == PIN_LENGTH) submit()
                    },
                    if (pin) ExSettings.pin else ExSettings.password, Modifier.focusRequester(rememberTypingFocus(wait == 0)), digits = pin, enabled = wait == 0, onDone = ::submit
                )
                (if (wait > 0) ExSettings.tooManyIncorrectPasswordAttemptsTry(waitText(wait)) else error)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                // Digits are tried as soon as there are enough of them.
                if (!pin) Button(::submit, Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = wait == 0 && input.isNotEmpty(), shape = RoundedCornerShape(16.dp)) { Text(ExSettings.unlock) }
                if (biometrics && wait == 0) TextButton({ triggerBiometric(context) }) { Text(ExSettings.unlockWithBiometrics) }
            }
        }
    }
}
