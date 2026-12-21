package org.telegram.ui.expressive

import android.content.SharedPreferences
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.*
import java.io.File
import java.text.DateFormat
import java.util.Date

internal const val TYPING_SEND_INTERVAL_MS = 4_000L

/** P2-A5: 0 = send the typing action now; otherwise wait this long first. */
internal fun typingDelayBeforeNextSend(nowMs: Long, lastSentMs: Long, intervalMs: Long = TYPING_SEND_INTERVAL_MS): Long {
    if (lastSentMs <= 0L || nowMs < lastSentMs) return 0L
    return (intervalMs - (nowMs - lastSentMs)).coerceAtLeast(0L)
}

/** How many rows before either end of the loaded messages the next page is loaded. */
private const val PREFETCH_ROWS = 25
private const val PAGE_RETRY_MS = 5_000L

/** What the list last followed new messages from. */
private class FollowState {
    var newest: ChatDisplayItem? = null
    var hadNewer = true
    var running = false
    /** Somebody just sent a message here. */
    var sentHere = false
}

@Composable internal fun ColumnScope.CachedChat(
    selection: ChatSelection,
    store: ChatDraftStore,
    nav: ExpressiveNavState,
    visit: ChatVisit,
    onCancelPendingOrigin: () -> Unit = {},
    originPending: () -> Boolean = { false },
    autoOpenSearch: Boolean = false,
    draftReloadNonce: Int = 0,
    onOpenReactionRank: ((List<CachedMessage>) -> Unit)? = null,
    onOpenComments: ((CachedMessage) -> Unit)? = null,
    onOpenUsername: ((String) -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    onOpenPeer: ((dialogId: Long, messageId: Int) -> Unit)? = null,
    onOpenDialogWithDraft: ((ChatSelection) -> Unit)? = null,
    onRegisterBackHandler: ((() -> Boolean)?) -> Unit = {},
    onAccountGone: () -> Unit
) {
    val account = selection.account
    var mediaRevision by remember(selection) { mutableIntStateOf(0) }
    var generation by rememberChatNotificationGeneration(account, selection.dialogId) { mediaRevision++ }
    var topicId by rememberSaveable(selection) { mutableLongStateOf(visit.topicFor(selection)) }
    val active = remember(generation, account) { account.isCurrent() }
    if (!active) { LaunchedEffect(Unit) { onAccountGone() }; return }
    val topicsController = MessagesController.getInstance(account.slot).topicsController
    val topics = remember(generation, selection) {
        topicsController.getTopics(-selection.dialogId).orEmpty()
            .map { CachedTopic(it.id.toLong(), it.title.orEmpty(), it.unread_count) }
    }
    val moreTopics = topics.isNotEmpty() && !topicsController.endIsReached(-selection.dialogId)
    LaunchedEffect(selection) { preloadForumTopics(account.slot, selection.dialogId) }
    if (topicId != 0L && topics.isNotEmpty() && topicsController.endIsReached(-selection.dialogId) && topics.none { it.id == topicId }) {
        LaunchedEffect(topics) { topicId = 0 }
        return
    }
    TopicSelector(topics, topicId, onMore = if (moreTopics) ({ topicsController.loadTopics(-selection.dialogId) }) else null) { topicId = it }
    val target = ChatKey(account, selection.dialogId, topicId)
    val context = LocalContext.current
    key(target) {
        DisposableEffect(target) {
            nav.visibleChat = target
            onDispose {
                if (nav.visibleChat == target) nav.visibleChat = null
                nav.leaveChat(target)
                nativeFlushRead(target)
            }
        }
        val cloudHistory = remember(target) {
            CloudHistoryLoader({ permissionIdentityValid(target) }) { from, limit, page -> fetchNativeCloudHistory(target, from, limit, page) }
        }
        val history = remember(target) { nativeCachedHistory(target, cloudHistory) }
        val position = remember(target) { LazyListState() }
        val scope = rememberCoroutineScope()
        val metadata = remember(target) { PermissionMetadata() }
        val permissions = rememberChatPermissions(target, metadata)
        val messageActions = remember(target) { nativeChatMessageActions(target, context) }
        val mediaActive = LocalChatMediaActive.current
        DisposableEffect(target, mediaActive) {
            val nc = if (mediaActive && account.slot == UserConfig.selectedAccount && account.isCurrent()) {
                NotificationsController.getInstance(account.slot)
            } else null
            nc?.setOpenedDialogId(target.dialogId, target.topicId)
            // An old notification can open history far above the latest message. Only visible reads
            // and explicit actions may retire the outstanding message and reaction notifications.
            onDispose { nc?.setOpenedDialogId(0, 0) }
        }
        ChatPermissionEffect(target, permissions, mediaActive)
        LaunchedEffect(target, mediaActive, permissions.ready) { if (mediaActive && permissions.ready) loadMissingChatFull(target) }
        DisposableEffect(permissions) { onDispose { permissions.close() } }
        DisposableEffect(cloudHistory) { onDispose { cloudHistory.close() } }
        var botStartConsumed by rememberSaveable(target) { mutableStateOf(false) }
        val unjoinedMode = remember(target, generation, permissions.revision) { readUnjoinedChannelMode(target) }
        val isBotPeer = remember(target, generation, permissions.revision) {
            target.dialogId > 0L && MessagesController.getInstance(account.slot).getUser(target.dialogId)?.bot == true
        }
        val bottomBarMode = determineChatBottomBarMode(
            isUnjoinedPublicChannel = unjoinedMode == ChatBottomBarMode.JoinChannel,
            isUnjoinedPublicGroup = unjoinedMode == ChatBottomBarMode.JoinGroup,
            isBot = isBotPeer,
            hasMessages = !history.initialized || history.messages.isNotEmpty(),
            hasBotStartParam = !selection.botStartParam.isNullOrBlank() && !botStartConsumed
        )
        if (bottomBarMode != ChatBottomBarMode.JoinChannel && bottomBarMode != ChatBottomBarMode.JoinGroup) {
            PermissionStatus(permissions)
        }
        CloudHistoryStatus(cloudHistory) {
            scope.launch {
                if (cloudHistory.retry()) history.refresh()
            }
        }
        LaunchedEffect(mediaRevision) {
            // P2-A1: downloads only re-resolve local media paths, never re-query SQLite.
            if (mediaRevision > 0 && history.initialized) history.remapMedia(account.slot)
        }
        val livePrefs = rememberExpressivePreferences()
        val secretChat = isSecretDialog(target.dialogId)
        val arriving = remember(target) { !visit.arrived }
        val opening = rememberChatOpening(
            target, visit, history, position, store,
            selection.initialAnchorId.takeIf { topicId == selection.initialTopicId } ?: 0,
            livePrefs.autoMarkRead, skipUnread = nav.returnsTo(target)
        )
        if (opening != null) {
        val initialAnchorId = opening.anchorId
        LaunchedEffect(generation) {
            if (generation > 0 && history.initialized) {
                history.refresh()
            }
        }
        SyncHistoryEffect(target, history, position, mediaActive, opening)
        val readRevision = rememberNotificationRevision(account.slot, NotificationCenter.updateInterfaces) { id, args ->
            isInterfaceUpdate(id, args, MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE)
        }
        val readState = remember(target, generation, readRevision) { nativeChatReadState(target) ?: ChatReadState() }
        // A refresh reads the pins again too. Other news of the chat leaves them alone.
        var pinReads by remember(target) { mutableIntStateOf(0) }
        val pinned = rememberPinnedMessage(target, rememberPinNews(target), pinReads, permissions.ready)
        val stickerProvider = remember(target) { nativeStickerPanelProvider(target, metadata, permissions) }
        val business = remember(target) { nativeChatBusiness(target, metadata, permissions) }
        val scheduledProvider = remember(target) { nativeScheduledMessagesProvider(target, business) }
        val isBroadcastChannel = remember(target, generation) {
            if (selection.kind != PeerKind.Channel || selection.dialogId >= 0) false
            else {
                val chat = MessagesController.getInstance(account.slot).getChat(-selection.dialogId)
                chat != null && ChatObject.isChannelAndNotMegaGroup(chat)
            }
        }
        val seenContent = remember(target) { SeenContentReporter(target) }
        fun markReadUpTo(message: CachedMessage, latest: Boolean) {
            val state = nativeChatReadState(target) ?: return
            val read = state.readUpTo?.let { history.messages.unreadAfter(it, secretChat, message.id) } ?: 0
            nativeMarkReadUpTo(target, message, latest, if (latest) 0 else (state.unread - read).coerceAtLeast(0))
        }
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
            onLatest = { history.open() },
            position = position,
            business = business,
            cloudHistory = if (secretChat) null else cloudHistory,
            onLoadCloudLatest = if (secretChat) null else ({
                scope.launch {
                    if (cloudHistory.load(0, 100)) history.refresh()
                }
            }),
            onLoadCloudOlder = if (secretChat) null else { offsetId ->
                scope.launch {
                    if (cloudHistory.load(offsetId, 100)) history.refresh()
                }
            },
            filling = history.filling,
            unreadCount = readState.unread,
            unreadMark = readState.marked,
            readUpTo = readState.readUpTo,
            opening = opening,
            onMarkRead = {
                nativeMarkDialogAsRead(target, history.messages.newestReadable(secretChat))
                generation++
            },
            messageActions = messageActions,
            pinnedMessageId = pinned?.id ?: 0,
            pinnedText = pinned?.text,
            autoOpenSearch = arriving && autoOpenSearch,
            draftReloadNonce = draftReloadNonce,
            onEnsureJumpTarget = { msgId -> ensureMessageCached(target, msgId) },
            onJumpToMessage = { msgId -> history.openForJump(msgId) },
            initialAnchorId = initialAnchorId,
            onOpenUsername = onOpenUsername,
            onOpenUrl = onOpenUrl,
            stickerProvider = stickerProvider,
            scheduledProvider = scheduledProvider,
            onOpenReactionRank = if (isBroadcastChannel && onOpenReactionRank != null) ({ onOpenReactionRank(history.messages) }) else null,
            onOpenComments = if (isBroadcastChannel) onOpenComments else null,
            onRegisterBackHandler = onRegisterBackHandler,
            confirmBeforeSend = livePrefs.confirmBeforeSend,
            autoMarkReadEnabled = livePrefs.autoMarkRead,
            onAutoMarkAsRead = ::markReadUpTo,
            onContentSeen = seenContent::report,
            onTypingActivity = { typing -> sendNativeTypingAction(target, cancel = !typing) },
            bottomBarMode = bottomBarMode,
            onJoinChannel = {
                val notice = nativeJoinPublicChannel(target)
                permissions.reload()
                history.refresh()
                generation++
                notice
            },
            onBotStart = {
                nativeSendBotStart(target, selection.botStartParam, business)
                botStartConsumed = true
                history.refresh()
                generation++
            },
            onBotCallback = { msg, data -> nativeSendBotCallback(target, msg.id, data) },
            onOpenPeer = onOpenPeer,
            onCancelPendingOrigin = onCancelPendingOrigin,
            originPending = originPending,
            onOpenDialogWithDraft = onOpenDialogWithDraft,
            onRefresh = { pinReads++; generation++ }
        )
        }
    }
}

@Composable internal fun TopicSelector(topics: List<CachedTopic>, selected: Long, onMore: (() -> Unit)? = null, onSelect: (Long) -> Unit) {
    if (topics.isEmpty()) return
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (listOf(CachedTopic(0, "全部消息")) + topics).forEach { topic ->
            FilterChip(
                selected == topic.id, { onSelect(topic.id) },
                label = { Text(if (topic.unread > 0) "${topic.title} · ${topic.unread}" else topic.title, maxLines = 1) }
            )
        }
        if (onMore != null) AssistChip(onMore, label = { Text("更多话题") })
    }
}

// Keep these independent effects and controls out of CachedChatBody to stay below the DEX register limit.
@Composable
private fun HistoryPrefetchEffect(
    target: ChatKey, position: LazyListState, messageCount: Int, positionSettled: Boolean,
    hasOlder: Boolean, hasNewer: Boolean, loading: Boolean, filling: HistoryPage?,
    onOlder: () -> Unit, onNewer: () -> Unit
) {
    val requestOlder by rememberUpdatedState(onOlder)
    val requestNewer by rememberUpdatedState(onNewer)
    // The next page is there before the reader is. What did not come, for want of a connection, is asked for again later.
    val nearOlder by remember(position) {
        derivedStateOf { position.layoutInfo.run { (visibleItemsInfo.lastOrNull()?.index ?: 0) + PREFETCH_ROWS >= totalItemsCount } }
    }
    val nearNewer by remember(position) { derivedStateOf { position.firstVisibleItemIndex < PREFETCH_ROWS } }
    var olderAskedAt by remember(target) { mutableIntStateOf(-1) }
    var newerAskedAt by remember(target) { mutableIntStateOf(-1) }
    LaunchedEffect(nearOlder, nearNewer, hasOlder, hasNewer, messageCount, positionSettled, loading, filling, olderAskedAt, newerAskedAt) {
        if (!positionSettled || loading || filling != null || messageCount == 0) return@LaunchedEffect
        val newer = nearNewer && hasNewer
        val older = nearOlder && hasOlder
        if (newer && newerAskedAt != messageCount) {
            newerAskedAt = messageCount
            requestNewer()
        } else if (older && olderAskedAt != messageCount) {
            olderAskedAt = messageCount
            requestOlder()
        } else if (newer || older) {
            delay(PAGE_RETRY_MS)
            newerAskedAt = -1
            olderAskedAt = -1
        }
    }
}

@Composable
private fun ChatUrlAuthDialog(
    screen: ChatScreenState, target: ChatKey, scope: kotlinx.coroutines.CoroutineScope, openUrl: ((String) -> Unit)?
) {
    screen.urlAuthPrompt?.let { (authMsgId, ask) ->
        var allowWrite by remember(ask) { mutableStateOf(ask.requestWrite) }
        var authBusy by remember(ask) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!authBusy) screen.urlAuthPrompt = null },
            title = { Text("登录 ${ask.domain}？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${ask.botName.ifBlank { "该机器人" }} 请求使用你的 Telegram 账号登录 ${ask.domain}。对方将获得你的名字、用户名和头像。")
                    if (ask.requestWrite) {
                        Row(
                            Modifier.fillMaxWidth().clickable { allowWrite = !allowWrite },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = allowWrite, onCheckedChange = { allowWrite = it })
                            Text("允许 ${ask.botName.ifBlank { "机器人" }} 给我发消息", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = !authBusy, onClick = {
                    authBusy = true
                    scope.launch {
                        val finalUrl = runCatching { nativeAcceptUrlAuth(target, authMsgId, ask, allowWrite) }
                            .onFailure { screen.actionError = formatExpressiveRpcError(it, "授权登录失败") }
                            .getOrNull()
                        authBusy = false
                        screen.urlAuthPrompt = null
                        if (finalUrl != null) openUrl?.invoke(finalUrl)
                    }
                }) { Text(if (authBusy) "登录中…" else "登录并打开") }
            },
            dismissButton = {
                Row {
                    TextButton(enabled = !authBusy, onClick = { screen.urlAuthPrompt = null; openUrl?.invoke(ask.url) }) { Text("仅打开链接") }
                    TextButton(enabled = !authBusy, onClick = { screen.urlAuthPrompt = null }) { Text(Ex.cancel) }
                }
            }
        )
    }
}

@Composable
private fun InlineTargetDialog(screen: ChatScreenState, messageActions: ChatMessageActions?) {
    screen.switchInlinePick?.let { queryText ->
        val pickTargets = remember(queryText) { messageActions?.forwardTargets?.invoke().orEmpty() }
        var pickFilter by remember(queryText) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { screen.switchInlinePick = null },
            title = { Text("选择要发送行内查询的会话") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(pickFilter, { pickFilter = it }, singleLine = true, label = { Text("搜索会话") }, modifier = Modifier.fillMaxWidth())
                    val shown = pickTargets.filter { pickFilter.isBlank() || it.name.contains(pickFilter.trim(), ignoreCase = true) }.take(60)
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                        items(shown.size) { idx ->
                            val t = shown[idx]
                            Text(
                                t.name,
                                Modifier.fillMaxWidth().clickable {
                                    screen.switchInlinePick = null
                                    screen.inlineQuery = InlineQueryRequest(t, queryText)
                                }.padding(vertical = 10.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (pickTargets.isEmpty()) Text("暂无可选会话", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { screen.switchInlinePick = null }) { Text(Ex.cancel) } }
        )
    }
}

@Composable
private fun ChatSelectionBar(
    screen: ChatScreenState, selectedMessages: List<CachedMessage>, messageActions: ChatMessageActions
) {
    val allForwardable = selectedMessages.isNotEmpty() && selectedMessages.all { messageActions.canForward(it) }
    val allDeletable = selectedMessages.isNotEmpty() && selectedMessages.all { messageActions.canDelete(it) }
    val anyCopyable = selectedMessages.any { messageActions.canCopy(it) }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        tonalElevation = 3.dp
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("已选 ${selectedMessages.size} 条消息", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = { screen.selectedIds = emptySet() }) { Text("退出多选") }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton(
                    enabled = anyCopyable,
                    onClick = {
                        runCatching { messageActions.copyBatch(selectedMessages) }
                            .onSuccess { screen.feedback = "已批量复制 ${selectedMessages.size} 条消息"; screen.selectedIds = emptySet(); screen.actionError = null }
                            .onFailure { screen.actionError = it.message }
                    },
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Icon(ExpressiveIcons.Copy, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("批量复制")
                }
                FilledTonalButton(
                    enabled = allForwardable,
                    onClick = { screen.batchForwardOpen = true },
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Icon(ExpressiveIcons.Forward, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("批量转发")
                }
                FilledTonalButton(
                    enabled = allDeletable,
                    onClick = { screen.batchDeleteOpen = true },
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    ),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Icon(ExpressiveIcons.Delete, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("批量删除")
                }
            }
        }
    }
}

@Composable
private fun ChatMembershipBar(
    screen: ChatScreenState, bottomBarMode: ChatBottomBarMode, scope: kotlinx.coroutines.CoroutineScope,
    onJoinChannel: (suspend () -> String)?, onBotStart: (suspend () -> Unit)?
) {
    ChatSpecialBottomBar(
        mode = bottomBarMode,
        busy = screen.specialBarBusy,
        notice = screen.specialBarNotice,
        onJoinChannel = {
            val joinFn = onJoinChannel
            if (!screen.specialBarBusy && joinFn != null) {
                screen.specialBarBusy = true
                screen.specialBarNotice = null
                scope.launch {
                    runCatching { joinFn() }
                        .onSuccess { msg -> screen.specialBarNotice = msg; screen.feedback = msg; screen.actionError = null }
                        .onFailure { screen.specialBarNotice = it.message ?: "加入失败" }
                    screen.specialBarBusy = false
                }
            }
        },
        onBotStart = {
            val startFn = onBotStart
            if (!screen.specialBarBusy && startFn != null) {
                screen.specialBarBusy = true
                screen.specialBarNotice = null
                scope.launch {
                    runCatching { startFn() }
                        .onSuccess { screen.specialBarNotice = null; screen.actionError = null }
                        .onFailure { screen.specialBarNotice = it.message ?: "启动失败" }
                    screen.specialBarBusy = false
                }
            }
        }
    )
}

@Composable
private fun ChatCacheFailure(onRetry: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("缓存读取失败，草稿已保留。", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onRetry) { Text("重试加载") }
        }
    }
}

@Composable internal fun ColumnScope.CachedChatBody(
    target: ChatKey, result: Result<List<CachedMessage>>?, store: ChatDraftStore,
    loading: Boolean = false, hasOlder: Boolean = false, hasNewer: Boolean = false,
    onOlder: () -> Unit = {}, onNewer: () -> Unit = {}, onRetry: (() -> Unit)? = null, onLatest: (suspend () -> Unit)? = null,
    position: LazyListState = remember(target) { LazyListState() }, business: ChatBusiness? = null,
    cloudHistory: CloudHistoryLoader? = null,
    onLoadCloudLatest: (() -> Unit)? = null,
    onLoadCloudOlder: ((Int) -> Unit)? = null,
    /** What the server is being asked for to go on with the list. */
    filling: HistoryPage? = null,
    unreadCount: Int = 0,
    unreadMark: Boolean = false,
    readUpTo: Int? = null,
    opening: ChatOpening = ChatOpening(),
    onMarkRead: (() -> Unit)? = null,
    messageActions: ChatMessageActions? = null,
    pinnedMessageId: Int = 0,
    /** What the pinned message says, for as long as it is not among the loaded ones. */
    pinnedText: String? = null,
    autoOpenSearch: Boolean = false,
    draftReloadNonce: Int = 0,
    onEnsureJumpTarget: (suspend (Int) -> Boolean)? = null,
    onJumpToMessage: (suspend (Int) -> Unit)? = null,
    onCancelPendingOrigin: () -> Unit = {},
    originPending: () -> Boolean = { false },
    initialAnchorId: Int = 0,
    onOpenUsername: ((String) -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    stickerProvider: StickerPanelProvider? = null,
    scheduledProvider: ScheduledMessagesProvider? = null,
    commentPost: CommentPost? = null,
    onOpenReactionRank: (() -> Unit)? = null,
    onOpenComments: ((CachedMessage) -> Unit)? = null,
    onRegisterBackHandler: ((() -> Boolean)?) -> Unit = {},
    confirmBeforeSend: Boolean = false,
    autoMarkReadEnabled: Boolean = false,
    /** The newest message that was seen, and whether it is the last one of the chat. */
    onAutoMarkAsRead: ((CachedMessage, Boolean) -> Unit)? = null,
    /** Messages whose mention or reactions came into view, or that were opened in the viewer. */
    onContentSeen: ((messages: List<CachedMessage>, opened: Boolean) -> Unit)? = null,
    onTypingActivity: ((Boolean) -> Unit)? = null,
    bottomBarMode: ChatBottomBarMode = ChatBottomBarMode.Normal,
    onJoinChannel: (suspend () -> String)? = null,
    onBotStart: (suspend () -> Unit)? = null,
    onBotCallback: (suspend (CachedMessage, ByteArray) -> BotCallbackResult)? = null,
    /** Goes to a person or a chat that a message names, or to a message there. */
    onOpenPeer: ((dialogId: Long, messageId: Int) -> Unit)? = null,
    onOpenDialogWithDraft: ((ChatSelection) -> Unit)? = null,
    onRefresh: () -> Unit
) {
    ChatBodyInputs(
        target = target,
        result = result,
        store = store,
        loading = loading,
        hasOlder = hasOlder,
        hasNewer = hasNewer,
        onOlder = onOlder,
        onNewer = onNewer,
        onRetry = onRetry,
        onLatest = onLatest,
        position = position,
        business = business,
        cloudHistory = cloudHistory,
        onLoadCloudLatest = onLoadCloudLatest,
        onLoadCloudOlder = onLoadCloudOlder,
        filling = filling,
        unreadCount = unreadCount,
        unreadMark = unreadMark,
        readUpTo = readUpTo,
        opening = opening,
        onMarkRead = onMarkRead,
        messageActions = messageActions,
        pinnedMessageId = pinnedMessageId,
        pinnedText = pinnedText,
        autoOpenSearch = autoOpenSearch,
        draftReloadNonce = draftReloadNonce,
        onEnsureJumpTarget = onEnsureJumpTarget,
        onJumpToMessage = onJumpToMessage,
        onCancelPendingOrigin = onCancelPendingOrigin,
        originPending = originPending,
        initialAnchorId = initialAnchorId,
        onOpenUsername = onOpenUsername,
        onOpenUrl = onOpenUrl,
        stickerProvider = stickerProvider,
        scheduledProvider = scheduledProvider,
        commentPost = commentPost,
        onOpenReactionRank = onOpenReactionRank,
        onOpenComments = onOpenComments,
        onRegisterBackHandler = onRegisterBackHandler,
        confirmBeforeSend = confirmBeforeSend,
        autoMarkReadEnabled = autoMarkReadEnabled,
        onAutoMarkAsRead = onAutoMarkAsRead,
        onContentSeen = onContentSeen,
        onTypingActivity = onTypingActivity,
        bottomBarMode = bottomBarMode,
        onJoinChannel = onJoinChannel,
        onBotStart = onBotStart,
        onBotCallback = onBotCallback,
        onOpenPeer = onOpenPeer,
        onOpenDialogWithDraft = onOpenDialogWithDraft,
        onRefresh = onRefresh
    ).ChatContent(Modifier.weight(1f))
}

// A single receiver keeps the Compose restart callback and the history rows from capturing
// dozens of parameters. Keep the named arguments and defaults at the call site above.
private class ChatBodyInputs(
    val target: ChatKey,
    val result: Result<List<CachedMessage>>?,
    val store: ChatDraftStore,
    val loading: Boolean,
    val hasOlder: Boolean,
    val hasNewer: Boolean,
    val onOlder: () -> Unit,
    val onNewer: () -> Unit,
    val onRetry: (() -> Unit)?,
    val onLatest: (suspend () -> Unit)?,
    val position: LazyListState,
    val business: ChatBusiness?,
    val cloudHistory: CloudHistoryLoader?,
    val onLoadCloudLatest: (() -> Unit)?,
    val onLoadCloudOlder: ((Int) -> Unit)?,
    val filling: HistoryPage?,
    val unreadCount: Int,
    val unreadMark: Boolean,
    val readUpTo: Int?,
    val opening: ChatOpening,
    val onMarkRead: (() -> Unit)?,
    val messageActions: ChatMessageActions?,
    val pinnedMessageId: Int,
    val pinnedText: String?,
    val autoOpenSearch: Boolean,
    val draftReloadNonce: Int,
    val onEnsureJumpTarget: (suspend (Int) -> Boolean)?,
    val onJumpToMessage: (suspend (Int) -> Unit)?,
    val onCancelPendingOrigin: () -> Unit,
    val originPending: () -> Boolean,
    val initialAnchorId: Int,
    val onOpenUsername: ((String) -> Unit)?,
    val onOpenUrl: ((String) -> Unit)?,
    val stickerProvider: StickerPanelProvider?,
    val scheduledProvider: ScheduledMessagesProvider?,
    val commentPost: CommentPost?,
    val onOpenReactionRank: (() -> Unit)?,
    val onOpenComments: ((CachedMessage) -> Unit)?,
    val onRegisterBackHandler: ((() -> Boolean)?) -> Unit,
    val confirmBeforeSend: Boolean,
    val autoMarkReadEnabled: Boolean,
    val onAutoMarkAsRead: ((CachedMessage, Boolean) -> Unit)?,
    val onContentSeen: ((messages: List<CachedMessage>, opened: Boolean) -> Unit)?,
    val onTypingActivity: ((Boolean) -> Unit)?,
    val bottomBarMode: ChatBottomBarMode,
    val onJoinChannel: (suspend () -> String)?,
    val onBotStart: (suspend () -> Unit)?,
    val onBotCallback: (suspend (CachedMessage, ByteArray) -> BotCallbackResult)?,
    val onOpenPeer: ((dialogId: Long, messageId: Int) -> Unit)?,
    val onOpenDialogWithDraft: ((ChatSelection) -> Unit)?,
    val onRefresh: () -> Unit
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatBodyInputs.ChatContent(historyModifier: Modifier) {
    val restored = remember(target) { runCatching { store.read(target) } }
    if (restored.isFailure) {
        Text("本机草稿读取失败，已保留原数据。请返回后重试。", Modifier.padding(16.dp))
        return
    }
    val screen = remember(target) { ChatScreenState() }
    var draft by remember(target) { mutableStateOf(restored.getOrThrow()) }
    var viewer by remember(target) { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    var searchOpen by rememberSaveable(target) { mutableStateOf(autoOpenSearch) }
    LaunchedEffect(autoOpenSearch) { if (autoOpenSearch) searchOpen = true }
    var searchQuery by rememberSaveable(target) { mutableStateOf("") }
    // Where a step through the matches starts. Kept by message, because loading more of them moves the rows.
    var searchedMessageId by remember(target, searchQuery) { mutableIntStateOf(0) }
    fun cancelSearchJump() {
        if (screen.jump?.fromSearch == true) screen.replaceJump()
    }
    fun closeSearch() {
        screen.search.reset()
        cancelSearchJump()
        searchOpen = false
        searchQuery = ""
    }
    // Cancel at the click, before resolving an external target or waiting for recomposition.
    fun interruptNavigation() {
        onCancelPendingOrigin()
        screen.search.cancel()
        screen.replaceJump()
    }
    fun leaveSearch() {
        interruptNavigation()
        if (searchOpen) closeSearch()
    }
    fun showViewer(id: Int) {
        interruptNavigation()
        viewer = id
    }
    fun showPins() {
        leaveSearch()
        screen.pinnedListOpen = true
    }
    val openPeer = onOpenPeer?.let { open -> { id: Long, messageId: Int -> leaveSearch(); open(id, messageId) } }
    val openUrl = onOpenUrl?.let { open -> { url: String -> leaveSearch(); open(url) } }
    if (commentPost != null) CommentPostHeader(commentPost, openPeer)
    val composeContext = LocalContext.current
    fun save(next: LocalChatDraft) {
        var saved = runCatching { store.read(target) }.getOrNull()?.let { composerEdit(it, next) } ?: next
        if (draft.submission.isEmpty() && (saved.text != draft.text || saved.replyId != draft.replyId)) saved = saved.copy(synced = false)
        business?.draftChanged(draft, saved)
        store.write(target, saved)
        draft = saved
    }
    /** A bot keyboard button sends its own text; whatever is typed or attached in the composer stays there. */
    fun sendKeyboardButton(keyboard: ActiveReplyKeyboard, text: String) {
        val sender = business ?: return
        if (screen.keyboardSending || draft.submission.isNotEmpty()) return
        screen.keyboardSending = true
        val replyId = draft.replyId
        scope.launch {
            try {
                submitReplyKeyboardText(sender, text, replyId)
                screen.actionError = null
                if (keyboard.singleUse) {
                    screen.dismissedReplyKeyboardMsgId = keyboard.messageId
                    screen.replyKeyboardOpen = false
                }
                onRefresh()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                screen.actionError = failure.message.orEmpty().ifBlank { "发送失败，请重试。" }
            } finally {
                screen.keyboardSending = false
            }
        }
    }
    val composerCursor = remember(target) { ComposerCursorState() }
    LaunchedEffect(draftReloadNonce) {
        if (draftReloadNonce > 0) {
            val reloaded = runCatching { store.read(target) }.getOrNull() ?: return@LaunchedEffect
            draft = reloaded
            composerCursor.pendingSelection = TextRange(reloaded.text.length)
        }
    }

    // A scroll, restore or close must never upload a cached draft from an earlier visit.
    val latestBusiness by rememberUpdatedState(business)
    fun markSynced() {
        if (draft.synced || draft.submission.isNotEmpty() || draft.text.isEmpty() && draft.replyId == 0) return
        if (latestBusiness?.let { it.syncNativeDraft != null && it.matchesCloud(draft) } != true) return
        if (runCatching { store.read(target) }.getOrNull() != draft) return // Another text was put in here just now.
        draft = draft.copy(synced = true)
        store.write(target, draft)
    }
    LaunchedEffect(draft.text, draft.replyId, draft.submission, business, screen.sendReviewActive) {
        if (business?.syncNativeDraft != null && draft.submission.isEmpty() && !screen.sendReviewActive) {
            delay(1500)
            business.syncEditedDraft(draft)
            markSynced()
        }
    }
    DisposableEffect(target) {
        onDispose {
            latestBusiness?.syncEditedDraft(draft)
            markSynced()
            store.flush()
        }
    }

    // Register back press handler priority: viewer -> emoji/reply panels -> multi-select -> in-chat search
    DisposableEffect(target) {
        onRegisterBackHandler {
            when {
                viewer != null -> { viewer = null; true }
                screen.emojiPanelOpen -> { screen.emojiPanelOpen = false; true }
                screen.replyKeyboardOpen -> { screen.replyKeyboardOpen = false; true }
                screen.selectedIds.isNotEmpty() -> { screen.selectedIds = emptySet(); true }
                searchOpen -> { closeSearch(); true }
                else -> false
            }
        }
        onDispose { onRegisterBackHandler(null) }
    }

    val typingCallback by rememberUpdatedState(onTypingActivity)
    fun cancelTyping() {
        if (screen.lastTypingSentMs != 0L) {
            screen.lastTypingSentMs = 0L
            typingCallback?.invoke(false)
        }
    }
    // Only actual input should advertise typing, not restoration, importing a draft or returning to the app.
    val hostActive = LocalChatMediaActive.current
    // What was written on another device goes on here, unless something else is in the composer.
    LaunchedEffect(target, business, hostActive, screen.cloudDraftNonce) {
        if (!hostActive || screen.sendReviewActive) return@LaunchedEffect
        val newer = business?.newerDraft(draft) ?: return@LaunchedEffect
        composerCursor.pendingSelection = TextRange(newer.text.length)
        store.write(target, newer)
        draft = newer
    }
    LaunchedEffect(screen.textEditRevision, draft.submission, hostActive, bottomBarMode) {
        if (!hostActive || draft.submission.isNotEmpty() || bottomBarMode != ChatBottomBarMode.Normal) {
            screen.textEditRevision = 0
        }
        if (screen.textEditRevision == 0 || draft.text.isBlank()) {
            cancelTyping()
            return@LaunchedEffect
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (typingDelayBeforeNextSend(now, screen.lastTypingSentMs) == 0L) {
            screen.lastTypingSentMs = now
            typingCallback?.invoke(true)
        }
        delay(6_000L)
        cancelTyping()
    }
    DisposableEffect(target) {
        onDispose { cancelTyping() }
    }

    LaunchedEffect(screen.highlightMessageId) {
        if (screen.highlightMessageId != null) {
            delay(2000)
            screen.highlightMessageId = null
        }
    }

    var lastMessages by remember(target) { mutableStateOf(emptyList<CachedMessage>()) }
    val messages = result?.getOrNull() ?: lastMessages
    SideEffect { if (result?.isSuccess == true) lastMessages = messages }
    val ownReactions = remember(target, messageActions) {
        OwnReactions(send = { message, reactions -> messageActions?.setReactions?.invoke(message, reactions) }, onRefused = { screen.feedback = it })
    }
    SideEffect { ownReactions.update(messages) }
    val displayItems = remember(messages) { buildChatDisplayItems(messages) }
    val activeReplyKeyboard = remember(messages) { resolveActiveReplyKeyboard(messages) }
    LaunchedEffect(activeReplyKeyboard?.messageId) {
        val kb = activeReplyKeyboard
        if (kb == null) {
            screen.replyKeyboardOpen = false
        } else if (kb.messageId != screen.dismissedReplyKeyboardMsgId && !kb.singleUse) {
            screen.replyKeyboardOpen = true
        }
    }

    var positionRestored by remember(target, initialAnchorId) { mutableStateOf(false) }
    val returningToLatest = screen.jump?.id == 0
    val positionSettled = positionRestored && !returningToLatest && screen.jump == null && result?.isSuccess == true
    val chatInView = hostActive && LocalChatInView.current && viewer == null
    DisposableEffect(screen, chatInView) {
        onDispose { if (chatInView) { screen.search.cancel(); screen.replaceJump() } }
    }
    LaunchedEffect(target, scheduledProvider, hostActive, screen.scheduledRefreshNonce) {
        if (!isSecretDialog(target.dialogId) && scheduledProvider != null && hostActive) {
            runCatching { scheduledProvider.load() }.onSuccess { screen.scheduledItems = it }
        }
    }
    val secretDialog = isSecretDialog(target.dialogId)
    // The newest message that was on the screen since the chat was opened. Everything before it counts as seen.
    var seen by remember(target) { mutableStateOf<CachedMessage?>(null) }
    NewestSeenEffect(displayItems, position, chatInView && positionSettled, secretDialog) { message ->
        if (seen.let { it == null || isNewerMessage(message.id, it.id, secretDialog) }) seen = message
    }
    LiveMessagesEffect(displayItems, position, chatInView, messageActions)
    val newestId = messages.newestReadable(secretDialog)?.id
    val seenLatest = !hasNewer && newestId != null && seen?.id == newestId
    val autoMarkCallback by rememberUpdatedState(onAutoMarkAsRead)
    var lastAutoMarkedKey by remember(target) { mutableStateOf("") }
    LaunchedEffect(autoMarkReadEnabled, chatInView, seen?.id, seenLatest, unreadCount, unreadMark, readUpTo) {
        val message = seen ?: return@LaunchedEffect
        val markKey = "${message.id}:$seenLatest:$unreadCount:$unreadMark"
        if (!autoMarkReadEnabled || !chatInView || markKey == lastAutoMarkedKey) return@LaunchedEffect
        if (shouldMarkRead(ChatReadState(unreadCount, unreadMark, readUpTo), message.id, seenLatest, secretDialog)) {
            // The count is ahead of the list when messages arrive. Where this one brings nothing new, they may be on the way.
            if (readUpTo == null || !isNewerMessage(message.id, readUpTo, secretDialog)) delay(1_000)
            runCatching { autoMarkCallback?.invoke(message, seenLatest) }.onSuccess { lastAutoMarkedKey = markKey }
        }
    }
    if (onContentSeen != null && autoMarkReadEnabled) {
        SeenContentEffect(displayItems, position, chatInView && positionSettled, target, screen.unreadFromJump) { seenRows ->
            onContentSeen(seenRows, false)
            if (seenRows.any { it.id == screen.unreadFromJump?.id }) screen.unreadFromJump = null
        }
    }
    // Messages count as waiting from the last one that was read, or from the end that the chat had when it was opened.
    var endWhenOpened by remember(target) { mutableStateOf<Int?>(null) }
    LaunchedEffect(positionSettled, hasNewer, newestId) {
        if (endWhenOpened == null && positionSettled && !hasNewer) endWhenOpened = newestId
    }
    val readMark = listOfNotNull(seen?.id, readUpTo, opening.unreadAfter ?: endWhenOpened)
        .reduceOrNull { a, b -> if (isNewerMessage(b, a, secretDialog)) b else a }
    val waiting = remember(messages, readMark, hasNewer, unreadCount) {
        val loaded = if (readMark == null) 0 else messages.unreadAfter(readMark, secretDialog)
        if (hasNewer) maxOf(loaded, unreadCount) else loaded
    }
    // The line in front of the new messages. Those that came while the app was away get one as well.
    var dividerAfter by remember(target, opening) { mutableStateOf(opening.unreadAfter) }
    var awayAfter by remember(target) { mutableStateOf<Int?>(null) }
    val latestItems by rememberUpdatedState(displayItems)
    LaunchedEffect(hostActive) {
        if (!hostActive) {
            if (seenLatest) awayAfter = seen?.id
            return@LaunchedEffect
        }
        val read = awayAfter ?: return@LaunchedEffect
        awayAfter = null
        dividerAfter = read
        delay(3_000) // By then the history was read again.
        if (dividerAfter == read && firstUnreadRow(latestItems, read, secretDialog) < 0) dividerAfter = null
    }
    val dividerKey = remember(displayItems, dividerAfter, hasOlder) {
        val row = dividerAfter?.let { firstUnreadRow(displayItems, it, secretDialog) } ?: -1
        // Nobody knows yet whether the oldest row that is loaded is the first unread one.
        if (row >= 0 && (row < displayItems.lastIndex || !hasOlder)) displayItems[row].key else null
    }

    // Scheduled messages and fast sends can leave the local history window before its next query.
    var handoff by remember(target) { mutableStateOf<DraftHandoff?>(null) }
    var handoffRevision by remember(target) { mutableIntStateOf(0) }
    var sentHere by remember(target) { mutableIntStateOf(0) }
    val follow = remember(target) { FollowState() }
    val center = business?.notifications
    val isOpeningOrigin by rememberUpdatedState(originPending)
    fun mayFollowSend() = !isOpeningOrigin() && screen.jump == null && !searchOpen && viewer == null && screen.selectedIds.isEmpty()
    DisposableEffect(target, center) {
        var observed = DraftHandoff(draft)
        val observer = NotificationCenter.NotificationCenterDelegate { event, slot, args ->
            if (slot != target.account.slot) return@NotificationCenterDelegate
            if (event == NotificationCenter.messageReceivedByServer) {
                if (args.getOrNull(3) == target.dialogId && args.getOrNull(6) == true) screen.scheduledRefreshNonce++
            }
            if (event == NotificationCenter.didReceiveNewMessages && args.firstOrNull() == target.dialogId && args.getOrNull(2) != true &&
                (args.getOrNull(1) as? List<*>).orEmpty().any { it is MessageObject && it.id < 0 && it.messageOwner?.out == true }) {
                follow.sentHere = mayFollowSend()
                if (follow.sentHere) sentHere++
            }
            if (event == NotificationCenter.newDraftReceived) {
                if (args.firstOrNull() == target.dialogId) screen.cloudDraftNonce++
                return@NotificationCenterDelegate
            }
            val token = draft.submission
            if (token.isEmpty()) return@NotificationCenterDelegate
            if (observed.token != token) observed = DraftHandoff(draft)
            observed.observe(event, args, target)
            if (event == NotificationCenter.didReceiveNewMessages && args.firstOrNull() == target.dialogId && args.getOrNull(2) == true &&
                observed.complete) screen.scheduledRefreshNonce++
            if (event == NotificationCenter.messageReceivedByServer) store.recordReceipt(target, token, args)
            if (observed.seen) store.noteHandoff(target, token)
            handoff = observed.takeIf { it.complete }
            if (handoff != null) handoffRevision++
        }
        val events = HANDOFF_EVENTS + NotificationCenter.newDraftReceived
        events.forEach { center?.addObserver(observer, it) }
        onDispose { events.forEach { center?.removeObserver(observer, it) } }
    }
    LaunchedEffect(messages, draft.submission, business, handoffRevision, ChatDraftStore.submissionsEnded) {
        val token = draft.submission
        if (business == null || token.isEmpty()) return@LaunchedEffect
        runCatching {
            if (store.read(target).submission == token) {
                val proof = handoff?.takeIf { it.token == token && it.complete } ?: draft.cachedHandoff(messages).also {
                    // Restoring a checkpoint only proves that an item was attempted.
                    if (it.seen) store.noteHandoff(target, token)
                    if (!it.complete) it.restore(store.recovery(target, token).entries)
                }
                if (!proof.complete || !business.verifyHandoff(target, proof) || !proof.complete) return@LaunchedEffect
                finishSubmission(target, token, store, business)
            }
            val next = store.read(target)
            if (next.composerText != draft.composerText) composerCursor.pendingSelection = TextRange(next.composerText.length)
            draft = next
        }.onFailure { screen.actionError = "未能核对本机提交记录。请保留原稿并查看会话。" }
    }

    val jump = screen.jump
    val reducedMotion = LocalReducedMotion.current
    DisposableEffect(screen) { onDispose { screen.replaceJump() } }
    LaunchedEffect(jump) {
        // The unread query owns its network timeout and offline fallback. Time only the resolved location.
        if (jump?.id == null) return@LaunchedEffect
        delay(12_000)
        if (screen.jump === jump) {
            screen.replaceJump()
            screen.feedback = "目标消息已被删除或无法访问。"
        }
    }
    // A new window can move the target row. Restart only the scroll, never the lookup.
    LaunchedEffect(displayItems, hasNewer, jump) {
        if (jump?.id == null || jump.id == 0 || screen.jump !== jump) return@LaunchedEffect
        val idx = displayItems.indexOfFirst { it.containsMessage(jump.id) }
        if (idx < 0) return@LaunchedEffect
        jump.scroll = coroutineContext[kotlinx.coroutines.Job]
        try {
            if (reducedMotion) position.scrollToItem(idx) else position.animateScrollToItem(idx)
        } catch (stopped: kotlinx.coroutines.CancellationException) {
            if (!isActive) throw stopped
            // A finger took over the list.
        }
        if (screen.jump === jump) {
            jump.scroll = null
            screen.highlightMessageId = jump.id
            screen.unreadFromJump = jump.unread
            screen.replaceJump()
        }
    }
    fun requestJump(msgId: Int, fromSearch: Boolean, unread: CachedMessage? = null) {
        if (msgId == 0) return
        onCancelPendingOrigin()
        if (!fromSearch) screen.search.cancel()
        searchedMessageId = msgId
        val request = ChatJump(msgId, fromSearch, unread)
        screen.replaceJump(request)
        if (displayItems.any { it.containsMessage(msgId) }) return
        if (onJumpToMessage == null) {
            screen.replaceJump()
            screen.feedback = "原消息未缓存，可先拉取云端历史"
            return
        }
        // Keep both the lookup and the database read in this job so closing search cancels both.
        request.loading = scope.launch {
            try {
                val found = msgId <= 0 || onEnsureJumpTarget?.invoke(msgId) != false
                if (!isActive || screen.jump !== request) return@launch
                if (found) {
                    onJumpToMessage(msgId)
                    return@launch
                }
                screen.feedback = "目标消息已被删除或无法访问。"
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                if (!isActive || screen.jump !== request) throw cancelled
                screen.feedback = "定位消息超时，请重试。"
            } catch (_: Exception) {
                if (screen.jump !== request) return@launch
                screen.feedback = "无法定位消息，请检查网络后重试。"
            }
            if (screen.jump === request) screen.replaceJump()
        }
    }
    fun jumpToMessage(msgId: Int) = requestJump(msgId, fromSearch = false)
    val searchGeneration = screen.search.generation
    fun currentSearch() = searchOpen && chatInView && viewer == null && screen.selectedIds.isEmpty() &&
        screen.search.generation === searchGeneration
    fun jumpToSearchMessage(msgId: Int) {
        if (currentSearch()) requestJump(msgId, fromSearch = true)
    }

    val entityClickHandler: (MessageEntityClick) -> Unit = { click ->
        when (click) {
            is MessageEntityClick.Hashtag -> {
                interruptNavigation()
                screen.search.reset()
                searchOpen = true
                searchQuery = click.tag
            }
            is MessageEntityClick.BotCommand -> {
                val nextText = draft.composerText.let { if (it.isBlank()) click.command else "${it.trimEnd()} ${click.command}" }
                if (nextText.length <= composerTextLimit(target.account.slot, draft.hasAttachments && draft.submission.isEmpty())) {
                    composerCursor.pendingSelection = TextRange(nextText.length)
                    save(draft.withComposerText(nextText))
                }
            }
            is MessageEntityClick.Username -> {
                if (onOpenUsername != null) { leaveSearch(); onOpenUsername(click.username) }
                else screen.feedback = "已点击 @${click.username}"
            }
            is MessageEntityClick.Url -> {
                if (openUrl != null) openUrl(click.url)
                else screen.feedback = "链接：${click.url}"
            }
            is MessageEntityClick.Email -> runCatching {
                composeContext.startActivity(android.content.Intent(android.content.Intent.ACTION_SENDTO, android.net.Uri.parse("mailto:${click.address}"))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { screen.feedback = "没有可处理邮件的应用：${click.address}" }
            is MessageEntityClick.Phone -> runCatching {
                composeContext.startActivity(android.content.Intent(android.content.Intent.ACTION_DIAL, android.net.Uri.parse("tel:${click.number.filter { it.isDigit() || it == '+' }}"))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { screen.feedback = "无法打开拨号：${click.number}" }
            is MessageEntityClick.MentionUser -> {
                if (openPeer != null) openPeer(click.userId, 0)
                else screen.feedback = "用户 ${click.userId}"
            }
            is MessageEntityClick.CopyCode -> {
                runCatching { copyTextToClipboard(composeContext, click.code) }
                screen.feedback = "已复制代码块"
            }
        }
    }

    val bubbleMaxWidth = expressiveBubbleMaxWidth(LocalExpressiveWindowClass.current)
    suspend fun scrollToIndex(idx: Int) {
        if (reducedMotion) position.scrollToItem(idx) else position.animateScrollToItem(idx)
    }

    // The list goes on to new messages if its end was in view, but not past the first one that was not seen. Paging toward
    // the present is not a new message, and a gesture or a requested jump is never interrupted. Whoever sends a message
    // wants to see it, wherever the list is.
    LaunchedEffect(displayItems, hasNewer, positionSettled) {
        val before = follow.newest
        val paged = follow.hadNewer
        val newest = displayItems.firstOrNull()
        follow.newest = newest
        follow.hadNewer = hasNewer
        if (!mayFollowSend()) { follow.sentHere = false; follow.running = false; return@LaunchedEffect }
        if (before == null || newest == null || paged || hasNewer || !positionSettled) return@LaunchedEffect
        if (newest.key == before.key && !follow.running) return@LaunchedEffect
        val sent = follow.sentHere && newest.lead.mine
        follow.sentHere = false
        val window = position.layoutInfo
        val end = window.visibleItemsInfo.firstOrNull { it.key == before.key }
        val atEnd = follow.running || when {
            end != null -> end.offset * 3 > window.viewportStartOffset - window.viewportEndOffset
            displayItems.any { it.key == before.key } -> false
            else -> position.firstVisibleItemIndex <= 1 // It was sent or deleted, and has another key or none.
        }
        if (!sent && (!atEnd || position.isScrollInProgress && !follow.running)) return@LaunchedEffect
        val read = seen?.id ?: before.newestReadable(secretDialog)?.id
        val unseen = if (newest.lead.mine || read == null) -1 else firstUnreadRow(displayItems, read, secretDialog)
        follow.running = true
        try {
            if (unseen >= 0) position.showFromTop(unseen, animate = !reducedMotion) else scrollToIndex(0)
        } catch (stopped: kotlinx.coroutines.CancellationException) {
            if (!isActive) throw stopped // More came in, and the next run goes on from here. Otherwise a finger took over.
        }
        follow.running = false
    }

    val selectedMessages = remember(messages, screen.selectedIds) {
        if (screen.selectedIds.isEmpty()) emptyList() else messages.filter { it.id in screen.selectedIds }
    }
    val multiSelectMode = screen.selectedIds.isNotEmpty()
    val showScrollToBottom by remember(position, hasNewer, waiting) {
        derivedStateOf { hasNewer || position.firstVisibleItemIndex > 2 || waiting > 0 && position.canScrollBackward }
    }
    val searchMatches = remember(target, displayItems, searchOpen, searchQuery, screen.search.filters) {
        if (searchOpen) localChatMatches(target, displayItems, searchQuery, screen.search.filters) else emptyList()
    }
    val searchedRow = remember(displayItems, searchedMessageId) {
        if (searchedMessageId == 0) -1 else displayItems.indexOfFirst { it.containsMessage(searchedMessageId) }
    }
    val focusedMatch = searchMatches.indexOf(searchedRow)
    val focusedMatchId = searchedMessageId.takeIf { focusedMatch >= 0 }
    fun stepMatch(older: Boolean) {
        if (!currentSearch() || searchMatches.isEmpty()) return
        // A second tap can arrive before the count has recomposed.
        val from = displayItems.indexOfFirst { it.containsMessage(searchedMessageId) }
        jumpToSearchMessage(displayItems[nextSearchMatch(searchMatches, from, older)].lead.id)
    }
    // Reloading around a cloud result must never move the list back to the first local hit.
    LaunchedEffect(target, searchOpen, searchQuery, searchGeneration) {
        if (currentSearch()) searchMatches.firstOrNull()?.let { jumpToSearchMessage(displayItems[it].lead.id) }
    }
    fun returnToLatest() {
        if (onLatest == null) return
        onCancelPendingOrigin()
        screen.search.cancel()
        val request = ChatJump(0, fromSearch = false)
        screen.replaceJump(request)
        screen.highlightMessageId = null
        request.loading = scope.launch { onLatest() }
    }
    LaunchedEffect(sentHere) {
        if (sentHere == 0 || !mayFollowSend()) return@LaunchedEffect
        dividerAfter = null
        if (hasNewer && positionRestored) returnToLatest()
    }
    LaunchedEffect(result, hasNewer, loading, returningToLatest, initialAnchorId) {
        if (loading || result?.isSuccess != true || displayItems.isEmpty()) return@LaunchedEffect
        if (returningToLatest) {
            if (hasNewer || jump !== screen.jump) return@LaunchedEffect
            position.scrollToItem(0)
            if (jump !== screen.jump) return@LaunchedEffect
            screen.replaceJump()
            positionRestored = true
        } else if (!positionRestored) {
            val explicit = initialAnchorId > 0 && displayItems.any { it.containsMessage(initialAnchorId) }
            val unread = if (explicit || !opening.atUnread) -1 else opening.unreadAfter?.let { firstUnreadRow(displayItems, it, secretDialog) } ?: -1
            if (unread >= 0) position.showFromTop(unread)
            else {
                val place = opening.readingPlace(target, draft)
                val anchorId = if (explicit) initialAnchorId else place.messageId
                val index = if (anchorId == 0) -1 else displayItems.indexOfFirst { it.containsMessage(anchorId) }
                position.scrollToItem(index.coerceAtLeast(0), if (index < 0 || explicit) 0 else place.offset)
            }
            if (explicit) screen.highlightMessageId = initialAnchorId
            positionRestored = true
        }
    }
    val floatingDate by remember(position, displayItems) {
        derivedStateOf {
            val topVisible = position.layoutInfo.visibleItemsInfo.lastOrNull { it.key is Int }
            displayItems.getOrNull(topVisible?.index ?: -1)?.lead?.date
        }
    }
    LaunchedEffect(position, positionSettled, hasNewer, autoMarkReadEnabled) {
        if (positionSettled) snapshotFlow {
            // Whoever leaves at the end of the chat comes back to its end, not to the message that was the last one then.
            if (autoMarkReadEnabled && !hasNewer && !position.canScrollBackward) return@snapshotFlow 0 to 0
            // The message at the lower edge is the place, however little of it is in view: the end of the one above it can be a screen away.
            position.layoutInfo.visibleItemsInfo.firstOrNull { it.index == position.firstVisibleItemIndex }?.key to position.firstVisibleItemScrollOffset
        }.collectLatest { (id, offset) ->
            // P2-A2: scroll position is persisted at most once per 300ms of stillness, not every frame.
            delay(300)
            // Patch only the position onto the *stored* draft: the in-memory copy may be stale if the draft
            // changed underneath (native draft sync, another pane), and must not clobber that text.
            if (id is Int) {
                val current = runCatching { store.read(target) }.getOrNull() ?: return@collectLatest
                if (current.anchor != id || current.offset != offset) {
                    draft = current.copy(anchor = id, offset = offset)
                    store.write(target, draft)
                }
            }
        }
    }
    HistoryPrefetchEffect(target, position, messages.size, positionSettled, hasOlder, hasNewer, loading, filling, onOlder, onNewer)
    viewer?.let {
        LocalMediaViewer(
            messages = messages,
            selected = it,
            protectedChat = MessagesController.getInstance(target.account.slot).getChat(-target.dialogId)?.noforwards == true,
            accountSlot = target.account.slot,
            canExport = { msg -> messageActions?.canExportMedia?.invoke(msg) ?: true },
            onOpenExternal = messageActions?.openExternal,
            onSaveToLocal = messageActions?.saveMedia,
            onShown = { if (autoMarkReadEnabled) onContentSeen?.invoke(listOf(it), true) }
        ) { viewer = null }
    }
    ChatUrlAuthDialog(screen, target, scope, openUrl)
    screen.inlineQuery?.let { request ->
        InlineQueryReplacement(request, target, store, business, onApplyHere = {
            composerCursor.pendingSelection = TextRange(it.text.length)
            save(it)
        }, onOpen = onOpenDialogWithDraft?.let { open -> { selection -> leaveSearch(); open(selection) } }, onClose = {
            screen.inlineQuery = null
            if (it != null) screen.feedback = it
        })
    }
    InlineTargetDialog(screen, messageActions)
    screen.keyboardConfirm?.let { (keyboard, text) ->
        val destination = remember(keyboard, text) { business?.destination?.invoke() }
        val reply = remember(keyboard, text) { draft.replyId }
        AlertDialog(
            onDismissRequest = { screen.keyboardConfirm = null },
            title = { Text("发送到当前会话") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    destination?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    Text(text, maxLines = 6, overflow = TextOverflow.Ellipsis)
                    if (reply != 0) Text("回复消息 #$reply", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = {
                screen.keyboardConfirm = null
                if (reply == draft.replyId && destination == business?.destination?.invoke()) sendKeyboardButton(keyboard, text)
                else screen.actionError = "回复目标或发言身份已变化，请重新核对。"
            }) { Text("确认发送") } },
            dismissButton = { TextButton(onClick = { screen.keyboardConfirm = null }) { Text(Ex.cancel) } }
        )
    }
    screen.botCallbackAlert?.let { alertMsg ->
        AlertDialog(
            onDismissRequest = { screen.botCallbackAlert = null },
            title = { Text("机器人提示") },
            text = { Text(alertMsg) },
            confirmButton = { TextButton(onClick = { screen.botCallbackAlert = null }) { Text(Ex.ok) } }
        )
    }
    // Posting rights or membership may change while the poll is being edited or reviewed.
    if (screen.pollOpen && business != null) {
        CreatePollDialog(
            key = target, replyToId = draft.replyId, business = business,
            confirmTarget = if (confirmBeforeSend) business.destination else null,
            onSent = { message -> screen.pollOpen = false; screen.feedback = message; onRefresh() },
            onDismiss = { screen.pollOpen = false }
        )
    }
    if (!secretDialog && screen.scheduledQueueOpen && scheduledProvider != null) {
        ChatScheduledQueueDialog(
            provider = scheduledProvider,
            initialItems = screen.scheduledItems,
            onChanged = { screen.scheduledItems = it },
            onFeedback = { screen.feedback = it; screen.actionError = null },
            onDismiss = { screen.scheduledQueueOpen = false }
        )
    }
    if (screen.secretInfoOpen) {
        SecretChatInfoDialog(target.account.slot, target.dialogId, onFeedback = { screen.feedback = it }, onDismiss = { screen.secretInfoOpen = false })
    }
    if (!secretDialog && screen.pinnedListOpen) {
        PinnedMessagesDialog(key = target, onJump = { id -> jumpToMessage(id) }, onDismiss = { screen.pinnedListOpen = false })
    }
    screen.stickerSetInput?.let { input ->
        StickerSetLinkDialog(
            accountSlot = target.account.slot,
            shortName = (input as? org.telegram.tgnet.TLRPC.TL_inputStickerSetShortName)?.short_name.orEmpty(),
            emoji = false,
            onDismiss = { screen.stickerSetInput = null },
            inputOverride = input
        )
    }
    screen.contactCard?.let { contact ->
        SharedContactDialog(contact, openPeer?.let { open -> { id -> open(id, 0) } }, onFeedback = { screen.feedback = it }, onDismiss = { screen.contactCard = null })
    }
    if (messageActions != null) {
        val mediaCaptionLimit = serverCaptionLimit(target.account.slot)
        val actionRow = screen.actionTarget?.let { chosen -> displayItems.firstOrNull { it.containsMessage(chosen.id) }?.messages ?: listOf(chosen) }.orEmpty()
        MessageActionDialogs(
            account = target.account,
            selectedMessage = screen.actionTarget,
            actions = messageActions,
            canReply = draft.submission.isEmpty(),
            onReply = { save(draft.withReply(it.id)) },
            onFeedback = { screen.feedback = it; screen.actionError = null },
            onRefresh = onRefresh,
            onDismiss = { screen.actionTarget = null },
            pinnedMessageId = pinnedMessageId,
            onEnterMultiSelect = { leaveSearch(); screen.selectedIds = actionRow.map { it.id }.toSet() },
            onQuoteReply = { msg, start, end ->
                save(draft.copy(replyId = msg.id, quoteReplyId = msg.id, quoteStart = start, quoteEnd = end))
            },
            mediaCaptionLimit = mediaCaptionLimit,
            row = actionRow,
            ownReactions = ownReactions
        )
        if (screen.batchForwardOpen && selectedMessages.isNotEmpty()) {
            AdvancedForwardDialog(
                messages = selectedMessages,
                actions = messageActions,
                onFeedback = { screen.feedback = it; screen.actionError = null },
                onDone = { screen.batchForwardOpen = false; screen.selectedIds = emptySet(); onRefresh() },
                onDismiss = { screen.batchForwardOpen = false }
            )
        }
        if (screen.batchDeleteOpen && selectedMessages.isNotEmpty()) {
            BatchDeleteDialog(
                messages = selectedMessages,
                actions = messageActions,
                onFeedback = { screen.feedback = it; screen.actionError = null },
                onDone = { screen.batchDeleteOpen = false; screen.selectedIds = emptySet(); onRefresh() },
                onDismiss = { screen.batchDeleteOpen = false }
            )
        }
    }
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                if (onLoadCloudLatest != null || messageActions != null || onJumpToMessage != null || searchOpen) {
                    TextButton(enabled = !multiSelectMode, onClick = { if (searchOpen) closeSearch() else { interruptNavigation(); searchOpen = true } }) {
                        Icon(ExpressiveIcons.Search, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (searchOpen) "收起搜索" else "搜索")
                    }
                }
                if (onLatest != null && hasNewer) TextButton(onClick = ::returnToLatest) { Text("最新消息") }
                if ((unreadCount > 0 || unreadMark) && onMarkRead != null) {
                    TextButton(onClick = {
                        runCatching { onMarkRead() }
                            .onSuccess { screen.feedback = "已标记为已读"; screen.actionError = null }
                            .onFailure { screen.actionError = it.message }
                    }) { Text(if (unreadCount > 0) "标为已读 ($unreadCount)" else "标为已读") }
                }
                if (!secretDialog && scheduledProvider != null && screen.scheduledItems.isNotEmpty()) {
                    TextButton(onClick = { screen.scheduledQueueOpen = true }) {
                        Text("定时 · ${screen.scheduledItems.size}")
                    }
                }
            }
            ChatHistoryMenu(messages.size, cloudHistory?.loading == true, onRefresh, onLoadCloudLatest,
                onOpenReactionRank?.let { open -> { leaveSearch(); open() } }, if (secretDialog) ({ screen.secretInfoOpen = true }) else null,
                if (!secretDialog && onJumpToMessage != null) ::showPins else null)
        }
    }
    if (pinnedMessageId > 0) PinnedMessageBar(
        messages.firstOrNull { it.id == pinnedMessageId }?.preview ?: pinnedText,
        onJump = { jumpToMessage(pinnedMessageId) },
        onShowAll = if (!secretDialog && onJumpToMessage != null) ::showPins else null
    )
    if (searchOpen) {
        ChatSearchBar(
            key = target, state = screen.search, query = searchQuery, messages = messages,
            matches = searchMatches.size, focused = focusedMatch,
            onChange = { text, filters ->
                if (text != searchQuery || filters != screen.search.filters) {
                    interruptNavigation()
                    screen.search.reset(filters)
                    searchedMessageId = 0
                    searchQuery = text
                }
            },
            onClose = ::closeSearch,
            onStep = ::stepMatch,
            onCancelJump = ::interruptNavigation,
            onCloudJump = if (secretDialog || !chatInView || onJumpToMessage == null) null else ::jumpToSearchMessage
        )
    }
    val isReadOnlyChannel = remember(target, business, business?.permissionState?.revision, business?.permissionState?.ready) {
        if (business == null || business.permissionState?.ready == false || target.dialogId >= 0) false
        else {
            val chat = org.telegram.messenger.MessagesController.getInstance(target.account.slot).getChat(-target.dialogId)
            chat != null && org.telegram.messenger.ChatObject.isChannelAndNotMegaGroup(chat) && !org.telegram.messenger.ChatObject.canPost(chat)
        }
    }
    val collapseReadOnlyComposer = isReadOnlyChannel &&
        draft.text.isEmpty() && draft.replyId == 0 && !draft.hasAttachments && draft.submission.isEmpty()
    // Where there is no composer, its place for errors is missing too.
    val composerShown = screen.selectedIds.isEmpty() && bottomBarMode == ChatBottomBarMode.Normal && !collapseReadOnlyComposer
    val failure = screen.actionError.takeIf { !composerShown }
    (failure ?: screen.feedback)?.let { note ->
        ChatNote(note, failed = failure != null, onClose = { if (failure != null) screen.actionError = null else screen.feedback = null })
    }
    if (result?.isFailure == true) {
        ChatCacheFailure(onRetry ?: onRefresh)
    }
    Surface(historyModifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainer) {
        ChatMediaScope(target, messages, viewer == null) {
        Box(Modifier.fillMaxSize().expressiveChatBackground(MaterialTheme.colorScheme.surfaceContainer)) {
        // The first frame would show the end of the chat, whatever the place is that the list is about to go to.
        val placing = !positionRestored && !loading && result?.isSuccess == true && messages.isNotEmpty()
        LazyColumn(
            Modifier.fillMaxSize().graphicsLayer { alpha = if (placing) 0f else 1f },
            state = position,
            reverseLayout = true,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp)
        ) {
            // No row for newer messages that are still to come: the list would hold on to that row instead of a message.
            if (result?.isSuccess == true && messages.isEmpty() && filling == null) item {
                Column(
                    Modifier.fillMaxWidth().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(ExpressiveIcons.Chat, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
                    Text(
                        if (onLoadCloudLatest != null) "本机暂无消息缓存，可直接从云端拉取。" else "本机暂无消息缓存，可下拉或点击刷新重新加载。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (onLoadCloudLatest != null) {
                        FilledTonalButton(
                            onClick = onLoadCloudLatest,
                            enabled = cloudHistory?.loading != true,
                            shape = RoundedCornerShape(18.dp)
                        ) {
                            Icon(ExpressiveIcons.Cloud, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("从云端拉取消息")
                        }
                    }
                }
            }
            itemsIndexed(
                displayItems,
                key = { _, item -> item.key },
                contentType = { _, item ->
                    when {
                        item is ChatDisplayItem.Album -> "album"
                        item.lead.service -> "service"
                        item.lead.media != null -> "media"
                        else -> "text"
                    }
                }
            ) { index, item ->
                val message = item.lead
                if (item is ChatDisplayItem.Album) {
                    item.items.forEach { albumItem ->
                        LaunchedEffect(albumItem.id, albumItem.media?.file, albumItem.media?.image) {
                            if (albumItem.source != null && albumItem.media != null) {
                                ChatAutoDownloadCoordinator.requestMessageMediaAutoDownload(target.account.slot, albumItem)
                            }
                        }
                    }
                } else {
                    LaunchedEffect(message.id, message.media?.file, message.media?.image) {
                        if (message.source != null && message.media != null) {
                            ChatAutoDownloadCoordinator.requestMessageMediaAutoDownload(target.account.slot, message)
                        }
                    }
                }
                val olderMsg = displayItems.getOrNull(index + 1)?.lead
                val newerMsg = displayItems.getOrNull(index - 1)?.lead
                val showDateDivider = olderMsg == null || chatDayBucket(olderMsg.date) != chatDayBucket(message.date)
                val startsUnread = item.key == dividerKey
                val groupedWithAbove = !item.oldestGap && !showDateDivider && !startsUnread && sameBubbleGroup(olderMsg, message)
                val groupedWithBelow = !message.service && displayItems.getOrNull(index - 1).let { it == null || it.key != dividerKey } && sameBubbleGroup(newerMsg, message)
                val selectableIds = remember(item) { item.allIds.filter { it > 0 } }
                val selectable = selectableIds.isNotEmpty() && !message.service && messageActions != null
                val isSelected = selectableIds.isNotEmpty() && selectableIds.all { it in screen.selectedIds }
                fun toggleSelection() {
                    if (screen.selectedIds.isEmpty()) leaveSearch()
                    screen.selectedIds = if (isSelected) screen.selectedIds - selectableIds.toSet() else screen.selectedIds + selectableIds
                }
                val onHold = if (selectable) ({ toggleSelection() }) else null
                /** Where a tap on a name in this message leads. */
                fun follow(peer: PeerLink?): (() -> Unit)? = when {
                    peer == null -> null
                    multiSelectMode && selectable -> ({ toggleSelection() })
                    peer.messageId > 0 && peer.dialogId == target.dialogId &&
                        (!target.isCommentThread || openPeer == null) -> ({ jumpToMessage(peer.messageId) })
                    openPeer == null -> null
                    else -> ({ openPeer(peer.dialogId, peer.messageId) })
                }
                Column(Modifier.fillMaxWidth().padding(top = if (groupedWithAbove) 3.dp else 10.dp)) {
                if (showDateDivider) {
                    ChatDateDivider(formatChatDatePill(message.date))
                }
                if (startsUnread) UnreadDivider()
                if (item.oldestGap && (index < displayItems.lastIndex || !hasOlder)) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
                        if (onLoadCloudOlder != null && message.id > 0) {
                            FilledTonalButton(
                                onClick = { onLoadCloudOlder(message.id) },
                                enabled = cloudHistory?.loading != true,
                                shape = RoundedCornerShape(16.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Icon(ExpressiveIcons.Cloud, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("部分消息未缓存 · 拉取缺失历史", style = MaterialTheme.typography.labelSmall)
                            }
                        } else {
                            Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                Text("部分历史消息尚未缓存，可拉取云端历史加载", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = if (message.service) Arrangement.Center else if (message.mine) Arrangement.End else Arrangement.Start,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (multiSelectMode && selectable) {
                        Surface(
                            shape = CircleShape,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                            modifier = Modifier.padding(end = 8.dp).size(22.dp).clickable { toggleSelection() }
                        ) {
                            if (isSelected) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(ExpressiveIcons.Check, contentDescription = "已选中", tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(14.dp))
                                }
                            }
                        }
                    }
                    val bubbleShape = groupedBubbleShape(message.mine, message.service, groupedWithAbove, groupedWithBelow)
                    val bubbleColor = when {
                        message.service -> MaterialTheme.colorScheme.surfaceContainerHigh
                        message.mine -> ownBubbleColor(MaterialTheme.colorScheme.primaryContainer)
                        else -> MaterialTheme.colorScheme.surface
                    }
                    val bubbleInk = when {
                        message.service -> MaterialTheme.colorScheme.onSurfaceVariant
                        message.mine -> MaterialTheme.colorScheme.onPrimaryContainer
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                    val bubbleBorder = when {
                        isSelected -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                        item.containsMessage(focusedMatchId) || item.containsMessage(screen.highlightMessageId) -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                        else -> null
                    }
                    val canReply = message.replyable && !message.service && !multiSelectMode &&
                        draft.submission.isEmpty() && !screen.sendReviewActive && composerShown
                    val bubbleActions = remember(item, canReply, messageActions, isSelected) {
                        buildList {
                            if (canReply) {
                                add(CustomAccessibilityAction("回复此消息") {
                                    save(draft.withReply(message.id))
                                    true
                                })
                            }
                            if (messageActions != null && !message.service) {
                                add(CustomAccessibilityAction("打开消息操作") {
                                    screen.actionTarget = message
                                    true
                                })
                            }
                            if (selectable) {
                                add(CustomAccessibilityAction(if (isSelected) "取消选中消息" else "选中消息") {
                                    toggleSelection()
                                    true
                                })
                            }
                        }
                    }
                    val isPureSticker = item !is ChatDisplayItem.Album &&
                        message.media?.isSticker == true &&
                        message.source?.message.isNullOrBlank() &&
                        message.replyPreview.isBlank() &&
                        message.forwarded.isBlank() &&
                        !message.media.spoiler &&
                        message.media.secretTtlSeconds == 0
                    val timeLabel = remember(message.date) { formatBubbleDateTime(message.date) }
                    val transferOnPicture = business != null && item !is ChatDisplayItem.Album && message.media?.transferOnPicture == true
                    val reactionHost = item.messages.reactionHost()
                    val footer: @Composable (bare: Boolean) -> Unit = { bare ->
                        MessageFooter(
                            message = message,
                            members = item.messages,
                            account = target.account,
                            reactions = ownReactions.chips(reactionHost),
                            time = timeLabel,
                            ink = if (bare) MaterialTheme.colorScheme.onSurfaceVariant else bubbleInk,
                            bare = bare,
                            secret = secretDialog,
                            replyEnabled = canReply,
                            retryEnabled = screen.retrying == null,
                            onReact = when {
                                messageActions?.setReactions == null || !messageActions.canReact(reactionHost) -> null
                                multiSelectMode && selectable -> { _ -> toggleSelection() }
                                else -> { reaction -> ownReactions.toggle(reactionHost, reaction, messageActions.maxReactions()) }
                            },
                            onReply = { save(draft.withReply(message.id)) },
                            onActions = if (messageActions != null && !message.service) ({ screen.actionTarget = message }) else null,
                            onComments = if (message.hasComments && onOpenComments != null && !message.service) ({ leaveSearch(); onOpenComments(message) }) else null,
                            onRetry = if (business == null) null else { failed ->
                                if (screen.retrying == null && failed.isOutgoingSubmission(MessageObject.MESSAGE_SEND_STATE_SEND_ERROR)) {
                                    screen.retrying = failed.id
                                    scope.launch {
                                        try { business.retry(failed) }
                                        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                                        catch (failure: Exception) { screen.actionError = failure.message ?: "重试失败，请核对原消息。" }
                                        finally { screen.retrying = null; onRefresh() }
                                    }
                                }
                            }
                        )
                    }
                    Column(
                        modifier = Modifier.widthIn(max = bubbleMaxWidth),
                        horizontalAlignment = if (message.mine) Alignment.End else Alignment.Start
                    ) {
                        if (isPureSticker) {
                            Column(
                                modifier = Modifier
                                    .focusable()
                                    .swipeToReply(
                                        enabled = canReply, consumeOnly = multiSelectMode && selectable,
                                        key = message.id,
                                        onReply = {
                                            if (draft.submission.isEmpty() && screen.selectedIds.isEmpty() && !screen.sendReviewActive) {
                                                save(draft.withReply(message.id))
                                            }
                                        }
                                    )
                                    .semantics(mergeDescendants = false) {
                                        if (bubbleActions.isNotEmpty()) customActions = bubbleActions
                                    },
                                horizontalAlignment = if (message.mine) Alignment.End else Alignment.Start
                            ) {
                                if (message.sender.isNotEmpty() && !message.mine && !groupedWithAbove) {
                                    PeerName(message.sender, follow(message.writer), onHold, Modifier.padding(horizontal = 4.dp, vertical = 2.dp))
                                }
                                FramelessStickerBubbleContainer(
                                    message = message,
                                    accountSlot = target.account.slot,
                                    mine = message.mine,
                                    timeLabel = timeLabel,
                                    selected = isSelected,
                                    onOpenViewer = if (message.media?.file != null || message.media?.image != null) ({
                                        val set = stickerSetOfMessage(message.source)
                                        if (set != null) screen.stickerSetInput = set else showViewer(message.id)
                                    }) else null,
                                    onLongPress = { if (selectable) toggleSelection() else if (messageActions != null) screen.actionTarget = message },
                                    onClickAction = if (multiSelectMode && selectable) ({ toggleSelection() }) else null
                                )
                                if (business != null) {
                                    NativeMessageTransfer(target, message, onRefresh)
                                }
                                footer(true)
                            }
                        } else {
                        Surface(
                            shape = bubbleShape,
                            color = bubbleColor,
                            contentColor = bubbleInk,
                            border = bubbleBorder,
                            modifier = Modifier
                                .fillMaxWidth(if (item is ChatDisplayItem.Album || message.media != null) 1f else 0.99f)
                                .widthIn(max = bubbleMaxWidth)
                                .focusable()
                                .swipeToReply(
                                    enabled = canReply, consumeOnly = multiSelectMode && selectable,
                                    key = message.id,
                                    onReply = {
                                        if (draft.submission.isEmpty() && screen.selectedIds.isEmpty() && !screen.sendReviewActive) {
                                            save(draft.withReply(message.id))
                                        }
                                    }
                                )
                                .semantics(mergeDescendants = false) {
                                    if (bubbleActions.isNotEmpty()) customActions = bubbleActions
                                }
                                .then(
                                if (selectable) Modifier.combinedClickable(
                                    onClick = {
                                        if (multiSelectMode) toggleSelection()
                                    },
                                    onLongClick = { toggleSelection() }
                                ) else Modifier
                            )
                        ) {
                            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (message.sender.isNotEmpty() && !message.service && !message.mine && !groupedWithAbove) {
                                    PeerName(message.sender, follow(message.writer), onHold)
                                }
                                if (item is ChatDisplayItem.Album) {
                                    if (message.forwarded.isNotBlank()) PeerName("转发自 ${message.forwarded}", follow(message.origin), onHold)
                                    if (message.replyPreview.isNotBlank()) ReplyBar(message.replyPreview, follow(message.replied(target.dialogId)), onHold)
                                    CachedAlbumGrid(
                                        items = item.items,
                                        onOpenItem = { openedId -> if (multiSelectMode && selectable) toggleSelection() else showViewer(openedId) },
                                        transfer = if (business != null) ({ tile -> NativeMessageTransfer(target, tile, onRefresh, TransferBadge("")) }) else null
                                    )
                                    val caption = message.source?.message
                                    if (!caption.isNullOrBlank()) {
                                        SpoilerAwareRichText(
                                            messageId = message.id,
                                            text = caption,
                                            entities = message.source.entities.orEmpty(),
                                            hasTextSpoiler = message.hasTextSpoiler,
                                            onEntityClick = entityClickHandler
                                        )
                                    }
                                } else {
                                    CachedMessageContent(
                                        message,
                                        onOpenMedia = {
                                            val set = message.takeIf { it.media?.isSticker == true }?.let { stickerSetOfMessage(it.source) }
                                            when {
                                                multiSelectMode && selectable -> toggleSelection()
                                                set != null -> screen.stickerSetInput = set
                                                screen.openShared(composeContext, message) -> Unit
                                                else -> showViewer(message.id)
                                            }
                                        },
                                        onLongPressMedia = onHold,
                                        audioEnabled = viewer == null,
                                        onOpenReply = follow(message.replied(target.dialogId)),
                                        onOpenOrigin = follow(message.origin),
                                        onEntityClick = entityClickHandler,
                                        onVotePoll = messageActions?.votePoll?.let { vote ->
                                            { optionBytes ->
                                                scope.launch {
                                                    runCatching { vote(message, optionBytes) }
                                                        .onSuccess {
                                                            screen.feedback = if (optionBytes.isEmpty()) "已撤回投票" else "已提交投票"
                                                            screen.actionError = null
                                                            onRefresh()
                                                        }
                                                        .onFailure { screen.actionError = it.message }
                                                }
                                            }
                                        },
                                        accountSlot = target.account.slot,
                                        transfer = if (transferOnPicture) ({
                                            NativeMessageTransfer(target, message, onRefresh, TransferBadge(formattedFileSize(message.source)))
                                        }) else null
                                    )
                                }
                                if (business != null && item !is ChatDisplayItem.Album && !transferOnPicture) NativeMessageTransfer(target, message, onRefresh)
                                footer(false)
                            }
                        }
                        }
                        if (message.inlineKeyboard.isNotEmpty() && !message.service) {
                            InlineKeyboardGrid(
                                messageId = message.id,
                                rows = message.inlineKeyboard,
                                pendingKey = screen.pendingBotCallbackKey,
                                onButtonClick = { rowIdx, colIdx, itemBtn ->
                                    when (val action = itemBtn.action) {
                                        is InlineButtonAction.Callback -> {
                                            if (action.requiresPassword) {
                                                screen.feedback = "该按钮需要两步验证密码确认，当前暂不支持。"
                                            } else if (onBotCallback != null) {
                                                val btnKey = "${message.id}:$rowIdx:$colIdx"
                                                screen.pendingBotCallbackKey = btnKey
                                                scope.launch {
                                                    runCatching { onBotCallback(message, action.data) }
                                                        .onSuccess { res ->
                                                            if (res.alert && !res.message.isNullOrBlank()) {
                                                                screen.botCallbackAlert = res.message
                                                            } else if (!res.message.isNullOrBlank()) {
                                                                screen.feedback = res.message
                                                            }
                                                            res.url?.let { targetUrl ->
                                                                if (openUrl != null) openUrl(targetUrl)
                                                                else screen.feedback = "链接：$targetUrl"
                                                            }
                                                            onRefresh()
                                                        }
                                                        .onFailure { err -> screen.actionError = err.message ?: "回调请求失败" }
                                                    screen.pendingBotCallbackKey = null
                                                }
                                            } else {
                                                screen.feedback = "当前环境不支持回调按钮"
                                            }
                                        }
                                        is InlineButtonAction.Url -> {
                                            if (openUrl != null && action.url.isNotBlank()) openUrl(action.url)
                                            else screen.feedback = "链接：${action.url}"
                                        }
                                        is InlineButtonAction.UrlAuth -> {
                                            val btnKey = "${message.id}:$rowIdx:$colIdx"
                                            screen.pendingBotCallbackKey = btnKey
                                            scope.launch {
                                                when (val outcome = runCatching { nativeRequestUrlAuth(target, message.id, action.buttonId, action.url) }
                                                    .getOrElse { UrlAuthOutcome.Open(action.url) }) {
                                                    is UrlAuthOutcome.Open -> openUrl?.invoke(outcome.url) ?: run { screen.feedback = "链接：${outcome.url}" }
                                                    is UrlAuthOutcome.Ask -> screen.urlAuthPrompt = message.id to outcome
                                                }
                                                screen.pendingBotCallbackKey = null
                                            }
                                        }
                                        is InlineButtonAction.CopyText -> {
                                            runCatching { copyTextToClipboard(composeContext, action.copyText) }
                                                .onSuccess { screen.feedback = "已复制内容" }
                                                .onFailure { screen.actionError = it.message }
                                        }
                                        is InlineButtonAction.SwitchInline -> {
                                            val botUser = runCatching {
                                                val ctrl = MessagesController.getInstance(target.account.slot)
                                                val viaBot = message.source?.via_bot_id ?: 0L
                                                val idToLookup = when {
                                                    viaBot > 0L -> viaBot
                                                    message.senderId > 0L -> message.senderId
                                                    else -> target.dialogId
                                                }
                                                if (idToLookup > 0L) UserObject.getPublicUsername(ctrl.getUser(idToLookup)) else null
                                            }.getOrNull()
                                            val queryText = buildSwitchInlineQuery(botUser, action.query).take(4096)
                                            if (!action.samePeer && onOpenDialogWithDraft != null) {
                                                screen.switchInlinePick = queryText
                                            } else if (action.samePeer) {
                                                screen.inlineQuery = InlineQueryRequest(null, queryText)
                                            } else screen.feedback = "当前页面不支持选择其他会话。"
                                        }
                                        is InlineButtonAction.UserProfile -> {
                                            if (openPeer != null && action.userId > 0L) openPeer(action.userId, 0)
                                            else screen.feedback = "用户 ID：${action.userId}"
                                        }
                                        is InlineButtonAction.Unsupported -> {
                                            screen.feedback = action.reason
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
                }
            }
            if (messages.isNotEmpty()) item("older") {
                val oldestPositiveId = messages.lastOrNull { it.id > 0 }?.id ?: 0
                Box(Modifier.fillMaxWidth().padding(vertical = 4.dp).heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                    if (hasOlder && filling == HistoryPage.Older) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    } else if (hasOlder) {
                        FilledTonalButton(onClick = onOlder, shape = RoundedCornerShape(18.dp)) { Text("加载更早消息") }
                    } else if (onLoadCloudOlder != null && oldestPositiveId > 0 && cloudHistory?.exhausted != true) {
                        FilledTonalButton(
                            onClick = { onLoadCloudOlder(oldestPositiveId) },
                            enabled = cloudHistory?.loading != true,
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
        FloatingDatePill(
            visible = position.isScrollInProgress,
            label = remember(floatingDate) { floatingDate?.let(::formatChatDatePill).orEmpty() },
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp)
        )
        if (result == null || cloudHistory?.loading == true || messages.isEmpty() && filling != null) {
            LinearProgressIndicator(Modifier.align(Alignment.TopCenter).fillMaxWidth())
        } else if (filling == HistoryPage.Newer) {
            LinearProgressIndicator(Modifier.align(Alignment.BottomCenter).fillMaxWidth())
        }
        Column(
            Modifier.align(Alignment.BottomEnd).padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (chatInView && !multiSelectMode) {
                UnreadJumpButtons(target, screen, ::leaveSearch, { screen.feedback = it }) { unread ->
                    requestJump(unread.id, fromSearch = false, unread = unread.message)
                }
            }
            if (showScrollToBottom) {
                BadgedBox(
                    badge = {
                        if (waiting > 0) {
                            Badge { Text(if (waiting > 999) "999+" else waiting.toString()) }
                        }
                    }
                ) {
                    SmallFloatingActionButton(
                        onClick = {
                            if (hasNewer && onLatest != null) {
                                returnToLatest()
                            } else {
                                interruptNavigation()
                                // New messages that came in further down are not skipped: the first tap goes to them.
                                val unseen = readMark?.let { firstUnreadRow(displayItems, it, secretDialog) } ?: -1
                                scope.launch {
                                    if (unseen >= 0 && unseen < position.firstVisibleItemIndex - 1) position.showFromTop(unseen, animate = !reducedMotion)
                                    else scrollToIndex(0)
                                }
                            }
                        },
                        shape = CircleShape,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    ) {
                        Icon(ExpressiveIcons.ArrowDown, contentDescription = "滚动到底部", modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
        }
        }
    }
    if (multiSelectMode && messageActions != null) {
        ChatSelectionBar(screen, selectedMessages, messageActions)
    } else if (bottomBarMode != ChatBottomBarMode.Normal) {
        ChatMembershipBar(screen, bottomBarMode, scope, onJoinChannel, onBotStart)
    } else {
    if (collapseReadOnlyComposer) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
            tonalElevation = 1.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "只读频道 · 仅管理员可发布消息",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    } else {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        tonalElevation = 2.dp
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(top = 6.dp, bottom = 4.dp)
                .onPreviewKeyEvent { keyEvent ->
                    if (keyEvent.type == KeyEventType.KeyDown) {
                        when {
                            keyEvent.key == Key.Escape -> {
                                when {
                                    screen.emojiPanelOpen -> { screen.emojiPanelOpen = false; true }
                                    screen.replyKeyboardOpen -> { screen.replyKeyboardOpen = false; true }
                                    searchOpen -> { closeSearch(); true }
                                    screen.selectedIds.isNotEmpty() -> { screen.selectedIds = emptySet(); true }
                                    else -> false
                                }
                            }
                            keyEvent.key == Key.Enter && keyEvent.isCtrlPressed -> {
                                if (business != null && draft.submission.isEmpty() && (draft.text.isNotBlank() || draft.hasAttachments)) {
                                    screen.externalDraftToSend = draft
                                    screen.externalSendNonce++
                                    true
                                } else false
                            }
                            else -> false
                        }
                    } else false
                }
        ) {
            if (draft.replyId != 0 && draft.submission.isEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(3.dp).height(26.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.primary))
                        Spacer(Modifier.width(8.dp))
                        val source = messages.firstOrNull { it.id == draft.replyId }
                        val quote = draftQuoteText(draft, source?.source?.message)
                        Text(
                            if (source == null || !source.replyable) "回复源不在当前缓存"
                            else if (quote != null) "引用：「$quote」" else "回复：${source.text}",
                            Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        TextButton(onClick = { save(draft.withReply(0)) }) { Text("取消回复") }
                    }
                }
            }
            if (store.writeFailed) TextButton(onClick = { store.flush() }, modifier = Modifier.padding(horizontal = 12.dp)) { Text("草稿保存失败，点此重试") }
            if (screen.tooLong) {
                val activeLimit = composerTextLimit(target.account.slot, draft.hasAttachments)
                Text("草稿最多 $activeLimit 字符，原内容已保留", Modifier.padding(horizontal = 16.dp, vertical = 2.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            screen.actionError?.let {
                Text(it, Modifier.padding(horizontal = 12.dp, vertical = 2.dp), maxLines = 3, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (business != null) {
                NativeChatActions(
                    key = target,
                    screen = screen,
                    draft = draft,
                    store = store,
                    business = business,
                    confirmBeforeSend = confirmBeforeSend,
                    tooLong = screen.tooLong,
                    onTooLongChange = { screen.tooLong = it },
                    onDraft = ::save,
                    onRefresh = onRefresh,
                    onSendReviewChange = { screen.sendReviewActive = it },
                    onTextEdited = { screen.textEditRevision++ },
                    hasStickerProvider = stickerProvider != null,
                    emojiPanelOpen = screen.emojiPanelOpen,
                    onToggleEmojiPanel = {
                        screen.emojiPanelOpen = !screen.emojiPanelOpen
                        if (screen.emojiPanelOpen) screen.replyKeyboardOpen = false
                    },
                    replyKeyboardPlaceholder = activeReplyKeyboard?.placeholder.orEmpty(),
                    hasReplyKeyboard = activeReplyKeyboard != null,
                    replyKeyboardOpen = screen.replyKeyboardOpen,
                    onToggleReplyKeyboard = {
                        screen.replyKeyboardOpen = !screen.replyKeyboardOpen
                        if (screen.replyKeyboardOpen) screen.emojiPanelOpen = false
                    },
                    externalSendNonce = screen.externalSendNonce,
                    externalDraftToSend = screen.externalDraftToSend,
                    onExternalSendConsumed = { screen.externalDraftToSend = null },
                    cursorState = composerCursor
                )
            } else {
                Text("本机草稿 · 不发送或同步", Modifier.padding(horizontal = 16.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = draft.text,
                    onValueChange = { screen.tooLong = it.length > 4096; if (!screen.tooLong) save(draft.copy(text = it)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    placeholder = { Text(if (draft.hasAttachments) "添加媒体说明…" else "写点什么…") },
                    enabled = draft.submission.isEmpty(),
                    maxLines = 3,
                    shape = RoundedCornerShape(26.dp),
                    isError = screen.tooLong,
                    leadingIcon = if (stickerProvider != null) ({
                        IconButton(
                            enabled = draft.submission.isEmpty(),
                            onClick = { screen.emojiPanelOpen = !screen.emojiPanelOpen }
                        ) {
                            Icon(
                                ExpressiveIcons.Emoji,
                                contentDescription = if (screen.emojiPanelOpen) "收起表情面板" else "打开表情与贴纸面板",
                                tint = if (screen.emojiPanelOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }) else null,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surface,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                    )
                )
            }
            if (screen.emojiPanelOpen && stickerProvider != null) {
                CompositionLocalProvider(LocalChatMediaActive provides (LocalChatMediaActive.current && viewer == null)) {
                    ChatEmojiStickerPanel(
                        provider = stickerProvider,
                        onInsertEmoji = { emoji ->
                            val before = draft.composerText
                            val selection = if (business == null) TextRange(before.length) else composerCursor.selection
                            val (nextText, nextSel) = insertAtSelection(before, selection, emoji)
                            screen.tooLong = nextText.length > composerTextLimit(target.account.slot, draft.hasAttachments && draft.submission.isEmpty())
                            if (!screen.tooLong) {
                                composerCursor.pendingSelection = nextSel
                                if (nextText != before) screen.textEditRevision++
                                save(draft.withComposerText(nextText))
                            }
                        },
                        onStickerSent = { msg ->
                            screen.feedback = msg
                            onRefresh()
                        },
                        onClose = { screen.emojiPanelOpen = false },
                        confirmBeforeSend = confirmBeforeSend,
                        confirmationTarget = if (target.isCommentThread) business?.destination else null,
                        replyToId = if (draft.submission.isEmpty()) draft.replyId else 0
                    )
                }
            } else if (screen.replyKeyboardOpen && activeReplyKeyboard != null) {
                ReplyKeyboardPanel(
                    keyboard = activeReplyKeyboard,
                    enabled = draft.submission.isEmpty() && !screen.keyboardSending,
                    onButtonTap = { btn ->
                        when {
                            !btn.isSupported -> screen.feedback = btn.unsupportedHint ?: "暂不支持该快捷键盘按钮"
                            business == null -> save(draft.copy(text = btn.text.take(4096), entitySpans = emptyList()))
                            confirmBeforeSend -> screen.keyboardConfirm = activeReplyKeyboard to btn.text
                            else -> sendKeyboardButton(activeReplyKeyboard, btn.text)
                        }
                    },
                    onDismiss = {
                        screen.dismissedReplyKeyboardMsgId = activeReplyKeyboard.messageId
                        screen.replyKeyboardOpen = false
                    }
                )
            }
        }
    }
    }
    }
}
