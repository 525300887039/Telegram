package org.telegram.ui.expressive

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.Calendar

internal val LocalChatSearchLoader = staticCompositionLocalOf<ChatSearchLoader> { ::nativeChatSearchPage }

/** The server is asked, and the list moves, once somebody has stopped typing for so long. */
internal const val SEARCH_PAUSE_MS = 350L

/** Leaving the screen cancels the RPC. A response delivered before recomposition must still own the request. */
@Composable
internal fun ChatSearchLoadEffect(state: ChatSearchState, onFound: (() -> Unit)? = null) {
    val request = state.pending ?: return
    val generation = state.generation
    val loader = LocalChatSearchLoader.current
    val found by rememberUpdatedState(onFound)
    LaunchedEffect(request) {
        val id = state.load(request, loader)
        if (!isActive || generation !== state.generation) return@LaunchedEffect
        if (id != null) found?.invoke()
        // A page can have nothing in it that is shown. Whoever waits for a message does not want to hear of that.
        else if (!request.pinnedOnly && state.pending == null && state.error == null && (state.goesOn || state.hits.isEmpty())) {
            val waiting = state.goesOn
            state.request(request.key, request.query)
            state.goesOn = waiting
        }
    }
}

/** All buttons keep the query that was actually displayed, even between an edit and recomposition. */
internal class ChatSearchActions(
    private val key: ChatKey,
    private val state: ChatSearchState,
    private val query: String,
    private val onChange: (String, ChatSearchFilters) -> Unit,
    private val hideKeyboard: () -> Unit
) {
    val generation = state.generation
    private var inputGeneration = generation
    private val pending = state.pending
    private val error = state.error
    private val current get() = generation === state.generation

    fun input(text: String) {
        if (inputGeneration !== state.generation) return
        onChange(text, state.filters)
        // One IME callback can deliver a whole pinyin sequence before the next frame.
        // Only that callback follows its own edits. The buttons still belong to the old query.
        inputGeneration = state.generation
    }

    fun filter(next: ChatSearchFilters) {
        if (current && next != state.filters) onChange(query, next)
    }

    fun perform(action: () -> Unit) {
        if (!current) return
        hideKeyboard() // Losing focus can commit another edit synchronously.
        if (current) action()
    }

    /** Asks the server, again after it did not answer. */
    fun load() = perform { if (pending == state.pending && error == state.error) state.request(key, query) }
}

/** What to look for in the open chat, in the bar that otherwise has its name. */
@Composable
internal fun ChatSearchField(key: ChatKey, state: ChatSearchState, words: () -> String, onChange: (String, ChatSearchFilters) -> Unit, onClose: () -> Unit) {
    DisposableEffect(key, state) { onDispose { state.reset() } }
    val hide = rememberKeyboardHider()
    TakeBar(onBack = { hide(); onClose() }) {
        val query = words()
        val focus = remember(key) { FocusRequester() }
        val actions = ChatSearchActions(key, state, query, onChange, hide)
        LaunchedEffect(key) { if (query.isEmpty()) focus.requestFocus() else hide() } // A tapped hashtag is complete.
        Row(verticalAlignment = Alignment.CenterVertically) {
            BareSearchField(query, actions::input, Modifier.weight(1f).padding(start = 6.dp).focusRequester(focus), ExChat.searchInChat)
            if (query.isNotEmpty()) BarButton(ExpressiveIcons.Close, ExDialogs.clearSearch) { actions.input("") }
        }
    }
}

@Composable
private fun rememberKeyboardHider(): () -> Unit {
    val keyboard = LocalSoftwareKeyboardController.current
    val manager = LocalFocusManager.current
    return remember(keyboard, manager) { { manager.clearFocus(); keyboard?.hide() } }
}

/**
 * What was found, in place of the composer: which of how many is shown and the way to the others, and what narrows it down.
 * With [onFound] the server is asked as well, as soon as nobody types any more.
 */
@Composable
internal fun ChatSearchRow(
    key: ChatKey,
    state: ChatSearchState,
    query: String,
    messages: List<CachedMessage>,
    found: FoundMessages,
    onChange: (String, ChatSearchFilters) -> Unit,
    onStep: (older: Boolean) -> Unit,
    onFound: (() -> Unit)?
) {
    val actions = ChatSearchActions(key, state, query, onChange, rememberKeyboardHider())
    val asking = query.isNotBlank() || state.filters.active
    if (onFound != null) {
        DisposableEffect(state) { onDispose { state.cancel() } }
        val unasked = asking && !state.started
        LaunchedEffect(state.generation, unasked) {
            if (!unasked) return@LaunchedEffect
            delay(SEARCH_PAUSE_MS)
            state.request(key, query)
        }
        ChatSearchLoadEffect(state, onFound)
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column {
            state.error?.let { error ->
                Row(Modifier.fillMaxWidth().padding(start = PAGE_EDGE, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(error, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = actions::load) { Text(Ex.retry) }
                }
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
                    androidx.compose.runtime.key(actions.generation) { ChatSearchFilterChips(key, state.filters, messages, state.hits, actions::filter) }
                }
                if (asking) {
                    if (state.pending != null) CircularProgressIndicator(
                        Modifier.padding(horizontal = 8.dp).size(18.dp).semantics { contentDescription = ExChat.searching }, strokeWidth = 2.dp
                    )
                    val label = searchCount(state, found, isSecretDialog(key.dialogId))
                    if (label != null) Text(label, Modifier.padding(horizontal = 6.dp), style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    val further = found.next(older = true) != null || state.leavesOut(null)
                    BarButton(ExpressiveIcons.ArrowUp, ExChat.olderResults, enabled = further && !state.goesOn) { actions.perform { onStep(true) } }
                    BarButton(ExpressiveIcons.ArrowDown, ExChat.newerResults, enabled = found.next(older = false) != null) { actions.perform { onStep(false) } }
                }
            }
        }
    }
}

/** "3 / 28", or only how many there are where nobody knows the place among them. Null while that is still to come. */
internal fun searchCount(state: ChatSearchState, found: FoundMessages, secret: Boolean): String? {
    val count = if (state.hasMore) maxOf(found.ids.size, state.total ?: 0) else found.ids.size
    val shown = found.ids.getOrNull(found.focused)
    return when {
        count > 0 && shown != null && !state.leavesOut(shown) -> "${found.focused + 1} / ${count}"
        count > 0 -> ExChat.messages(count)
        state.pending != null || state.error != null -> null
        secret -> ExChat.notFoundInLoadedMessages
        !state.hasMore -> ExChat.notFound
        else -> null
    }
}

/** Whose messages, and of which day. A tap on what is set takes it back. */
@Composable
private fun ChatSearchFilterChips(
    key: ChatKey,
    filters: ChatSearchFilters,
    messages: List<CachedMessage>,
    hits: List<CloudSearchHit>,
    onChange: (ChatSearchFilters) -> Unit
) {
    var calendar by remember(key) { mutableStateOf(false) }
    var senders by remember(key) { mutableStateOf(false) }
    @Composable
    fun chip(label: String, chosen: String?, onClear: () -> Unit, onPick: () -> Unit) = FilterChip(
        selected = chosen != null, onClick = if (chosen != null) onClear else onPick, shape = RoundedCornerShape(12.dp),
        label = { Text(chosen ?: label, Modifier.widthIn(max = 140.dp), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingIcon = if (chosen == null) null else ({ Icon(ExpressiveIcons.Close, contentDescription = ExChat.unlimited(label), modifier = Modifier.size(16.dp)) })
    )
    chip(ExChat.sender, filters.sender?.name, { onChange(filters.copy(sender = null)) }) { senders = true }
    chip(ExChat.date, filters.day?.let { formatChatDatePill(it.start) }, { onChange(filters.copy(day = null)) }) { calendar = true }
    if (calendar) {
        val context = LocalContext.current
        val change by rememberUpdatedState(onChange)
        DisposableEffect(key, context) {
            val date = Calendar.getInstance().apply { filters.day?.let { timeInMillis = it.start * 1000L } }
            val picker = android.app.DatePickerDialog(context, { _, y, m, d ->
                calendar = false
                change(filters.copy(day = chatSearchDay(y, m, d)))
            }, date.get(Calendar.YEAR), date.get(Calendar.MONTH), date.get(Calendar.DAY_OF_MONTH))
            picker.datePicker.minDate = scheduleEpochFromLocal(2013, 0, 1, 0, 0) * 1000L
            picker.datePicker.maxDate = System.currentTimeMillis()
            picker.setOnCancelListener { calendar = false }
            picker.show()
            onDispose { picker.dismiss() }
        }
    }
    if (senders) {
        val choices = remember(key, messages, hits) {
            val names = linkedMapOf(key.account.userId to ExChat.me)
            fun include(id: Long, label: String) {
                if (id != 0L && id !in names) names[id] = label.ifBlank { ExChat.sender2(id) }
            }
            hits.forEach { include(it.senderId, it.sender) }
            messages.forEach { include(it.searchSenderId(key), it.sender) }
            if (key.dialogId > 0L && !isSecretDialog(key.dialogId)) include(key.dialogId, ExChat.otherParty)
            names.map { ChatSearchSender(it.key, it.value) }
        }
        SenderPicker(choices, onPick = { senders = false; onChange(filters.copy(sender = it)) }, onClose = { senders = false })
    }
}

/** Everybody who wrote something that is known here. */
@Composable
private fun SenderPicker(choices: List<ChatSearchSender>, onPick: (ChatSearchSender) -> Unit, onClose: () -> Unit) {
    var term by remember { mutableStateOf("") }
    val matching = remember(choices, term) { choices.filter { it.name.contains(term.trim(), true) } }
    val twice = remember(choices) { choices.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys }
    PickWindow(ExChat.sender, onClose) {
        SearchField(term, { term = it }, Modifier.padding(horizontal = PAGE_EDGE))
        if (matching.isEmpty()) PageNote(ExChat.notFound)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), rememberFoundPosition(term), PaddingValues(horizontal = 6.dp, vertical = 6.dp)) {
            items(matching, key = { it.id }) { sender ->
                PeerRow(
                    sender.name, sender.id, if (sender.id < 0) PeerKind.Channel else PeerKind.User,
                    // Two people can have the same name.
                    about = if (sender.name in twice) ExChat.no(sender.id) else "", onClick = { onPick(sender) }
                )
            }
        }
    }
}
