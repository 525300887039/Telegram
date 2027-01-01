package org.telegram.ui.expressive

import android.content.Context
import android.os.Build
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch

/** What a page is doing, one thing at a time, and what came of the last one. */
@Stable
internal class PageTask(private val scope: CoroutineScope) {
    var busy by mutableStateOf(false)
        private set
    var note by mutableStateOf<String?>(null)
        private set
    var failed by mutableStateOf(false)
        private set

    fun say(text: String?, failed: Boolean = false) {
        note = text
        this.failed = failed
    }

    /** Does [work], which returns what there is to say about it if that is not plain to see. [failure] says what did not work. */
    fun run(failure: String, work: suspend () -> String?) {
        if (busy) return
        busy = true
        say(null)
        scope.launch {
            try { say(work()) }
            catch (e: Exception) { say(failureText(e, failure), failed = true) }
            finally { busy = false }
        }
    }

    fun copy(context: Context, text: String) = run(ExCommon.couldnTCopy) {
        copyTextToClipboard(context, text)
        // From this version on the system says so itself.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) ExCommon.copied else null
    }
}

/** What to say about [error] after [failure], which names what did not work: the server's reasons are put into words, those of this app are words already. */
internal fun failureText(error: Throwable, failure: String): String = when (error) {
    is TimeoutCancellationException -> ExCommon.serverDidnTRespondPleaseTry(failure)
    is CancellationException -> throw error
    is ExpressiveRpcException -> formatExpressiveRpcError(error, failure)
    else -> ownWords(error) ?: ExCommon.pleaseTryAgain(failure, error.javaClass.simpleName)
}

/** What [error] says, if this app said it. What the system says is in English, often with a path in it, and for those who wrote it. */
internal fun ownWords(error: Throwable): String? =
    error.message?.takeIf { it.endsWith('。') || (it.firstOrNull(Char::isLetter) ?: 'a') in '一'..'龥' }

/** What a page shows once it is here, or why it is not. */
@Stable
internal class PageData<T : Any> {
    var value by mutableStateOf<T?>(null)
    var error by mutableStateOf<String?>(null)
    var attempt by mutableIntStateOf(0)

    /** Asks for it once more. It is not shown until then, as it has changed. */
    fun again() {
        value = null
        attempt++
    }
}

/** Loads what a page shows, and again with every further attempt. What was there stays until then. */
@Composable
internal fun <T : Any> rememberPageData(key: Any?, load: suspend () -> T): PageData<T> {
    val data = remember(key) { PageData<T>() }
    val latest by rememberUpdatedState(load)
    LaunchedEffect(data, data.attempt) {
        data.error = null
        try { data.value = latest() } catch (e: Exception) { data.error = failureText(e, ExCommon.couldnTLoad) }
    }
    return data
}

@Composable
internal fun <T : Any> PageContent(data: PageData<T>, content: @Composable (T) -> Unit) {
    val value = data.value
    val error = data.error
    if (value != null) content(value)
    else if (error != null) PageNote(error) { data.attempt++ }
    else PageLoading()
}

@Composable
internal fun rememberPageTask(): PageTask {
    val scope = rememberCoroutineScope()
    return remember { PageTask(scope) }
}

@Composable
internal fun PageTaskNote(task: PageTask) {
    task.note?.let { ChatNote(it, task.failed) { task.say(null) } }
}

/** A list that is loaded a page at a time. */
@Stable
internal class RowList<T : Any>(private val key: (T) -> Any) {
    /** Null before the first answer. */
    var rows by mutableStateOf<List<T>?>(null)
    /** Whether others may follow. */
    var more by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var attempt by mutableIntStateOf(0)
    private var found: Any? = null

    fun again() {
        rows = null
        attempt++
    }

    /** Whether the rows are those for [wanted]. */
    fun has(wanted: Any): Boolean = rows != null && found == wanted

    /** Asks for the first rows for [wanted], or for those that follow the rows that are there. */
    suspend fun load(wanted: Any, page: suspend (List<T>) -> List<T>) {
        error = null
        fun known() = if (has(wanted)) rows.orEmpty() else emptyList()
        try {
            val next = page(known())
            // One of the rows can have been taken away meanwhile.
            val now = known()
            val all = (now + next).distinctBy(key)
            // Rows can be left out of a page, so it is not its length that tells whether it was the last one.
            more = all.size > now.size
            rows = all
            found = wanted
        } catch (e: Exception) {
            error = failureText(e, ExCommon.couldnTLoad)
            if (found != wanted) rows = null
        }
    }
}

/** Fills [list] with what is [wanted], and goes on when its end comes near. [page] gets the rows that are there already. */
@Composable
internal fun <T : Any> RowListEffect(list: RowList<T>, position: LazyListState, wanted: Any, page: suspend (List<T>) -> List<T>) {
    val latest by rememberUpdatedState(page)
    LaunchedEffect(list, wanted, list.attempt) {
        if (!list.has(wanted)) {
            list.load(wanted) { latest(it) }
            position.requestScrollToItem(0)
        }
        snapshotFlow {
            val size = list.rows?.size ?: 0
            val layout = position.layoutInfo
            // What has just come is on the page with the next frame.
            val nearEnd = layout.totalItemsCount > size && (layout.visibleItemsInfo.lastOrNull()?.index ?: 0) >= layout.totalItemsCount - 10
            if (list.more && nearEnd) size else -1
        }.collect { size -> if (size >= 0) list.load(wanted) { latest(it) } }
    }
}

/** What stands below the rows of [list]: that others are on their way, why they are not, or that there are [none]. */
internal fun LazyListScope.rowListEnd(list: RowList<*>, none: String) {
    val error = list.error
    when {
        error != null -> item("failed") { PageNote(error) { list.attempt++ } }
        list.rows == null || list.more -> item("loading") { PageLoading() }
        list.rows?.isEmpty() == true -> item("empty") { PageNote(none) }
    }
}
