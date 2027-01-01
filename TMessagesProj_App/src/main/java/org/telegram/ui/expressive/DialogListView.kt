package org.telegram.ui.expressive

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable

/** What the cloud found for a search. */
internal data class CloudSearchResults(
    val query: String,
    val peers: List<GlobalSearchPeer> = emptyList(),
    /** Of each kind that was looked at. */
    val messages: Map<GlobalSearchTab, GlobalMessagesPage> = emptyMap()
)

/** What the user set the chat list of one account to. It outlives the list, which makes way for a chat on a phone. */
@Stable
internal class DialogListView(
    folderId: Int = 0,
    query: String = "",
    unread: Boolean = false,
    searchTab: GlobalSearchTab = GlobalSearchTab.Messages
) {
    var folderId by mutableIntStateOf(folderId)
    var query by mutableStateOf(query)
    /** The bar above the list is there to type in. */
    var searching by mutableStateOf(query.isNotEmpty())
    var unread by mutableStateOf(unread)
    /** Whether the filter strip above the list is expanded. */
    var filtersOpen by mutableStateOf(false)
    var searchTab by mutableStateOf(searchTab)
    var selectedIds by mutableStateOf<Set<Long>>(emptySet())

    /** Kept in memory only, for the way back from a chat that was opened out of these results. */
    var found by mutableStateOf<CloudSearchResults?>(null)
    /** The search whose chats, contacts or others are all shown instead of the first few. */
    var allChatsFor by mutableStateOf<String?>(null)
    var allContactsFor by mutableStateOf<String?>(null)
    var allOthersFor by mutableStateOf<String?>(null)

    fun cancelSelection(): Boolean {
        if (selectedIds.isEmpty()) return false
        selectedIds = emptySet()
        return true
    }

    /** Counts how often the search was asked for: while it is open, whoever asks again wants to type. */
    var asked by mutableIntStateOf(0)
        private set

    fun search() {
        selectedIds = emptySet()
        filtersOpen = false
        searching = true
        asked++
    }

    fun stopSearch() {
        searching = false
        query = ""
    }

    /** Undoes what the list was narrowed down to: a search, then the filter, then the folder, then an open filter strip. False if nothing is left to undo. */
    fun stepBack(): Boolean {
        when {
            searching -> stopSearch()
            unread -> unread = false
            folderId != 0 -> folderId = 0
            filtersOpen -> filtersOpen = false
            else -> return false
        }
        return true
    }
}

private fun DialogListView.saved(): List<Any> = listOf(folderId, query, unread, searchTab.ordinal)

private fun dialogListViewOf(saved: List<Any>) =
    DialogListView(saved[0] as Int, saved[1] as String, saved[2] as Boolean, GlobalSearchTab.entries[saved[3] as Int])

internal val dialogListViewSaver = listSaver<DialogListView, Any>(save = { it.saved() }, restore = { dialogListViewOf(it) })

private val dialogListViewsSaver = listSaver<MutableMap<String, DialogListView>, Any>(
    save = { views -> views.flatMap { (account, view) -> listOf<Any>(account) + view.saved() } },
    restore = { saved -> saved.chunked(5).associateTo(HashMap()) { it[0] as String to dialogListViewOf(it.drop(1)) } }
)

/** The same for every account, by its key. */
@Composable
internal fun rememberDialogListViews(): MutableMap<String, DialogListView> = rememberSaveable(saver = dialogListViewsSaver) { HashMap() }
