package org.telegram.ui.expressive

import android.content.Context
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.SharedConfig

internal fun isExpressivePasscodeLocked(): Boolean =
    SharedConfig.passcodeHash.isNotEmpty() &&
        (SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter || AndroidUtilities.needShowPasscode(true))

@Composable
internal fun ExpressivePasscodeGate(
    onUnlocked: () -> Unit
) {
    val context = LocalContext.current
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var retryRemainSec by remember { mutableIntStateOf(0) }
    val isPin = SharedConfig.passcodeType == SharedConfig.PASSCODE_TYPE_PIN

    LaunchedEffect(retryRemainSec) {
        if (retryRemainSec > 0) {
            delay(1000)
            val left = ((SharedConfig.passcodeRetryInMs - (SystemClock.elapsedRealtime() - SharedConfig.lastUptimeMillis)).coerceAtLeast(0L) / 1000L).toInt()
            retryRemainSec = left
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
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !SharedConfig.useFingerprintLock) return
        runCatching {
            val prompt = android.hardware.biometrics.BiometricPrompt.Builder(ctx)
                .setTitle("解锁 Telegram Expressive")
                .setSubtitle("验证生物识别以继续使用")
                .setNegativeButton("使用密码", ctx.mainExecutor) { _, _ -> }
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

    LaunchedEffect(Unit) {
        if (SharedConfig.passcodeRetryInMs > 0) {
            val elapsed = SystemClock.elapsedRealtime() - SharedConfig.lastUptimeMillis
            retryRemainSec = ((SharedConfig.passcodeRetryInMs - elapsed).coerceAtLeast(0L) / 1000L).toInt()
        }
        if (retryRemainSec == 0) {
            triggerBiometric(context)
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(
            Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                tonalElevation = 2.dp,
                modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                        Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) {
                            Icon(ExpressiveIcons.Shield, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(26.dp))
                        }
                    }
                    Text("应用已锁定", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (isPin) "请输入 4 位 PIN 锁屏密码" else "请输入应用锁屏密码",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = input,
                        onValueChange = { next ->
                            input = if (isPin) next.filter(Char::isDigit).take(4) else next.take(64)
                            error = null
                        },
                        label = { Text(if (isPin) "PIN 码" else "密码") },
                        singleLine = true,
                        enabled = retryRemainSec == 0,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = if (isPin) KeyboardType.NumberPassword else KeyboardType.Password),
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    error?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    if (retryRemainSec > 0) {
                        Text("尝试次数过多，请等待 ${retryRemainSec} 秒后重试", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    Button(
                        onClick = {
                            if (retryRemainSec > 0 || input.isEmpty()) return@Button
                            if (SharedConfig.checkPasscode(input)) {
                                unlockNow()
                            } else {
                                input = ""
                                SharedConfig.increaseBadPasscodeTries()
                                if (SharedConfig.passcodeRetryInMs > 0) {
                                    retryRemainSec = (SharedConfig.passcodeRetryInMs / 1000L).toInt().coerceAtLeast(1)
                                }
                                error = "密码错误，请重试"
                            }
                        },
                        enabled = retryRemainSec == 0 && input.isNotEmpty(),
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    ) { Text("解锁") }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && SharedConfig.useFingerprintLock && retryRemainSec == 0) {
                        TextButton(onClick = { triggerBiometric(context) }) {
                            Text("使用生物识别解锁")
                        }
                    }
                }
            }
        }
    }
}
