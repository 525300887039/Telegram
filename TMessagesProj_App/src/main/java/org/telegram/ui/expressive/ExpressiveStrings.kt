package org.telegram.ui.expressive

import android.content.res.Configuration
import android.content.res.Resources
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.NotificationCenter
import java.util.Locale

/**
 * P2-B8: resolves a UI string. Normally Telegram's language via LocaleController (remote pack first, then
 * the bundled en / zh-rCN resource). Exception: on a Chinese system Telegram does not find its Chinese pack by
 * itself and falls back to English (and even persists that once the remote "en" pack downloads); following it
 * there would mix English buttons into the Chinese-first Expressive UI, so a Chinese system wins over a non-Chinese
 * Telegram language (LocaleController.usesBundledChinese, which holds for the texts of the core as well).
 * The Chinese literal is the last resort (JVM tests / early startup).
 */
internal fun exs(res: Int, fallback: String): String {
    // Observe language revision in Compose so strings update in place without wiping navigation state.
    ExpressiveLocaleState.revision
    val value = try {
        if (LocaleController.usesBundledChinese()) {
            chineseResources.getString(res)
        } else if (isExplicitSimplifiedChinese() && isExpressiveOnlyResource(res)) {
            chineseResources.getString(res)
        } else {
            LocaleController.getString(res)
        }
    } catch (_: Throwable) {
        null
    }
    return if (value.isNullOrBlank() || value.startsWith("LOC_ERR")) fallback else value
}

private fun isExplicitSimplifiedChinese(): Boolean = runCatching {
    val info = LocaleController.getInstance().currentLocaleInfo ?: return@runCatching false
    val code = info.shortName.orEmpty().lowercase(Locale.ROOT)
    code == "zh_hans" || code == "zh-hans" || code == "zh_cn" || code == "zh-cn"
}.getOrDefault(false)

private fun isExpressiveOnlyResource(res: Int): Boolean = runCatching {
    ApplicationLoader.applicationContext.resources.getResourceEntryName(res).startsWith("ex_")
}.getOrDefault(false)

/** App resources resolved in Chinese (LocaleController rewrites the app's own configuration). */
private val chineseResources: Resources by lazy {
    val app = ApplicationLoader.applicationContext
    val config = Configuration(app.resources.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
    app.createConfigurationContext(config).resources
}

/** The language dates are written in, that of the texts around them. */
internal fun dateLocale(): Locale = if (LocaleController.usesBundledChinese()) Locale.SIMPLIFIED_CHINESE else Locale.getDefault()

/** Formats a resource string with arguments, falling back to the Chinese template. */
internal fun exf(res: Int, fallback: String, vararg args: Any?): String =
    runCatching { String.format(exs(res, fallback), *args) }.getOrElse {
        runCatching { String.format(fallback, *args) }.getOrElse { fallback }
    }

/** Formats an upstream Telegram plural string key via LocaleController, falling back to the Chinese template. */
internal fun exp(key: String, count: Int, fallback: String, vararg args: Any?): String {
    ExpressiveLocaleState.revision
    val value = try {
        LocaleController.formatPluralString(key, count, *args)
    } catch (_: Throwable) {
        null
    }
    if (!value.isNullOrBlank() && !value.startsWith("LOC_ERR")) return value
    return runCatching { String.format(fallback, count, *args) }.getOrElse { fallback }
}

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
