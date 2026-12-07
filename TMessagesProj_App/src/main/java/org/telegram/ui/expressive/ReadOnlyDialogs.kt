package org.telegram.ui.expressive

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import java.io.File

private val bootstrappedDialogAccounts = HashSet<String>()

internal fun shouldLoadMoreDialogs(
    totalCount: Int,
    lastVisibleIndex: Int,
    isLoading: Boolean,
    endReached: Boolean,
    threshold: Int = 12
): Boolean {
    if (totalCount <= 0 || lastVisibleIndex < 0 || isLoading || endReached) return false
    val triggerIndex = (totalCount - 1 - threshold.coerceAtLeast(0)).coerceAtLeast(0)
    return lastVisibleIndex >= triggerIndex
}

/** Reads and bootstraps the account dialogs snapshot; optional navigation opens our cache reader. */
@Composable internal fun ReadOnlyDialogs(
    visible: Boolean,
    drafts: ChatDraftStore? = null,
    activeDialogId: Long? = null,
    listPosition: LazyListState? = null,
    onMultiSelectChanged: ((Boolean) -> Unit)? = null,
    onOpenWithAnchor: ((DialogAccount, DialogRow, Int) -> Unit)? = null,
    onOpen: ((DialogAccount, DialogRow) -> Unit)? = null
) {
    var generation by remember { mutableIntStateOf(0) }
    var avatarEpoch by remember { mutableIntStateOf(0) }
    val pulse = remember { Channel<Int>(Channel.CONFLATED) }
    val avatarDirty = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    LaunchedEffect(pulse) {
        for (ev in pulse) {
            delay(120)
            if (avatarDirty.getAndSet(false) || ev == NotificationCenter.fileLoaded || ev == NotificationCenter.updateInterfaces) avatarEpoch++
            generation++
        }
    }
    DisposableEffect(Unit) {
        val observer = NotificationCenter.NotificationCenterDelegate { id, _, _ ->
            if (id == NotificationCenter.appDidLogout || id == NotificationCenter.onDatabaseReset) {
                bootstrappedDialogAccounts.clear()
                ChatAutoDownloadCoordinator.clear()
            }
            if (id == NotificationCenter.fileLoaded || id == NotificationCenter.updateInterfaces || id == NotificationCenter.mainUserInfoChanged) {
                avatarDirty.set(true)
            }
            pulse.trySend(id)
        }
        val events = intArrayOf(
            NotificationCenter.dialogsNeedReload,
            NotificationCenter.updateInterfaces,
            NotificationCenter.mainUserInfoChanged,
            NotificationCenter.appDidLogout,
            NotificationCenter.dialogFiltersUpdated,
            NotificationCenter.fileLoaded,
            NotificationCenter.onDatabaseReset,
            NotificationCenter.contentSettingsLoaded
        )
        for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) for (e in events) NotificationCenter.getInstance(a).addObserver(observer, e)
        val global = NotificationCenter.getGlobalInstance()
        global.addObserver(observer, NotificationCenter.activeAccountChanged)
        onDispose {
            for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) for (e in events) NotificationCenter.getInstance(a).removeObserver(observer, e)
            global.removeObserver(observer, NotificationCenter.activeAccountChanged)
        }
    }
    val accounts = remember(generation) {
        (0 until UserConfig.MAX_ACCOUNT_COUNT).mapNotNull { slot ->
            UserConfig.getInstance(slot).let { config -> config.currentUser?.let { DialogAccount(slot, it.id, config.loginTime) } }
        }
    }
    LaunchedEffect(accounts) {
        drafts?.retainAccounts(accounts)
        if (accounts.isEmpty()) ExpressiveBitmapCache.evictAll()
    }
    // Keep the holder alive while the demo is visible, including logout invalidation.
    ReadOnlyDialogAccounts(visible, accounts, UserConfig.selectedAccount) { selected ->
        var selectedFolderId by rememberSaveable { mutableIntStateOf(0) }
        val controller = MessagesController.getInstance(selected.slot)
        val accountInstance = AccountInstance.getInstance(selected.slot)
        LaunchedEffect(selected.key) {
            if (selected.isCurrent() && bootstrappedDialogAccounts.add(selected.key)) {
                controller.loadGlobalNotificationsSettings()
                controller.getContentSettings(null)
                if (controller.getDialogs(0).isEmpty() && !controller.isLoadingDialogs(0)) {
                    controller.loadDialogs(0, 0, 100, true)
                }
                if (controller.getDialogs(1).isEmpty() && !controller.isLoadingDialogs(1)) {
                    controller.loadDialogs(1, 0, 100, true)
                }
                controller.loadPinnedDialogs(0, 0, null)
                controller.loadHintDialogs()
                accountInstance.userConfig.currentUser?.let { controller.loadUserInfo(it, false, 0) }
                val cc = accountInstance.contactsController
                cc.checkInviteText()
                if (!cc.contactsLoaded) {
                    cc.loadContacts(true, 0)
                }
                accountInstance.mediaDataController.checkAllMedia(false)
                AndroidUtilities.runOnUIThread({ accountInstance.downloadController.loadDownloadingFiles() }, 200)
            }
        }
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
        val avatarCache = remember(selected, avatarEpoch) { HashMap<Long, File?>() }
        val rows = remember(selected, generation, activeFolderId, avatarEpoch) {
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
            val ignoredRestrictions = ignoredRestrictionReasonsForAccount(selected.slot)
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
                val preview = latest?.let { formatDialogPreview(it, ignoredRestrictions) }.orEmpty()
                val time = formatDialogTime(latest?.date ?: d.last_message_date)
                val muted = runCatching { controller.isDialogMuted(d.id, 0) }.getOrDefault(false)
                val avatar = if (kind == PeerKind.Self) null else {
                    val cached = avatarCache[d.id]?.takeIf { it.isFile && it.length() > 0 }
                    val resolved = cached ?: localAvatarFile(selected.slot, peer)?.also { avatarCache[d.id] = it }
                    if (resolved == null) {
                        ChatAutoDownloadCoordinator.requestAvatarAutoDownload(selected.slot, peer)
                    }
                    resolved
                }
                DialogRow(d.id, title, d.unread_count, d.unread_mark, preview, time, d.pinned, muted, kind, avatar, archived = d.folder_id == 1)
            }
        }
        val dialogActions = remember(selected) { nativeDialogListActions(selected) }
        val globalSearch = remember(selected) { nativeGlobalSearchProvider(selected) }
        val targetFolderId = if (activeFolderId == ARCHIVE_FOLDER_ID) 1 else 0
        val isLoadingDialogs = controller.isLoadingDialogs(targetFolderId) ||
            (activeFolderId > 0 && controller.isLoadingDialogs(1))
        val hasMoreDialogs = when (activeFolderId) {
            ARCHIVE_FOLDER_ID -> !controller.isDialogsEndReached(1)
            0 -> !controller.isDialogsEndReached(0)
            else -> {
                val includeArchived = controller.dialogFilters.firstOrNull { !it.isDefault() && it.id == activeFolderId }
                    ?.let { (it.flags and MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED) == 0 } == true
                !controller.isDialogsEndReached(0) || (includeArchived && !controller.isDialogsEndReached(1))
            }
        }
        val triggerLoadMore: () -> Unit = {
            when (activeFolderId) {
                ARCHIVE_FOLDER_ID -> {
                    if (!controller.isLoadingDialogs(1) && !controller.isDialogsEndReached(1)) {
                        controller.loadDialogs(1, -1, 100, true)
                    }
                }
                0 -> {
                    if (!controller.isLoadingDialogs(0) && !controller.isDialogsEndReached(0)) {
                        controller.loadDialogs(0, -1, 100, true)
                    }
                }
                else -> {
                    if (!controller.isLoadingDialogs(0) && !controller.isDialogsEndReached(0)) {
                        controller.loadDialogs(0, -1, 100, true)
                    } else if (!controller.isLoadingDialogs(1) && !controller.isDialogsEndReached(1)) {
                        controller.loadDialogs(1, -1, 100, true)
                    }
                }
            }
        }
        ReadOnlyDialogRows(
            rows = rows,
            position = listPosition ?: rememberLazyListState(),
            folders = folders,
            selectedFolderId = activeFolderId,
            onSelectFolder = { selectedFolderId = it },
            onOpen = onOpen?.let { open -> { row -> open(selected, row) } },
            actions = dialogActions,
            globalSearch = globalSearch,
            onOpenGlobalMessage = onOpenWithAnchor?.let { openAnchor -> { row, msgId -> openAnchor(selected, row, msgId) } },
            onMultiSelectChanged = onMultiSelectChanged,
            activeDialogId = activeDialogId,
            onRefresh = {
                if (!controller.isLoadingDialogs(targetFolderId)) {
                    if (targetFolderId == 0 && mainDialogs.isEmpty()) {
                        controller.loadDialogs(0, 0, 100, false)
                    } else if (targetFolderId == 1 && archivedDialogs.isEmpty()) {
                        controller.loadDialogs(1, 0, 100, false)
                    }
                }
                generation++
            },
            isLoading = isLoadingDialogs,
            hasMore = hasMoreDialogs,
            onLoadMore = triggerLoadMore
        )
    }
}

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

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun ReadOnlyDialogRows(
    rows: List<DialogRow>,
    position: LazyListState = rememberLazyListState(),
    onOpen: ((DialogRow) -> Unit)? = null,
    folders: List<DialogFolder> = emptyList(),
    selectedFolderId: Int = 0,
    onSelectFolder: (Int) -> Unit = {},
    actions: DialogListActions? = null,
    globalSearch: GlobalSearchProvider? = null,
    onOpenGlobalMessage: ((DialogRow, Int) -> Unit)? = null,
    onMultiSelectChanged: ((Boolean) -> Unit)? = null,
    activeDialogId: Long? = null,
    onRefresh: () -> Unit = {},
    isLoading: Boolean = false,
    hasMore: Boolean = false,
    onLoadMore: () -> Unit = {}
) {
    var query by rememberSaveable { mutableStateOf("") }
    var unread by rememberSaveable { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var actionFeedback by remember { mutableStateOf<String?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var deleteConfirm by remember { mutableStateOf<Pair<List<DialogRow>, Boolean>?>(null) } // rows to onlyHistory
    var deleteRevoke by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // Global cloud search state
    var searchTab by rememberSaveable { mutableStateOf(GlobalSearchTab.Messages) }
    var globalPeers by remember { mutableStateOf<List<GlobalSearchPeer>>(emptyList()) }
    var globalMessages by remember { mutableStateOf<List<GlobalSearchMessage>>(emptyList()) }
    var globalNextCursor by remember { mutableStateOf<GlobalMessageCursor?>(null) }
    var globalReachedEnd by remember { mutableStateOf(true) }
    var globalLoading by remember { mutableStateOf(false) }
    var globalLoadingMore by remember { mutableStateOf(false) }
    var globalError by remember { mutableStateOf<String?>(null) }
    var globalOffline by remember { mutableStateOf(false) }
    var globalSearchEpoch by remember { mutableIntStateOf(0) }

    LaunchedEffect(selectedFolderId) {
        selectedIds = emptySet()
    }
    LaunchedEffect(rows) {
        if (selectedIds.isNotEmpty()) {
            val valid = rows.map { it.id }.toSet()
            selectedIds = selectedIds.intersect(valid)
        }
    }
    LaunchedEffect(selectedIds.isNotEmpty()) {
        onMultiSelectChanged?.invoke(selectedIds.isNotEmpty())
    }
    DisposableEffect(Unit) {
        onDispose { onMultiSelectChanged?.invoke(false) }
    }

    val trimmedQuery = query.trim()
    LaunchedEffect(trimmedQuery, searchTab, globalSearch, globalSearchEpoch) {
        if (globalSearch == null || trimmedQuery.length < 2) {
            globalPeers = emptyList()
            globalMessages = emptyList()
            globalNextCursor = null
            globalReachedEnd = true
            globalLoading = false
            globalError = null
            globalOffline = false
            return@LaunchedEffect
        }
        delay(350)
        if (!globalSearch.isOnline()) {
            globalOffline = true
            globalPeers = emptyList()
            globalMessages = emptyList()
            globalNextCursor = null
            globalReachedEnd = true
            globalLoading = false
            globalError = null
            return@LaunchedEffect
        }
        globalOffline = false
        globalLoading = true
        globalError = null
        try {
            val peers = globalSearch.searchPeers(trimmedQuery)
            val page = globalSearch.searchMessages(trimmedQuery, searchTab, null)
            globalPeers = peers
            globalMessages = page.items
            globalNextCursor = page.nextCursor
            globalReachedEnd = page.reachedEnd
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            globalError = failure.message ?: "云端搜索失败，请重试。"
        } finally {
            globalLoading = false
        }
    }

    val selectedRows = remember(rows, selectedIds) { rows.filter { it.id in selectedIds } }
    val multiSelectMode = actions != null && selectedIds.isNotEmpty()

    if (multiSelectMode) {
        val allPinned = selectedRows.isNotEmpty() && selectedRows.all { it.pinned }
        val allMuted = selectedRows.isNotEmpty() && selectedRows.all { it.muted }
        val anyUnread = selectedRows.any { it.count > 0 || it.marked }
        val archivable = selectedRows.filter { it.kind != PeerKind.Self }
        val allArchived = archivable.isNotEmpty() && archivable.all { it.archived || selectedFolderId == ARCHIVE_FOLDER_ID }
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("已选 ${selectedRows.size} 个会话", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    TextButton(enabled = !busy, onClick = { selectedIds = emptySet() }) { Text("取消选择") }
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        enabled = !busy && selectedRows.isNotEmpty(),
                        onClick = {
                            busy = true; actionError = null
                            scope.launch {
                                try {
                                    selectedRows.forEach { actions.pin(it.id, !allPinned) }
                                    actionFeedback = if (allPinned) "已取消置顶" else "已置顶所选会话"
                                    selectedIds = emptySet()
                                    onRefresh()
                                } catch (c: CancellationException) { throw c }
                                catch (e: Exception) { actionError = e.message }
                                finally { busy = false }
                            }
                        }
                    ) {
                        Icon(if (allPinned) ExpressiveIcons.Unpin else ExpressiveIcons.Pin, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (allPinned) "取消置顶" else "置顶")
                    }
                    TextButton(
                        enabled = !busy && selectedRows.isNotEmpty(),
                        onClick = {
                            busy = true; actionError = null
                            scope.launch {
                                try {
                                    selectedRows.forEach { actions.mute(it.id, !allMuted) }
                                    actionFeedback = if (allMuted) "已取消静音" else "已静音所选会话"
                                    selectedIds = emptySet()
                                    onRefresh()
                                } catch (c: CancellationException) { throw c }
                                catch (e: Exception) { actionError = e.message }
                                finally { busy = false }
                            }
                        }
                    ) {
                        Icon(if (allMuted) ExpressiveIcons.Unmute else ExpressiveIcons.Mute, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (allMuted) "取消静音" else "静音")
                    }
                    if (archivable.isNotEmpty()) {
                        TextButton(
                            enabled = !busy,
                            onClick = {
                                busy = true; actionError = null
                                scope.launch {
                                    try {
                                        actions.archive(archivable.map { it.id }, !allArchived)
                                        actionFeedback = if (allArchived) "已移出归档" else "已归档所选会话"
                                        selectedIds = emptySet()
                                        onRefresh()
                                    } catch (c: CancellationException) { throw c }
                                    catch (e: Exception) { actionError = e.message }
                                    finally { busy = false }
                                }
                            }
                        ) {
                            Icon(ExpressiveIcons.Archive, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (allArchived) "移出归档" else "归档")
                        }
                    }
                    TextButton(
                        enabled = !busy && selectedRows.isNotEmpty(),
                        onClick = {
                            busy = true; actionError = null
                            scope.launch {
                                try {
                                    actions.markRead(selectedRows.map { it.id }, anyUnread)
                                    actionFeedback = if (anyUnread) "已标为已读" else "已标为未读"
                                    selectedIds = emptySet()
                                    onRefresh()
                                } catch (c: CancellationException) { throw c }
                                catch (e: Exception) { actionError = e.message }
                                finally { busy = false }
                            }
                        }
                    ) {
                        Icon(if (anyUnread) ExpressiveIcons.DoneAll else ExpressiveIcons.MarkUnread, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (anyUnread) "标为已读" else "标为未读")
                    }
                    TextButton(
                        enabled = !busy && selectedRows.isNotEmpty(),
                        onClick = { deleteRevoke = false; deleteConfirm = selectedRows to true }
                    ) {
                        Icon(ExpressiveIcons.Clear, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("清空记录")
                    }
                    TextButton(
                        enabled = !busy && selectedRows.isNotEmpty(),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        onClick = { deleteRevoke = false; deleteConfirm = selectedRows to false }
                    ) {
                        Icon(ExpressiveIcons.Delete, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("删除")
                    }
                }
            }
        }
    }

    deleteConfirm?.let { (targets, onlyHistory) ->
        val hasUser = targets.any { it.kind == PeerKind.User }
        val hasGroupOrChannel = targets.any { it.kind == PeerKind.Group || it.kind == PeerKind.Channel }
        AlertDialog(
            onDismissRequest = { if (!busy) deleteConfirm = null },
            shape = RoundedCornerShape(28.dp),
            title = {
                Text(
                    if (onlyHistory) "清空聊天记录" else if (hasGroupOrChannel && !hasUser) "退出并删除会话" else "删除会话",
                    color = MaterialTheme.colorScheme.error
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val names = targets.take(3).joinToString("、") { it.name } + if (targets.size > 3) " 等 ${targets.size} 个会话" else ""
                    Text(
                        if (onlyHistory) "确认清空「$names」的聊天记录？此操作不可撤销。"
                        else if (hasGroupOrChannel) "确认删除「$names」？其中群组或频道将同步退出。"
                        else "确认删除「$names」？此操作不可撤销。"
                    )
                    if (hasUser) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable { deleteRevoke = !deleteRevoke }
                        ) {
                            Checkbox(checked = deleteRevoke, onCheckedChange = { deleteRevoke = it })
                            Text("同时为对方删除", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                    onClick = {
                        busy = true; actionError = null
                        scope.launch {
                            try {
                                targets.forEach { actions?.delete?.invoke(it.id, onlyHistory, deleteRevoke && it.kind == PeerKind.User) }
                                actionFeedback = if (onlyHistory) "已清空所选聊天记录" else "已删除所选会话"
                                selectedIds = emptySet()
                                deleteConfirm = null
                                onRefresh()
                            } catch (c: CancellationException) { throw c }
                            catch (e: Exception) { actionError = e.message; deleteConfirm = null }
                            finally { busy = false }
                        }
                    }
                ) { Text(if (onlyHistory) "确认清空" else "确认删除") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { deleteConfirm = null }) { Text("取消") }
            }
        )
    }

    actionFeedback?.let { note ->
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
        ) {
            Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(note, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { actionFeedback = null }) { Text("知道了") }
            }
        }
    }
    actionError?.let { err ->
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
        ) {
            Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(err, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { actionError = null }) { Text("关闭") }
            }
        }
    }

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
            (trimmedQuery.isEmpty() || it.name.contains(trimmedQuery, ignoreCase = true) || it.preview.contains(trimmedQuery, ignoreCase = true))
    }
    LaunchedEffect(position, filtered.size, isLoading, hasMore, trimmedQuery) {
        if (trimmedQuery.isEmpty() && hasMore && !isLoading) {
            snapshotFlow { position.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
                .collect { lastIdx ->
                    if (shouldLoadMoreDialogs(filtered.size, lastIdx, isLoading, !hasMore)) {
                        onLoadMore()
                    }
                }
        }
    }
    val showGlobalSection = globalSearch != null && trimmedQuery.length >= 2
    LazyColumn(
        state = position,
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (showGlobalSection && filtered.isNotEmpty()) {
            item("section-local") {
                Text(
                    "本机会话命中 (${filtered.size})",
                    Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
        if (filtered.isEmpty() && !showGlobalSection) item("empty") {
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
                    when {
                        rows.isEmpty() && isLoading -> "正在加载会话列表…"
                        rows.isEmpty() -> "暂无会话，点击右下角开始聊天"
                        else -> "没有匹配会话"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        items(filtered, key = { it.id }, contentType = { "dialog" }) { row ->
            val isSelected = row.id in selectedIds
            val isActiveDetail = activeDialogId != null && activeDialogId == row.id
            val cardColor = when {
                isSelected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                isActiveDetail -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f)
                row.pinned -> MaterialTheme.colorScheme.surfaceContainer
                else -> MaterialTheme.colorScheme.surfaceContainerLow
            }
            val clickModifier = if (actions != null) {
                Modifier.combinedClickable(
                    onClickLabel = if (multiSelectMode) "切换选中" else "阅读本机缓存",
                    onLongClickLabel = "多选会话",
                    onLongClick = {
                        selectedIds = if (isSelected) selectedIds - row.id else selectedIds + row.id
                    },
                    onClick = {
                        if (multiSelectMode) {
                            selectedIds = if (isSelected) selectedIds - row.id else selectedIds + row.id
                        } else {
                            onOpen?.invoke(row)
                        }
                    }
                )
            } else if (onOpen != null) {
                Modifier.clickable(onClickLabel = "阅读本机缓存") { onOpen(row) }
            } else Modifier
            val a11yActions = remember(row, actions) {
                if (actions == null) emptyList()
                else listOf(
                    CustomAccessibilityAction(if (row.pinned) "取消置顶会话" else "置顶会话") {
                        scope.launch { runCatching { actions.pin(row.id, !row.pinned) }.onSuccess { onRefresh() } }
                        true
                    },
                    CustomAccessibilityAction(if (row.count > 0 || row.marked) "标为已读" else "标为未读") {
                        scope.launch { runCatching { actions.markRead(listOf(row.id), row.count > 0 || row.marked) }.onSuccess { onRefresh() } }
                        true
                    }
                )
            }
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = cardColor,
                border = if (isSelected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusable()
                    .semantics(mergeDescendants = false) {
                        if (a11yActions.isNotEmpty()) customActions = a11yActions
                    }
                    .then(clickModifier)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (multiSelectMode) {
                        Surface(
                            shape = CircleShape,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                            modifier = Modifier.size(22.dp)
                        ) {
                            if (isSelected) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(ExpressiveIcons.Check, contentDescription = "已选中", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(14.dp))
                                }
                            }
                        }
                    }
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
        if (trimmedQuery.isEmpty() && rows.isNotEmpty()) {
            if (isLoading) {
                item("dialogs-paging-loading") {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("正在加载更多会话…", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else if (hasMore) {
                item("dialogs-paging-more") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
                        TextButton(onClick = onLoadMore) {
                            Text("加载更多会话")
                        }
                    }
                }
            }
        }
        if (showGlobalSection) {
            if (globalOffline) {
                item("global-offline") {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("离线状态 · 仅展示本机会话", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(onClick = { globalSearchEpoch++ }) { Text("重试") }
                        }
                    }
                }
            } else {
                if (globalLoading) {
                    item("global-loading") {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text("正在搜索云端联系人与消息…", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                globalError?.let { err ->
                    item("global-error") {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(err, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = { globalSearchEpoch++ }) { Text("重试") }
                            }
                        }
                    }
                }
                if (globalPeers.isNotEmpty()) {
                    item("section-peers") {
                        Text(
                            "全局联系人与公开频道 (${globalPeers.size})",
                            Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    items(globalPeers, key = { "peer:${it.dialogId}" }) { peer ->
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth().clickable {
                                onOpen?.invoke(peer.toDialogRow())
                            }
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                ExpressiveAvatar(peer.name, peer.dialogId, peer.kind, peer.avatarFile, size = 40.dp)
                                Column(Modifier.weight(1f)) {
                                    Text(peer.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (peer.subtitle.isNotBlank()) {
                                        Text(peer.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
                item("section-cloud-messages") {
                    Column(Modifier.fillMaxWidth().padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "云端消息命中 (${globalMessages.size})",
                            Modifier.padding(horizontal = 8.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            GlobalSearchTab.entries.forEach { tab ->
                                FilterChip(
                                    selected = searchTab == tab,
                                    onClick = { searchTab = tab },
                                    label = { Text(tab.label) },
                                    shape = RoundedCornerShape(14.dp)
                                )
                            }
                        }
                    }
                }
                if (!globalLoading && globalError == null && globalMessages.isEmpty()) {
                    item("global-messages-empty") {
                        Text(
                            "云端暂无匹配的${searchTab.label}",
                            Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                items(globalMessages, key = { "gmsg:${it.dialogId}:${it.messageId}" }) { hit ->
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth().clickable {
                            val row = hit.toDialogRow()
                            if (onOpenGlobalMessage != null) onOpenGlobalMessage(row, hit.messageId)
                            else onOpen?.invoke(row)
                        }
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            ExpressiveAvatar(hit.dialogName, hit.dialogId, hit.kind, hit.avatarFile, size = 40.dp)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(hit.dialogName, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (hit.time.isNotEmpty()) {
                                        Text(hit.time, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Text(hit.snippet, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                if (!globalReachedEnd && globalNextCursor != null) {
                    item("global-load-more") {
                        Box(Modifier.fillMaxWidth().padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
                            FilledTonalButton(
                                enabled = !globalLoadingMore,
                                onClick = {
                                    val cursor = globalNextCursor ?: return@FilledTonalButton
                                    globalLoadingMore = true
                                    scope.launch {
                                        try {
                                            val page = globalSearch.searchMessages(trimmedQuery, searchTab, cursor)
                                            globalMessages = (globalMessages + page.items).distinctBy { it.dialogId to it.messageId }
                                            globalNextCursor = page.nextCursor
                                            globalReachedEnd = page.reachedEnd
                                        } catch (c: CancellationException) { throw c }
                                        catch (e: Exception) { globalError = e.message }
                                        finally { globalLoadingMore = false }
                                    }
                                },
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Text(if (globalLoadingMore) "正在加载…" else "加载更多云端结果")
                            }
                        }
                    }
                }
            }
        }
    }
}
