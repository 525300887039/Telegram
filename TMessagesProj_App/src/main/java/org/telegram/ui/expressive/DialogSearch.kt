package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** How many of the chats in the list, and of the others, come first: the messages below them are to be in sight as well. */
internal class FirstFound(val chats: Int, val others: Int)
/** Only a tablet that stands upright has room for more, by its [height] in dp. */
internal fun firstFound(height: Int) = if (height < 900) FirstFound(3, 2) else FirstFound(4, 3)

/** The first [few], or [all] of them. One more is simply shown, instead of a line that offers it. */
internal fun <T> List<T>.firstOnes(few: Int, all: Boolean): List<T> = if (all || size <= few + 1) this else take(few)

/** How many characters are left before the words that were searched for. */
private const val BEFORE_FOUND = 12

/** What [text] says around what was searched for, and where the words are in it. */
internal class Snippet(val text: String, val marks: List<IntRange>)

internal fun snippetOf(text: String, query: String): Snippet {
    val words = (listOf(query.trim()) + query.trim().split(Regex("\\s+"))).filter { it.isNotEmpty() }.distinct()
    // The whole of it counts more than one of its words.
    val first = words.firstNotNullOfOrNull { word -> text.indexOf(word, ignoreCase = true).takeIf { it >= 0 } } ?: return Snippet(text, emptyList())
    var from = if (first <= BEFORE_FOUND + 1) 0 else first - BEFORE_FOUND
    if (from > 0 && text[from].isLowSurrogate()) from++
    val shown = if (from == 0) text else "…" + text.substring(from)
    val marks = ArrayList<IntRange>()
    for (word in words) {
        var at = shown.indexOf(word, ignoreCase = true)
        while (at >= 0) {
            val end = at + word.length - 1
            if (marks.none { at <= it.last && end >= it.first }) marks += at..end
            at = shown.indexOf(word, at + word.length, ignoreCase = true)
        }
    }
    return Snippet(shown, marks.sortedBy { it.first })
}

/** What the server finds for the search in a list. It is kept in the [view], for the way back from a chat that was opened out of it. */
@Stable
internal class CloudSearch(private val view: DialogListView, private val server: GlobalSearchProvider?, private val query: String) {
    val offered = server != null && cloudDialogQueryAllowed(query)
    var offline by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    /** Counts how often it was tried again. */
    var tries by mutableIntStateOf(0)
        private set
    private var lookingFor by mutableStateOf<GlobalSearchTab?>(null)

    val found: CloudSearchResults? get() = view.found?.takeIf { it.query == query }
    fun messages(tab: GlobalSearchTab): GlobalMessagesPage? = found?.messages?.get(tab)
    fun looks(tab: GlobalSearchTab) = lookingFor == tab
    /** Whether a tap still means what is on the screen. */
    fun isCurrent() = view.query.trim() == query

    fun retry() {
        error = null
        tries++
    }

    /** Looks for what is not there yet: who and what there is of that name, and the first messages of this kind. */
    suspend fun look(tab: GlobalSearchTab) {
        offline = false
        error = null
        if (server == null || !offered || messages(tab) != null) {
            if (found == null) view.found = null
            return
        }
        lookingFor = tab
        try {
            if (found == null) {
                view.found = null
                delay(350)
            }
            if (!server.isOnline()) {
                offline = true
                return
            }
            if (found == null) {
                val peers = server.searchPeers(query)
                currentCoroutineContext().ensureActive()
                if (!isCurrent()) return
                view.found = CloudSearchResults(query, peers)
            }
            keep(tab, server.searchMessages(query, tab, null))
        } catch (gone: CancellationException) {
            throw gone
        } catch (failure: Exception) {
            error = failureText(failure, ExDialogs.searchFailed)
        } finally {
            if (lookingFor == tab) lookingFor = null
        }
    }

    /** Goes on where the messages end. */
    suspend fun more(tab: GlobalSearchTab) {
        val page = messages(tab) ?: return
        val cursor = page.nextCursor ?: return
        try {
            val next = checkNotNull(server).searchMessages(query, tab, cursor)
            if (messages(tab) === page) keep(tab, next.copy(items = (page.items + next.items).distinctBy { it.dialogId to it.messageId }))
        } catch (gone: CancellationException) {
            throw gone
        } catch (failure: Exception) {
            error = failureText(failure, ExDialogs.searchFailed)
        }
    }

    private suspend fun keep(tab: GlobalSearchTab, page: GlobalMessagesPage) {
        currentCoroutineContext().ensureActive()
        if (isCurrent()) found?.let { view.found = it.copy(messages = it.messages + (tab to page)) }
    }
}

@Composable
internal fun rememberCloudSearch(view: DialogListView, server: GlobalSearchProvider?, query: String): CloudSearch {
    val search = remember(view, server, query) { CloudSearch(view, server, query) }
    LaunchedEffect(search, view.searchTab, search.tries) { search.look(view.searchTab) }
    return search
}

/** Heads what is of one kind. Where only the first few of them stand below, [all] says how many there are, and a tap shows them. */
@Composable
internal fun ListSection(title: String, all: String? = null, onAll: () -> Unit = {}) {
    val style = MaterialTheme.typography.labelMedium
    val color = MaterialTheme.colorScheme.primary
    if (all == null) Text(title, Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 4.dp), color, style = style)
    else Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(role = Role.Button, onClick = onAll).heightIn(min = 40.dp).padding(horizontal = 8.dp),
        Arrangement.SpaceBetween, Alignment.CenterVertically
    ) {
        Text(title, color = color, style = style)
        Text(all, color = color, style = style)
    }
}

/** Those of one kind who are not in the list. The first [few] of them come first, unless [all] are asked for. */
internal fun LazyListScope.foundPeers(
    title: String, found: List<GlobalSearchPeer>, few: Int, all: Boolean, onAll: () -> Unit, onOpen: (GlobalSearchPeer) -> Unit
) {
    if (found.isEmpty()) return
    val first = found.firstOnes(few, all)
    item("section:${title}") { ListSection(title, ExDialogs.all(found.size).takeIf { first.size < found.size }, onAll) }
    items(first, key = { "${title}:${it.dialogId}" }) { peer ->
        FoundRow(peer.name, "", Snippet(peer.subtitle, emptyList()), peer.dialogId, peer.kind, peer.avatarFile) { onOpen(peer) }
    }
}

/** What the server found, below the chats of the list. [others] are those that are not among them. */
internal fun LazyListScope.cloudResults(
    search: CloudSearch, view: DialogListView, query: String, others: List<GlobalSearchPeer>, few: Int,
    onPeer: (GlobalSearchPeer) -> Unit, onMessage: (GlobalSearchMessage) -> Unit
) {
    if (search.offline) {
        item("global-offline") {
            Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(ExDialogs.offlineSearchedLocalChatsOnly, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = search::retry) { Text(Ex.retry) }
            }
        }
        return
    }
    foundPeers(ExDialogs.publicChannelsOtherUsers, others, few, view.allOthersFor == query, { view.allOthersFor = query }) { if (search.isCurrent()) onPeer(it) }
    val tab = view.searchTab
    val page = search.messages(tab)
    item("section-cloud-messages") {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GlobalSearchTab.entries.forEach { kind ->
                FilterChip(selected = tab == kind, onClick = { view.searchTab = kind }, label = { Text(kind.label) }, shape = RoundedCornerShape(14.dp))
            }
        }
    }
    items(page?.items.orEmpty(), key = { "gmsg:${it.dialogId}:${it.messageId}" }) { hit ->
        val snippet = remember(hit.snippet, query) { snippetOf(hit.snippet, query) }
        FoundRow(hit.dialogName, hit.time, snippet, hit.dialogId, hit.kind, hit.avatarFile, lines = 2) { if (search.isCurrent()) onMessage(hit) }
    }
    val error = search.error
    when {
        error != null -> item("global-error") { PageNote(error, onRetry = search::retry) }
        page == null -> if (search.looks(tab)) item("global-loading") { PageLoading() }
        page.items.isEmpty() -> item("global-messages-empty") { PageNote(ExDialogs.noMatching(tab.label)) }
        page.nextCursor != null -> item("global-more") {
            LaunchedEffect(page) { search.more(tab) }
            PageLoading()
        }
    }
}
