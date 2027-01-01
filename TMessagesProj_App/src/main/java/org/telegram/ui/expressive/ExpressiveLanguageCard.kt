package org.telegram.ui.expressive

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter

internal const val LANGUAGE_CARD_CLOSED = "expressive_language_card_closed"

/** Makes [language] the one of the whole app and downloads its pack. [onDone] runs afterwards, also when that failed. */
internal fun chooseLanguage(slot: Int, language: LocaleController.LocaleInfo, onDone: () -> Unit): Int {
    MessagesController.getGlobalMainSettings().edit()
        .putString("expressive_explicit_language", language.shortName.orEmpty())
        .apply()
    return LocaleController.getInstance().applyLanguage(language, true, false, false, true, slot) {
        AndroidUtilities.runOnUIThread {
            ExpressiveLocaleState.bump()
            onDone()
        }
    }
}

/** The Chinese pack that the server suggests for the language of the system. */
private fun suggestedChinesePack(slot: Int): LocaleController.LocaleInfo? =
    LocaleController.getInstance().getLanguageFromDict(MessagesController.getInstance(slot).suggestedLangCode)
        ?.takeIf { it.isRemote && it.pluralLangCode.orEmpty().startsWith("zh") }

/**
 * Offers the Chinese pack of Telegram above the chat list of a Chinese system. Without it notifications and other texts
 * of the core stay English, see [LocaleController.usesBundledChinese]. The card goes when the pack is here, when
 * another language is chosen in the settings, or for good when it is closed.
 */
@Composable
internal fun LanguageCard(
    slot: Int,
    choose: (language: LocaleController.LocaleInfo, onDone: () -> Unit) -> Unit = { language, onDone -> chooseLanguage(slot, language, onDone) }
) {
    val settings = remember { MessagesController.getGlobalMainSettings() }
    var closed by remember { mutableStateOf(settings.getBoolean(LANGUAGE_CARD_CLOSED, false)) }
    ExpressiveLocaleState.revision // Read, so that a change of the language is noticed.
    if (closed || !LocaleController.usesBundledChinese()) return

    var pack by remember(slot) { mutableStateOf(suggestedChinesePack(slot)) }
    DisposableEffect(slot) {
        val center = NotificationCenter.getGlobalInstance()
        val observer = NotificationCenter.NotificationCenterDelegate { _, _, _ -> pack = suggestedChinesePack(slot) }
        center.addObserver(observer, NotificationCenter.suggestedLangpack)
        if (pack == null) LocaleController.getInstance().loadRemoteLanguages(slot, false)
        onDispose { center.removeObserver(observer, NotificationCenter.suggestedLangpack) }
    }
    val language = pack ?: return

    // Already the current language: it was chosen before, and its texts are still on their way.
    var loading by remember(language) { mutableStateOf(LocaleController.getInstance().currentLocaleInfo === language) }
    var failed by remember(language) { mutableStateOf(false) }
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(ExSettings.notificationsCanAlsoShowInChinese, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(
                when {
                    loading -> ExSettings.downloadingWillSwitchAutomaticallyWhenDone(language.name)
                    failed -> ExSettings.downloadFailedWillRetryNextLaunch
                    else -> ExSettings.switchingToTelegramSOfficialPack(language.name)
                },
                style = MaterialTheme.typography.bodySmall
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = {
                    closed = true
                    settings.edit().putBoolean(LANGUAGE_CARD_CLOSED, true).apply()
                }) { Text(if (loading || failed) Ex.close else ExSettings.noThanks) }
                Button(
                    enabled = !loading,
                    onClick = {
                        loading = true
                        failed = false
                        choose(language) {
                            loading = false
                            failed = language.version == 0
                            if (!failed) Toast.makeText(ApplicationLoader.applicationContext, ExSettings.switchedTo(language.name), Toast.LENGTH_SHORT).show()
                        }
                    }
                ) { Text(if (loading) ExSettings.downloading else if (failed) Ex.retry else ExSettings.switch) }
            }
        }
    }
}
