package org.telegram.ui.expressive

import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.telegram.messenger.FileLog
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter

/** Only changes to the search domain, membership or read state invalidate disk results. */
internal val OFFLINE_DIALOG_EVENTS = intArrayOf(
    NotificationCenter.appDidLogout, NotificationCenter.onDatabaseReset,
    NotificationCenter.dialogsNeedReload, NotificationCenter.dialogDeleted, NotificationCenter.folderBecomeEmpty,
    NotificationCenter.dialogFiltersUpdated, NotificationCenter.dialogFiltersUnreadOnlyChanged,
    NotificationCenter.notificationsSettingsUpdated, NotificationCenter.contactsDidLoad,
    NotificationCenter.topicsDidLoaded, NotificationCenter.chatSwitchedForum, NotificationCenter.communitySwitchedCollapsed,
    NotificationCenter.dialogsUnreadCounterChanged, NotificationCenter.dialogsUnreadReactionsCounterChanged,
    NotificationCenter.channelRightsUpdated, NotificationCenter.chatInfoDidLoad, NotificationCenter.chatInfoCantLoad,
    NotificationCenter.contentSettingsLoaded, NotificationCenter.encryptedChatUpdated
)

internal fun invalidatesOfflineDialogs(id: Int, slot: Int, selected: Int, args: Array<out Any?>): Boolean {
    if (id == NotificationCenter.activeAccountChanged) return true
    if (slot != selected) return false
    return id in OFFLINE_DIALOG_EVENTS || isInterfaceUpdate(id, args,
        MessagesController.UPDATE_MASK_NAME or MessagesController.UPDATE_MASK_CHAT_NAME or
            MessagesController.UPDATE_MASK_CHAT or MessagesController.UPDATE_MASK_CHAT_MEMBERS or
            MessagesController.UPDATE_MASK_NEW_MESSAGE or MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE or
            MessagesController.UPDATE_MASK_REACTIONS_READ)
}

internal data class OfflineDialogQuery(val account: DialogAccount, val text: String, val unread: Boolean) {
    fun matches(owner: DialogAccount, query: String, onlyUnread: Boolean): Boolean =
        account == owner && text == query.trim() && unread == onlyUnread
}

internal class OfflineDialogSearch(
    val account: DialogAccount,
    val current: () -> Boolean,
    val recheck: suspend (OfflineDialogQuery, DialogRow) -> DialogRow? = { _, row -> row },
    val recheckLoaded: suspend (OfflineDialogQuery, DialogRow) -> DialogRow? = recheck,
    val find: suspend (OfflineDialogQuery, OfflineDialogCursor?) -> OfflineDialogPage
)

/**
 * Live rows win even when only the stored username matched, or a badge was cleared during the lookup.
 * A chat with exactly this name comes first, then those that are called something with it, and after them those that only
 * have it in their last message. Each of the three is in the order of the list.
 */
internal fun matchingDialogRows(
    rows: List<DialogRow>, stored: List<DialogRow>, query: String, unread: Boolean, selecting: Boolean
): List<DialogRow> {
    if (query.isEmpty()) return if (unread) rows.filter { it.hasUnread } else rows
    val called = stored.mapTo(HashSet()) { it.id }
    fun named(row: DialogRow) = row.id in called || row.name.contains(query, ignoreCase = true)
    val result = rows.filterTo(ArrayList()) { named(it) || it.preview.contains(query, ignoreCase = true) }
    if (!selecting) {
        val listed = rows.mapTo(HashSet()) { it.id }
        stored.filterTo(result) { listed.add(it.id) }
    }
    return result.filter { !unread || it.hasUnread }.sortedBy {
        when {
            it.name.equals(query, ignoreCase = true) -> 0
            named(it) -> 1
            else -> 2
        }
    }
}

internal class OfflineDialogResults(
    val request: OfflineDialogQuery?, private val loadedIds: Set<Long> = emptySet()
) {
    var rows by mutableStateOf(emptyList<DialogRow>())
    var loading by mutableStateOf(request != null)
    var failed by mutableStateOf(false)
    var next by mutableStateOf<OfflineDialogCursor?>(null)
    var attempt by mutableIntStateOf(0)
    var openingDialogId by mutableStateOf<Long?>(null)
        private set
    var failedOpenRow by mutableStateOf<DialogRow?>(null)
        private set
    private var opening: Job? = null

    fun clearFailedOpen() {
        failedOpenRow = null
    }

    /** A new click wins. The scope belongs to the displayed search and active detail pane. */
    fun open(
        scope: CoroutineScope, search: OfflineDialogSearch, view: DialogListView, row: DialogRow,
        onError: (String) -> Unit, onOpen: (DialogRow) -> Unit
    ) {
        val query = request ?: return
        val loaded = row.id in loadedIds
        val tab = view.searchTab
        fun valid() = search.current() && view.selectedIds.isEmpty() && view.searchTab == tab && (loaded || row in rows) &&
            query.matches(search.account, view.query, view.unread)
        if (!valid()) return
        opening?.cancel()
        failedOpenRow = null
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val fresh = try {
                    if (loaded) search.recheckLoaded(query, row) else search.recheck(query, row)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (valid()) {
                        runCatching { FileLog.e(failure) }
                        failedOpenRow = row
                        onError("暂时无法核对本机会话，请重试。")
                    }
                    return@launch
                }
                currentCoroutineContext().ensureActive()
                if (!valid()) return@launch
                if (fresh == null || fresh.id != row.id) {
                    rows = rows.filterNot { it.id == row.id }
                    onError("会话已变更或无法访问，请重新搜索。")
                } else {
                    onOpen(fresh)
                }
            } finally {
                if (opening === job) {
                    opening = null
                    openingDialogId = null
                }
            }
        }
        opening = job
        openingDialogId = row.id
        job.start()
    }

    fun more() {
        if (!loading) {
            loading = true
            failed = false
            attempt++
        }
    }
}

/** Each change gets fresh state, including A → B → A. A late page can never replace the active list. */
@Composable
internal fun rememberOfflineDialogs(
    search: OfflineDialogSearch?, view: DialogListView, loadedIds: Set<Long>
): OfflineDialogResults {
    val text = view.query.trim()
    val request = if (search != null && text.isNotEmpty()) OfflineDialogQuery(search.account, text, view.unread) else null
    val result = remember(view, search, request, loadedIds) { OfflineDialogResults(request, loadedIds) }
    LaunchedEffect(result, result.attempt) {
        if (request == null || search == null) return@LaunchedEffect
        try {
            if (result.attempt == 0) delay(200)
            do {
                if (!search.current()) return@LaunchedEffect
                val page = search.find(request, result.next)
                currentCoroutineContext().ensureActive()
                if (!search.current() || !request.matches(search.account, view.query, view.unread)) return@LaunchedEffect
                check(page.next == null || page.next != result.next)
                if (page.rows.isNotEmpty()) result.rows = (result.rows + page.rows).distinctBy { it.id }
                result.next = page.next
                // A whole page may already be loaded. Keep going until there is a new hit.
            } while (page.next != null && page.rows.none { it.id !in loadedIds })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (search.current()) {
                FileLog.e(failure)
                result.failed = true
            }
        } finally {
            result.loading = false
        }
    }
    return result
}
