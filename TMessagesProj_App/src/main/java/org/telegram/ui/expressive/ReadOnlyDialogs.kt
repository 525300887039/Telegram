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
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import org.telegram.tgnet.ConnectionsManager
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    onMultiSelectChanged: ((Boolean) -> Unit)? = null,
    onOpenWithAnchor: ((DialogAccount, DialogRow, Int) -> Unit)? = null,
    activeAccountSlot: Int = UserConfig.selectedAccount,
    onSwitchAccount: ((Int) -> Unit)? = null,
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
            if (invalidatesOfflineDialogs(id, slot, UserConfig.selectedAccount, args)) searchRevision++
            if (id == NotificationCenter.appDidLogout || id == NotificationCenter.onDatabaseReset) {
                bootstrappedDialogAccounts.clear()
                ChatAutoDownloadCoordinator.clear()
            }
            if (id == NotificationCenter.fileLoaded || id == NotificationCenter.mainUserInfoChanged || isInterfaceUpdate(id, args, AVATAR_UPDATE_MASK)) {
                avatarDirty.set(true)
            }
            pulse.trySend(id)
        }
        val events = OFFLINE_DIALOG_EVENTS + intArrayOf(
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
    ReadOnlyDialogAccounts(visible, accounts, activeAccountSlot, onSwitchAccount) { selected ->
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
        val avatarCache = remember(selected, avatarEpoch) { HashMap<Long, File?>() }
        val activeFilter = remember(selected, generation, activeFolderId) {
            if (activeFolderId > 0) controller.dialogFilters.firstOrNull { !it.isDefault() && it.id == activeFolderId } else null
        }
        val folderPinnedRank = remember(activeFilter, generation) {
            val sp = activeFilter?.pinnedDialogs
            if (sp == null) emptyMap() else (0 until sp.size()).associate { sp.keyAt(it) to sp.valueAt(it) }
        }
        val rows = remember(selected, generation, activeFolderId, avatarEpoch, listBadges) {
            val sourceDialogs = when (activeFolderId) {
                0 -> mainDialogs
                ARCHIVE_FOLDER_ID -> archivedDialogs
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
                val latestObject = controller.dialogMessage.get(d.id)?.firstOrNull()
                val latest = latestObject?.messageOwner
                val preview = currentDialogPreview(selected.slot, latestObject, ignoredRestrictions)
                val badges = listBadges.badges(d, chat)
                // P2-B7: draft, typing, mentions / reactions, sender name, ticks and online dot.
                val draft = runCatching { MediaDataController.getInstance(selected.slot).getDraft(d.id, 0) }.getOrNull()
                    .let { shownDraft(it, latest?.date ?: d.last_message_date, badges.unread, chat) }
                val time = formatDialogTime(draft?.date ?: latest?.date ?: d.last_message_date)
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
                    senderPrefix = senderPrefix,
                    outState = outState,
                    online = online,
                    badgeUnit = badges.unit
                )
            }
        }
        val dialogActions = remember(selected, activeFolderId) { nativeDialogListActions(selected, activeFolderId) }
        val position = listPositions.getOrPut("${selected.key}/$activeFolderId") { LazyListState() }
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
        ReadOnlyDialogRows(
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
            onOpen = onOpen?.let { open -> { row -> if (view.query.isBlank() || activeDialogSearchAccount(selected)) open(selected, row) } },
            actions = dialogActions,
            globalSearch = globalSearch,
            offlineSearch = offlineSearch,
            onOpenGlobalMessage = onOpenWithAnchor?.let { openAnchor -> { row, msgId -> if (activeDialogSearchAccount(selected)) openAnchor(selected, row, msgId) } },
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
    onSwitchAccount: ((Int) -> Unit)? = null,
    content: @Composable (DialogAccount) -> Unit
) {
    var selectedKey by rememberSaveable { mutableStateOf(accounts.firstOrNull { it.slot == initialSlot }?.key) }
    // P0-10: follow the global active account (switched from settings, notifications or another chip).
    // Only a real change of the active slot re-selects; list changes alone keep the current / fallback tab.
    // If the new slot's account is not listed yet, it is applied as soon as it appears.
    val accountKeys = accounts.map { it.key }
    var appliedSlot by rememberSaveable { mutableIntStateOf(initialSlot) }
    LaunchedEffect(initialSlot, accountKeys) {
        if (initialSlot != appliedSlot) {
            accounts.firstOrNull { it.slot == initialSlot }?.let {
                selectedKey = it.key
                appliedSlot = initialSlot
            }
        }
    }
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
                    onClick = {
                        // P0-10: switching the list must also switch UserConfig.selectedAccount, otherwise every
                        // write (send, mark read, pin…) is rejected for the non-selected account.
                        if (a.slot != UserConfig.selectedAccount) onSwitchAccount?.invoke(a.slot)
                        selectedKey = a.key
                    },
                    label = { Text("账号 ${a.slot + 1}") },
                    leadingIcon = if (selected == a) ({ Icon(ExpressiveIcons.Check, null, Modifier.size(16.dp)) }) else null,
                    shape = RoundedCornerShape(16.dp)
                )
            }
        }
    }
    holder.SaveableStateProvider(selected.key) { content(selected) }
}

internal fun currentDialogPreview(slot: Int, message: MessageObject?, ignoredRestrictions: Set<String>): String =
    when (val latest = message?.messageOwner) {
        null -> ""
        is TLRPC.TL_messageService -> serviceMessageText(slot, latest, message).replace('\n', ' ').trim()
        else -> formatDialogPreview(latest, ignoredRestrictions)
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
    onMultiSelectChanged: ((Boolean) -> Unit)? = null,
    activeDialogId: Long? = null,
    onRefresh: () -> Unit = {},
    isLoading: Boolean = false,
    hasMore: Boolean = false,
    onLoadMore: () -> Unit = {},
    offlineSearch: OfflineDialogSearch? = null,
    /** P2-B7: pull-to-refresh reloads the first dialog page from the server. */
    onPullRefresh: (suspend () -> Unit)? = null
) {
    var pullRefreshing by remember { mutableStateOf(false) }
    val pullState = androidx.compose.material3.pulltorefresh.rememberPullToRefreshState()
    var query by view::query
    var unread by view::unread
    var selectedIds by view::selectedIds
    var actionFeedback by remember { mutableStateOf<String?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var deleteConfirm by remember { mutableStateOf<Pair<List<DialogRow>, Boolean>?>(null) } // rows to onlyHistory
    var deleteRevoke by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // Global cloud search state
    var searchTab by view::searchTab
    val trimmedQuery = query.trim()
    val tab = searchTab
    val cloud = view.found?.takeIf { it.isFor(trimmedQuery, tab) }
    val globalPeers = cloud?.peers.orEmpty()
    val globalMessages = cloud?.messages.orEmpty()
    val globalNextCursor = cloud?.nextCursor
    val globalReachedEnd = cloud?.reachedEnd != false
    val cloudRequest = remember(view, globalSearch, trimmedQuery, tab) { Any() }
    val cloudScope = key(cloudRequest) { rememberCoroutineScope() }
    var globalLoading by remember(cloudRequest) {
        mutableStateOf(globalSearch != null && cloud == null && cloudDialogQueryAllowed(trimmedQuery))
    }
    var globalLoadingMore by remember(cloudRequest) { mutableStateOf(false) }
    var globalError by remember(cloudRequest) { mutableStateOf<String?>(null) }
    var globalOffline by remember(cloudRequest) { mutableStateOf(false) }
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

    LaunchedEffect(cloudRequest, globalSearchEpoch) {
        // Coming back from a chat that was opened out of these results must not search for them again.
        val known = cloud != null
        if (globalSearch == null || !cloudDialogQueryAllowed(trimmedQuery) || known) {
            if (!known) view.found = null
            globalLoading = false
            globalError = null
            globalOffline = false
            return@LaunchedEffect
        }
        view.found = null
        delay(350)
        if (!globalSearch.isOnline()) {
            globalOffline = true
            view.found = null
            globalLoading = false
            globalError = null
            return@LaunchedEffect
        }
        globalOffline = false
        globalLoading = true
        globalError = null
        try {
            val peers = globalSearch.searchPeers(trimmedQuery)
            currentCoroutineContext().ensureActive()
            if (view.query.trim() != trimmedQuery || view.searchTab != tab) return@LaunchedEffect
            val page = globalSearch.searchMessages(trimmedQuery, tab, null)
            currentCoroutineContext().ensureActive()
            if (view.query.trim() != trimmedQuery || view.searchTab != tab) return@LaunchedEffect
            view.found = CloudSearchResults(trimmedQuery, tab, peers, page.items, page.nextCursor, page.reachedEnd)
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
        val anyUnread = selectedRows.any { it.hasUnread }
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
                        Text(Ex.delete)
                    }
                }
            }
        }
    }

    deleteConfirm?.let { (targets, onlyHistory) ->
        val hasUser = targets.any { it.kind == PeerKind.User }
        val hasGroupOrChannel = targets.any { it.kind == PeerKind.Group || it.kind == PeerKind.Channel }
        val cacheOnly = if (onlyHistory) targets.count { actions?.clearsCacheOnly?.invoke(it.id) == true } else 0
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
                        if (cacheOnly > 0 && cacheOnly == targets.size) "频道和公开群的记录不能清空，这里只清除「$names」存在本机的消息，之后会重新加载。"
                        else if (cacheOnly > 0) "确认清空「$names」的聊天记录？此操作不可撤销。其中的频道和公开群只清除存在本机的消息，之后会重新加载。"
                        else if (onlyHistory) "确认清空「$names」的聊天记录？此操作不可撤销。"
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
                                // One chat that cannot be removed must not stop the rest.
                                val failed = ArrayList<Pair<DialogRow, String>>()
                                targets.forEach { row ->
                                    try {
                                        actions?.delete?.invoke(row.id, onlyHistory, deleteRevoke && row.kind == PeerKind.User)
                                    } catch (c: CancellationException) { throw c }
                                    catch (e: Exception) { failed += row to (e.message ?: "操作失败，请重试。") }
                                }
                                if (failed.isEmpty()) {
                                    actionFeedback = when {
                                        cacheOnly == targets.size -> "已清除存在本机的消息"
                                        onlyHistory -> "已清空所选聊天记录"
                                        else -> "已删除所选会话"
                                    }
                                } else if (failed.size < targets.size) {
                                    actionFeedback = "已处理 ${targets.size - failed.size} 个会话"
                                }
                                actionError = dialogFailureText(failed.map { (row, reason) -> row.name to reason })
                                selectedIds = selectedIds.intersect(failed.map { (row, _) -> row.id }.toSet())
                                deleteConfirm = null
                                onRefresh()
                            } finally { busy = false }
                        }
                    }
                ) { Text(if (busy) "处理中…" else if (onlyHistory) "确认清空" else "确认删除") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { deleteConfirm = null }) { Text(Ex.cancel) }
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
                TextButton(onClick = { actionFeedback = null }) { Text(Ex.gotIt) }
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
                TextButton(onClick = { actionError = null }) { Text(Ex.close) }
            }
        }
    }

    // Clearing the search also drops focus, so the cursor and keyboard go away with the query.
    val searchFocusManager = androidx.compose.ui.platform.LocalFocusManager.current
    LaunchedEffect(view.steppedBack) { if (view.steppedBack > 0) searchFocusManager.clearFocus() }
    OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        singleLine = true,
        shape = RoundedCornerShape(28.dp),
        leadingIcon = { Icon(ExpressiveIcons.Search, contentDescription = null, modifier = Modifier.size(20.dp)) },
        trailingIcon = if (query.isNotEmpty()) ({
            IconButton(onClick = { query = ""; searchFocusManager.clearFocus() }) {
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
                        Text(folderChipLabel(folder), maxLines = 1)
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
    val loadedIds = remember(rows, trimmedQuery.isNotEmpty()) {
        if (trimmedQuery.isEmpty()) emptySet<Long>() else rows.mapTo(HashSet()) { it.id }
    }
    val offline = rememberOfflineDialogs(offlineSearch, view, selectedFolderId, loadedIds)
    val latestOffline by rememberUpdatedState(offline)
    val latestOnOpen by rememberUpdatedState(onOpen)
    val offlineOpenScope = key(offline, activeDialogId, multiSelectMode, tab) { rememberCoroutineScope() }
    fun openRow(row: DialogRow) {
        if (latestOffline !== offline || view.query.trim() != trimmedQuery || onOpen == null) return
        if (trimmedQuery.isEmpty() || offlineSearch == null) {
            latestOnOpen?.invoke(row)
        } else {
            offline.open(offlineOpenScope, offlineSearch, view, row, onError = { actionError = it }) {
                latestOnOpen?.invoke(it)
            }
        }
    }
    val filtered = remember(rows, unread, trimmedQuery, offline.rows, multiSelectMode) {
        matchingDialogRows(rows, offline.rows, trimmedQuery, unread, multiSelectMode)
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
        val unreadTotal = remember(rows) { rows.count { it.hasUnread } }
        Text(
            if (trimmedQuery.isNotEmpty()) "本机 · ${filtered.size}" else if (unread) "未读 · $unreadTotal" else "会话 · ${rows.size}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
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
    val showGlobalSection = globalSearch != null && cloudDialogQueryAllowed(trimmedQuery)
    // Only the "pulling or not" edge recomposes this list; the indicator lambda reads the fraction itself.
    val pulling by remember(pullState) { derivedStateOf { pullState.distanceFraction > 0f } }
    if (pullRefreshing) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    } else if (pulling) {
        LinearProgressIndicator(progress = { pullState.distanceFraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
    }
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
    LazyColumn(
        state = position,
        modifier = Modifier.fillMaxWidth().then(pullModifier),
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
        if (filtered.isEmpty() && !showGlobalSection && !offline.loading && !offline.failed) item("empty") {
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
                        trimmedQuery.isNotEmpty() -> "没有匹配会话"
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
            val storedOnly = trimmedQuery.isNotEmpty() && row.id !in loadedIds
            val isSelected = row.id in selectedIds
            val isActiveDetail = activeDialogId != null && activeDialogId == row.id
            val cardColor = when {
                isSelected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                isActiveDetail -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f)
                row.pinned -> MaterialTheme.colorScheme.surfaceContainer
                else -> MaterialTheme.colorScheme.surfaceContainerLow
            }
            val clickModifier = if (actions != null && !storedOnly) {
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
                            openRow(row)
                        }
                    }
                )
            } else if (onOpen != null) {
                Modifier.clickable(onClickLabel = "阅读本机缓存") { openRow(row) }
            } else Modifier
            val a11yActions = remember(row, actions, storedOnly) {
                if (actions == null || storedOnly) emptyList()
                else listOf(
                    CustomAccessibilityAction(if (row.pinned) "取消置顶会话" else "置顶会话") {
                        scope.launch { runCatching { actions.pin(row.id, !row.pinned) }.onSuccess { onRefresh() }.onFailure { actionError = it.message } }
                        true
                    },
                    CustomAccessibilityAction(if (row.hasUnread) "标为已读" else "标为未读") {
                        scope.launch { runCatching { actions.markRead(listOf(row.id), row.hasUnread) }.onSuccess { onRefresh() }.onFailure { actionError = it.message } }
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
                    Box {
                        ExpressiveAvatar(row.name, row.id, row.kind, row.avatarFile, size = 46.dp)
                        if (row.online) {
                            Surface(
                                shape = CircleShape,
                                color = Color(0xFF34C759),
                                border = BorderStroke(2.dp, cardColor),
                                modifier = Modifier.size(13.dp).align(Alignment.BottomEnd).semantics { contentDescription = "在线" }
                            ) {}
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                row.name,
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            when (row.outState) {
                                DialogOutState.Read -> Text("✓✓", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                DialogOutState.Sent -> Text("✓", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                DialogOutState.Sending -> Text("🕓", style = MaterialTheme.typography.labelSmall)
                                DialogOutState.Failed -> Text("!", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                                DialogOutState.None -> Unit
                            }
                            if (row.time.isNotEmpty()) {
                                Text(
                                    row.time,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                        val subtitle = buildDialogSubtitle(row)
                        if (subtitle.text.isNotEmpty() || row.pinned || row.muted || subtitle.prefix.isNotEmpty()) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                val prefixColor = if (subtitle.prefix == Ex.draftPrefix) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                                Text(
                                    buildAnnotatedString {
                                        if (subtitle.prefix.isNotEmpty()) withStyle(SpanStyle(color = prefixColor)) { append(subtitle.prefix) }
                                        append(subtitle.text.ifEmpty { if (row.kind == PeerKind.Channel) "频道" else "点击查看消息" })
                                    },
                                    Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (subtitle.highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (row.pinned) Icon(ExpressiveIcons.Pin, contentDescription = "已置顶", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                                if (row.muted) Icon(ExpressiveIcons.Mute, contentDescription = "已静音", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                    if (row.unreadReactions > 0) {
                        Badge(containerColor = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.semantics { contentDescription = row.reactionBadgeDescription }) { Text("❤") }
                    }
                    if (row.mentions > 0) {
                        Badge(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.semantics { contentDescription = row.mentionBadgeDescription }) { Text("@", fontWeight = FontWeight.Bold) }
                    }
                    if (row.count > 0) {
                        Badge(
                            containerColor = if (row.muted) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.primary,
                            contentColor = if (row.muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.semantics { contentDescription = row.unreadBadgeDescription }
                        ) { Text(row.unreadBadgeText, fontWeight = FontWeight.SemiBold) }
                    } else if (row.marked) {
                        Badge(
                            containerColor = if (row.muted) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.semantics { contentDescription = "已标为未读" }
                        )
                    }
                }
            }
        }
        if (!multiSelectMode && (offline.loading || offline.failed || offline.next != null)) {
            item("offline-search-more") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    when {
                        offline.loading -> Text("正在查找本机会话…", style = MaterialTheme.typography.bodySmall)
                        offline.failed -> {
                            Text("本机会话查找失败", style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = offline::more) { Text(Ex.retry) }
                        }
                        else -> TextButton(onClick = offline::more) { Text("加载更多本机会话") }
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
                            TextButton(onClick = { globalSearchEpoch++ }) { Text(Ex.retry) }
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
                                TextButton(onClick = { globalSearchEpoch++ }) { Text(Ex.retry) }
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
                                if (view.found === cloud && cloud?.isFor(view.query.trim(), view.searchTab) == true) onOpen?.invoke(peer.toDialogRow())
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
                            if (view.found !== cloud || cloud?.isFor(view.query.trim(), view.searchTab) != true) return@clickable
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
                                    if (view.found !== cloud || cloud?.isFor(view.query.trim(), view.searchTab) != true) return@FilledTonalButton
                                    globalLoadingMore = true
                                    cloudScope.launch {
                                        try {
                                            val page = globalSearch.searchMessages(trimmedQuery, tab, cursor)
                                            currentCoroutineContext().ensureActive()
                                            view.found?.takeIf { it === cloud && it.isFor(view.query.trim(), view.searchTab) && it.nextCursor == cursor }?.let {
                                                view.found = it.copy(
                                                    messages = (it.messages + page.items).distinctBy { hit -> hit.dialogId to hit.messageId },
                                                    nextCursor = page.nextCursor,
                                                    reachedEnd = page.reachedEnd
                                                )
                                            }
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
