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
    SettingsLine("广告过滤管理", about = "管理本机规则和已隐藏消息",
        value = if (SharedConfig.localAdFilterEnabled) "${summary.enabledRuleCount} 条规则 · $count 条已隐藏" else "已关闭", onClick = open)
}

private enum class HiddenSource(val label: String) { All("全部"), Manual("手动隐藏"), Blocked("规则拦截") }
private enum class ClearFilter(val label: String) { Rules("清空全部规则"), Messages("清空并恢复全部已隐藏消息") }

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
                note.value = ActionNote(failureText(failure, "操作没有保存"), failed = true)
            } finally { busy = false }
        }
    }

    fun restore(row: LocalAdFilter.Record, rule: Rule?) {
        apply("已恢复显示", after = { disable = rule?.takeIf { it.enabled } }) {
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
                SwitchLine("启用广告过滤", enabled, about = "关闭后立即显示全部消息，保留本机规则和记录。", onChange = LocalAdFilter::setGlobalEnabled)
                SwitchLine("拦截广告消息通知", blockNotifications, enabled = enabled, onChange = LocalAdFilter::setBlockNotifications)
                SwitchLine("屏蔽官方推广与诈骗频道", official) {
                    AdFreeController.setEnabled(it)
                    official = it
                }
                FlowRow(Modifier.padding(horizontal = LINE_EDGE), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceChip("规则 (${rules.size})", !hidden) { hidden = false }
                    ChoiceChip("已隐藏消息 (${records.size})", hidden) { hidden = true }
                }
            }
            if (!hidden) {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        FilledTonalButton(onClick = { actions.add = true }) { Text("添加规则") }
                        if (rules.isNotEmpty()) ClearButton(ClearFilter.Rules, actions)
                    }
                    if (rules.isEmpty()) SettingsLine("暂无规则", about = "标记广告时可以选择标签、链接等特征，也可以在这里添加关键词或链接。")
                }
                items(rules, key = { "rule/${it.id}" }) { RuleCard(it, actions) }
            } else {
                item {
                    FlowRow(Modifier.padding(horizontal = LINE_EDGE), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HiddenSource.entries.forEach { ChoiceChip(it.label, source == it) { source = it } }
                    }
                    if (records.isNotEmpty()) ClearButton(ClearFilter.Messages, actions)
                    if (shown.isEmpty()) SettingsLine("暂无隐藏记录")
                    else if (actions.store.isLogFull) Text("只列出最近 ${LocalAdFilter.LOG_LIMIT} 条，更早的可用上面的按钮一起恢复。",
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
        SwitchLine("${adRuleKind(rule.kind)} · ${rule.displayLabel}", rule.enabled, "$label · 已拦截 ${rule.hitCount} 次", enabled = !actions.busy) {
            actions.apply { setRuleEnabled(rule.id, it) }
        }
        Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = !actions.busy, onClick = { actions.changeScope = rule }) { Text("更改范围") }
            TextButton(enabled = !actions.busy, onClick = { actions.apply("已删除规则") { deleteRule(rule.id) } }) {
                Text("删除", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun HiddenCard(row: LocalAdFilter.Record, rule: Rule?, actions: FilterActions) {
    val time = remember(row.timestamp) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(row.timestamp)) }
    val source = if (row.ruleId == 0L) "手动隐藏" else "命中规则：${rule?.let { adRuleName(it.kind, it.displayLabel) } ?: "已删除"}"
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(row.dialogTitle.ifBlank { adDialogTitle(actions.account.slot, row.dialogId) }, style = MaterialTheme.typography.titleSmall)
            Text(source, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Text(if (row.secret) "私密聊天消息" else row.preview.ifBlank { "媒体消息" },
                maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(time, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(enabled = !actions.busy, onClick = { actions.restore(row, rule) }) { Text("恢复显示") }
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
            if (dialog != rule.scopeDialogId) actions.apply("已更改范围") { setRuleScope(rule.id, dialog) }
        }
    }
    actions.clear?.let { what ->
        AskDialog("${what.label}？", "确认", onAction = {
            actions.clear = null
            actions.apply(if (what == ClearFilter.Rules) "已清空规则" else "已恢复显示") {
                if (what == ClearFilter.Rules) clearAllRules() else clearAllHiddenAndLogs()
            }
        }, onDismiss = { actions.clear = null }, dangerous = true) {
            Text(if (what == ClearFilter.Rules) "将删除本账号的所有本机规则，手动隐藏记录会保留。" else "恢复所有已隐藏的消息并清空记录，规则仍会拦截以后的广告。")
        }
    }
    actions.disable?.let { matched ->
        AskDialog("同时停用这条规则？", "停用", onAction = {
            actions.disable = null
            actions.apply("已恢复显示，规则已停用") { setRuleEnabled(matched.id, false) }
        }, onDismiss = { actions.disable = null }) {
            Text("消息已恢复显示。停用后，其他命中「${adRuleName(matched.kind, matched.displayLabel)}」的消息也可重新显示。")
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
    AskDialog("添加规则", "保存", onAction = {
        actions.add = false
        actions.apply("已保存规则") {
            if (link) addManualRule(dialog, AdFilterMatcher.KIND_LINK_TARGET, pattern, pattern)
            else addManualRule(dialog, AdFilterMatcher.KIND_KEYWORD, pattern, input.trim())
        }
    }, onDismiss = { actions.add = false }, enabled = valid && !actions.busy, typing = true) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip("关键词", !link) { link = false }
                ChoiceChip("链接", link) { link = true }
            }
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text(if (link) "域名或完整链接" else "关键词（至少两个字符）") }, isError = input.isNotBlank() && !valid)
            if (link) Text(if (valid) "匹配 $pattern" else "公共平台链接需包含路径，例如 t.me/promo_bot", style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip(adDialogTitle(actions.account.slot, 0L), dialog == 0L) { dialog = 0L }
                ChoiceChip(if (dialog == 0L) "指定会话" else adDialogTitle(actions.account.slot, dialog), dialog != 0L) { picking = true }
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
    PickWindow("生效范围", onClose) {
        SearchField(query, { query = it }, Modifier.padding(horizontal = PAGE_EDGE), "搜索会话")
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), rememberFoundPosition(query), PaddingValues(horizontal = 6.dp, vertical = 6.dp)) {
            items(shown, key = { it.dialogId }) { chat ->
                PeerRow(chat.name, chat.dialogId, chat.kind, "", { onPick(chat.dialogId) }, chosen = chat.dialogId == chosen)
            }
            if (shown.isEmpty()) item("none") { PageNote("没有找到会话。") }
        }
    }
}
