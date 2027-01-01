package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.AdFilterMatcher
import org.telegram.messenger.AdFilterMatcher.Rule
import org.telegram.messenger.AdFreeController
import org.telegram.messenger.LocalAdFilter
import org.telegram.messenger.MessagesController
import org.telegram.messenger.SharedConfig
import java.text.DateFormat
import java.util.Date

@Composable
internal fun AdFilterSettingsLine(slot: Int, open: () -> Unit) {
    val revision = rememberAdFilterLogRevision(slot)
    val summary = remember(slot, revision) { LocalAdFilter.getInstance(slot).summary }
    val count = summary.hiddenCount + summary.blockedLogCount
    SettingsLine(ExSettings.adFilterManagement, about = ExSettings.manageLocalRulesAndHiddenMessages,
        value = if (SharedConfig.localAdFilterEnabled) ExSettings.rulesHidden(summary.enabledRuleCount, count) else ExSettings.off, onClick = open)
}

private enum class HiddenSource(val label: String) { All(Ex.all), Manual(ExSettings.manuallyHidden), Blocked(ExSettings.blockedByRule) }
private enum class ClearFilter(val label: String) { Rules(ExSettings.clearAllRules), Messages(ExSettings.clearRestoreAllHiddenMessages) }

private class FilterActions(val account: DialogAccount, private val scope: CoroutineScope) {
    val store = LocalAdFilter.getInstance(account.slot)
    var add by mutableStateOf(false)
    var changeScope by mutableStateOf<Rule?>(null)
    var clear by mutableStateOf<ClearFilter?>(null)
    var disable by mutableStateOf<Rule?>(null)
    var busy by mutableStateOf(false)
    val note = mutableStateOf<ActionNote?>(null)

    fun apply(message: String? = null, after: () -> Unit = {}, write: LocalAdFilter.() -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    check(account.isCurrent())
                    store.write()
                }
                note.value = message?.let { ActionNote(it) }
                after()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                note.value = ActionNote(failureText(failure, ExSettings.actionWasnTSaved), failed = true)
            } finally { busy = false }
        }
    }

    fun restore(row: LocalAdFilter.Record, rule: Rule?) {
        apply(ExSettings.restored, after = { disable = rule?.takeIf { it.enabled } }) {
            if (row.ruleId == 0L) restoreHiddenMessage(row.dialogId, row.mid, row.groupedId)
            else allowBlockedMessage(row.dialogId, row.mid, row.groupedId)
        }
    }
}

@Composable
internal fun ExpressiveAdFilterSettingsScreen(slot: Int) {
    val revision = rememberAdFilterLogRevision(slot)
    val scope = rememberCoroutineScope()
    val actions = remember(slot) { FilterActions(DialogAccount.of(slot), scope) }
    val rules = remember(actions, revision) { actions.store.allRules }
    val byId = remember(rules) { rules.associateBy { it.id } }
    val records = remember(actions, revision) {
        (actions.store.hiddenMessages + actions.store.blockedLogs).sortedByDescending { it.timestamp }
    }
    var hidden by remember(slot) { mutableStateOf(false) }
    var source by remember(slot) { mutableStateOf(HiddenSource.All) }
    val shown = remember(records, source) {
        records.filter { source == HiddenSource.All || (it.ruleId == 0L) == (source == HiddenSource.Manual) }
    }
    val enabled = SharedConfig.localAdFilterEnabled
    val blockNotifications = SharedConfig.adFilterBlockNotifications
    var official by remember(slot, revision) { mutableStateOf(AdFreeController.isEnabled()) }
    Column(Modifier.fillMaxSize()) {
        ActionNoteLine(actions.note)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = SETTINGS_PADDING, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item {
                SwitchLine(ExSettings.enableAdFilter, enabled, about = ExSettings.turningThisOffImmediatelyShowsAll, onChange = LocalAdFilter::setGlobalEnabled)
                SwitchLine(ExSettings.blockAdMessageNotifications, blockNotifications, enabled = enabled, onChange = LocalAdFilter::setBlockNotifications)
                SwitchLine(ExSettings.blockOfficialSponsoredAdsScamChannels, official) {
                    AdFreeController.setEnabled(it)
                    official = it
                }
                FlowRow(Modifier.padding(horizontal = LINE_EDGE), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceChip(ExSettings.rules(rules.size), !hidden) { hidden = false }
                    ChoiceChip(ExSettings.hiddenMessages(records.size), hidden) { hidden = true }
                }
            }
            if (!hidden) {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        FilledTonalButton(onClick = { actions.add = true }) { Text(ExSettings.addRule) }
                        if (rules.isNotEmpty()) ClearButton(ClearFilter.Rules, actions)
                    }
                    if (rules.isEmpty()) SettingsLine(ExSettings.noRulesYet, about = ExSettings.pickHashtagsLinksOrOtherTraits)
                }
                items(rules, key = { "rule/${it.id}" }) { RuleCard(it, actions) }
            } else {
                item {
                    FlowRow(Modifier.padding(horizontal = LINE_EDGE), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HiddenSource.entries.forEach { ChoiceChip(it.label, source == it) { source = it } }
                    }
                    if (records.isNotEmpty()) ClearButton(ClearFilter.Messages, actions)
                    if (shown.isEmpty()) SettingsLine(ExSettings.noHiddenLogsYet)
                    else if (actions.store.isLogFull) Text(ExSettings.showingTheLatestItemsUseThe(LocalAdFilter.LOG_LIMIT),
                        Modifier.padding(LINE_EDGE), style = MaterialTheme.typography.bodySmall)
                }
                items(shown, key = { "record/${if (it.ruleId == 0L) "m" else "b"}/${it.dialogId}/${it.mid}" }) { HiddenCard(it, byId[it.ruleId], actions) }
            }
        }
    }
    FilterDialogs(actions)
}

@Composable
private fun ClearButton(what: ClearFilter, actions: FilterActions) {
    TextButton(onClick = { actions.clear = what }, enabled = !actions.busy) { Text(what.label, color = MaterialTheme.colorScheme.error) }
}

@Composable
private fun RuleCard(rule: Rule, actions: FilterActions) {
    val label = adDialogTitle(actions.account.slot, rule.scopeDialogId)
    Card(Modifier.fillMaxWidth()) {
        SwitchLine("${adRuleKind(rule.kind)} · ${rule.displayLabel}", rule.enabled, ExSettings.blockedTimes(label, rule.hitCount), enabled = !actions.busy) {
            actions.apply { setRuleEnabled(rule.id, it) }
        }
        Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = !actions.busy, onClick = { actions.changeScope = rule }) { Text(ExSettings.changeScope) }
            TextButton(enabled = !actions.busy, onClick = { actions.apply(ExSettings.ruleDeleted) { deleteRule(rule.id) } }) {
                Text(Ex.delete, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun HiddenCard(row: LocalAdFilter.Record, rule: Rule?, actions: FilterActions) {
    val time = remember(row.timestamp) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(row.timestamp)) }
    val source = if (row.ruleId == 0L) ExSettings.manuallyHidden else ExSettings.matchedRule(rule?.let { adRuleName(it.kind, it.displayLabel) } ?: ExSettings.deleted)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(row.dialogTitle.ifBlank { adDialogTitle(actions.account.slot, row.dialogId) }, style = MaterialTheme.typography.titleSmall)
            Text(source, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Text(if (row.secret) ExSettings.secretChatMessages else row.preview.ifBlank { ExChat.mediaMessage },
                maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(time, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(enabled = !actions.busy, onClick = { actions.restore(row, rule) }) { Text(ExSettings.restore) }
            }
        }
    }
}

@Composable
private fun FilterDialogs(actions: FilterActions) {
    if (actions.add) AddRuleDialog(actions)
    actions.changeScope?.let { rule ->
        ScopePicker(actions.account, rule.scopeDialogId, onClose = { actions.changeScope = null }) { dialog ->
            actions.changeScope = null
            if (dialog != rule.scopeDialogId) actions.apply(ExSettings.scopeUpdated) { setRuleScope(rule.id, dialog) }
        }
    }
    actions.clear?.let { what ->
        AskDialog("${what.label}？", ExSettings.confirm, onAction = {
            actions.clear = null
            actions.apply(if (what == ClearFilter.Rules) ExSettings.rulesCleared else ExSettings.restored) {
                if (what == ClearFilter.Rules) clearAllRules() else clearAllHiddenAndLogs()
            }
        }, onDismiss = { actions.clear = null }, dangerous = true) {
            Text(if (what == ClearFilter.Rules) ExSettings.allLocalRulesForThisAccount else ExSettings.restoreAllHiddenMessagesAndClear)
        }
    }
    actions.disable?.let { matched ->
        AskDialog(ExSettings.alsoDisableThisRule, ExSettings.disable, onAction = {
            actions.disable = null
            actions.apply(ExSettings.restoredAndRuleDisabled) { setRuleEnabled(matched.id, false) }
        }, onDismiss = { actions.disable = null }) {
            Text(ExSettings.messageRestoredDisablingThisRuleWill(adRuleName(matched.kind, matched.displayLabel)))
        }
    }
}

@Composable
private fun AddRuleDialog(actions: FilterActions) {
    var link by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var dialog by remember { mutableLongStateOf(0L) }
    var picking by remember { mutableStateOf(false) }
    val pattern = if (link) AdFilterMatcher.normalizeLinkTarget(input) else AdFilterMatcher.foldForKeyword(input).trim()
    val valid = pattern.length >= 2
    AskDialog(ExSettings.addRule, Ex.save, onAction = {
        actions.add = false
        actions.apply(ExSettings.ruleSaved) {
            if (link) addManualRule(dialog, AdFilterMatcher.KIND_LINK_TARGET, pattern, pattern)
            else addManualRule(dialog, AdFilterMatcher.KIND_KEYWORD, pattern, input.trim())
        }
    }, onDismiss = { actions.add = false }, enabled = valid && !actions.busy, typing = true) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip(ExSettings.keyword, !link) { link = false }
                ChoiceChip(ExChat.link, link) { link = true }
            }
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(if (link) ExSettings.domainOrFullLink else ExSettings.keywordAtLeast2Characters) }, isError = input.isNotBlank() && !valid)
            if (link) Text(if (valid) ExSettings.matches(pattern) else ExSettings.publicPlatformLinksMustIncludeA, style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip(adDialogTitle(actions.account.slot, 0L), dialog == 0L) { dialog = 0L }
                ChoiceChip(if (dialog == 0L) ExSettings.specificChats else adDialogTitle(actions.account.slot, dialog), dialog != 0L) { picking = true }
            }
        }
    }
    if (picking) ScopePicker(actions.account, dialog, onClose = { picking = false }) { dialog = it; picking = false }
}

/** Where a rule holds: in one chat, or in all of them for 0. A tap takes it. */
@Composable
private fun ScopePicker(account: DialogAccount, chosen: Long, onClose: () -> Unit, onPick: (Long) -> Unit) {
    var query by remember { mutableStateOf("") }
    val chats = remember(account) {
        val dialogs = MessagesController.getInstance(account.slot).allDialogs.map { it.id }.filter { isSupportedDialogId(it) && it != account.userId }
        (listOf(0L, chosen) + dialogs).distinct().map { ChatSelection(account, it, adDialogTitle(account.slot, it), if (it == 0L) PeerKind.Group else peerSelection(account, it).kind) }
    }
    val shown = remember(chats, query) { chats.filter { it.name.contains(query.trim(), ignoreCase = true) } }
    PickWindow(ExSettings.scope, onClose) {
        SearchField(query, { query = it }, Modifier.padding(horizontal = PAGE_EDGE), ExSettings.searchChats)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), rememberFoundPosition(query), PaddingValues(horizontal = 6.dp, vertical = 6.dp)) {
            items(shown, key = { it.dialogId }) { chat ->
                PeerRow(chat.name, chat.dialogId, chat.kind, "", { onPick(chat.dialogId) }, chosen = chat.dialogId == chosen)
            }
            if (shown.isEmpty()) item("none") { PageNote(ExSettings.noChatsFound) }
        }
    }
}
