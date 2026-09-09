package org.telegram.debug

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.telegram.messenger.*

/** Reads the already-loaded controller snapshot; optional navigation opens only our cache reader. */
@Composable internal fun ReadOnlyDialogs(visible: Boolean, drafts: ChatDraftStore? = null, onOpen: ((DialogAccount, DialogRow) -> Unit)? = null) {
    var generation by remember { mutableIntStateOf(0) }
    DisposableEffect(Unit) {
        val observer = NotificationCenter.NotificationCenterDelegate { _, _, _ -> generation++ }
        val events = intArrayOf(NotificationCenter.dialogsNeedReload, NotificationCenter.updateInterfaces,
            NotificationCenter.mainUserInfoChanged, NotificationCenter.appDidLogout)
        for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) for (e in events) NotificationCenter.getInstance(a).addObserver(observer, e)
        onDispose { for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) for (e in events) NotificationCenter.getInstance(a).removeObserver(observer, e) }
    }
    val accounts = remember(generation) {
        (0 until UserConfig.MAX_ACCOUNT_COUNT).mapNotNull { slot ->
            UserConfig.getInstance(slot).let { config -> config.currentUser?.let { DialogAccount(slot, it.id, config.loginTime) } }
        }
    }
    LaunchedEffect(accounts) { drafts?.retainAccounts(accounts) }
    // Keep the holder alive while the demo is visible, including logout invalidation.
    ReadOnlyDialogAccounts(visible, accounts, UserConfig.selectedAccount) { selected ->
        val rows = remember(selected, generation) {
            val controller = MessagesController.getInstance(selected.slot)
            controller.getDialogs(0).filter { DialogObject.isUserDialog(it.id) || DialogObject.isChatDialog(it.id) }.map { d ->
                val peer = if (DialogObject.isUserDialog(d.id)) controller.getUser(d.id) else controller.getChat(-d.id)
                DialogRow(d.id, DialogObject.getDialogTitle(peer).ifBlank { "未加载名称" }, d.unread_count, d.unread_mark)
            }
        }
        ReadOnlyDialogRows(rows, onOpen = onOpen?.let { open -> { row -> open(selected, row) } })
    }
}

internal data class DialogAccount(val slot: Int, val userId: Long, val loginTime: Int = 0) {
    val key: String get() = "$slot:$userId:$loginTime"
    fun isCurrent(): Boolean = UserConfig.getInstance(slot).let { it.clientUserId == userId && it.loginTime == loginTime }
}
internal data class DialogRow(val id: Long, val name: String, val count: Int, val marked: Boolean)

@Composable internal fun ReadOnlyDialogAccounts(
    visible: Boolean,
    accounts: List<DialogAccount>,
    initialSlot: Int,
    content: @Composable (DialogAccount) -> Unit
) {
    var selectedKey by rememberSaveable { mutableStateOf(accounts.firstOrNull { it.slot == initialSlot }?.key) }
    val holder = rememberSaveableStateHolder()
    var retainedKeys by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val keys = accounts.map { it.key }
    LaunchedEffect(keys) {
        (retainedKeys - keys.toSet()).forEach { holder.removeState(it) }
        retainedKeys = ArrayList(keys)
    }
    val selected = accounts.firstOrNull { it.key == selectedKey } ?: accounts.firstOrNull()
    SideEffect { selectedKey = selected?.key }
    if (!visible) return
    if (selected == null) {
        Text("尚未登录账号，无法显示真实会话", Modifier.padding(24.dp))
        return
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        accounts.forEach { a ->
            FilterChip(selected == a, { selectedKey = a.key }, label = { Text("账号 ${a.slot + 1}") })
        }
    }
    holder.SaveableStateProvider(selected.key) { content(selected) }
}

@Composable internal fun ReadOnlyDialogRows(rows: List<DialogRow>, position: LazyListState = rememberLazyListState(), onOpen: ((DialogRow) -> Unit)? = null) {
    var query by rememberSaveable { mutableStateOf("") }
    var unread by rememberSaveable { mutableStateOf(false) }
    OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        singleLine = true, placeholder = { Text("搜索真实会话名称") })
    FilterChip(unread, { unread = !unread }, label = { Text("仅未读") }, modifier = Modifier.padding(horizontal = 12.dp))
    Text("只读 · 已加载的主列表 · 不含归档与加密会话", Modifier.padding(12.dp), style = MaterialTheme.typography.labelSmall)
    val filtered = rows.filter { (!unread || it.count > 0 || it.marked) && it.name.contains(query.trim(), ignoreCase = true) }
    LazyColumn(state = position, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (filtered.isEmpty()) item { Text(if (rows.isEmpty()) "主列表尚无已加载会话，请返回原页面加载" else "没有匹配会话") }
        items(filtered, key = { it.id }) { row ->
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = if (onOpen == null) Modifier else Modifier.clickable(onClickLabel = "阅读本机缓存") { onOpen(row) }) {
                Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(row.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (row.count > 0) Badge(Modifier.semantics { contentDescription = "${row.count} 条未读" }) { Text(row.count.toString()) }
                    else if (row.marked) Badge(Modifier.semantics { contentDescription = "已标为未读" })
                }
            }
        }
    }
}
