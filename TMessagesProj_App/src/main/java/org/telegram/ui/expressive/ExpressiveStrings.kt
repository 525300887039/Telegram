package org.telegram.ui.expressive

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import org.telegram.messenger.LocaleController
import org.telegram.messenger.NotificationCenter

/**
 * P2-B8: resolves a UI string. Normally Telegram's language via LocaleController (remote pack first, then
 * the bundled en / zh-rCN resource). Exception: Telegram ships no Chinese, so on a Chinese system it falls
 * back to English (and even persists that once the remote "en" pack downloads); following it there would
 * mix English buttons into the Chinese-first Expressive UI, so a Chinese system wins over a non-Chinese
 * Telegram language. The Chinese literal is the last resort (JVM tests / early startup).
 */
internal fun exs(res: Int, fallback: String): String {
    // Observe language revision in Compose so strings update in place without wiping navigation state.
    ExpressiveLocaleState.revision
    val value = try {
        if (systemChineseOverridesTelegram()) systemLocaleResources().getString(res) else LocaleController.getString(res)
    } catch (_: Throwable) {
        null
    }
    return if (value.isNullOrBlank() || value.startsWith("LOC_ERR")) fallback else value
}

private fun systemLocale(): java.util.Locale {
    val sys = android.content.res.Resources.getSystem().configuration
    @Suppress("DEPRECATION")
    return if (android.os.Build.VERSION.SDK_INT >= 24) sys.locales[0] else sys.locale
}

private fun systemChineseOverridesTelegram(): Boolean {
    if (systemLocale().language != "zh") return false
    val controller = LocaleController.getInstance()
    if (controller.currentLocale?.language == "zh") return false
    val explicit = runCatching {
        org.telegram.messenger.MessagesController.getGlobalMainSettings()
            .getString("expressive_explicit_language", "").orEmpty()
    }.getOrDefault("")
    val current = controller.currentLocaleInfo?.shortName.orEmpty()
    if (explicit.isNotEmpty() && explicit == current) return false
    return true
}

private var cachedSystemResources: Pair<java.util.Locale, android.content.res.Resources>? = null

/** App resources resolved against the system locale (LocaleController rewrites the app's own configuration). */
private fun systemLocaleResources(): android.content.res.Resources {
    val locale = systemLocale()
    cachedSystemResources?.let { (l, r) -> if (l == locale) return r }
    val app = org.telegram.messenger.ApplicationLoader.applicationContext
    val config = android.content.res.Configuration(app.resources.configuration).apply { setLocale(locale) }
    return app.createConfigurationContext(config).resources.also { cachedSystemResources = locale to it }
}

/** Formats a resource string with arguments, falling back to the Chinese template. */
internal fun exf(res: Int, fallback: String, vararg args: Any?): String =
    runCatching { String.format(exs(res, fallback), *args) }.getOrElse { fallback }

/** Bumped whenever Telegram switches language (NotificationCenter.reloadInterface). */
internal object ExpressiveLocaleState {
    var revision by mutableIntStateOf(0)
        private set

    fun bump() { revision++ }
}

/** True when the current Telegram language is right-to-left. */
internal fun isExpressiveRtl(): Boolean = runCatching { LocaleController.isRTL }.getOrDefault(false)

/**
 * Re-composes the whole Expressive tree on language change and flips the layout direction for RTL languages.
 */
@Composable
internal fun ExpressiveLocaleProvider(content: @Composable () -> Unit) {
    DisposableEffect(Unit) {
        val center = NotificationCenter.getGlobalInstance()
        val observer = NotificationCenter.NotificationCenterDelegate { id, _, _ ->
            if (id == NotificationCenter.reloadInterface) ExpressiveLocaleState.bump()
        }
        center.addObserver(observer, NotificationCenter.reloadInterface)
        onDispose { center.removeObserver(observer, NotificationCenter.reloadInterface) }
    }
    val revision = ExpressiveLocaleState.revision
    val direction = remember(revision) { if (isExpressiveRtl()) LayoutDirection.Rtl else LayoutDirection.Ltr }
    CompositionLocalProvider(LocalLayoutDirection provides direction) {
        content()
    }
}
