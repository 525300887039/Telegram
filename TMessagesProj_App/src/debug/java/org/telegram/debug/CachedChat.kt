package org.telegram.debug

import android.content.SharedPreferences
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.telegram.messenger.*
import java.text.DateFormat
import java.util.Date

internal data class ChatSelection(val account: DialogAccount, val dialogId: Long, val name: String)
internal data class ChatKey(val account: DialogAccount, val dialogId: Long, val topicId: Long = 0) {
    val storageKey: String get() = "${account.key}:$dialogId:$topicId"
}
internal data class CachedTopic(val id: Long, val title: String)
internal data class LocalChatDraft(val text: String = "", val replyId: Int = 0, val anchor: Int = 0, val offset: Int = 0, val submission: String = "", val attachment: DraftAttachment? = null)

/** Editing remains local; submission is a separate explicit action, persisted before handoff. */
internal class ChatDraftStore(private val prefs: SharedPreferences, private val attachments: java.io.File? = null) {
    var writeFailed by mutableStateOf(false)
        private set
    fun flush(): Boolean {
        writeFailed = !prefs.edit().commit()
        return !writeFailed
    }
    fun read(key: ChatKey): LocalChatDraft {
        val raw = prefs.getString(key.storageKey, null) ?: return LocalChatDraft()
        val json = JSONObject(raw) // Do not silently discard an unreadable draft.
        return LocalChatDraft(json.optString("text"), json.optInt("reply"), json.optInt("anchor"), json.optInt("offset").coerceAtLeast(0), json.optString("submission"), json.optJSONObject("attachment")?.let(DraftAttachment::fromJson))
    }
    fun write(key: ChatKey, draft: LocalChatDraft) {
        prefs.edit().putString(key.storageKey, JSONObject().put("text", draft.text).put("reply", draft.replyId)
            .put("anchor", draft.anchor).put("offset", draft.offset).put("submission", draft.submission).put("attachment", draft.attachment?.json()).toString()).apply()
    }
    fun nextDraft(key: ChatKey): LocalChatDraft {
        val previous = read(key)
        check(previous.submission.isNotEmpty())
        // Retain every submitted copy until this login identity is removed, including uncertain handoffs.
        prefs.edit().putString("${key.storageKey}:sent:${previous.submission}", prefs.getString(key.storageKey, null)).apply()
        check(flush()) { "提交副本保存失败，原草稿保留。" }
        return previous.copy(text = "", replyId = 0, submission = "", attachment = null).also { write(key, it); check(flush()) { "新草稿保存失败，请重试。" } }
    }
    fun submittedCopies(key: ChatKey): List<String> = prefs.all.filterKeys { it.startsWith("${key.storageKey}:sent:") }
        .values.map { JSONObject(it as String).let { json -> json.optString("text") + (json.optJSONObject("attachment")?.let { "\n附件：${it.optString("name")}" } ?: "") } }
    fun retainAccounts(accounts: List<DialogAccount>) {
        val prefixes = accounts.map { "${it.key}:" }
        val stale = prefs.all.keys.filter { key -> prefixes.none { key.startsWith(it) } }
        if (stale.isNotEmpty()) prefs.edit().also { editor -> stale.forEach { editor.remove(it) } }.apply()
        attachments?.listFiles()?.filter { directory -> prefixes.none { directory.name.startsWith(it) } }?.forEach { it.deleteRecursively() }
    }
}

@Composable internal fun ColumnScope.CachedChat(selection: ChatSelection, store: ChatDraftStore, onAccountGone: () -> Unit) {
    val account = selection.account
    var generation by remember { mutableIntStateOf(0) }
    var topicId by rememberSaveable(selection) { mutableLongStateOf(0) }
    DisposableEffect(account) {
        val center = NotificationCenter.getInstance(account.slot)
        val events = intArrayOf(NotificationCenter.dialogsNeedReload, NotificationCenter.didReceiveNewMessages,
            NotificationCenter.replaceMessagesObjects, NotificationCenter.messagesDeleted, NotificationCenter.appDidLogout,
            NotificationCenter.topicsDidLoaded, NotificationCenter.updateInterfaces, NotificationCenter.updateMessageMedia,
            NotificationCenter.fileLoaded, NotificationCenter.fileLoadFailed, NotificationCenter.messageReceivedByServer,
            NotificationCenter.messageSendError, NotificationCenter.chatInfoDidLoad, NotificationCenter.userInfoDidLoad,
            NotificationCenter.blockedUsersDidLoad, NotificationCenter.channelRightsUpdated)
        val observer = NotificationCenter.NotificationCenterDelegate { _, _, _ -> generation++ }
        events.forEach { center.addObserver(observer, it) }
        onDispose { events.forEach { center.removeObserver(observer, it) } }
    }
    val active = remember(generation, account) { account.isCurrent() }
    if (!active) { LaunchedEffect(Unit) { onAccountGone() }; return }
    val topics = remember(generation, selection) {
        MessagesController.getInstance(account.slot).topicsController.getTopics(-selection.dialogId).orEmpty()
            .map { CachedTopic(it.id.toLong(), it.title.orEmpty()) }
    }
    if (topicId != 0L && topics.none { it.id == topicId }) {
        LaunchedEffect(topics) { topicId = 0 }
        return
    }
    TopicSelector(topics, topicId) { topicId = it }
    val target = ChatKey(account, selection.dialogId, topicId)
    key(target) {
        val history = remember(target) { CachedHistory { query -> loadCachedMessages(target, query) } }
        val scope = rememberCoroutineScope()
        val metadata = remember(target) { PermissionMetadata() }
        val permissions = remember(target) { ChatPermissions({ permissionIdentityValid(target) }) { loadPermissionMetadata(target, metadata) } }
        val mediaActive = LocalChatMediaActive.current
        LaunchedEffect(target, mediaActive) { if (mediaActive && !permissions.ready) permissions.load() }
        DisposableEffect(permissions) { onDispose { permissions.close() } }
        PermissionStatus(permissions)
        LaunchedEffect(generation) {
            if (history.initialized) history.refresh() else history.open(runCatching { store.read(target).anchor }.getOrDefault(0))
        }
        CachedChatBody(target, if (!history.initialized && history.failure == null) null else history.failure?.let { Result.failure(it) } ?: Result.success(history.messages), store,
            loading = history.loading, hasOlder = history.hasOlder, hasNewer = history.hasNewer,
            onOlder = { scope.launch { history.older() } }, onNewer = { scope.launch { history.newer() } },
            onRetry = { scope.launch { history.retry() } }, onLatest = { scope.launch { history.open() } }, business = remember(target) { nativeChatBusiness(target, metadata, permissions) }, onRefresh = { generation++ })
    }
}

@Composable internal fun TopicSelector(topics: List<CachedTopic>, selected: Long, onSelect: (Long) -> Unit) {
    if (topics.isEmpty()) return
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (listOf(CachedTopic(0, "全部消息")) + topics).forEach { topic ->
            FilterChip(selected == topic.id, { onSelect(topic.id) }, label = { Text(topic.title, maxLines = 1) })
        }
    }
}

@Composable internal fun ColumnScope.CachedChatBody(
    target: ChatKey, result: Result<List<CachedMessage>>?, store: ChatDraftStore,
    loading: Boolean = false, hasOlder: Boolean = false, hasNewer: Boolean = false,
    onOlder: () -> Unit = {}, onNewer: () -> Unit = {}, onRetry: () -> Unit = {}, onLatest: (() -> Unit)? = null,
    position: LazyListState = remember(target) { LazyListState() }, business: ChatBusiness? = null, onRefresh: () -> Unit
) {
    val restored = remember(target) { runCatching { store.read(target) } }
    if (restored.isFailure) {
        Text("本机草稿读取失败，已保留原数据。请返回后重试。", Modifier.padding(16.dp))
        return
    }
    DisposableEffect(target) { onDispose { store.flush() } }
    var draft by remember(target) { mutableStateOf(restored.getOrThrow()) }
    var tooLong by remember(target) { mutableStateOf(false) }
    var viewer by rememberSaveable(target) { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    var retrying by remember(target) { mutableStateOf<Int?>(null) }
    var actionError by remember(target) { mutableStateOf<String?>(null) }
    fun save(next: LocalChatDraft) { store.write(target, next); draft = next }
    var lastMessages by remember(target) { mutableStateOf(emptyList<CachedMessage>()) }
    val messages = result?.getOrNull() ?: lastMessages
    SideEffect { if (result?.isSuccess == true) lastMessages = messages }
    var positionRestored by remember(target) { mutableStateOf(false) }
    LaunchedEffect(result) {
        if (!positionRestored && result?.isSuccess == true && messages.isNotEmpty()) {
            val index = messages.indexOfFirst { it.id == draft.anchor }
            position.scrollToItem(index.coerceAtLeast(0) + if (hasNewer) 1 else 0, if (index < 0) 0 else draft.offset)
            positionRestored = true
        }
    }
    LaunchedEffect(positionRestored) {
        if (positionRestored) snapshotFlow {
            position.layoutInfo.visibleItemsInfo.firstOrNull { it.index == position.firstVisibleItemIndex }?.key to position.firstVisibleItemScrollOffset
        }.collect { (id, offset) -> if (id is Int) save(draft.copy(anchor = id, offset = offset)) }
    }
    val requestOlder by rememberUpdatedState(onOlder)
    val requestNewer by rememberUpdatedState(onNewer)
    LaunchedEffect(position, messages.size, hasOlder, hasNewer, loading, result?.isFailure) {
        if (!loading && result?.isSuccess == true) snapshotFlow {
            val visible = position.layoutInfo.visibleItemsInfo
            // Trigger only at an edge the user reaches; buttons also support accessibility navigation.
            (!position.isScrollInProgress && visible.any { it.key == "older" }) to
                (!position.isScrollInProgress && visible.any { it.key == "newer" })
        }.collect { (older, newer) ->
            if (older && hasOlder) requestOlder() else if (newer && hasNewer) requestNewer()
        }
    }
    viewer?.let { LocalMediaViewer(messages, it, protectedChat = MessagesController.getInstance(target.account.slot).getChat(-target.dialogId)?.noforwards == true) { viewer = null } }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("本机缓存 · ${messages.size} 条", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
        if (onLatest != null && hasNewer) TextButton(onClick = { positionRestored = false; save(draft.copy(anchor = 0, offset = 0)); onLatest() }, enabled = !loading) { Text("最新消息") }
        TextButton(onClick = onRefresh, enabled = !loading) { Text("刷新缓存") }
    }
    if (result == null || loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (result?.isFailure == true) {
        Text("缓存读取失败，请重试；草稿仍保留。", Modifier.padding(horizontal = 12.dp))
        TextButton(onClick = onRetry) { Text("重试加载") }
    }
    LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = position, reverseLayout = true,
        contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (hasNewer) item("newer") { TextButton(onClick = onNewer, enabled = !loading) { Text("加载较新缓存") } }
        if (result?.isSuccess == true && messages.isEmpty()) item { Text("本机暂无消息缓存，可返回原会话加载。") }
        items(messages, key = { it.id }) { message ->
            if (message.olderGap) Text("部分消息未缓存，可在原会话加载", Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.labelSmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = if (message.service) Arrangement.Center else if (message.mine) Arrangement.End else Arrangement.Start) {
                Surface(shape = MaterialTheme.shapes.large,
                    color = if (message.service) MaterialTheme.colorScheme.surfaceContainer else if (message.mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.widthIn(max = 320.dp)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (message.sender.isNotEmpty() && !message.service) Text(message.sender, style = MaterialTheme.typography.labelMedium)
                        CachedMessageContent(message, onOpenMedia = { viewer = message.id }, audioEnabled = viewer == null)
                        if (business != null) NativeMessageTransfer(target, message, onRefresh)
                        if (message.mine) Text(when (message.sendState) {
                            MessageObject.MESSAGE_SEND_STATE_SENDING -> "发送中"
                            MessageObject.MESSAGE_SEND_STATE_SEND_ERROR -> "发送失败"
                            else -> if (message.id > 0) "已发送" else "等待发送状态"
                        }, style = MaterialTheme.typography.labelSmall)
                        if (business != null && message.sendState == MessageObject.MESSAGE_SEND_STATE_SEND_ERROR &&
                            message.source?.params?.containsKey("expressive_submission") == true) TextButton(enabled = retrying == null, onClick = {
                            retrying = message.id
                            scope.launch {
                                runCatching { business.retry(message) }.onFailure { actionError = it.message }
                                retrying = null; onRefresh()
                            }
                        }) { Text("重试原消息") }
                        Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(message.date * 1000L)) + if (message.edited) " · 已编辑" else "", style = MaterialTheme.typography.labelSmall)
                        if (message.replyable) TextButton(enabled = draft.submission.isEmpty(), onClick = { save(draft.copy(replyId = message.id)) }) { Text("回复到草稿") }
                    }
                }
            }
        }
        if (messages.isNotEmpty()) item("older") {
            if (hasOlder) TextButton(onClick = onOlder, enabled = !loading) { Text("加载更早缓存") }
            else Text("已到本机缓存起点 · 可能存在未缓存的消息", style = MaterialTheme.typography.labelSmall)
        }
    }
    if (draft.replyId != 0) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        val source = messages.firstOrNull { it.id == draft.replyId }
        Text(if (source == null || !source.replyable) "回复源不在当前缓存" else "回复：${source.text}", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        TextButton(enabled = draft.submission.isEmpty(), onClick = { save(draft.copy(replyId = 0)) }) { Text("取消回复") }
    }
    if (store.writeFailed) TextButton(onClick = { store.flush() }) { Text("草稿保存失败，点此重试") }
    actionError?.let { Text(it, Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.error) }
    if (business != null) NativeChatActions(target, draft, store, business, ::save, onRefresh)
    Text(if (business == null) "本机草稿 · 不发送或同步" else "编辑自动存本机 · 确认后发送", Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.labelSmall)
    OutlinedTextField(draft.text, { tooLong = it.length > 4096; if (!tooLong) save(draft.copy(text = it)) },
        modifier = Modifier.fillMaxWidth().padding(12.dp), placeholder = { Text("写下本机草稿…") },
        enabled = draft.submission.isEmpty(), maxLines = 3, isError = tooLong, supportingText = { if (tooLong) Text("草稿最多 4096 字符，原内容已保留") })
}
