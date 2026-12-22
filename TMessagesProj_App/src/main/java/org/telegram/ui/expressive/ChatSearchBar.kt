package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.isActive
import java.util.Calendar

internal val LocalChatSearchLoader = staticCompositionLocalOf<ChatSearchLoader> { ::nativeChatSearchPage }

/** Leaving the screen cancels the RPC. A response delivered before recomposition must still own the request. */
@Composable
internal fun ChatSearchLoadEffect(state: ChatSearchState, onJump: ((Int) -> Unit)? = null) {
    val request = state.pending ?: return
    val generation = state.generation
    val loader = LocalChatSearchLoader.current
    val jump by rememberUpdatedState(onJump)
    LaunchedEffect(request) {
        val id = state.load(request, loader)
        if (id != null && isActive && generation === state.generation) jump?.invoke(id)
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
    private val sameRequest get() = pending === state.pending && error == state.error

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

    fun stepLocal(older: Boolean, onStep: (Boolean) -> Unit) = perform {
        state.cancel()
        onStep(older)
    }

    fun load(onCancelJump: () -> Unit) = perform {
        if (sameRequest && pending == null && state.hasMore) {
            onCancelJump()
            if (current) state.request(key, query)
        }
    }

    fun stepCloud(older: Boolean, jump: (Int) -> Unit) = perform {
        if (sameRequest) state.step(older)?.let(jump)
    }

    fun cancel() {
        if (current && sameRequest) state.cancel()
    }
}

@Composable
internal fun ChatSearchBar(
    key: ChatKey,
    state: ChatSearchState,
    query: String,
    messages: List<CachedMessage>,
    matches: Int,
    focused: Int,
    onChange: (String, ChatSearchFilters) -> Unit,
    onClose: () -> Unit,
    onStep: (Boolean) -> Unit,
    onCancelJump: () -> Unit,
    onCloudJump: ((Int) -> Unit)?
) {
    val focus = remember(key) { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val manager = LocalFocusManager.current
    var filtering by remember(key) { mutableStateOf(false) }
    val filters = state.filters
    fun hideKeyboard() { manager.clearFocus(); keyboard?.hide() }
    val actions = ChatSearchActions(key, state, query, onChange, ::hideKeyboard)
    val currentCloudJump by rememberUpdatedState(onCloudJump)
    LaunchedEffect(key) {
        if (query.isEmpty()) focus.requestFocus() else hideKeyboard() // A tapped hashtag is complete.
    }
    DisposableEffect(key, state) { onDispose { state.reset() } }
    if (onCloudJump != null) {
        DisposableEffect(state) { onDispose { state.cancel() } }
        ChatSearchLoadEffect(state, onCloudJump)
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = actions::input,
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                singleLine = true,
                shape = RoundedCornerShape(24.dp),
                leadingIcon = {
                    TextButton(onClick = { actions.perform { filtering = !filtering } }) {
                        Text(if (filters.active) "已筛选" else "筛选")
                    }
                },
                trailingIcon = {
                    IconButton(onClick = { actions.perform(onClose) }) {
                        Icon(ExpressiveIcons.Close, contentDescription = "关闭搜索", modifier = Modifier.size(18.dp))
                    }
                },
                placeholder = { Text("搜索本会话", maxLines = 1, overflow = TextOverflow.Ellipsis) }
            )
            if (filtering) {
                androidx.compose.runtime.key(actions.generation) {
                    ChatSearchFilterRow(key, filters, messages, state.hits, actions::filter)
                }
            }
            if (query.isNotBlank() || filters.active) {
                val canStep = matches > if (focused < 0) 0 else 1
                val cloud = onCloudJump != null && !isSecretDialog(key.dialogId)
                // Until somebody asks the server, its button is all there is to that.
                val unasked = state.pending == null && state.error == null && !state.started && state.hits.isEmpty()
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when {
                            matches == 0 -> "无匹配消息"
                            focused < 0 -> "命中 $matches 条"
                            else -> "命中 ${focused + 1} / $matches"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(8.dp))
                    TextButton(enabled = canStep, onClick = { actions.stepLocal(true, onStep) }) { Text("更早一条") }
                    TextButton(enabled = canStep, onClick = { actions.stepLocal(false, onStep) }) { Text("较新一条") }
                    if (cloud && unasked) TextButton(enabled = state.hasMore, onClick = { if (currentCloudJump != null) actions.load(onCancelJump) }) { Text("云端搜索") }
                }
                if (isSecretDialog(key.dialogId)) {
                    Text("私密聊天仅搜索已加载的本机消息", style = MaterialTheme.typography.labelMedium)
                } else if (cloud && !unasked) {
                    ChatCloudMatches(
                        state,
                        onLoad = { if (currentCloudJump != null) actions.load(onCancelJump) },
                        onStep = { older -> currentCloudJump?.let { actions.stepCloud(older, it) } },
                        onCancel = actions::cancel
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatCloudMatches(
    state: ChatSearchState,
    onLoad: () -> Unit,
    onStep: (Boolean) -> Unit,
    onCancel: () -> Unit
) {
    val current = state.hits.getOrNull(state.cursor)
    val busy = state.pending != null
    val error = state.error
    val status = when {
        busy -> "正在搜索云端历史…"
        error != null -> error
        current != null -> {
            val title = listOf(current.sender, formatDialogTime(current.date), current.preview).filter { it.isNotBlank() }
            "云端 ${state.cursor + 1} / ${state.hits.size} · ${title.joinToString(" · ")}"
        }
        !state.hasMore -> "云端无匹配"
        else -> "本页没有可显示的消息"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            status, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
            color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (error == null) 2 else 3, overflow = TextOverflow.Ellipsis
        )
        when {
            busy -> TextButton(onClick = onCancel) { Text(Ex.cancel) }
            error != null -> {
                TextButton(onClick = onLoad) { Text("重试") }
                if (current != null) TextButton(onClick = onCancel) { Text("返回结果") }
            }
            current == null -> if (state.hasMore) TextButton(onClick = onLoad) { Text("加载更多") }
            else -> Row(Modifier.widthIn(max = 210.dp).horizontalScroll(rememberScrollState())) {
                TextButton(
                    enabled = state.cursor < state.hits.lastIndex || state.hasMore,
                    onClick = { if (state.cursor == state.hits.lastIndex) onLoad() else onStep(true) }
                ) { Text("上一条") }
                TextButton(enabled = state.cursor > 0, onClick = { onStep(false) }) { Text("下一条") }
                if (state.hasMore) TextButton(onClick = onLoad) { Text("加载更多") }
            }
        }
    }
}

@Composable
private fun ChatSearchFilterRow(
    key: ChatKey,
    filters: ChatSearchFilters,
    messages: List<CachedMessage>,
    hits: List<CloudSearchHit>,
    onChange: (ChatSearchFilters) -> Unit
) {
    var calendar by remember(key) { mutableStateOf(false) }
    var senders by remember(key) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        TextButton(onClick = { calendar = true }) { Text(filters.day?.let { formatChatDatePill(it.start) } ?: "选择日期") }
        TextButton(onClick = { senders = true }) { Text(filters.sender?.let { "发送人 · ${it.name}" } ?: "发送人") }
        if (filters.day != null && filters.sender != null) {
            TextButton(onClick = { onChange(filters.copy(day = null)) }) { Text("不限日期") }
        }
        if (filters.active) TextButton(onClick = { onChange(ChatSearchFilters()) }) { Text("清除筛选") }
    }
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
        val choices = remember(key, messages, hits, filters.sender) {
            val names = linkedMapOf(key.account.userId to "我")
            fun include(id: Long, label: String) {
                if (id != 0L && id !in names) names[id] = label.ifBlank { "发送人 $id" }
            }
            filters.sender?.let { include(it.id, it.name) }
            hits.forEach { include(it.senderId, it.sender) }
            messages.forEach { include(it.searchSenderId(key), it.sender) }
            if (key.dialogId > 0L && !isSecretDialog(key.dialogId)) include(key.dialogId, "对方")
            names.map { ChatSearchSender(it.key, it.value) }
        }
        var term by remember(key) { mutableStateOf("") }
        val matching = remember(choices, term) {
            choices.filter { it.name.contains(term.trim(), true) || it.id.toString().contains(term.trim()) }
        }
        AlertDialog(
            onDismissRequest = { senders = false },
            title = { Text("选择发送人") },
            text = {
                Column(Modifier.heightIn(max = 400.dp)) {
                    OutlinedTextField(term, { term = it }, singleLine = true, placeholder = { Text("查找已加载的发送人") })
                    if (matching.isEmpty()) Text("没有匹配的发送人。", Modifier.padding(vertical = 8.dp))
                    LazyColumn {
                        items(matching, key = { it.id }) { sender ->
                            Text("${sender.name} · ${sender.id}", Modifier.fillMaxWidth().clickable {
                                senders = false
                                onChange(filters.copy(sender = sender))
                            }.padding(vertical = 14.dp))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { senders = false; onChange(filters.copy(sender = null)) }) { Text("所有发送人") } },
            dismissButton = { TextButton(onClick = { senders = false }) { Text(Ex.cancel) } }
        )
    }
}
