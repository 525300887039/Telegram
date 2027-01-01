package org.telegram.ui.expressive

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.FileLog
import org.telegram.messenger.MessagesController

// Where a share or a forward can go. The chat list has only read its beginning into memory; everything below is about the rest.

private const val FOUND_CHATS = 60

/** Finds [query] anywhere in a text, and nothing but it: what LIKE takes for a wildcard is an ordinary letter. */
internal fun likePattern(query: String): String =
    "%" + query.trim().removePrefix("@").lowercase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

// Reuse the same name and username columns and literal LIKE semantics for the home list and send targets.
internal const val STORED_USER_DIALOGS = "FROM dialogs AS d INNER JOIN users AS u ON u.uid = d.did WHERE u.name LIKE ? ESCAPE '\\'"
internal const val STORED_CHAT_DIALOGS = "FROM dialogs AS d INNER JOIN chats AS c ON c.uid = -d.did WHERE c.name LIKE ? ESCAPE '\\'"

/** Chats whose name or username has [query] in it, the latest first, followed by such contacts without a chat. Storage queue only. */
internal fun storedChatsByName(database: SQLiteDatabase, query: String, limit: Int = FOUND_CHATS): List<Long> {
    val pattern = likePattern(query)
    if (pattern == "%%") return emptyList()
    val dates = LinkedHashMap<Long, Int>()
    fun collect(sql: String) {
        val cursor = database.queryFinalized(sql, pattern, limit)
        try { while (cursor.next()) dates.getOrPut(cursor.longValue(0)) { cursor.intValue(1) } } finally { cursor.dispose() }
    }
    collect("SELECT d.did, d.date ${STORED_USER_DIALOGS} ORDER BY d.date DESC LIMIT ?")
    collect("SELECT d.did, d.date ${STORED_CHAT_DIALOGS} ORDER BY d.date DESC LIMIT ?")
    collect("SELECT u.uid, 0 FROM contacts AS c INNER JOIN users AS u ON u.uid = c.uid WHERE u.name LIKE ? ESCAPE '\\' LIMIT ?")
    return dates.entries.sortedByDescending { it.value }.map { it.key }.take(limit)
}

/** Runs [find] on the database and has the chats that it names in memory afterwards. */
private suspend fun storedChats(account: DialogAccount, find: (SQLiteDatabase) -> List<Long>): List<Long> =
    readStorage(ChatKey(account, account.userId), emptyList()) { database ->
        find(database).also { ids -> loadStoredPeers(account.slot, ids.filter { it > 0 }, ids.filter { it < 0 }.map { -it }) }
    }

internal suspend fun findStoredChats(account: DialogAccount, query: String): List<Long> = storedChats(account) { storedChatsByName(it, query) }

/** A chat that is asked for by its id, whether or not the chat list has got to it. */
internal suspend fun loadStoredChat(account: DialogAccount, dialogId: Long) { storedChats(account) { listOf(dialogId) } }

/** What [find] has for [query], a moment after the last letter was typed. */
@Composable
internal fun <T> rememberFound(owner: Any, query: String, find: suspend (String) -> List<T>): List<T> {
    val wanted = query.trim()
    val found by produceState(emptyList<T>(), owner, wanted) {
        if (wanted.isEmpty()) { value = emptyList(); return@produceState }
        delay(200)
        value = try { find(wanted) } catch (cancelled: CancellationException) { throw cancelled } catch (failure: Exception) { FileLog.e(failure); emptyList() }
    }
    return found
}

/** Reads the next chats of the chat list, and waits for them. False when that was all, or when they do not come. */
internal suspend fun loadMoreChats(account: DialogAccount): Boolean {
    if (!account.isCurrent()) return false
    val controller = MessagesController.getInstance(account.slot)
    if (controller.isDialogsEndReached(0)) return false
    val before = controller.getDialogs(0).size
    if (!controller.isLoadingDialogs(0)) controller.loadDialogs(0, -1, 100, true)
    withTimeoutOrNull(20_000) { while (controller.isLoadingDialogs(0)) delay(100) }
    return account.isCurrent() && controller.getDialogs(0).size > before
}

/** Asks for [more] for as long as the end of the list is in view, or nearly, and until there is nothing left. */
@Composable
internal fun LoadAtEnd(state: LazyListState, enabled: Boolean, more: suspend () -> Boolean) {
    val near by remember(state) {
        derivedStateOf { state.layoutInfo.visibleItemsInfo.lastOrNull()?.let { it.index >= state.layoutInfo.totalItemsCount - 5 } == true }
    }
    val latestMore by rememberUpdatedState(more)
    LaunchedEffect(state, near, enabled) {
        if (near && enabled) while (latestMore()) delay(300) // What came has to show first, then the end may be out of view.
    }
}
