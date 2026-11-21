package org.telegram.debug

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import java.io.File

/** Reads the already-loaded controller snapshot; optional navigation opens only our cache reader. */
@Composable internal fun ReadOnlyDialogs(visible: Boolean, drafts: ChatDraftStore? = null, onOpen: ((DialogAccount, DialogRow) -> Unit)? = null) {
    var generation by remember { mutableIntStateOf(0) }
    DisposableEffect(Unit) {
        val observer = NotificationCenter.NotificationCenterDelegate { _, _, _ -> generation++ }
        val events = intArrayOf(NotificationCenter.dialogsNeedReload, NotificationCenter.updateInterfaces,
            NotificationCenter.mainUserInfoChanged, NotificationCenter.appDidLogout, NotificationCenter.dialogFiltersUpdated)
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
        var selectedFolderId by rememberSaveable { mutableIntStateOf(0) }
        val controller = MessagesController.getInstance(selected.slot)
        val accountInstance = AccountInstance.getInstance(selected.slot)
        val mainDialogs = remember(selected, generation) {
            controller.getDialogs(0).filter { DialogObject.isUserDialog(it.id) || DialogObject.isChatDialog(it.id) }
        }
        val archivedDialogs = remember(selected, generation) {
            controller.getDialogs(1).filter { DialogObject.isUserDialog(it.id) || DialogObject.isChatDialog(it.id) }
        }
        val folders = remember(selected, generation) {
            buildList {
                val allUnread = mainDialogs.count { it.unread_count > 0 || it.unread_mark }
                add(DialogFolder(0, "全部", allUnread))
                val combined = (mainDialogs + archivedDialogs).distinctBy { it.id }
                controller.dialogFilters
                    .filter { !it.isDefault() && !it.name.isNullOrBlank() }
                    .sortedBy { it.order }
                    .forEach { filter ->
                        val count = combined.count { d ->
                            (d.unread_count > 0 || d.unread_mark) &&
                                runCatching { filter.includesDialog(accountInstance, d.id, d) }.getOrDefault(false)
                        }
                        add(DialogFolder(filter.id, filter.name.orEmpty(), count))
                    }
                if (archivedDialogs.isNotEmpty()) {
                    val archiveUnread = archivedDialogs.count { it.unread_count > 0 || it.unread_mark }
                    add(DialogFolder(ARCHIVE_FOLDER_ID, "归档", archiveUnread, isArchive = true))
                }
            }
        }
        val activeFolderId = if (folders.any { it.id == selectedFolderId }) selectedFolderId else 0
        SideEffect { if (activeFolderId != selectedFolderId) selectedFolderId = activeFolderId }
        val rows = remember(selected, generation, activeFolderId) {
            val sourceDialogs = when (activeFolderId) {
                0 -> mainDialogs
                ARCHIVE_FOLDER_ID -> archivedDialogs
                else -> {
                    val filter = controller.dialogFilters.firstOrNull { !it.isDefault() && it.id == activeFolderId }
                    if (filter == null) mainDialogs else (mainDialogs + archivedDialogs).distinctBy { it.id }.filter { d ->
                        runCatching { filter.includesDialog(accountInstance, d.id, d) }.getOrDefault(false)
                    }
                }
            }
            sourceDialogs.map { d ->
                val user = if (DialogObject.isUserDialog(d.id)) controller.getUser(d.id) else null
                val chat = if (user == null) controller.getChat(-d.id) else null
                val peer = user ?: chat
                val kind = when {
                    d.id == selected.userId -> PeerKind.Self
                    chat != null && ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
                    chat != null -> PeerKind.Group
                    else -> PeerKind.User
                }
                val title = if (kind == PeerKind.Self) "收藏消息" else DialogObject.getDialogTitle(peer).ifBlank { "未加载名称" }
                val latest = controller.dialogMessage.get(d.id)?.firstOrNull()?.messageOwner
                val preview = latest?.let { formatDialogPreview(it) }.orEmpty()
                val time = formatDialogTime(latest?.date ?: d.last_message_date)
                val muted = runCatching { controller.isDialogMuted(d.id, 0) }.getOrDefault(false)
                val avatar = if (kind == PeerKind.Self) null else localAvatarFile(selected.slot, peer)
                DialogRow(d.id, title, d.unread_count, d.unread_mark, preview, time, d.pinned, muted, kind, avatar)
            }
        }
        ReadOnlyDialogRows(
            rows = rows,
            folders = folders,
            selectedFolderId = activeFolderId,
            onSelectFolder = { selectedFolderId = it },
            onOpen = onOpen?.let { open -> { row -> open(selected, row) } }
        )
    }
}

internal const val ARCHIVE_FOLDER_ID = -1

internal data class DialogFolder(
    val id: Int,
    val title: String,
    val unreadCount: Int = 0,
    val isArchive: Boolean = false
)

private fun formatDialogPreview(message: TLRPC.Message): String {
    val safe = cachedMessage(message, message.id, message.date, message.out, message.ttl_period)
    return safe.text.replace('\n', ' ').trim()
}

internal data class DialogAccount(val slot: Int, val userId: Long, val loginTime: Int = 0) {
    val key: String get() = "$slot:$userId:$loginTime"
    fun isCurrent(): Boolean = UserConfig.getInstance(slot).let { it.clientUserId == userId && it.loginTime == loginTime }
}

internal data class DialogRow(
    val id: Long,
    val name: String,
    val count: Int,
    val marked: Boolean,
    val preview: String = "",
    val time: String = "",
    val pinned: Boolean = false,
    val muted: Boolean = false,
    val kind: PeerKind = PeerKind.User,
    val avatarFile: File? = null
)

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
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                    Icon(ExpressiveIcons.Chat, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }
            Text("尚未登录账号，无法显示真实会话", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    if (accounts.size > 1) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            accounts.forEach { a ->
                FilterChip(
                    selected = selected == a,
                    onClick = { selectedKey = a.key },
                    label = { Text("账号 ${a.slot + 1}") },
                    leadingIcon = if (selected == a) ({ Icon(ExpressiveIcons.Check, null, Modifier.size(16.dp)) }) else null,
                    shape = RoundedCornerShape(16.dp)
                )
            }
        }
    }
    holder.SaveableStateProvider(selected.key) { content(selected) }
}

@Composable internal fun ReadOnlyDialogRows(
    rows: List<DialogRow>,
    position: LazyListState = rememberLazyListState(),
    onOpen: ((DialogRow) -> Unit)? = null,
    folders: List<DialogFolder> = emptyList(),
    selectedFolderId: Int = 0,
    onSelectFolder: (Int) -> Unit = {}
) {
    var query by rememberSaveable { mutableStateOf("") }
    var unread by rememberSaveable { mutableStateOf(false) }
    OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        singleLine = true,
        shape = RoundedCornerShape(28.dp),
        leadingIcon = { Icon(ExpressiveIcons.Search, contentDescription = null, modifier = Modifier.size(20.dp)) },
        trailingIcon = if (query.isNotEmpty()) ({
            IconButton(onClick = { query = "" }) {
                Icon(ExpressiveIcons.Close, contentDescription = "清除搜索", modifier = Modifier.size(18.dp))
            }
        }) else null,
        placeholder = { Text("搜索会话、联系人与内容", maxLines = 1, overflow = TextOverflow.Ellipsis) },
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
            focusedBorderColor = MaterialTheme.colorScheme.primary,
            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        )
    )
    if (folders.size > 1) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            folders.forEach { folder ->
                val selected = folder.id == selectedFolderId
                FilterChip(
                    selected = selected,
                    onClick = { onSelectFolder(folder.id) },
                    label = {
                        Text(
                            if (folder.unreadCount > 0) "${folder.title} · ${folder.unreadCount}" else folder.title,
                            maxLines = 1
                        )
                    },
                    leadingIcon = if (folder.isArchive) ({
                        Icon(ExpressiveIcons.Archive, contentDescription = null, modifier = Modifier.size(16.dp))
                    }) else if (selected) ({
                        Icon(ExpressiveIcons.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                    }) else null,
                    shape = RoundedCornerShape(16.dp)
                )
            }
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilterChip(
            selected = unread,
            onClick = { unread = !unread },
            label = { Text("仅未读") },
            leadingIcon = if (unread) ({ Icon(ExpressiveIcons.Check, null, Modifier.size(16.dp)) }) else null,
            shape = RoundedCornerShape(16.dp)
        )
        Spacer(Modifier.weight(1f))
        val unreadTotal = rows.count { it.count > 0 || it.marked }
        Text(
            if (unread) "未读 · $unreadTotal" else "会话 · ${rows.size}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
    val filtered = rows.filter {
        (!unread || it.count > 0 || it.marked) &&
            (query.isBlank() || it.name.contains(query.trim(), ignoreCase = true) || it.preview.contains(query.trim(), ignoreCase = true))
    }
    LazyColumn(
        state = position,
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (filtered.isEmpty()) item("empty") {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    if (unread && rows.isNotEmpty()) ExpressiveIcons.Check else ExpressiveIcons.Chat,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(36.dp)
                )
                Text(
                    if (rows.isEmpty()) "主列表尚无已加载会话，请返回原页面加载" else "没有匹配会话",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        items(filtered, key = { it.id }) { row ->
            val cardColor = if (row.pinned) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surfaceContainerLow
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = cardColor,
                modifier = Modifier.fillMaxWidth().then(
                    if (onOpen == null) Modifier else Modifier.clickable(onClickLabel = "阅读本机缓存") { onOpen(row) }
                )
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    ExpressiveAvatar(row.name, row.id, row.kind, row.avatarFile, size = 46.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                row.name,
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (row.time.isNotEmpty()) {
                                Text(
                                    row.time,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                        if (row.preview.isNotEmpty() || row.pinned || row.muted) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    row.preview.ifEmpty { if (row.kind == PeerKind.Channel) "频道" else "点击查看消息" },
                                    Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (row.pinned) Icon(ExpressiveIcons.Pin, contentDescription = "已置顶", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                                if (row.muted) Icon(ExpressiveIcons.Mute, contentDescription = "已静音", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                    if (row.count > 0) {
                        Badge(
                            containerColor = if (row.muted) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.primary,
                            contentColor = if (row.muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.semantics { contentDescription = "${row.count} 条未读" }
                        ) { Text(row.count.toString(), fontWeight = FontWeight.SemiBold) }
                    } else if (row.marked) {
                        Badge(
                            containerColor = if (row.muted) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.semantics { contentDescription = "已标为未读" }
                        )
                    }
                }
            }
        }
    }
}
