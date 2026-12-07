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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.*
import java.io.File
import java.text.DateFormat
import java.util.Date

internal fun shouldAutoMarkDialogRead(
    enabled: Boolean,
    mediaActive: Boolean,
    hasNewer: Boolean,
    firstVisibleItemIndex: Int,
    unreadCount: Int,
    unreadMark: Boolean,
    latestMessageId: Int,
    lastAutoMarkedKey: String
): Boolean {
    if (!enabled || !mediaActive || hasNewer) return false
    if (firstVisibleItemIndex > 1) return false
    if (unreadCount <= 0 && !unreadMark) return false
    val markKey = "$latestMessageId:$unreadCount:$unreadMark"
    return markKey != lastAutoMarkedKey
}

@Composable internal fun ColumnScope.CachedChat(
    selection: ChatSelection,
    store: ChatDraftStore,
    autoOpenSearch: Boolean = false,
    onOpenReactionRank: ((List<CachedMessage>) -> Unit)? = null,
    onOpenComments: ((CachedMessage) -> Unit)? = null,
    onOpenUsername: ((String) -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    onOpenUserProfile: ((Long) -> Unit)? = null,
    onRegisterBackHandler: ((() -> Boolean)?) -> Unit = {},
    onAccountGone: () -> Unit
) {
    val account = selection.account
    var generation by remember { mutableIntStateOf(0) }
    var topicId by rememberSaveable(selection) { mutableLongStateOf(0) }
    val pulse = remember(selection) { Channel<Unit>(Channel.CONFLATED) }
    LaunchedEffect(pulse) {
        for (ignored in pulse) {
            delay(120)
            generation++
        }
    }
    DisposableEffect(account, selection.dialogId) {
        val center = NotificationCenter.getInstance(account.slot)
        val events = intArrayOf(NotificationCenter.dialogsNeedReload, NotificationCenter.didReceiveNewMessages,
            NotificationCenter.replaceMessagesObjects, NotificationCenter.messagesDeleted, NotificationCenter.appDidLogout,
            NotificationCenter.topicsDidLoaded, NotificationCenter.updateInterfaces, NotificationCenter.updateMessageMedia,
            NotificationCenter.fileLoaded, NotificationCenter.fileLoadFailed, NotificationCenter.messageReceivedByServer,
            NotificationCenter.messageSendError, NotificationCenter.chatInfoDidLoad, NotificationCenter.userInfoDidLoad,
            NotificationCenter.blockedUsersDidLoad, NotificationCenter.channelRightsUpdated,
            NotificationCenter.contentSettingsLoaded)
        val observer = NotificationCenter.NotificationCenterDelegate { id, _, args ->
            val relevant = when (id) {
                NotificationCenter.didReceiveNewMessages,
                NotificationCenter.replaceMessagesObjects -> (args.getOrNull(0) as? Long) == selection.dialogId
                NotificationCenter.messagesDeleted -> {
                    val channelId = args.getOrNull(1) as? Long ?: 0L
                    channelId == 0L || channelId == -selection.dialogId
                }
                NotificationCenter.chatInfoDidLoad -> {
                    val full = args.getOrNull(0) as? org.telegram.tgnet.TLRPC.ChatFull
                    full == null || full.id == -selection.dialogId
                }
                NotificationCenter.userInfoDidLoad -> {
                    val uid = args.getOrNull(0) as? Long
                    uid == null || uid == selection.dialogId
                }
                else -> true
            }
            if (relevant) pulse.trySend(Unit)
        }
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
        val initialPermReady = remember(target) { isPermissionMetadataCached(target, metadata) }
        val permissions = remember(target) {
            ChatPermissions({ permissionIdentityValid(target) }, initialReady = initialPermReady) {
                loadPermissionMetadata(target, metadata)
            }
        }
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
        var botStartConsumed by rememberSaveable(target) { mutableStateOf(false) }
        val unjoinedMode = remember(target, generation) { readUnjoinedChannelMode(target) }
        val isBotPeer = remember(target, generation) {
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
        LaunchedEffect(generation) {
            if (history.initialized) {
                history.refresh()
            } else {
                val initialAnchor = if (selection.initialAnchorId > 0) selection.initialAnchorId
                else runCatching { store.read(target).anchor }.getOrDefault(0)
                history.open(initialAnchor)
            }
        }
        // Automatically pull one read-only cloud page when a real chat has sparse local cache.
        LaunchedEffect(target, mediaActive, history.initialized, history.loading, history.messages.size, history.hasOlder) {
            if (mediaActive && history.initialized && !history.loading && !cloudHistory.autoLoaded && !cloudHistory.loading &&
                history.messages.size < 15 && !history.hasOlder && permissionIdentityValid(target)) {
                if (cloudHistory.load(0, 30, markAuto = true)) history.refresh()
            }
        }
        val (unreadCount, unreadMark) = remember(target, generation) { nativeDialogUnreadState(target) }
        val pinnedMessageId = remember(target, generation, permissions.ready) { readNativePinnedMessageId(target, metadata) }
        val stickerProvider = remember(target) { nativeStickerPanelProvider(target) }
        val scheduledProvider = remember(target) { nativeScheduledMessagesProvider(target) }
        val livePrefs = rememberExpressivePreferences()
        val isBroadcastChannel = remember(target, generation) {
            if (selection.kind != PeerKind.Channel || selection.dialogId >= 0) false
            else {
                val chat = MessagesController.getInstance(account.slot).getChat(-selection.dialogId)
                chat != null && ChatObject.isChannelAndNotMegaGroup(chat)
            }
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
            pinnedMessageId = pinnedMessageId,
            autoOpenSearch = autoOpenSearch,
            onJumpToMessage = { msgId -> scope.launch { history.open(msgId) } },
            onOpenUsername = onOpenUsername,
            onOpenUrl = onOpenUrl,
            stickerProvider = stickerProvider,
            scheduledProvider = scheduledProvider,
            onOpenReactionRank = if (isBroadcastChannel && onOpenReactionRank != null) ({ onOpenReactionRank(history.messages) }) else null,
            onOpenComments = if (isBroadcastChannel) onOpenComments else null,
            onRegisterBackHandler = onRegisterBackHandler,
            confirmBeforeSend = livePrefs.confirmBeforeSend,
            autoMarkReadEnabled = livePrefs.autoMarkRead,
            onAutoMarkAsRead = {
                val newest = history.messages.firstOrNull { it.id > 0 }
                nativeMarkDialogAsRead(target, newest?.id ?: 0, newest?.date ?: 0)
                generation++
            },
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
                nativeSendBotStart(target, selection.botStartParam)
                botStartConsumed = true
                history.refresh()
                generation++
            },
            onBotCallback = { msg, data -> nativeSendBotCallback(target, msg.id, data) },
            onOpenUserProfile = onOpenUserProfile,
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

@OptIn(ExperimentalFoundationApi::class)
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
    pinnedMessageId: Int = 0,
    pinnedMessagePreview: String = "",
    autoOpenSearch: Boolean = false,
    onJumpToMessage: ((Int) -> Unit)? = null,
    onOpenUsername: ((String) -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    stickerProvider: StickerPanelProvider? = null,
    scheduledProvider: ScheduledMessagesProvider? = null,
    onOpenReactionRank: (() -> Unit)? = null,
    onOpenComments: ((CachedMessage) -> Unit)? = null,
    onRegisterBackHandler: ((() -> Boolean)?) -> Unit = {},
    confirmBeforeSend: Boolean = false,
    autoMarkReadEnabled: Boolean = false,
    onAutoMarkAsRead: (() -> Unit)? = null,
    onTypingActivity: ((Boolean) -> Unit)? = null,
    bottomBarMode: ChatBottomBarMode = ChatBottomBarMode.Normal,
    onJoinChannel: (suspend () -> String)? = null,
    onBotStart: (suspend () -> Unit)? = null,
    onBotCallback: (suspend (CachedMessage, ByteArray) -> BotCallbackResult)? = null,
    onOpenUserProfile: ((Long) -> Unit)? = null,
    onRefresh: () -> Unit
) {
    val restored = remember(target) { runCatching { store.read(target) } }
    if (restored.isFailure) {
        Text("本机草稿读取失败，已保留原数据。请返回后重试。", Modifier.padding(16.dp))
        return
    }
    var draft by remember(target) { mutableStateOf(restored.getOrThrow()) }
    var tooLong by remember(target) { mutableStateOf(false) }
    var viewer by rememberSaveable(target) { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    var retrying by remember(target) { mutableStateOf<Int?>(null) }
    var actionError by remember(target) { mutableStateOf<String?>(null) }
    var feedback by remember(target) { mutableStateOf<String?>(null) }
    var actionTarget by remember(target) { mutableStateOf<CachedMessage?>(null) }
    var searchOpen by rememberSaveable(target) { mutableStateOf(autoOpenSearch) }
    LaunchedEffect(autoOpenSearch) { if (autoOpenSearch) searchOpen = true }
    var searchQuery by rememberSaveable(target) { mutableStateOf("") }
    var matchCursor by remember(target, searchQuery) { mutableIntStateOf(0) }
    var selectedIds by remember(target) { mutableStateOf<Set<Int>>(emptySet()) }
    var batchForwardOpen by remember(target) { mutableStateOf(false) }
    var batchDeleteOpen by remember(target) { mutableStateOf(false) }
    var highlightMessageId by remember(target) { mutableStateOf<Int?>(null) }
    var pendingJumpId by remember(target) { mutableStateOf<Int?>(null) }
    var emojiPanelOpen by remember(target) { mutableStateOf(false) }
    var replyKeyboardOpen by remember(target) { mutableStateOf(false) }
    var dismissedReplyKeyboardMsgId by remember(target) { mutableIntStateOf(0) }
    var sendReviewActive by remember(target) { mutableStateOf(false) }
    var scheduledItems by remember(target) { mutableStateOf<List<ScheduledMessageItem>>(emptyList()) }
    var scheduledQueueOpen by remember(target) { mutableStateOf(false) }
    var scheduledRefreshNonce by remember(target) { mutableIntStateOf(0) }
    var pendingBotCallbackKey by remember(target) { mutableStateOf<String?>(null) }
    var botCallbackAlert by remember(target) { mutableStateOf<String?>(null) }
    var specialBarBusy by remember(target) { mutableStateOf(false) }
    var specialBarNotice by remember(target) { mutableStateOf<String?>(null) }
    var externalSendNonce by remember(target) { mutableIntStateOf(0) }
    var externalDraftToSend by remember(target) { mutableStateOf<LocalChatDraft?>(null) }
    val composeContext = LocalContext.current
    fun save(next: LocalChatDraft) { store.write(target, next); draft = next }

    // Debounced native draft sync (1.5s) and flush on dispose (respects non-simple native draft guard).
    val latestDraft by rememberUpdatedState(draft)
    val latestBusiness by rememberUpdatedState(business)
    LaunchedEffect(draft.text, draft.replyId, draft.submission, business, sendReviewActive) {
        if (business?.syncNativeDraft != null && draft.submission.isEmpty() && !sendReviewActive) {
            delay(1500)
            business.syncNativeDraft.invoke(draft.text, draft.replyId)
        }
    }
    DisposableEffect(target) {
        onDispose {
            store.flush()
            val d = latestDraft
            if (d.submission.isEmpty()) {
                latestBusiness?.syncNativeDraft?.invoke(d.text, d.replyId)
            }
        }
    }

    // Register back press handler priority: viewer -> emoji/reply panels -> multi-select -> in-chat search
    DisposableEffect(target) {
        onRegisterBackHandler {
            when {
                viewer != null -> { viewer = null; true }
                emojiPanelOpen -> { emojiPanelOpen = false; true }
                replyKeyboardOpen -> { replyKeyboardOpen = false; true }
                selectedIds.isNotEmpty() -> { selectedIds = emptySet(); true }
                searchOpen -> { searchOpen = false; searchQuery = ""; true }
                else -> false
            }
        }
        onDispose { onRegisterBackHandler(null) }
    }

    val typingCallback by rememberUpdatedState(onTypingActivity)
    var typingSent by remember(target) { mutableStateOf(false) }
    LaunchedEffect(target, draft.text, draft.submission, business, bottomBarMode) {
        if (business == null || bottomBarMode != ChatBottomBarMode.Normal || draft.text.isBlank() || draft.submission.isNotEmpty()) {
            if (typingSent) {
                typingSent = false
                typingCallback?.invoke(false)
            }
            return@LaunchedEffect
        }
        typingSent = true
        while (isActive) {
            typingCallback?.invoke(true)
            delay(4000)
        }
    }
    DisposableEffect(target) {
        onDispose {
            if (typingSent) typingCallback?.invoke(false)
        }
    }

    LaunchedEffect(highlightMessageId) {
        if (highlightMessageId != null) {
            delay(2000)
            highlightMessageId = null
        }
    }

    var lastMessages by remember(target) { mutableStateOf(emptyList<CachedMessage>()) }
    val messages = result?.getOrNull() ?: lastMessages
    SideEffect { if (result?.isSuccess == true) lastMessages = messages }
    val displayItems = remember(messages) { buildChatDisplayItems(messages) }
    val activeReplyKeyboard = remember(messages) { resolveActiveReplyKeyboard(messages) }
    LaunchedEffect(activeReplyKeyboard?.messageId) {
        val kb = activeReplyKeyboard
        if (kb == null) {
            replyKeyboardOpen = false
        } else if (kb.messageId != dismissedReplyKeyboardMsgId && !kb.singleUse) {
            replyKeyboardOpen = true
        }
    }

    val mediaActiveForRead = LocalChatMediaActive.current
    LaunchedEffect(target, scheduledProvider, mediaActiveForRead, scheduledRefreshNonce) {
        if (scheduledProvider != null && mediaActiveForRead) {
            runCatching { scheduledProvider.load() }.onSuccess { scheduledItems = it }
        }
    }
    var lastAutoMarkedKey by remember(target) { mutableStateOf("") }
    val latestPositiveId = messages.firstOrNull { it.id > 0 }?.id ?: 0
    val autoMarkCallback by rememberUpdatedState(onAutoMarkAsRead)
    LaunchedEffect(autoMarkReadEnabled, mediaActiveForRead, hasNewer, position.firstVisibleItemIndex, unreadCount, unreadMark, latestPositiveId) {
        val trigger = autoMarkCallback ?: return@LaunchedEffect
        if (shouldAutoMarkDialogRead(autoMarkReadEnabled, mediaActiveForRead, hasNewer, position.firstVisibleItemIndex, unreadCount, unreadMark, latestPositiveId, lastAutoMarkedKey)) {
            delay(600)
            if (shouldAutoMarkDialogRead(autoMarkReadEnabled, mediaActiveForRead, hasNewer, position.firstVisibleItemIndex, unreadCount, unreadMark, latestPositiveId, lastAutoMarkedKey)) {
                lastAutoMarkedKey = "$latestPositiveId:$unreadCount:$unreadMark"
                runCatching { trigger() }
            }
        }
    }

    // Auto-unlock composer once a real submission is confirmed in local/server messages (keeps safety banner on crash/error or mock tests).
    var preSubmissionIds by remember(target) { mutableStateOf<Set<Int>?>(null) }
    LaunchedEffect(draft.submission) {
        if (draft.submission.isEmpty()) {
            preSubmissionIds = null
        } else if (preSubmissionIds == null) {
            preSubmissionIds = messages.map { it.id }.toSet()
        }
    }
    LaunchedEffect(messages, draft.submission, business) {
        val token = draft.submission
        val baseline = preSubmissionIds
        if (token.isNotEmpty() && business != null) {
            val confirmed = messages.any { msg ->
                val tokenMatch = msg.source?.params?.get("expressive_submission") == token &&
                    msg.sendState != MessageObject.MESSAGE_SEND_STATE_SEND_ERROR
                val freshSent = baseline != null && msg.mine && msg.id > 0 &&
                    msg.sendState == MessageObject.MESSAGE_SEND_STATE_SENT && msg.id !in baseline
                tokenMatch || freshSent
            }
            if (confirmed) {
                runCatching { store.nextDraft(target) }.onSuccess { next ->
                    draft = next
                    preSubmissionIds = null
                }
            }
        }
    }

    // Auto-scroll to bottom when new message arrives and user is already at bottom (or just sent a message)
    var prevTopId by remember(target) { mutableIntStateOf(0) }
    LaunchedEffect(messages.firstOrNull()?.id) {
        val top = messages.firstOrNull()
        val topId = top?.id ?: 0
        if (prevTopId != 0 && topId != 0 && topId != prevTopId && !hasNewer &&
            (position.firstVisibleItemIndex <= 1 || top?.mine == true)
        ) {
            position.animateScrollToItem(0)
        }
        prevTopId = topId
    }

    // Complete pending jump after history.open(msgId) reloads messages
    LaunchedEffect(displayItems, pendingJumpId) {
        val jumpId = pendingJumpId ?: return@LaunchedEffect
        val idx = displayItems.indexOfFirst { jumpId in it.allIds }
        if (idx >= 0) {
            position.animateScrollToItem(idx + if (hasNewer) 1 else 0)
            highlightMessageId = jumpId
            pendingJumpId = null
        }
    }

    fun jumpToMessage(msgId: Int) {
        if (msgId <= 0) return
        val idx = displayItems.indexOfFirst { msgId in it.allIds }
        if (idx >= 0) {
            highlightMessageId = msgId
            scope.launch { position.animateScrollToItem(idx + if (hasNewer) 1 else 0) }
        } else if (onJumpToMessage != null) {
            pendingJumpId = msgId
            onJumpToMessage(msgId)
        } else {
            feedback = "原消息未缓存，可先拉取云端历史"
        }
    }

    val entityClickHandler: (MessageEntityClick) -> Unit = { click ->
        when (click) {
            is MessageEntityClick.Hashtag -> {
                searchOpen = true
                searchQuery = click.tag
                matchCursor = 0
            }
            is MessageEntityClick.BotCommand -> {
                if (draft.submission.isEmpty()) {
                    val nextText = if (draft.text.isBlank()) click.command else "${draft.text.trimEnd()} ${click.command}"
                    if (nextText.length <= 4096) save(draft.copy(text = nextText))
                }
            }
            is MessageEntityClick.Username -> {
                if (onOpenUsername != null) onOpenUsername(click.username)
                else feedback = "已点击 @${click.username}"
            }
            is MessageEntityClick.Url -> {
                if (onOpenUrl != null) onOpenUrl(click.url)
                else feedback = "链接：${click.url}"
            }
        }
    }

    val reducedMotion = LocalReducedMotion.current
    val bubbleMaxWidth = expressiveBubbleMaxWidth(LocalExpressiveWindowClass.current)
    suspend fun scrollToIndex(idx: Int) {
        if (reducedMotion) position.scrollToItem(idx) else position.animateScrollToItem(idx)
    }

    val selectedMessages = remember(messages, selectedIds) { messages.filter { it.id in selectedIds } }
    val multiSelectMode = selectedIds.isNotEmpty()
    val showScrollToBottom by remember(position, hasNewer) {
        derivedStateOf { position.firstVisibleItemIndex > 2 || hasNewer }
    }
    val searchMatches = remember(displayItems, searchOpen, searchQuery) {
        val needle = searchQuery.trim()
        if (!searchOpen || needle.isEmpty()) emptyList()
        else displayItems.mapIndexedNotNull { idx, item ->
            val msg = item.lead
            val hit = msg.text.contains(needle, ignoreCase = true) ||
                msg.sender.contains(needle, ignoreCase = true) ||
                msg.forwarded.contains(needle, ignoreCase = true) ||
                msg.replyPreview.contains(needle, ignoreCase = true) ||
                (msg.media?.title?.contains(needle, ignoreCase = true) == true)
            if (hit) idx else null
        }
    }
    val focusedMatchIndex = searchMatches.getOrNull(matchCursor.coerceIn(0, (searchMatches.size - 1).coerceAtLeast(0)))
    val focusedMatchId = focusedMatchIndex?.let { displayItems.getOrNull(it)?.lead?.id }
    LaunchedEffect(searchOpen, searchQuery, focusedMatchIndex) {
        if (searchOpen && focusedMatchIndex != null) {
            position.animateScrollToItem(focusedMatchIndex + if (hasNewer) 1 else 0)
        }
    }
    var positionRestored by remember(target) { mutableStateOf(false) }
    LaunchedEffect(result) {
        if (!positionRestored && result?.isSuccess == true && displayItems.isNotEmpty()) {
            val index = displayItems.indexOfFirst { draft.anchor in it.allIds }
            position.scrollToItem(index.coerceAtLeast(0) + if (hasNewer) 1 else 0, if (index < 0) 0 else draft.offset)
            positionRestored = true
        }
    }
    val floatingDateLabel by remember(position, displayItems, hasNewer) {
        derivedStateOf {
            val offset = if (hasNewer) 1 else 0
            val topVisible = position.layoutInfo.visibleItemsInfo.lastOrNull { it.key is Int }
            val idx = topVisible?.let { it.index - offset } ?: -1
            displayItems.getOrNull(idx)?.lead?.date?.let(::formatChatDatePill).orEmpty()
        }
    }
    LaunchedEffect(positionRestored) {
        if (positionRestored) snapshotFlow {
            val visible = position.layoutInfo.visibleItemsInfo
            val first = visible.firstOrNull { it.index == position.firstVisibleItemIndex }
            val scrollOffset = position.firstVisibleItemScrollOffset
            if (first != null && first.size > 0 && scrollOffset > first.size / 2) {
                visible.firstOrNull { it.index == position.firstVisibleItemIndex + 1 }?.let { it.key to 0 }
                    ?: (first.key to scrollOffset)
            } else {
                first?.key to scrollOffset
            }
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
    viewer?.let {
        LocalMediaViewer(
            messages = messages,
            selected = it,
            protectedChat = MessagesController.getInstance(target.account.slot).getChat(-target.dialogId)?.noforwards == true,
            accountSlot = target.account.slot,
            canExport = { msg -> messageActions?.canExportMedia?.invoke(msg) ?: true },
            onOpenExternal = messageActions?.openExternal,
            onSaveToLocal = messageActions?.saveMedia
        ) { viewer = null }
    }
    botCallbackAlert?.let { alertMsg ->
        AlertDialog(
            onDismissRequest = { botCallbackAlert = null },
            title = { Text("机器人提示") },
            text = { Text(alertMsg) },
            confirmButton = { TextButton(onClick = { botCallbackAlert = null }) { Text("确定") } }
        )
    }
    if (scheduledQueueOpen && scheduledProvider != null) {
        ChatScheduledQueueDialog(
            provider = scheduledProvider,
            initialItems = scheduledItems,
            onChanged = { scheduledItems = it },
            onFeedback = { feedback = it; actionError = null },
            onDismiss = { scheduledQueueOpen = false }
        )
    }
    if (messageActions != null) {
        MessageActionDialogs(
            selectedMessage = actionTarget,
            actions = messageActions,
            canReply = draft.submission.isEmpty(),
            onReply = { save(draft.copy(replyId = it.id)) },
            onFeedback = { feedback = it; actionError = null },
            onRefresh = onRefresh,
            onDismiss = { actionTarget = null },
            pinnedMessageId = pinnedMessageId,
            onEnterMultiSelect = { msg -> selectedIds = setOf(msg.id) }
        )
        if (batchForwardOpen && selectedMessages.isNotEmpty()) {
            BatchForwardDialog(
                messages = selectedMessages,
                actions = messageActions,
                onFeedback = { feedback = it; actionError = null },
                onDone = { batchForwardOpen = false; selectedIds = emptySet(); onRefresh() },
                onDismiss = { batchForwardOpen = false }
            )
        }
        if (batchDeleteOpen && selectedMessages.isNotEmpty()) {
            BatchDeleteDialog(
                messages = selectedMessages,
                actions = messageActions,
                onFeedback = { feedback = it; actionError = null },
                onDone = { batchDeleteOpen = false; selectedIds = emptySet(); onRefresh() },
                onDismiss = { batchDeleteOpen = false }
            )
        }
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
                if (onOpenReactionRank != null) {
                    TextButton(
                        onClick = onOpenReactionRank,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Icon(ExpressiveIcons.Trophy, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Reaction 排行")
                    }
                }
                if (scheduledProvider != null && scheduledItems.isNotEmpty()) {
                    TextButton(
                        onClick = { scheduledQueueOpen = true },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text("定时 · ${scheduledItems.size}")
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
    if (pinnedMessageId > 0) {
        val pinnedMsg = messages.firstOrNull { it.id == pinnedMessageId }
        val pinnedLabel = pinnedMsg?.text?.replace('\n', ' ')?.take(80)?.ifBlank { "媒体消息" }
            ?: pinnedMessagePreview.ifBlank { "置顶消息 #$pinnedMessageId" }
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.fillMaxWidth().clickable(onClickLabel = "跳转到置顶消息") { jumpToMessage(pinnedMessageId) }
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(ExpressiveIcons.Pin, contentDescription = "置顶消息", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                Text(
                    "置顶：$pinnedLabel",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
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
        Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize(),
            state = position,
            reverseLayout = true,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp)
        ) {
            if (hasNewer) item("newer") {
                Box(Modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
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
                        if (onLoadCloudLatest != null) "本机暂无消息缓存，可直接从云端拉取。" else "本机暂无消息缓存，可下拉或点击刷新重新加载。",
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
                            if (albumItem.source != null && albumItem.media != null && albumItem.id > 0) {
                                ChatAutoDownloadCoordinator.requestMessageMediaAutoDownload(target.account.slot, albumItem)
                            }
                        }
                    }
                } else {
                    LaunchedEffect(message.id, message.media?.file, message.media?.image) {
                        if (message.source != null && message.media != null && message.id > 0) {
                            ChatAutoDownloadCoordinator.requestMessageMediaAutoDownload(target.account.slot, message)
                        }
                    }
                }
                val olderMsg = displayItems.getOrNull(index + 1)?.lead
                val newerMsg = displayItems.getOrNull(index - 1)?.lead
                val showDateDivider = olderMsg == null || chatDayBucket(olderMsg.date) != chatDayBucket(message.date)
                val groupedWithAbove = !item.oldestGap && !showDateDivider && sameBubbleGroup(olderMsg, message)
                val groupedWithBelow = !message.service && sameBubbleGroup(newerMsg, message)
                val selectableIds = remember(item) { item.allIds.filter { it > 0 } }
                val selectable = selectableIds.isNotEmpty() && !message.service && messageActions != null
                val isSelected = selectableIds.isNotEmpty() && selectableIds.all { it in selectedIds }
                fun toggleSelection() {
                    selectedIds = if (isSelected) selectedIds - selectableIds.toSet() else selectedIds + selectableIds
                }
                Column(Modifier.fillMaxWidth().padding(top = if (groupedWithAbove) 3.dp else 10.dp)) {
                if (showDateDivider) {
                    ChatDateDivider(formatChatDatePill(message.date))
                }
                if (item.oldestGap) {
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
                        message.mine -> MaterialTheme.colorScheme.primaryContainer
                        else -> MaterialTheme.colorScheme.surface
                    }
                    val bubbleInk = when {
                        message.service -> MaterialTheme.colorScheme.onSurfaceVariant
                        message.mine -> MaterialTheme.colorScheme.onPrimaryContainer
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                    val bubbleBorder = when {
                        isSelected -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                        focusedMatchId in item.allIds || highlightMessageId in item.allIds -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                        else -> null
                    }
                    val bubbleActions = remember(item, draft.submission, messageActions, isSelected) {
                        buildList {
                            if (message.replyable && draft.submission.isEmpty()) {
                                add(CustomAccessibilityAction("回复此消息") {
                                    save(draft.copy(replyId = message.id))
                                    true
                                })
                            }
                            if (messageActions != null && !message.service) {
                                add(CustomAccessibilityAction("打开消息操作") {
                                    actionTarget = message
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
                    val timeLabel = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(message.date * 1000L))
                    Column(
                        modifier = Modifier.widthIn(max = bubbleMaxWidth),
                        horizontalAlignment = if (message.mine) Alignment.End else Alignment.Start
                    ) {
                        if (isPureSticker) {
                            Column(
                                modifier = Modifier
                                    .focusable()
                                    .semantics(mergeDescendants = false) {
                                        if (bubbleActions.isNotEmpty()) customActions = bubbleActions
                                    },
                                horizontalAlignment = if (message.mine) Alignment.End else Alignment.Start
                            ) {
                                if (message.sender.isNotEmpty() && !message.mine && !groupedWithAbove) {
                                    Text(
                                        message.sender,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                                    )
                                }
                                FramelessStickerBubbleContainer(
                                    message = message,
                                    accountSlot = target.account.slot,
                                    mine = message.mine,
                                    timeLabel = timeLabel,
                                    selected = isSelected,
                                    onOpenViewer = if (message.media?.file != null || message.media?.image != null) ({ viewer = message.id }) else null,
                                    onLongPress = { if (selectable) toggleSelection() else if (messageActions != null) actionTarget = message },
                                    onClickAction = if (multiSelectMode && selectable) ({ toggleSelection() }) else null
                                )
                                if (business != null) {
                                    NativeMessageTransfer(target, message, onRefresh)
                                }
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
                                    Text(message.sender, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                                }
                                if (item is ChatDisplayItem.Album) {
                                    if (message.forwarded.isNotBlank()) {
                                        Text("转发自 ${message.forwarded}", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                    }
                                    CachedAlbumGrid(items = item.items, onOpenItem = { openedId -> viewer = openedId })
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
                                        onOpenMedia = { viewer = message.id },
                                        audioEnabled = viewer == null,
                                        onClickReply = ::jumpToMessage,
                                        onEntityClick = entityClickHandler,
                                        onVotePoll = messageActions?.votePoll?.let { vote ->
                                            { optionBytes ->
                                                scope.launch {
                                                    runCatching { vote(message, optionBytes) }
                                                        .onSuccess {
                                                            feedback = "已提交投票"
                                                            actionError = null
                                                            onRefresh()
                                                        }
                                                        .onFailure { actionError = it.message }
                                                }
                                            }
                                        },
                                        accountSlot = target.account.slot
                                    )
                                }
                                if (business != null) {
                                    val transferMsg = if (item is ChatDisplayItem.Album) {
                                        item.items.firstOrNull { it.media?.file == null } ?: message
                                    } else message
                                    NativeMessageTransfer(target, transferMsg, onRefresh)
                                }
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
                                            timeLabel +
                                                (if (message.edited) " · 已编辑" else "") +
                                                (if (message.antiDeleted) " · 已防撤回" else "") +
                                                (if (message.autoDeleteSeconds > 0) " · 自动删除 ${formatTtlDuration(message.autoDeleteSeconds)}" else "") +
                                                (if (message.secretMediaTtlSeconds > 0) " · 限时媒体" else ""),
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
                                                modifier = Modifier.minimumInteractiveComponentSize().heightIn(min = 36.dp)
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
                                                modifier = Modifier.minimumInteractiveComponentSize().heightIn(min = 36.dp)
                                            ) {
                                                Icon(ExpressiveIcons.MoreVert, contentDescription = null, modifier = Modifier.size(14.dp))
                                                Text("操作", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                                            }
                                        }
                                    }
                                }
                                if (message.hasComments && onOpenComments != null && !message.service) {
                                    FilledTonalButton(
                                        onClick = { onOpenComments(message) },
                                        shape = RoundedCornerShape(14.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                        modifier = Modifier.padding(top = 2.dp)
                                    ) {
                                        Icon(ExpressiveIcons.Comment, contentDescription = null, modifier = Modifier.size(14.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text(
                                            if (message.commentsCount > 0) "评论 · ${message.commentsCount}" else "查看评论",
                                            style = MaterialTheme.typography.labelSmall
                                        )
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
                        if (message.inlineKeyboard.isNotEmpty() && !message.service) {
                            InlineKeyboardGrid(
                                messageId = message.id,
                                rows = message.inlineKeyboard,
                                pendingKey = pendingBotCallbackKey,
                                onButtonClick = { rowIdx, colIdx, itemBtn ->
                                    when (val action = itemBtn.action) {
                                        is InlineButtonAction.Callback -> {
                                            if (action.requiresPassword) {
                                                feedback = "该按钮需要两步验证密码确认，当前暂不支持。"
                                            } else if (onBotCallback != null) {
                                                val btnKey = "${message.id}:$rowIdx:$colIdx"
                                                pendingBotCallbackKey = btnKey
                                                scope.launch {
                                                    runCatching { onBotCallback(message, action.data) }
                                                        .onSuccess { res ->
                                                            if (res.alert && !res.message.isNullOrBlank()) {
                                                                botCallbackAlert = res.message
                                                            } else if (!res.message.isNullOrBlank()) {
                                                                feedback = res.message
                                                            }
                                                            res.url?.let { targetUrl ->
                                                                if (onOpenUrl != null) onOpenUrl(targetUrl)
                                                                else feedback = "链接：$targetUrl"
                                                            }
                                                            onRefresh()
                                                        }
                                                        .onFailure { err -> actionError = err.message ?: "回调请求失败" }
                                                    pendingBotCallbackKey = null
                                                }
                                            } else {
                                                feedback = "当前环境不支持回调按钮"
                                            }
                                        }
                                        is InlineButtonAction.Url -> {
                                            if (onOpenUrl != null && action.url.isNotBlank()) onOpenUrl(action.url)
                                            else feedback = "链接：${action.url}"
                                        }
                                        is InlineButtonAction.CopyText -> {
                                            runCatching { copyTextToClipboard(composeContext, action.copyText) }
                                                .onSuccess { feedback = "已复制内容" }
                                                .onFailure { actionError = it.message }
                                        }
                                        is InlineButtonAction.SwitchInline -> {
                                            if (draft.submission.isEmpty()) {
                                                val botUser = runCatching {
                                                    val ctrl = MessagesController.getInstance(target.account.slot)
                                                    val idToLookup = if (message.senderId > 0L) message.senderId else target.dialogId
                                                    if (idToLookup > 0L) ctrl.getUser(idToLookup)?.username else null
                                                }.getOrNull()
                                                val queryText = if (!botUser.isNullOrBlank()) "@$botUser ${action.query}" else action.query
                                                save(draft.copy(text = queryText.take(4096)))
                                                feedback = "已填入行内查询内容"
                                            }
                                        }
                                        is InlineButtonAction.UserProfile -> {
                                            if (onOpenUserProfile != null && action.userId > 0L) onOpenUserProfile(action.userId)
                                            else feedback = "用户 ID：${action.userId}"
                                        }
                                        is InlineButtonAction.Unsupported -> {
                                            feedback = action.reason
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
        FloatingDatePill(
            visible = position.isScrollInProgress,
            label = floatingDateLabel,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp)
        )
        if (showScrollToBottom) {
            Box(Modifier.align(Alignment.BottomEnd).padding(14.dp)) {
                BadgedBox(
                    badge = {
                        if (unreadCount > 0) {
                            Badge { Text(unreadCount.toString()) }
                        }
                    }
                ) {
                    SmallFloatingActionButton(
                        onClick = {
                            if (hasNewer && onLatest != null) {
                                positionRestored = false
                                save(draft.copy(anchor = 0, offset = 0))
                                onLatest()
                            } else {
                                scope.launch { scrollToIndex(0) }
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
    if (multiSelectMode && messageActions != null) {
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
                    TextButton(onClick = { selectedIds = emptySet() }) { Text("退出多选") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton(
                        enabled = anyCopyable,
                        onClick = {
                            runCatching { messageActions.copyBatch(selectedMessages) }
                                .onSuccess { feedback = "已批量复制 ${selectedMessages.size} 条消息"; selectedIds = emptySet(); actionError = null }
                                .onFailure { actionError = it.message }
                        },
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Icon(ExpressiveIcons.Copy, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("批量复制")
                    }
                    FilledTonalButton(
                        enabled = allForwardable,
                        onClick = { batchForwardOpen = true },
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Icon(ExpressiveIcons.Forward, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("批量转发")
                    }
                    FilledTonalButton(
                        enabled = allDeletable,
                        onClick = { batchDeleteOpen = true },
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
    } else if (bottomBarMode != ChatBottomBarMode.Normal) {
        ChatSpecialBottomBar(
            mode = bottomBarMode,
            busy = specialBarBusy,
            notice = specialBarNotice,
            onJoinChannel = {
                val joinFn = onJoinChannel
                if (!specialBarBusy && joinFn != null) {
                    specialBarBusy = true
                    specialBarNotice = null
                    scope.launch {
                        runCatching { joinFn() }
                            .onSuccess { msg -> specialBarNotice = msg; feedback = msg; actionError = null }
                            .onFailure { err -> specialBarNotice = err.message ?: "加入失败"; actionError = err.message }
                        specialBarBusy = false
                    }
                }
            },
            onBotStart = {
                val startFn = onBotStart
                if (!specialBarBusy && startFn != null) {
                    specialBarBusy = true
                    specialBarNotice = null
                    scope.launch {
                        runCatching { startFn() }
                            .onSuccess { specialBarNotice = null; actionError = null }
                            .onFailure { err -> specialBarNotice = err.message ?: "启动失败"; actionError = err.message }
                        specialBarBusy = false
                    }
                }
            }
        )
    } else {
    val isReadOnlyChannel = remember(target.account.slot, target.dialogId, business) {
        if (business == null || target.dialogId >= 0) false
        else {
            val chat = org.telegram.messenger.MessagesController.getInstance(target.account.slot).getChat(-target.dialogId)
            chat != null && org.telegram.messenger.ChatObject.isChannelAndNotMegaGroup(chat) && !org.telegram.messenger.ChatObject.canPost(chat)
        }
    }
    val collapseReadOnlyComposer = isReadOnlyChannel &&
        draft.text.isEmpty() && draft.replyId == 0 && !draft.hasAttachments && draft.submission.isEmpty()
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
                                    emojiPanelOpen -> { emojiPanelOpen = false; true }
                                    replyKeyboardOpen -> { replyKeyboardOpen = false; true }
                                    searchOpen -> { searchOpen = false; searchQuery = ""; true }
                                    selectedIds.isNotEmpty() -> { selectedIds = emptySet(); true }
                                    else -> false
                                }
                            }
                            keyEvent.key == Key.Enter && keyEvent.isCtrlPressed -> {
                                if (business != null && draft.submission.isEmpty() && (draft.text.isNotBlank() || draft.hasAttachments)) {
                                    externalDraftToSend = draft
                                    externalSendNonce++
                                    true
                                } else false
                            }
                            else -> false
                        }
                    } else false
                }
        ) {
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
            if (tooLong) Text("草稿最多 4096 字符，原内容已保留", Modifier.padding(horizontal = 16.dp, vertical = 2.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            actionError?.let { Text(it, Modifier.padding(horizontal = 12.dp, vertical = 2.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            if (business != null) {
                NativeChatActions(
                    key = target,
                    draft = draft,
                    store = store,
                    business = business,
                    confirmBeforeSend = confirmBeforeSend,
                    tooLong = tooLong,
                    onTooLongChange = { tooLong = it },
                    onDraft = ::save,
                    onRefresh = onRefresh,
                    onSendReviewChange = { sendReviewActive = it },
                    hasStickerProvider = stickerProvider != null,
                    emojiPanelOpen = emojiPanelOpen,
                    onToggleEmojiPanel = {
                        emojiPanelOpen = !emojiPanelOpen
                        if (emojiPanelOpen) replyKeyboardOpen = false
                    },
                    replyKeyboardPlaceholder = activeReplyKeyboard?.placeholder.orEmpty(),
                    hasReplyKeyboard = activeReplyKeyboard != null,
                    replyKeyboardOpen = replyKeyboardOpen,
                    onToggleReplyKeyboard = {
                        replyKeyboardOpen = !replyKeyboardOpen
                        if (replyKeyboardOpen) emojiPanelOpen = false
                    },
                    externalSendNonce = externalSendNonce,
                    externalDraftToSend = externalDraftToSend,
                    onExternalSendConsumed = { externalDraftToSend = null },
                    onScheduledSubmitted = { scheduledRefreshNonce++ }
                )
            } else {
                Text("本机草稿 · 不发送或同步", Modifier.padding(horizontal = 16.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = draft.text,
                    onValueChange = { tooLong = it.length > 4096; if (!tooLong) save(draft.copy(text = it)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    placeholder = { Text(if (draft.hasAttachments) "添加媒体说明…" else "写点什么…") },
                    enabled = draft.submission.isEmpty(),
                    maxLines = 3,
                    shape = RoundedCornerShape(26.dp),
                    isError = tooLong,
                    leadingIcon = if (stickerProvider != null) ({
                        IconButton(
                            enabled = draft.submission.isEmpty(),
                            onClick = { emojiPanelOpen = !emojiPanelOpen }
                        ) {
                            Icon(
                                ExpressiveIcons.Emoji,
                                contentDescription = if (emojiPanelOpen) "收起表情面板" else "打开表情与贴纸面板",
                                tint = if (emojiPanelOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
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
            if (emojiPanelOpen && stickerProvider != null) {
                ChatEmojiStickerPanel(
                    provider = stickerProvider,
                    onInsertEmoji = { emoji ->
                        if (draft.submission.isEmpty() && draft.text.length + emoji.length <= 4096) {
                            save(draft.copy(text = draft.text + emoji))
                        }
                    },
                    onStickerSent = { msg -> feedback = msg; onRefresh() },
                    onClose = { emojiPanelOpen = false },
                    confirmBeforeSend = confirmBeforeSend
                )
            } else if (replyKeyboardOpen && activeReplyKeyboard != null) {
                ReplyKeyboardPanel(
                    keyboard = activeReplyKeyboard,
                    enabled = draft.submission.isEmpty(),
                    onButtonTap = { btn ->
                        if (!btn.isSupported) {
                            feedback = btn.unsupportedHint ?: "暂不支持该快捷键盘按钮"
                        } else {
                            if (activeReplyKeyboard.singleUse) {
                                dismissedReplyKeyboardMsgId = activeReplyKeyboard.messageId
                                replyKeyboardOpen = false
                            }
                            if (business != null && draft.submission.isEmpty()) {
                                val nextDraft = draft.copy(text = btn.text.take(4096))
                                save(nextDraft)
                                externalDraftToSend = nextDraft
                                externalSendNonce++
                            } else if (draft.submission.isEmpty()) {
                                save(draft.copy(text = btn.text.take(4096)))
                            }
                        }
                    },
                    onDismiss = {
                        dismissedReplyKeyboardMsgId = activeReplyKeyboard.messageId
                        replyKeyboardOpen = false
                    }
                )
            }
        }
    }
    }
    }
}
