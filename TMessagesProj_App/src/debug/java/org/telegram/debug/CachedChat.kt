package org.telegram.debug

import android.content.SharedPreferences
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.telegram.messenger.*
import java.io.File
import java.text.DateFormat
import java.util.Date

internal data class ChatSelection(
    val account: DialogAccount,
    val dialogId: Long,
    val name: String,
    val kind: PeerKind = PeerKind.User,
    val avatarFile: File? = null
)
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
    val context = LocalContext.current
    key(target) {
        val history = remember(target) { CachedHistory { query -> loadCachedMessages(target, query) } }
        val scope = rememberCoroutineScope()
        val metadata = remember(target) { PermissionMetadata() }
        val permissions = remember(target) { ChatPermissions({ permissionIdentityValid(target) }) { loadPermissionMetadata(target, metadata) } }
        val cloudHistory = remember(target) {
            CloudHistoryLoader({ permissionIdentityValid(target) }) { offsetId, limit ->
                fetchNativeCloudHistory(target, offsetId, limit)
            }
        }
        val messageActions = remember(target) { nativeChatMessageActions(target, context) }
        val mediaActive = LocalChatMediaActive.current
        LaunchedEffect(target, mediaActive) { if (mediaActive && !permissions.ready) permissions.load() }
        DisposableEffect(permissions) { onDispose { permissions.close() } }
        DisposableEffect(cloudHistory) { onDispose { cloudHistory.close() } }
        PermissionStatus(permissions)
        CloudHistoryStatus(cloudHistory) {
            scope.launch {
                if (cloudHistory.retry()) history.refresh()
            }
        }
        LaunchedEffect(generation) {
            if (history.initialized) history.refresh() else history.open(runCatching { store.read(target).anchor }.getOrDefault(0))
        }
        // Automatically pull one read-only cloud page when a real chat has sparse local cache.
        LaunchedEffect(target, mediaActive, history.initialized, history.loading, history.messages.size, history.hasOlder) {
            if (mediaActive && history.initialized && !history.loading && !cloudHistory.autoLoaded && !cloudHistory.loading &&
                history.messages.size < 15 && !history.hasOlder && permissionIdentityValid(target)) {
                if (cloudHistory.load(0, 30, markAuto = true)) history.refresh()
            }
        }
        val (unreadCount, unreadMark) = remember(target, generation) { nativeDialogUnreadState(target) }
        CachedChatBody(
            target,
            if (!history.initialized && history.failure == null) null else history.failure?.let { Result.failure(it) } ?: Result.success(history.messages),
            store,
            loading = history.loading || cloudHistory.loading,
            hasOlder = history.hasOlder,
            hasNewer = history.hasNewer,
            onOlder = { scope.launch { history.older() } },
            onNewer = { scope.launch { history.newer() } },
            onRetry = { scope.launch { history.retry() } },
            onLatest = { scope.launch { history.open() } },
            business = remember(target) { nativeChatBusiness(target, metadata, permissions) },
            cloudHistory = cloudHistory,
            onLoadCloudLatest = {
                scope.launch {
                    if (cloudHistory.load(0, 30)) history.refresh()
                }
            },
            onLoadCloudOlder = { offsetId ->
                scope.launch {
                    if (cloudHistory.load(offsetId, 30)) history.refresh()
                }
            },
            unreadCount = unreadCount,
            unreadMark = unreadMark,
            onMarkRead = {
                val newest = history.messages.firstOrNull { it.id > 0 }
                nativeMarkDialogAsRead(target, newest?.id ?: 0, newest?.date ?: 0)
                generation++
            },
            messageActions = messageActions,
            onRefresh = { generation++ }
        )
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
    position: LazyListState = remember(target) { LazyListState() }, business: ChatBusiness? = null,
    cloudHistory: CloudHistoryLoader? = null,
    onLoadCloudLatest: (() -> Unit)? = null,
    onLoadCloudOlder: ((Int) -> Unit)? = null,
    unreadCount: Int = 0,
    unreadMark: Boolean = false,
    onMarkRead: (() -> Unit)? = null,
    messageActions: ChatMessageActions? = null,
    onRefresh: () -> Unit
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
    var feedback by remember(target) { mutableStateOf<String?>(null) }
    var actionTarget by remember(target) { mutableStateOf<CachedMessage?>(null) }
    var searchOpen by rememberSaveable(target) { mutableStateOf(false) }
    var searchQuery by rememberSaveable(target) { mutableStateOf("") }
    var matchCursor by remember(target, searchQuery) { mutableIntStateOf(0) }
    fun save(next: LocalChatDraft) { store.write(target, next); draft = next }
    var lastMessages by remember(target) { mutableStateOf(emptyList<CachedMessage>()) }
    val messages = result?.getOrNull() ?: lastMessages
    SideEffect { if (result?.isSuccess == true) lastMessages = messages }
    val searchMatches = remember(messages, searchOpen, searchQuery) {
        val needle = searchQuery.trim()
        if (!searchOpen || needle.isEmpty()) emptyList()
        else messages.mapIndexedNotNull { idx, msg ->
            val hit = msg.text.contains(needle, ignoreCase = true) ||
                msg.sender.contains(needle, ignoreCase = true) ||
                msg.forwarded.contains(needle, ignoreCase = true) ||
                msg.replyPreview.contains(needle, ignoreCase = true) ||
                (msg.media?.title?.contains(needle, ignoreCase = true) == true)
            if (hit) idx else null
        }
    }
    val focusedMatchIndex = searchMatches.getOrNull(matchCursor.coerceIn(0, (searchMatches.size - 1).coerceAtLeast(0)))
    val focusedMatchId = focusedMatchIndex?.let { messages.getOrNull(it)?.id }
    LaunchedEffect(searchOpen, searchQuery, focusedMatchIndex) {
        if (searchOpen && focusedMatchIndex != null) {
            position.animateScrollToItem(focusedMatchIndex + if (hasNewer) 1 else 0)
        }
    }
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
    if (messageActions != null) {
        MessageActionDialogs(
            selectedMessage = actionTarget,
            actions = messageActions,
            canReply = draft.submission.isEmpty(),
            onReply = { save(draft.copy(replyId = it.id)) },
            onFeedback = { feedback = it; actionError = null },
            onRefresh = onRefresh,
            onDismiss = { actionTarget = null }
        )
    }
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.Center
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "本机缓存 · ${messages.size} 条",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if ((unreadCount > 0 || unreadMark) && onMarkRead != null) {
                    TextButton(
                        onClick = {
                            runCatching { onMarkRead() }
                                .onSuccess { feedback = "已标记为已读"; actionError = null }
                                .onFailure { actionError = it.message }
                        },
                        enabled = !loading,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Icon(ExpressiveIcons.DoneAll, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (unreadCount > 0) "标为已读 ($unreadCount)" else "标为已读")
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                if (onLatest != null && hasNewer) {
                    TextButton(
                        onClick = { positionRestored = false; save(draft.copy(anchor = 0, offset = 0)); onLatest() },
                        enabled = !loading,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) { Text("最新消息") }
                }
                if (onLoadCloudLatest != null || messageActions != null) {
                    TextButton(
                        onClick = {
                            searchOpen = !searchOpen
                            if (!searchOpen) searchQuery = ""
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Icon(ExpressiveIcons.Search, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (searchOpen) "收起搜索" else "搜索")
                    }
                }
                if (onLoadCloudLatest != null) {
                    TextButton(
                        onClick = onLoadCloudLatest,
                        enabled = !loading && cloudHistory?.loading != true,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Icon(ExpressiveIcons.Cloud, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("拉取云端")
                    }
                }
                TextButton(
                    onClick = onRefresh,
                    enabled = !loading,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Icon(ExpressiveIcons.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("刷新缓存")
                }
            }
        }
    }
    if (searchOpen) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it; matchCursor = 0 },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    leadingIcon = { Icon(ExpressiveIcons.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    trailingIcon = {
                        IconButton(onClick = { searchQuery = ""; searchOpen = false }) {
                            Icon(ExpressiveIcons.Close, contentDescription = "关闭搜索", modifier = Modifier.size(18.dp))
                        }
                    },
                    placeholder = { Text("搜索本会话已加载消息…") }
                )
                if (searchQuery.isNotBlank()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            if (searchMatches.isEmpty()) "无匹配消息"
                            else "命中 ${matchCursor.coerceIn(0, searchMatches.lastIndex) + 1} / ${searchMatches.size}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(
                                enabled = searchMatches.size > 1,
                                onClick = { matchCursor = (matchCursor + 1) % searchMatches.size },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                            ) { Text("更早一条") }
                            TextButton(
                                enabled = searchMatches.size > 1,
                                onClick = { matchCursor = (matchCursor - 1 + searchMatches.size) % searchMatches.size },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                            ) { Text("较新一条") }
                        }
                    }
                }
            }
        }
    }
    feedback?.let { note ->
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(note, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { feedback = null }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) { Text("知道了") }
            }
        }
    }
    if (result == null || loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (result?.isFailure == true) {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("缓存读取失败，请重试；草稿仍保留。", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onRetry) { Text("重试加载") }
            }
        }
    }
    Surface(Modifier.weight(1f).fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainer) {
        LazyColumn(
            Modifier.fillMaxSize(),
            state = position,
            reverseLayout = true,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (hasNewer) item("newer") {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    FilledTonalButton(onClick = onNewer, enabled = !loading, shape = RoundedCornerShape(18.dp)) { Text("加载较新缓存") }
                }
            }
            if (result?.isSuccess == true && messages.isEmpty()) item {
                Column(
                    Modifier.fillMaxWidth().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(ExpressiveIcons.Chat, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
                    Text(
                        if (onLoadCloudLatest != null) "本机暂无消息缓存，可直接从云端拉取。" else "本机暂无消息缓存，可返回原会话加载。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (onLoadCloudLatest != null) {
                        FilledTonalButton(
                            onClick = onLoadCloudLatest,
                            enabled = !loading && cloudHistory?.loading != true,
                            shape = RoundedCornerShape(18.dp)
                        ) {
                            Icon(ExpressiveIcons.Cloud, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("从云端拉取消息")
                        }
                    }
                }
            }
            items(messages, key = { it.id }) { message ->
                if (message.olderGap) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
                        if (onLoadCloudOlder != null && message.id > 0) {
                            FilledTonalButton(
                                onClick = { onLoadCloudOlder(message.id) },
                                enabled = !loading && cloudHistory?.loading != true,
                                shape = RoundedCornerShape(16.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Icon(ExpressiveIcons.Cloud, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("部分消息未缓存 · 拉取缺失历史", style = MaterialTheme.typography.labelSmall)
                            }
                        } else {
                            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                Text("部分消息未缓存，可在原会话加载", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = if (message.service) Arrangement.Center else if (message.mine) Arrangement.End else Arrangement.Start
                ) {
                    val bubbleShape = when {
                        message.service -> RoundedCornerShape(16.dp)
                        message.mine -> RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomStart = 22.dp, bottomEnd = 6.dp)
                        else -> RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomStart = 6.dp, bottomEnd = 22.dp)
                    }
                    val bubbleColor = when {
                        message.service -> MaterialTheme.colorScheme.surfaceContainerHigh
                        message.mine -> MaterialTheme.colorScheme.primaryContainer
                        else -> MaterialTheme.colorScheme.surface
                    }
                    val bubbleInk = when {
                        message.service -> MaterialTheme.colorScheme.onSurfaceVariant
                        message.mine -> MaterialTheme.colorScheme.onPrimaryContainer
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                    Surface(
                        shape = bubbleShape,
                        color = bubbleColor,
                        contentColor = bubbleInk,
                        border = if (focusedMatchId == message.id) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                        modifier = Modifier.widthIn(max = 320.dp)
                    ) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (message.sender.isNotEmpty() && !message.service && !message.mine) {
                                Text(message.sender, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                            }
                            CachedMessageContent(message, onOpenMedia = { viewer = message.id }, audioEnabled = viewer == null)
                            if (business != null) NativeMessageTransfer(target, message, onRefresh)
                            if (message.reactions.isNotEmpty()) {
                                FlowRow(
                                    Modifier.fillMaxWidth().padding(top = 2.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    val canReact = messageActions?.canReact?.invoke(message) == true
                                    message.reactions.forEach { chip ->
                                        Surface(
                                            shape = RoundedCornerShape(14.dp),
                                            color = if (chip.chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                                            contentColor = if (chip.chosen) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                            modifier = if (!canReact) Modifier else Modifier.clickable {
                                                scope.launch {
                                                    runCatching { messageActions.toggleReaction(message, chip.emoji) }
                                                        .onSuccess {
                                                            feedback = if (chip.chosen) "已取消 ${chip.emoji} 反应" else "已添加 ${chip.emoji} 反应"
                                                            actionError = null
                                                            onRefresh()
                                                        }
                                                        .onFailure { actionError = it.message }
                                                }
                                            }
                                        ) {
                                            Text(
                                                "${chip.emoji} ${chip.count}",
                                                Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Medium
                                            )
                                        }
                                    }
                                }
                            }
                            FlowRow(
                                Modifier.fillMaxWidth().padding(top = 2.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(message.date * 1000L)) + if (message.edited) " · 已编辑" else "",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = bubbleInk.copy(alpha = 0.68f),
                                        maxLines = 1
                                    )
                                    if (message.mine) {
                                        Text(
                                            when (message.sendState) {
                                                MessageObject.MESSAGE_SEND_STATE_SENDING -> "发送中"
                                                MessageObject.MESSAGE_SEND_STATE_SEND_ERROR -> "发送失败"
                                                else -> if (message.id > 0) "已发送" else "等待发送状态"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (message.sendState == MessageObject.MESSAGE_SEND_STATE_SEND_ERROR) MaterialTheme.colorScheme.error else bubbleInk.copy(alpha = 0.72f),
                                            fontWeight = if (message.sendState == MessageObject.MESSAGE_SEND_STATE_SEND_ERROR) FontWeight.SemiBold else FontWeight.Medium,
                                            maxLines = 1
                                        )
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    if (message.replyable) {
                                        TextButton(
                                            enabled = draft.submission.isEmpty(),
                                            onClick = { save(draft.copy(replyId = message.id)) },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                            modifier = Modifier.heightIn(min = 32.dp)
                                        ) {
                                            Icon(ExpressiveIcons.Reply, contentDescription = null, modifier = Modifier.size(14.dp))
                                            Spacer(Modifier.width(3.dp))
                                            Text("回复到草稿", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                                        }
                                    }
                                    if (messageActions != null && !message.service) {
                                        TextButton(
                                            onClick = { actionTarget = message },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                            modifier = Modifier.heightIn(min = 32.dp)
                                        ) {
                                            Icon(ExpressiveIcons.MoreVert, contentDescription = null, modifier = Modifier.size(14.dp))
                                            Text("操作", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                            }
                            if (business != null && message.sendState == MessageObject.MESSAGE_SEND_STATE_SEND_ERROR &&
                                message.source?.params?.containsKey("expressive_submission") == true) {
                                FilledTonalButton(
                                    enabled = retrying == null,
                                    onClick = {
                                        retrying = message.id
                                        scope.launch {
                                            runCatching { business.retry(message) }.onFailure { actionError = it.message }
                                            retrying = null; onRefresh()
                                        }
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = MaterialTheme.colorScheme.errorContainer,
                                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                                    ),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                ) { Text("重试原消息") }
                            }
                        }
                    }
                }
            }
            if (messages.isNotEmpty()) item("older") {
                val oldestPositiveId = messages.lastOrNull { it.id > 0 }?.id ?: 0
                Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
                    if (hasOlder) {
                        FilledTonalButton(onClick = onOlder, enabled = !loading, shape = RoundedCornerShape(18.dp)) { Text("加载更早缓存") }
                    } else if (onLoadCloudOlder != null && oldestPositiveId > 0 && cloudHistory?.exhausted != true) {
                        FilledTonalButton(
                            onClick = { onLoadCloudOlder(oldestPositiveId) },
                            enabled = !loading && cloudHistory?.loading != true,
                            shape = RoundedCornerShape(18.dp)
                        ) {
                            Icon(ExpressiveIcons.Cloud, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("加载更早云端消息")
                        }
                    } else {
                        Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                            Text(
                                if (cloudHistory?.exhausted == true) "已加载全部云端历史" else "已到本机缓存起点 · 可能存在未缓存的消息",
                                Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        tonalElevation = 2.dp
    ) {
        Column(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp)) {
            if (draft.replyId != 0) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(3.dp).height(26.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.primary))
                        Spacer(Modifier.width(8.dp))
                        val source = messages.firstOrNull { it.id == draft.replyId }
                        Text(
                            if (source == null || !source.replyable) "回复源不在当前缓存" else "回复：${source.text}",
                            Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        TextButton(enabled = draft.submission.isEmpty(), onClick = { save(draft.copy(replyId = 0)) }) { Text("取消回复") }
                    }
                }
            }
            if (store.writeFailed) TextButton(onClick = { store.flush() }, modifier = Modifier.padding(horizontal = 12.dp)) { Text("草稿保存失败，点此重试") }
            actionError?.let { Text(it, Modifier.padding(horizontal = 12.dp, vertical = 2.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            if (business != null) NativeChatActions(target, draft, store, business, ::save, onRefresh)
            else Text("本机草稿 · 不发送或同步", Modifier.padding(horizontal = 16.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(
                value = draft.text,
                onValueChange = { tooLong = it.length > 4096; if (!tooLong) save(draft.copy(text = it)) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                placeholder = { Text(if (draft.attachment != null) "添加媒体说明…" else "写点什么…") },
                enabled = draft.submission.isEmpty(),
                maxLines = 3,
                shape = RoundedCornerShape(26.dp),
                isError = tooLong,
                supportingText = if (tooLong) ({ Text("草稿最多 4096 字符，原内容已保留") }) else null,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                )
            )
        }
    }
}
