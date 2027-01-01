package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.telegram.messenger.LocaleController
import org.telegram.messenger.NotificationCenter

internal const val SIMPLIFIED_CHINESE = "zh_hans"

/** The languages that most people here look for. */
private val FIRST_LANGUAGES = listOf(SIMPLIFIED_CHINESE, "zh_hant", "en")

/** The languages that most people look for first, then the others as they came. */
internal fun <T> languagesInOrder(languages: List<T>, code: (T) -> String): List<T> =
    languages.sortedBy { language -> FIRST_LANGUAGES.indexOf(code(language)).let { if (it < 0) FIRST_LANGUAGES.size else it } }

/** The language of what is on the screen. On a Chinese system that is Chinese until a language is picked, see [LocaleController.usesBundledChinese]. */
internal fun shownLanguage(bundledChinese: Boolean, current: String): String = if (bundledChinese) SIMPLIFIED_CHINESE else current

private fun LocaleController.LocaleInfo.matches(query: String) = query.isEmpty() ||
    listOf(name, nameEnglish, shortName).any { it.orEmpty().contains(query, ignoreCase = true) }

@Composable
internal fun ExpressiveLanguageSettingsScreen(accountSlot: Int, onLanguageApplied: () -> Unit) {
    var changes by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var applying by remember { mutableStateOf<String?>(null) }
    DisposableEffect(accountSlot) {
        LocaleController.getInstance().loadRemoteLanguages(accountSlot, false)
        val global = NotificationCenter.getGlobalInstance()
        val observer = NotificationCenter.NotificationCenterDelegate { _, _, _ -> changes++ }
        global.addObserver(observer, NotificationCenter.suggestedLangpack)
        global.addObserver(observer, NotificationCenter.reloadInterface)
        onDispose {
            global.removeObserver(observer, NotificationCenter.suggestedLangpack)
            global.removeObserver(observer, NotificationCenter.reloadInterface)
        }
    }
    val languages = remember(changes) {
        val controller = LocaleController.getInstance()
        val all = controller.languages.orEmpty() + controller.remoteLanguages.orEmpty()
        languagesInOrder(all.filter { !it.getKey().isNullOrBlank() }.distinctBy { it.getKey() }) { it.shortName.orEmpty() }
    }
    val shown = remember(changes) {
        shownLanguage(LocaleController.usesBundledChinese(), LocaleController.getInstance().currentLocaleInfo?.getKey().orEmpty())
    }
    fun choose(language: LocaleController.LocaleInfo) {
        fun applied() {
            applying = null
            changes++
            onLanguageApplied()
        }
        applying = language.getKey()
        // Without a request there is nothing to wait for: the language is there already.
        if (chooseLanguage(accountSlot, language, ::applied) == 0) {
            ExpressiveLocaleState.bump()
            applied()
        }
    }
    Column(Modifier.fillMaxSize()) {
        SearchField(query, { query = it }, Modifier.padding(horizontal = PAGE_EDGE, vertical = 6.dp), ExSettings.searchLanguages)
        val found = remember(languages, query) { languages.filter { it.matches(query.trim()) } }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), rememberFoundPosition(query), SETTINGS_PADDING) {
            // Its texts come with the app, also where the list of the server does not have it.
            if (query.isBlank() && shown == SIMPLIFIED_CHINESE && languages.none { it.getKey() == SIMPLIFIED_CHINESE }) item("bundled") {
                LanguageLine("简体中文", "Chinese (Simplified)", chosen = true, applying = false, enabled = false) {}
            }
            items(found, key = { it.getKey().orEmpty() }) { language ->
                val name = language.name.orEmpty().ifBlank { language.shortName.orEmpty() }
                LanguageLine(
                    name, language.nameEnglish.orEmpty().takeIf { it != name }.orEmpty(),
                    chosen = language.getKey() == shown, applying = applying == language.getKey(), enabled = applying == null
                ) { choose(language) }
            }
            if (found.isEmpty()) item("none") { PageNote(ExSettings.languageNotFound) }
        }
    }
}

@Composable
private fun LanguageLine(name: String, english: String, chosen: Boolean, applying: Boolean, enabled: Boolean, onChoose: () -> Unit) = SettingsLine(
    name, about = english, onClick = if (enabled) onChoose else null,
    end = {
        if (applying) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        else if (chosen) Icon(ExpressiveIcons.Check, contentDescription = ExSettings.currentLanguage, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
    }
)
