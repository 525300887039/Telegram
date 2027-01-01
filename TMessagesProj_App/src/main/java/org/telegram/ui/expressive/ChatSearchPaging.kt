package org.telegram.ui.expressive

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.TimeZone

internal data class ChatSearchSender(val id: Long, val name: String)
internal data class ChatSearchDay(val start: Int, val endExclusive: Int)

/** Two local midnights. Days with a clock change need not last 24 hours. */
internal fun chatSearchDay(year: Int, month0: Int, day: Int, zone: TimeZone = TimeZone.getDefault()) = ChatSearchDay(
    scheduleEpochFromLocal(year, month0, day, 0, 0, zone),
    scheduleEpochFromLocal(year, month0, day + 1, 0, 0, zone)
)

internal data class ChatSearchFilters(val day: ChatSearchDay? = null, val sender: ChatSearchSender? = null) {
    val active get() = day != null || sender != null

    fun accepts(date: Int, senderId: Long): Boolean =
        (day == null || date in day.start until day.endExclusive) && (sender == null || sender.id == senderId)
}

/** Private messages and unsigned channel posts may omit from_id. An explicit send-as identity wins. */
internal fun searchSenderId(key: ChatKey, from: Long, mine: Boolean, post: Boolean): Long = when {
    from != 0L -> from
    post -> key.dialogId
    mine -> key.account.userId
    key.dialogId > 0L && !isSecretDialog(key.dialogId) -> key.dialogId
    else -> 0L
}

internal fun CachedMessage.searchSenderId(key: ChatKey): Long = searchSenderId(key, senderId, mine, source?.post == true)

/** The loaded rows that say [query] or have it in the name of their file, as the server would find them. */
internal fun localChatMatches(key: ChatKey, rows: List<ChatDisplayItem>, query: String, filters: ChatSearchFilters): List<Int> {
    val needle = query.trim()
    if (needle.isEmpty() && !filters.active) return emptyList()
    fun matches(message: CachedMessage): Boolean {
        if (filters.active && !filters.accepts(message.date, message.searchSenderId(key))) return false
        return needle.isEmpty() || message.text.contains(needle, ignoreCase = true) || message.media?.title?.contains(needle, ignoreCase = true) == true
    }
    return rows.mapIndexedNotNull { index, row ->
        if (row.messages.any(::matches)) index else null
    }
}

/** What a search found, newest first. [focused] is the place of the message that it shows, or -1 if [shown] is none of them. */
internal class FoundMessages(val ids: List<Int>, val focused: Int, private val shown: Int, private val secret: Boolean) {
    /** Where a step leads to, or null if there is nothing that way. If the reader went elsewhere meanwhile, it starts from there. */
    fun next(older: Boolean): Int? = when {
        focused >= 0 -> ids.getOrNull(if (older) focused + 1 else focused - 1)
        shown == 0 -> ids.firstOrNull()
        older -> ids.firstOrNull { isNewerMessage(shown, it, secret) }
        else -> ids.lastOrNull { isNewerMessage(it, shown, secret) }
    }
}

/** What the server has told of so far, along with what the loaded [rows] have. */
internal fun findMessages(key: ChatKey, rows: List<ChatDisplayItem>, query: String, state: ChatSearchState, shown: Int): FoundMessages {
    val secret = isSecretDialog(key.dialogId)
    val known = state.hits.mapTo(HashSet()) { it.id }
    // An album is one row, and the server names the one of its pictures that has the words.
    val here = localChatMatches(key, rows, query, state.filters).map { rows[it] }.filter { row -> row.allIds.none { it in known } }.map { it.lead.id }
    val ids = (known + here.filter { secret || it > 0 }).sortedWith { a, b -> if (a == b) 0 else if (isNewerMessage(a, b, secret)) -1 else 1 }
    val row = rows.firstOrNull { it.containsMessage(shown) }
    return FoundMessages(ids, ids.indexOfFirst { it == shown || row?.containsMessage(it) == true }, shown, secret)
}

/** Request identity, including across closing and reopening the very same query, also keys the loading effect. */
internal class ChatSearchRequest(
    val key: ChatKey,
    val query: String,
    val filters: ChatSearchFilters = ChatSearchFilters(),
    val pinnedOnly: Boolean = false,
    val offsetId: Int = 0,
    val limit: Int = if (pinnedOnly) 100 else 50
)

/** Keep the unfiltered server ids for the offset even when some messages cannot be displayed. */
internal data class ChatSearchPage(
    val hits: List<CloudSearchHit>,
    val rawIds: List<Int> = hits.map { it.id },
    val total: Int? = null
)

internal typealias ChatSearchLoader = suspend (ChatSearchRequest) -> ChatSearchPage

/** One instance per search bar or pinned dialog. Only a user action asks for a further page. */
internal class ChatSearchState {
    // Reset synchronously invalidates callbacks even when the next search has identical text and filters.
    var generation by mutableStateOf(Any())
        private set
    var filters by mutableStateOf(ChatSearchFilters())
        private set
    var hits by mutableStateOf<List<CloudSearchHit>>(emptyList())
        private set
    var cursor by mutableIntStateOf(0)
        private set
    var pending by mutableStateOf<ChatSearchRequest?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var offset by mutableStateOf<Int?>(0)
    private var received = 0
    /** How many there are in all, as far as the server says the same with every page. */
    var total by mutableStateOf<Int?>(null)
        private set
    /** Whether the reader wants to be taken to an older message as soon as the server has told of more. */
    var goesOn = false
    val hasMore get() = offset != null
    val started get() = offset != 0 || pending != null || error != null

    /** Whether only the server knows what comes next: it has told of messages down to a newer one than [id]. */
    fun leavesOut(id: Int?): Boolean = offset.let { it != null && it > 0 && (id == null || id < it) }

    fun cancel() { pending = null; error = null; goesOn = false }

    fun reset(next: ChatSearchFilters = ChatSearchFilters()) {
        generation = Any()
        cancel()
        hits = emptyList()
        cursor = 0
        offset = 0
        received = 0
        total = null
        filters = next
    }

    fun request(key: ChatKey, query: String, pinnedOnly: Boolean = false) {
        val from = offset ?: return
        if (pending != null || isSecretDialog(key.dialogId)) return
        if (!pinnedOnly && query.isBlank() && !filters.active) return
        error = null
        pending = ChatSearchRequest(key, query.trim(), filters, pinnedOnly, from)
    }

    /** Returns the first new search hit, never an automatic chat jump for a pinned list. */
    suspend fun load(request: ChatSearchRequest, loader: ChatSearchLoader): Int? {
        if (pending !== request) return null
        try {
            val page = loader(request)
            currentCoroutineContext().ensureActive()
            if (pending !== request) return null
            fun older(id: Int) = id > 0 && (request.offsetId == 0 || id < request.offsetId)
            val seen = hits.mapTo(HashSet()) { it.id }
            val fresh = page.hits.filter { older(it.id) && filters.accepts(it.date, it.senderId) && seen.add(it.id) }
            val first = hits.size
            hits = hits + fresh
            // Only ids below the previous boundary can extend the page, even when the server repeats a row.
            val raw = page.rawIds.filter(::older).distinct()
            received += raw.size
            // A deletion above the offset still counts in received. Only a consistent exact count
            // across every page can close a full page early. Otherwise probe using the raw boundary.
            if (request.offsetId == 0) total = page.total
            else if (total != page.total) total = null
            val more = (page.total ?: 0) > received ||
                (page.rawIds.size >= request.limit && total != received)
            offset = raw.minOrNull()?.takeIf { it > 1 && more }
            if (fresh.isEmpty()) return null
            cursor = first
            return if (request.pinnedOnly) null else fresh.first().id
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (pending === request) {
                val label = if (request.pinnedOnly) ExChat.failedToLoadPinnedMessages else ExDialogs.searchFailed
                error = when ((failure as? ExpressiveRpcException)?.rpcText) {
                    "CHAT_ADMIN_REQUIRED", "CHANNEL_PRIVATE", "CHAT_FORBIDDEN", "USER_BANNED_IN_CHANNEL" -> ExChat.thisAccountDoesnTHavePermission
                    "FROM_PEER_INVALID", "USER_ID_INVALID" -> ExChat.senderInfoIsUnavailablePleaseSelect
                    else -> failureText(failure, label)
                }
            }
            return null
        } finally {
            if (pending === request) pending = null
        }
    }
}
