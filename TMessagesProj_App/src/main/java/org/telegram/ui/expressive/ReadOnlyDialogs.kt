package org.telegram.ui.expressive

import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import org.telegram.tgnet.ConnectionsManager
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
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

internal const val MAX_AUTO_PREFETCH_PAGES = 5

/** P1-11: an empty custom-folder / unread-only view keeps paging (bounded) until something matches. */
internal fun shouldAutoPrefetchDialogs(
    visibleEmpty: Boolean,
    hasMore: Boolean,
    isLoading: Boolean,
    autoPagesUsed: Int,
    searching: Boolean,
    maxPages: Int = MAX_AUTO_PREFETCH_PAGES
): Boolean = visibleEmpty && hasMore && !isLoading && !searching && autoPagesUsed < maxPages

/**
 * P1-11: custom folder order — folder pins first (by their pinnedDialogs rank), then everything by last
 * message date (main + archive merged).
 */
internal fun orderFolderDialogIds(dates: List<Pair<Long, Int>>, pinnedRank: Map<Long, Int>): List<Long> =
    dates.sortedWith(
        compareBy<Pair<Long, Int>> { if (pinnedRank.containsKey(it.first)) 0 else 1 }
            .thenBy { pinnedRank[it.first] ?: Int.MAX_VALUE }
            .thenByDescending { it.second }
    ).map { it.first }

/** Names each chat that could not be removed and why; a long list is cut so the banner stays readable. */
internal fun dialogFailureText(failed: List<Pair<String, String>>): String? {
    if (failed.isEmpty()) return null
    val lines = failed.take(3).map { (name, reason) -> "「$name」：$reason" }
    return (if (failed.size > 3) lines + "另有 ${failed.size - 3} 个会话未处理。" else lines).joinToString("\n")
}

/** P1-11: pinned list of a custom folder after pinning / unpinning one dialog. */
internal fun updateFolderPinnedIds(currentOrdered: List<Long>, dialogId: Long, pin: Boolean): List<Long> =
    if (pin) listOf(dialogId) + currentOrdered.filter { it != dialogId } else currentOrdered.filter { it != dialogId }

internal val dialogListPositionsSaver = listSaver<MutableMap<String, LazyListState>, Any>(
    save = { positions -> positions.flatMap { (list, state) -> listOf(list, state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset) } },
    restore = { saved -> saved.chunked(3).associateTo(HashMap()) { (list, index, offset) -> list as String to LazyListState(index as Int, offset as Int) } }
)

/** Scroll positions by account and folder, so that no list opens where another one was left. */
@Composable internal fun rememberDialogListPositions(): MutableMap<String, LazyListState> =
    rememberSaveable(saver = dialogListPositionsSaver) { HashMap() }

/** Reads and bootstraps the account dialogs snapshot; optional navigation opens our cache reader. */
@Composable internal fun ReadOnlyDialogs(
    visible: Boolean,
    listPositions: MutableMap<String, LazyListState>,
    listViews: MutableMap<String, DialogListView>,
    /** Hears which list is on the screen, for the back key, and null once it is gone. */
    onViewChanged: (DialogListView?) -> Unit = {},
    drafts: ChatDraftStore? = null,
    activeDialogId: Long? = null,
    onOpenWithAnchor: ((DialogAccount, DialogRow, Int) -> Unit)? = null,
    activeAccountSlot: Int = UserConfig.selectedAccount,
    onOpen: ((DialogAccount, DialogRow) -> Unit)? = null
) {
    var generation by remember { mutableIntStateOf(0) }
    var avatarEpoch by remember { mutableIntStateOf(0) }
    var searchRevision by remember { mutableIntStateOf(0) }
    val pulse = remember { Channel<Int>(Channel.CONFLATED) }
    val avatarDirty = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    LaunchedEffect(pulse) {
        for (ev in pulse) {
            delay(120)
            // Avatar cache is only dropped for avatar changes, not for every typing / online pulse.
            if (avatarDirty.getAndSet(false)) avatarEpoch++
            generation++
        }
    }
    DisposableEffect(Unit) {
        val observer = NotificationCenter.NotificationCenterDelegate { id, slot, args ->
            if (invalidatesOfflineDialogs(id, slot, UserConfig.selectedAccount, args) ||
                id == NotificationCenter.adFilterChanged || id == NotificationCenter.adFreeSettingsChanged) searchRevision++
            if (id == NotificationCenter.appDidLogout || id == NotificationCenter.onDatabaseReset) {
                bootstrappedDialogAccounts.clear()
                ChatAutoDownloadCoordinator.clear()
                DialogPreviewFallbackStore.clear()
            }
            if (id == NotificationCenter.fileLoaded || id == NotificationCenter.mainUserInfoChanged || isInterfaceUpdate(id, args, AVATAR_UPDATE_MASK)) {
                avatarDirty.set(true)
            }
            pulse.trySend(id)
        }
        val events = OFFLINE_DIALOG_EVENTS + intArrayOf(
            NotificationCenter.adFilterChanged, NotificationCenter.adFreeSettingsChanged,
            NotificationCenter.updateInterfaces,
            NotificationCenter.mainUserInfoChanged,
            NotificationCenter.fileLoaded,
            NotificationCenter.newDraftReceived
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
    ReadOnlyDialogAccounts(visible, accounts, activeAccountSlot) { selected ->
        val view = listViews.getOrPut(selected.key) { DialogListView() }
        val latestOnViewChanged by rememberUpdatedState(onViewChanged)
        DisposableEffect(view) {
            latestOnViewChanged(view)
            onDispose { latestOnViewChanged(null) }
        }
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
            controller.getDialogs(0).filter { isSupportedDialogId(it.id) }
        }
        val archivedDialogs = remember(selected, generation) {
            controller.getDialogs(1).filter { isSupportedDialogId(it.id) }
        }
        val evidence = rememberForumEvidence(selected, mainDialogs, archivedDialogs)
        val listBadges = remember(selected, generation, evidence) { DialogListBadges(accountInstance, evidence) }
        val folders = remember(selected, generation, listBadges) {
            buildList {
                val allUnread = listBadges.count(mainDialogs)
                add(DialogFolder(0, "全部", allUnread))
                val combined = (mainDialogs + archivedDialogs).distinctBy { it.id }
                controller.dialogFilters
                    .filter { !it.isDefault() && !it.name.isNullOrBlank() }
                    .sortedBy { it.order }
                    .forEach { filter ->
                        val count = listBadges.count(combined, filter)
                        add(DialogFolder(filter.id, filter.name.orEmpty(), count, locked = filter.locked))
                    }
                if (archivedDialogs.isNotEmpty()) {
                    val archiveUnread = listBadges.count(archivedDialogs)
                    add(DialogFolder(ARCHIVE_FOLDER_ID, "归档", archiveUnread, isArchive = true))
                }
            }
        }
        val activeFolderId = if (folders.any { it.id == view.folderId }) view.folderId else 0
        // Folders are loaded after the list is there. Until then the one that was chosen is only missing, not gone.
        SideEffect { if (activeFolderId != view.folderId && controller.dialogFiltersLoaded) view.folderId = activeFolderId }
        // A search is for every chat, whatever folder it is started from.
        val listedFolderId = if (view.query.isBlank()) activeFolderId else EVERY_FOLDER_ID
        val avatarCache = remember(selected, avatarEpoch) { HashMap<Long, File?>() }
        val activeFilter = remember(selected, generation, listedFolderId) {
            if (listedFolderId > 0) controller.dialogFilters.firstOrNull { !it.isDefault() && it.id == listedFolderId } else null
        }
        val folderPinnedRank = remember(activeFilter, generation) {
            val sp = activeFilter?.pinnedDialogs
            if (sp == null) emptyMap() else (0 until sp.size()).associate { sp.keyAt(it) to sp.valueAt(it) }
        }
        val rows = remember(selected, generation, listedFolderId, avatarEpoch, listBadges, DialogPreviewFallbackStore.revision) {
            val sourceDialogs = when (listedFolderId) {
                0 -> mainDialogs
                ARCHIVE_FOLDER_ID -> archivedDialogs
                EVERY_FOLDER_ID -> (mainDialogs + archivedDialogs).distinctBy { it.id }.sortedByDescending { it.last_message_date }
                else -> {
                    val filter = activeFilter
                    if (filter == null) mainDialogs else {
                        val matched = (mainDialogs + archivedDialogs).distinctBy { it.id }.filter { d ->
                            runCatching { listBadges.includes(filter, d) }.getOrDefault(false)
                        }
                        val byId = matched.associateBy { it.id }
                        orderFolderDialogIds(matched.map { it.id to it.last_message_date }, folderPinnedRank).mapNotNull { byId[it] }
                    }
                }
            }
            val ignoredRestrictions = ignoredRestrictionReasonsForAccount(selected.slot)
            sourceDialogs.map { d ->
                val secret = isSecretDialog(d.id)
                val user = if (DialogObject.isUserDialog(d.id)) controller.getUser(d.id) else if (secret) secretChatUser(selected.slot, d.id) else null
                val chat = if (user == null && d.id < 0) controller.getChat(-d.id) else null
                val peer = user ?: chat
                val kind = when {
                    d.id == selected.userId -> PeerKind.Self
                    chat != null && ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
                    chat != null -> PeerKind.Group
                    else -> PeerKind.User
                }
                val title = when {
                    kind == PeerKind.Self -> "收藏消息"
                    secret -> secretChatTitle(selected.slot, d.id)
                    else -> DialogObject.getDialogTitle(peer).ifBlank { "未加载名称" }
                }
                val latestGroup = controller.dialogMessage.get(d.id)
                val fallback = DialogPreviewFallbackStore.lookup(selected, d.id, latestGroup, ignoredRestrictions)
                val latestObject = latestGroup?.firstOrNull()?.takeIf { fallback == null }
                val latest = latestObject?.messageOwner
                val preview = fallback?.text ?: currentDialogPreview(selected.slot, latestObject, ignoredRestrictions)
                val previewDate = fallback?.date ?: latest?.date ?: d.last_message_date
                val badges = listBadges.badges(d, chat)
                // P2-B7: draft, typing, mentions / reactions, sender name, ticks and online dot.
                val draft = runCatching { MediaDataController.getInstance(selected.slot).getDraft(d.id, 0) }.getOrNull()
                    .let { shownDraft(it, previewDate, badges.unread, chat) }
                val time = formatDialogTime(draft?.date ?: previewDate)
                val muted = runCatching { controller.isDialogMuted(d.id, 0) }.getOrDefault(false)
                val avatar = if (kind == PeerKind.Self) null else {
                    val cached = avatarCache[d.id]?.takeIf { it.isFile && it.length() > 0 }
                    val resolved = cached ?: localAvatarFile(selected.slot, peer)?.also { avatarCache[d.id] = it }
                    if (resolved == null) {
                        ChatAutoDownloadCoordinator.requestAvatarAutoDownload(selected.slot, peer)
                    }
                    resolved
                }
                val pinnedHere = if (activeFilter != null) folderPinnedRank.containsKey(d.id) else d.pinned
                val typing = runCatching { controller.getPrintingString(d.id, 0, true)?.toString() }.getOrNull().orEmpty()
                val senderPrefix = if (latest == null || chat == null || ChatObject.isChannelAndNotMegaGroup(chat) || latest.action != null) "" else if (latest.out) Ex.you else {
                    val fromId = MessageObject.getPeerId(latest.from_id)
                    if (fromId > 0) controller.getUser(fromId)?.let { UserObject.getFirstName(it) }.orEmpty() else ""
                }
                val outState = if (latest == null || draft != null || kind == PeerKind.Self || kind == PeerKind.Channel) DialogOutState.None
                    else resolveDialogOutState(latest.out, latest.id, latest.send_state, d.read_outbox_max_id, encrypted = secret)
                val online = user != null && !user.bot && kind != PeerKind.Self &&
                    (user.status?.expires ?: 0) > ConnectionsManager.getInstance(selected.slot).currentTime
                DialogRow(
                    d.id, title, badges.unread, d.unread_mark, preview, time, pinnedHere, muted, kind, avatar, archived = d.folder_id == 1,
                    draft = draft?.message.orEmpty(),
                    typing = typing,
                    mentions = badges.mentions,
                    unreadReactions = badges.reactions,
                    senderPrefix = fallback?.senderPrefix ?: senderPrefix,
                    outState = outState,
                    online = online,
                    badgeUnit = badges.unit
                )
            }
        }
        val dialogActions = remember(selected, listedFolderId) { nativeDialogListActions(selected, listedFolderId) }
        val position = listPositions.getOrPut("${selected.key}/$listedFolderId") { LazyListState() }
        val pendingForums by rememberUpdatedState(remember(rows) {
            rows.mapNotNullTo(HashSet<Long>()) { row -> row.id.takeIf { row.pendingForum } }
        })
        val waitingForNetwork = rememberWaitingForNetwork(selected.slot)
        LaunchedEffect(selected, position, waitingForNetwork) {
            var previous = emptySet<Long>()
            snapshotFlow {
                val pending = pendingForums
                if (pending.isEmpty()) emptySet<Long>() else position.layoutInfo.visibleItemsInfo.mapNotNullTo(HashSet<Long>()) { item ->
                    (item.key as? Long)?.takeIf { it in pending }
                }
            }.collect { shown ->
                for (id in shown) if (id !in previous) preloadForumBadge(selected, id, waitingForNetwork)
                previous = shown
            }
        }
        var paginationEpoch by remember(selected) { mutableIntStateOf(0) }
        LaunchedEffect(paginationEpoch) {
            // P1-11: the CONFLATED 120ms pulse may coalesce loading=true→false; re-read once loading settles.
            if (paginationEpoch == 0) return@LaunchedEffect
            var waited = 0
            while (waited < 20_000 && (controller.isLoadingDialogs(0) || controller.isLoadingDialogs(1))) {
                delay(400)
                waited += 400
            }
            generation++
        }
        val globalSearch = remember(selected) { nativeGlobalSearchProvider(selected) }
        // Reject a click or a late page as soon as the notification arrives, even before recomposition.
        val revision = searchRevision
        val offlineSearch = remember(selected, revision) { nativeOfflineDialogSearch(selected) { searchRevision == revision } }
        val targetFolderId = if (activeFolderId == ARCHIVE_FOLDER_ID) 1 else 0
        val includeArchived = activeFilter?.let { (it.flags and MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED) == 0 } == true
        val isLoadingDialogs = controller.isLoadingDialogs(targetFolderId) ||
            (activeFolderId > 0 && includeArchived && controller.isLoadingDialogs(1))
        val hasMoreDialogs = when (activeFolderId) {
            ARCHIVE_FOLDER_ID -> !controller.isDialogsEndReached(1)
            0 -> !controller.isDialogsEndReached(0)
            else -> !controller.isDialogsEndReached(0) || (includeArchived && !controller.isDialogsEndReached(1))
        }
        val triggerLoadMore: () -> Unit = {
            paginationEpoch++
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
                    } else if (includeArchived && !controller.isLoadingDialogs(1) && !controller.isDialogsEndReached(1)) {
                        controller.loadDialogs(1, -1, 100, true)
                    }
                }
            }
        }
        UnconfirmedLoginCard(selected)
        LanguageCard(selected.slot)
        // Whoever is looked for need not have a chat yet.
        val contacts = if (view.query.isBlank()) null else rememberContacts(selected)
        ReadOnlyDialogRows(
            contacts = contacts.orEmpty(),
            onPullRefresh = {
                val folder = if (activeFolderId == ARCHIVE_FOLDER_ID) 1 else 0
                runCatching { ConnectionsManager.getInstance(selected.slot).resumeNetworkMaybe() }
                runCatching { controller.getDifference() }
                runCatching { controller.loadPinnedDialogs(folder, 0, null) }
                if (!controller.isLoadingDialogs(folder)) controller.loadDialogs(folder, 0, 100, true)
                var waited = 0
                delay(300)
                while (waited < 10_000 && controller.isLoadingDialogs(folder)) { delay(300); waited += 300 }
                generation++
            },
            rows = rows,
            position = position,
            view = view,
            folders = folders,
            selectedFolderId = activeFolderId,
            onSelectFolder = { view.folderId = it },
            onOpen = onOpen?.let { open -> { row -> if (view.query.isBlank() || selected.isActive()) open(selected, row) } },
            actions = dialogActions,
            globalSearch = globalSearch,
            offlineSearch = offlineSearch,
            onOpenGlobalMessage = onOpenWithAnchor?.let { openAnchor -> { row, msgId -> if (selected.isActive()) openAnchor(selected, row, msgId) } },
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
    activeSlot: Int,
    content: @Composable (DialogAccount) -> Unit
) {
    val holder = rememberSaveableStateHolder()
    var retainedKeys by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val keys = accounts.map { it.key }
    LaunchedEffect(keys) {
        (retainedKeys - keys.toSet()).forEach { holder.removeState(it) }
        retainedKeys = ArrayList(keys)
    }
    // The one that everything is written with. While it is only just logging in, the list of another is still there.
    var shownKey by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = accounts.firstOrNull { it.slot == activeSlot } ?: accounts.firstOrNull { it.key == shownKey } ?: accounts.firstOrNull()
    SideEffect { shownKey = selected?.key }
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
    holder.SaveableStateProvider(selected.key) { content(selected) }
}

internal fun currentDialogPreview(slot: Int, message: MessageObject?, ignoredRestrictions: Set<String>): String =
    when (val latest = message?.messageOwner) {
        null -> ""
        is TLRPC.TL_messageService -> serviceMessageText(slot, latest, message).replace('\n', ' ').trim()
        else -> formatDialogPreview(latest, ignoredRestrictions)
    }

/** What narrows the list down. It is out of view until the list is pulled down, and as long as nothing of it is on. */
@Composable
private fun DialogFilters(unread: Boolean, onUnread: (Boolean) -> Unit, archive: DialogFolder?, archived: Boolean, onArchived: (Boolean) -> Unit) {
    @Composable
    fun chip(label: String, on: Boolean, icon: ImageVector?, onChange: (Boolean) -> Unit) = FilterChip(
        selected = on,
        onClick = { onChange(!on) },
        label = { Text(label, maxLines = 1) },
        leadingIcon = (if (on) ExpressiveIcons.Check else icon)?.let { { Icon(it, contentDescription = null, modifier = Modifier.size(16.dp)) } },
        shape = RoundedCornerShape(16.dp)
    )
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        chip("仅未读", unread, null, onUnread)
        if (archive != null) chip(folderChipLabel(archive), archived, ExpressiveIcons.Archive, onArchived)
    }
}

internal fun dialogSearchEmptyMessage(
    trimmedQuery: String,
    cloudSearchAvailable: Boolean,
    cloudOffered: Boolean,
    unread: Boolean,
    hasRows: Boolean,
    selectedFolderId: Int
): String = when {
    trimmedQuery.isNotEmpty() && cloudSearchAvailable && !cloudOffered ->
        "没有匹配会话\n云端搜索需要至少两个字符或一个中日韩字符"
    trimmedQuery.isNotEmpty() -> "没有匹配会话"
    unread && hasRows -> "没有未读会话"
    selectedFolderId != 0 -> "这里还没有会话"
    else -> "暂无会话，点击右下角开始聊天"
}

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun ReadOnlyDialogRows(
    rows: List<DialogRow>,
    position: LazyListState = rememberLazyListState(),
    view: DialogListView = rememberSaveable(saver = dialogListViewSaver) { DialogListView() },
    onOpen: ((DialogRow) -> Unit)? = null,
    folders: List<DialogFolder> = emptyList(),
    selectedFolderId: Int = 0,
    onSelectFolder: (Int) -> Unit = {},
    actions: DialogListActions? = null,
    globalSearch: GlobalSearchProvider? = null,
    onOpenGlobalMessage: ((DialogRow, Int) -> Unit)? = null,
    activeDialogId: Long? = null,
    onRefresh: () -> Unit = {},
    isLoading: Boolean = false,
    hasMore: Boolean = false,
    onLoadMore: () -> Unit = {},
    offlineSearch: OfflineDialogSearch? = null,
    /** A search goes through them as well. */
    contacts: List<ContactRow> = emptyList(),
    /** P2-B7: pull-to-refresh reloads the first dialog page from the server. */
    onPullRefresh: (suspend () -> Unit)? = null
) {
    val context = LocalContext.current
    var pullRefreshing by remember { mutableStateOf(false) }
    val pullState = androidx.compose.material3.pulltorefresh.rememberPullToRefreshState()
    var query by view::query
    var unread by view::unread
    var selectedIds by view::selectedIds
    var actionError by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var deleteConfirm by remember { mutableStateOf<Pair<List<DialogRow>, Boolean>?>(null) } // rows to onlyHistory
    var deleteRevoke by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val trimmedQuery = query.trim()
    val cloud = rememberCloudSearch(view, globalSearch, trimmedQuery)

    LaunchedEffect(selectedFolderId) {
        selectedIds = emptySet()
    }
    LaunchedEffect(rows) {
        if (selectedIds.isNotEmpty()) {
            val valid = rows.map { it.id }.toSet()
            selectedIds = selectedIds.intersect(valid)
        }
    }

    fun say(note: String) = Toast.makeText(context, note, Toast.LENGTH_SHORT).show()
    val selectedRows = remember(rows, selectedIds) { rows.filter { it.id in selectedIds } }
    val multiSelectMode = actions != null && selectedRows.isNotEmpty()
    /** Does it with the chosen chats. Only what cannot be seen in the list afterwards needs a [note]. */
    fun act(note: String? = null, run: suspend DialogListActions.() -> Unit) {
        val target = actions ?: return
        busy = true
        actionError = null
        scope.launch {
            try {
                target.run()
                note?.let(::say)
                selectedIds = emptySet()
                onRefresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                actionError = failureText(failure, "没有改成")
            } finally { busy = false }
        }
    }
    val tabs = folders.filterNot { it.isArchive }
    ListBar(
        tabs = if (tabs.size > 1) ({ FolderTabs(tabs, selectedFolderId, onSelectFolder) }) else null,
        search = if (view.searching) BarContent(
            leading = { BarButton(ExpressiveIcons.Back, "关闭搜索") { view.stopSearch() } },
            title = { BarSearchField(query, view.asked) { query = it } }
        ) else null,
        chosen = if (multiSelectMode) BarContent(
            leading = { BarButton(ExpressiveIcons.Close, "取消选择", !busy) { selectedIds = emptySet() } },
            title = { Text("已选 ${selectedRows.size} 个", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            tools = {
                val allPinned = selectedRows.all { it.pinned }
                val allMuted = selectedRows.all { it.muted }
                val anyUnread = selectedRows.any { it.hasUnread }
                val archivable = selectedRows.filter { it.kind != PeerKind.Self }
                val allArchived = archivable.all { it.archived || selectedFolderId == ARCHIVE_FOLDER_ID }
                var more by remember { mutableStateOf(false) }
                BarButton(if (anyUnread) ExpressiveIcons.DoneAll else ExpressiveIcons.MarkUnread, if (anyUnread) "标为已读" else "标为未读", !busy) {
                    act { markRead(selectedRows.map { it.id }, anyUnread) }
                }
                BarButton(if (allPinned) ExpressiveIcons.Unpin else ExpressiveIcons.Pin, if (allPinned) "取消置顶" else "置顶", !busy) {
                    act { selectedRows.forEach { pin(it.id, !allPinned) } }
                }
                BarButton(if (allMuted) ExpressiveIcons.Unmute else ExpressiveIcons.Mute, if (allMuted) "取消静音" else "静音", !busy) {
                    act { selectedRows.forEach { mute(it.id, !allMuted) } }
                }
                Box {
                    BarButton(ExpressiveIcons.MoreVert, "更多操作", !busy) { more = true }
                    PageMenu(more, { more = false }) {
                        @Composable
                        fun item(label: String, icon: ImageVector, tint: Color = LocalContentColor.current, onClick: () -> Unit) = DropdownMenuItem(
                            text = { Text(label, color = tint) },
                            leadingIcon = { Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp)) },
                            onClick = { more = false; onClick() }
                        )
                        if (archivable.isNotEmpty()) item(if (allArchived) "移出归档" else "归档", ExpressiveIcons.Archive) {
                            act(if (allArchived) "已移出归档" else "已归档") { archive(archivable.map { it.id }, !allArchived) }
                        }
                        item("清空记录", ExpressiveIcons.Clear) { deleteRevoke = false; deleteConfirm = selectedRows to true }
                        item(Ex.delete, ExpressiveIcons.Delete, MaterialTheme.colorScheme.error) { deleteRevoke = false; deleteConfirm = selectedRows to false }
                    }
                }
            }
        ) else null,
        onSearch = view::search
    )

    deleteConfirm?.let { (targets, onlyHistory) ->
        val hasUser = targets.any { it.kind == PeerKind.User }
        val hasGroupOrChannel = targets.any { it.kind == PeerKind.Group || it.kind == PeerKind.Channel }
        val cacheOnly = if (onlyHistory) targets.count { actions?.clearsCacheOnly?.invoke(it.id) == true } else 0
        val leaving = !onlyHistory && hasGroupOrChannel && !hasUser
        val one = targets.singleOrNull()?.name
        AskDialog(
            title = when {
                onlyHistory -> if (one != null) "清空「$one」的聊天记录？" else "清空 ${targets.size} 个会话的聊天记录？"
                leaving -> if (one != null) "退出「$one」？" else "退出这 ${targets.size} 个群组和频道？"
                else -> if (one != null) "删除「$one」？" else "删除 ${targets.size} 个会话？"
            },
            action = if (onlyHistory) "清空" else if (leaving) "退出" else Ex.delete,
            enabled = !busy, dangerous = true, onDismiss = { if (!busy) deleteConfirm = null },
            onAction = {
                busy = true; actionError = null
                scope.launch {
                    try {
                        // One chat that cannot be removed must not stop the rest.
                        val failed = ArrayList<Pair<DialogRow, String>>()
                        targets.forEach { row ->
                            try {
                                actions?.delete?.invoke(row.id, onlyHistory, deleteRevoke && row.kind == PeerKind.User)
                            } catch (c: CancellationException) { throw c }
                            catch (e: Exception) { failed += row to failureText(e, "没有成功") }
                        }
                        // Whatever else was done can be seen in the list.
                        if (failed.isEmpty() && cacheOnly == targets.size) say("已清除存在本机的消息")
                        actionError = dialogFailureText(failed.map { (row, reason) -> row.name to reason })
                        selectedIds = selectedIds.intersect(failed.map { (row, _) -> row.id }.toSet())
                        deleteConfirm = null
                        onRefresh()
                    } finally { busy = false }
                }
            }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (one == null) Text(targets.take(3).joinToString("、") { it.name } + if (targets.size > 3) " 等" else "")
                Text(when {
                    cacheOnly > 0 && cacheOnly == targets.size -> "频道和公开群的记录不能清空，这里只清除存在本机的消息，之后会重新加载。"
                    cacheOnly > 0 -> "清空后不能恢复。其中的频道和公开群只清除存在本机的消息，之后会重新加载。"
                    onlyHistory -> "清空后不能恢复。"
                    leaving -> if (one != null) "它会从会话列表中移除。" else "它们会从会话列表中移除。"
                    hasGroupOrChannel -> "聊天记录会一起删除，不能恢复。其中的群组和频道会同时退出。"
                    else -> "聊天记录会一起删除，不能恢复。"
                })
                if (hasUser) Row(
                    Modifier.fillMaxWidth().toggleable(deleteRevoke, enabled = !busy, role = Role.Checkbox) { deleteRevoke = it },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = deleteRevoke, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                    Text("同时为对方删除", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }

    val loadedIds = remember(rows, trimmedQuery.isNotEmpty()) {
        if (trimmedQuery.isEmpty()) emptySet<Long>() else rows.mapTo(HashSet()) { it.id }
    }
    val offline = rememberOfflineDialogs(offlineSearch, view, loadedIds)
    val latestOffline by rememberUpdatedState(offline)
    val latestOnOpen by rememberUpdatedState(onOpen)
    val offlineOpenScope = key(offline, activeDialogId, multiSelectMode, view.searchTab) { rememberCoroutineScope() }
    fun openRow(row: DialogRow) {
        if (latestOffline !== offline || view.query.trim() != trimmedQuery || onOpen == null) return
        actionError = null
        if (trimmedQuery.isEmpty()) view.stopSearch() // Nothing was searched for, so there is nothing to come back to.
        if (trimmedQuery.isEmpty() || offlineSearch == null) {
            latestOnOpen?.invoke(row)
        } else {
            offline.open(offlineOpenScope, offlineSearch, view, row, onError = { actionError = it }) {
                latestOnOpen?.invoke(it)
            }
        }
    }

    actionError?.let { err ->
        val retryRow = offline.failedOpenRow
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
        ) {
            Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(err, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                if (retryRow != null) {
                    TextButton(onClick = { actionError = null; openRow(retryRow) }) { Text(Ex.retry) }
                }
                TextButton(onClick = { actionError = null; offline.clearFailedOpen() }) { Text(Ex.close) }
            }
        }
    }
    val filtered = remember(rows, unread, trimmedQuery, offline.rows, multiSelectMode) {
        matchingDialogRows(rows, offline.rows, trimmedQuery, unread, multiSelectMode)
    }
    val known = remember(contacts, filtered, trimmedQuery) {
        val listed = filtered.mapTo(HashSet()) { it.id }
        if (trimmedQuery.isEmpty()) emptyList()
        else sortContacts(findContacts(contacts, trimmedQuery).filter { it.userId !in listed }, ContactSort.LastSeen).map(ContactRow::found)
    }
    // The server finds those that stand above as well.
    val peers = cloud.found?.peers.orEmpty()
    val others = remember(peers, filtered, known) {
        val listed = filtered.mapTo(HashSet()) { it.id }.also { ids -> known.mapTo(ids) { it.dialogId } }
        peers.filter { it.dialogId !in listed }
    }
    var autoPagesUsed by remember(selectedFolderId, unread) { mutableIntStateOf(0) }
    LaunchedEffect(filtered.isEmpty(), hasMore, isLoading, selectedFolderId, unread, trimmedQuery) {
        if (shouldAutoPrefetchDialogs(filtered.isEmpty(), hasMore, isLoading, autoPagesUsed, trimmedQuery.isNotEmpty())) {
            autoPagesUsed++
            onLoadMore()
        }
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
    val showGlobalSection = cloud.offered
    val first = firstFound(LocalConfiguration.current.screenHeightDp)
    val listed = if (showGlobalSection) filtered.firstOnes(first.chats, view.allChatsFor == trimmedQuery || multiSelectMode) else filtered
    // Only the "pulling or not" edge recomposes this list; the indicator lambda reads the fraction itself.
    val pulling by remember(pullState) { derivedStateOf { pullState.distanceFraction > 0f } }
    @OptIn(ExperimentalMaterial3Api::class)
    val pullModifier = if (onPullRefresh == null) Modifier else Modifier.pullToRefresh(
        isRefreshing = pullRefreshing,
        state = pullState,
        onRefresh = {
            pullRefreshing = true
            scope.launch {
                try { onPullRefresh() } finally { pullRefreshing = false }
            }
        }
    )
    // A chat with a new message moves up. LazyColumn keeps the first row in place then, which would leave that chat out of
    // view above a list that is at its top.
    DisposableEffect(position, filtered) {
        val atTop = position.firstVisibleItemIndex == 0 && position.firstVisibleItemScrollOffset == 0
        if (atTop && !position.isScrollInProgress) position.requestScrollToItem(0)
        onDispose { }
    }
    // What another search finds is read from its top. The same results, after a chat out of them, are where they were.
    val searched = remember { arrayOf(trimmedQuery) }
    LaunchedEffect(trimmedQuery) {
        if (searched[0] != trimmedQuery && trimmedQuery.isNotEmpty()) position.requestScrollToItem(0)
        searched[0] = trimmedQuery
    }
    if (view.searching) HideKeyboardWhileMoving(position)
    // A search goes through the archive as well.
    val archive = folders.firstOrNull { it.isArchive && !view.searching }
    val inArchive = selectedFolderId == ARCHIVE_FOLDER_ID
    // Out of the way on purpose: one pull asks for news, the second does nothing, the third brings the filters.
    val filters = rememberPulledRow(position, held = unread || archive != null && inArchive, pulls = 3) {
        // Pulled again at once, the line of the first pull would stay where the finger stopped it.
        @OptIn(ExperimentalMaterial3Api::class)
        if (!pullRefreshing) scope.launch { pullState.animateToHidden() }
    }
    LaunchedEffect(activeDialogId) { filters.startOver() }
    Box(Modifier.fillMaxSize()) {
        PulledRow(filters, row = {
            DialogFilters(unread, { unread = it }, archive, inArchive) { onSelectFolder(if (it) ARCHIVE_FOLDER_ID else 0) }
        }) {
            LazyColumn(
                state = position,
                // The row is asked first about what the list does not need of a pull, and refreshing gets what it leaves.
                modifier = Modifier.fillMaxSize().then(pullModifier).nestedScroll(filters),
                // The last chat can be scrolled out from under the button for a new one.
                contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 88.dp)
            ) {
                if ((showGlobalSection || known.isNotEmpty()) && filtered.isNotEmpty()) item("section-local") {
                    val all = "全部 ${filtered.size}${if (offline.next != null) "+" else ""} 个"
                    ListSection("会话", all.takeIf { listed.size < filtered.size }) { view.allChatsFor = trimmedQuery }
                }
                val waiting = offline.loading || offline.failed || rows.isEmpty() && isLoading
                if (filtered.isEmpty() && known.isEmpty() && !showGlobalSection && !waiting) item("empty") {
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
                            dialogSearchEmptyMessage(
                                trimmedQuery = trimmedQuery,
                                cloudSearchAvailable = globalSearch != null,
                                cloudOffered = showGlobalSection,
                                unread = unread,
                                hasRows = rows.isNotEmpty(),
                                selectedFolderId = selectedFolderId
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    }
                }
                items(listed, key = { it.id }, contentType = { "dialog" }) { row ->
                    val storedOnly = trimmedQuery.isNotEmpty() && row.id !in loadedIds
                    val chosen = row.id in selectedIds
                    fun choose() { selectedIds = if (chosen) selectedIds - row.id else selectedIds + row.id }
                    val offered = remember(row, actions, storedOnly) {
                        if (actions == null || storedOnly) emptyList()
                        else listOf(
                            CustomAccessibilityAction(if (row.pinned) "取消置顶会话" else "置顶会话") {
                                scope.launch { runCatching { actions.pin(row.id, !row.pinned) }.onSuccess { onRefresh() }.onFailure { actionError = failureText(it, "没有改成") } }
                                true
                            },
                            CustomAccessibilityAction(if (row.hasUnread) "标为已读" else "标为未读") {
                                scope.launch { runCatching { actions.markRead(listOf(row.id), row.hasUnread) }.onSuccess { onRefresh() }.onFailure { actionError = failureText(it, "没有改成") } }
                                true
                            }
                        )
                    }
                    val press = when {
                        actions != null && !storedOnly -> Modifier.combinedClickable(
                            onClickLabel = if (multiSelectMode) "切换选中" else "打开会话",
                            onLongClickLabel = "多选会话",
                            onLongClick = ::choose,
                            onClick = { if (multiSelectMode) choose() else openRow(row) }
                        )
                        onOpen != null -> Modifier.clickable(onClickLabel = "打开会话") { openRow(row) }
                        else -> Modifier
                    }
                    DialogListRow(
                        row,
                        chosen,
                        open = activeDialogId == row.id && !multiSelectMode,
                        Modifier.semantics { if (offered.isNotEmpty()) customActions = offered }.then(press),
                        loading = offline.openingDialogId == row.id
                    )
                }
                if (listed.size == filtered.size && !multiSelectMode && (offline.loading || offline.failed || offline.next != null)) {
                    item("offline-search-more") {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                            when {
                                offline.loading -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                offline.failed -> {
                                    Text("会话查找失败", style = MaterialTheme.typography.bodySmall)
                                    TextButton(onClick = offline::more) { Text(Ex.retry) }
                                }
                                else -> TextButton(onClick = offline::more) { Text("更多会话") }
                            }
                        }
                    }
                }
                if (trimmedQuery.isEmpty()) {
                    if (isLoading) {
                        item("dialogs-paging-loading") {
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 12.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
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
                foundPeers("联系人", known, first.others, view.allContactsFor == trimmedQuery, { view.allContactsFor = trimmedQuery }) { onOpen?.invoke(it.toDialogRow()) }
                if (showGlobalSection) cloudResults(
                    cloud, view, trimmedQuery, others, first.others, onPeer = { onOpen?.invoke(it.toDialogRow()) },
                    onMessage = { hit -> hit.toDialogRow().let { if (onOpenGlobalMessage != null) onOpenGlobalMessage(it, hit.messageId) else onOpen?.invoke(it) } }
                )
            }
        }
        // Over the list, which does not move for it. Without a track there is nothing but what the pull has come to.
        if (pullRefreshing) LinearProgressIndicator(Modifier.fillMaxWidth(), trackColor = Color.Transparent)
        else if (pulling) LinearProgressIndicator(
            progress = { pullState.distanceFraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth(), trackColor = Color.Transparent, drawStopIndicator = {}
        )
    }
}
