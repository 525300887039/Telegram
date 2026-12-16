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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
    autoOpenSearch: Boolean = false,
    draftReloadNonce: Int = 0,
    onOpenReactionRank: ((List<CachedMessage>) -> Unit)? = null,
    onOpenComments: ((CachedMessage) -> Unit)? = null,
    onOpenUsername: ((String) -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    onOpenUserProfile: ((Long) -> Unit)? = null,
    onOpenDialogWithDraft: ((Long, Long, String) -> Unit)? = null,
    onRegisterBackHandler: ((() -> Boolean)?) -> Unit = {},
    onAccountGone: () -> Unit
) {
    val account = selection.account
    var mediaRevision by remember(selection) { mutableIntStateOf(0) }
    var generation by rememberChatNotificationGeneration(account, selection.dialogId) { mediaRevision++ }
    var topicId by rememberSaveable(selection) { mutableLongStateOf(selection.initialTopicId) }
    val active = remember(generation, account) { account.isCurrent() }
    if (!active) { LaunchedEffect(Unit) { onAccountGone() }; return }
    val topicsController = MessagesController.getInstance(account.slot).topicsController
    val topics = remember(generation, selection) {
        topicsController.getTopics(-selection.dialogId).orEmpty()
            .map { CachedTopic(it.id.toLong(), it.title.orEmpty()) }
    }
    if (topicId != 0L && topics.isNotEmpty() && topicsController.endIsReached(-selection.dialogId) && topics.none { it.id == topicId }) {
        LaunchedEffect(topics) { topicId = 0 }
        return
    }
    TopicSelector(topics, topicId) { topicId = it }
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
        val initialPermReady = remember(target) { isPermissionMetadataCached(target, metadata) }
        val permissions = remember(target) {
            ChatPermissions({ permissionIdentityValid(target) }, initialReady = initialPermReady) {
                loadPermissionMetadata(target, metadata)
            }
        }
        val messageActions = remember(target) { nativeChatMessageActions(target, context) }
        val mediaActive = LocalChatMediaActive.current
        DisposableEffect(target, mediaActive) {
            val nc = if (mediaActive && account.slot == UserConfig.selectedAccount && account.isCurrent()) {
                NotificationsController.getInstance(account.slot)
            } else null
            nc?.setOpenedDialogId(target.dialogId, target.topicId)
            if (target.topicId == 0L) nc?.removeNotificationsForDialog(target.dialogId)
            else nc?.removeNotificationsForTopic(target.dialogId, target.topicId)
            onDispose { nc?.setOpenedDialogId(0, 0) }
        }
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
        LaunchedEffect(mediaRevision) {
            // P2-A1: downloads only re-resolve local media paths, never re-query SQLite.
            if (mediaRevision > 0 && history.initialized) history.remapMedia(account.slot)
        }
        val livePrefs = rememberExpressivePreferences()
        val secretChat = isSecretDialog(target.dialogId)
        var opening by remember(target) { mutableStateOf(ChatOpening()) }
        LaunchedEffect(target, selection.initialAnchorId) {
            if (selection.initialAnchorId > 0) {
                ensureMessageCached(target, selection.initialAnchorId)
                history.open(selection.initialAnchorId)
                return@LaunchedEffect
            }
            val anchor = runCatching { store.read(target).anchor }.getOrDefault(0)
            // Turning the device puts the chat up again, but the reader never left it.
            val state = if (nav.returnsTo(target)) ChatReadState() else loadChatReadState(target)
            opening = history.openChat(state, anchor, livePrefs.autoMarkRead, secretChat)
        }
        LaunchedEffect(generation) {
            if (generation > 0 && history.initialized) {
                history.refresh()
            }
        }
        SyncHistoryEffect(target, history, position, mediaActive)
        val readRevision = rememberNotificationRevision(account.slot, NotificationCenter.updateInterfaces) { id, args ->
            isInterfaceUpdate(id, args, MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE)
        }
        val readState = remember(target, generation, readRevision) { nativeChatReadState(target) ?: ChatReadState() }
        // P1-1: pinned banner follows local pin storage (own pin/unpin and remote updates) with ChatFull fallback.
        val pinnedMessageId by produceState(readNativePinnedMessageId(target, metadata), target, generation, permissions.ready) {
            value = loadNativePinnedMessageId(target, metadata)
        }
        val stickerProvider = remember(target) { nativeStickerPanelProvider(target) }
        val scheduledProvider = remember(target) { nativeScheduledMessagesProvider(target) }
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
            onLatest = { scope.launch { history.open() } },
            position = position,
            business = remember(target) { nativeChatBusiness(target, metadata, permissions) },
            cloudHistory = cloudHistory,
            onLoadCloudLatest = {
                scope.launch {
                    if (cloudHistory.load(0, 100)) history.refresh()
                }
            },
            onLoadCloudOlder = { offsetId ->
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
            pinnedMessageId = pinnedMessageId,
            autoOpenSearch = autoOpenSearch,
            draftReloadNonce = draftReloadNonce,
            onEnsureJumpTarget = { msgId -> ensureMessageCached(target, msgId) },
            onJumpToMessage = { msgId ->
                scope.launch {
                    history.open(msgId)
                }
            },
            initialAnchorId = selection.initialAnchorId,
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
                nativeSendBotStart(target, selection.botStartParam)
                botStartConsumed = true
                history.refresh()
                generation++
            },
            onBotCallback = { msg, data -> nativeSendBotCallback(target, msg.id, data) },
            onOpenUserProfile = onOpenUserProfile,
            onOpenDialogWithDraft = onOpenDialogWithDraft,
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
    /** What the server is being asked for to go on with the list. */
    filling: HistoryPage? = null,
    unreadCount: Int = 0,
    unreadMark: Boolean = false,
    readUpTo: Int? = null,
    opening: ChatOpening = ChatOpening(),
    onMarkRead: (() -> Unit)? = null,
    messageActions: ChatMessageActions? = null,
    pinnedMessageId: Int = 0,
    autoOpenSearch: Boolean = false,
    draftReloadNonce: Int = 0,
    onEnsureJumpTarget: (suspend (Int) -> Boolean)? = null,
    onJumpToMessage: ((Int) -> Unit)? = null,
    initialAnchorId: Int = 0,
    onOpenUsername: ((String) -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    stickerProvider: StickerPanelProvider? = null,
    scheduledProvider: ScheduledMessagesProvider? = null,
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
    onOpenUserProfile: ((Long) -> Unit)? = null,
    onOpenDialogWithDraft: ((Long, Long, String) -> Unit)? = null,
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
    // Where a step through the matches starts. Kept by message, because loading more of them moves the rows.
    var searchedMessageId by remember(target, searchQuery) { mutableIntStateOf(0) }
    var selectedIds by remember(target) { mutableStateOf<Set<Int>>(emptySet()) }
    var batchForwardOpen by remember(target) { mutableStateOf(false) }
    // P2-B5: cloud search, pinned list and sticker-set preview.
    var cloudHits by remember(target) { mutableStateOf<List<CloudSearchHit>>(emptyList()) }
    var cloudCursor by remember(target) { mutableIntStateOf(0) }
    var cloudSearching by remember(target) { mutableStateOf(false) }
    var cloudQuery by remember(target) { mutableStateOf("") }
    var pinnedListOpen by remember(target) { mutableStateOf(false) }
    var secretInfoOpen by remember(target) { mutableStateOf(false) }
    var stickerSetInput by remember(target) { mutableStateOf<org.telegram.tgnet.TLRPC.InputStickerSet?>(null) }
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
    var urlAuthPrompt by remember(target) { mutableStateOf<Pair<Int, UrlAuthOutcome.Ask>?>(null) }
    var switchInlinePick by remember(target) { mutableStateOf<String?>(null) }
    var specialBarBusy by remember(target) { mutableStateOf(false) }
    var specialBarNotice by remember(target) { mutableStateOf<String?>(null) }
    var externalSendNonce by remember(target) { mutableIntStateOf(0) }
    var externalDraftToSend by remember(target) { mutableStateOf<LocalChatDraft?>(null) }
    var keyboardSending by remember(target) { mutableStateOf(false) }
    var keyboardConfirm by remember(target) { mutableStateOf<Pair<ActiveReplyKeyboard, String>?>(null) }
    val composeContext = LocalContext.current
    var textEditRevision by remember(target) { mutableIntStateOf(0) }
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
        if (keyboardSending || draft.submission.isNotEmpty()) return
        keyboardSending = true
        val replyId = draft.replyId
        scope.launch {
            try {
                submitReplyKeyboardText(sender, text, replyId)
                actionError = null
                if (keyboard.singleUse) {
                    dismissedReplyKeyboardMsgId = keyboard.messageId
                    replyKeyboardOpen = false
                }
                if (replyId != 0 && draft.replyId == replyId && draft.submission.isEmpty()) save(draft.withReply(0))
                onRefresh()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                actionError = failure.message.orEmpty().ifBlank { "发送失败，请重试。" }
            } finally {
                keyboardSending = false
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
    LaunchedEffect(draft.text, draft.replyId, draft.submission, business, sendReviewActive) {
        if (business?.syncNativeDraft != null && draft.submission.isEmpty() && !sendReviewActive) {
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
    /** 0 = no typing action outstanding. */
    var lastTypingSentMs by remember(target) { mutableLongStateOf(0L) }
    fun cancelTyping() {
        if (lastTypingSentMs != 0L) {
            lastTypingSentMs = 0L
            typingCallback?.invoke(false)
        }
    }
    // Only actual input should advertise typing, not restoration, importing a draft or returning to the app.
    val hostActive = LocalChatMediaActive.current
    // What was written on another device goes on here, unless something else is in the composer.
    var cloudDraftNonce by remember(target) { mutableIntStateOf(0) }
    LaunchedEffect(target, business, hostActive, cloudDraftNonce) {
        if (!hostActive || sendReviewActive) return@LaunchedEffect
        val newer = business?.newerDraft(draft) ?: return@LaunchedEffect
        composerCursor.pendingSelection = TextRange(newer.text.length)
        store.write(target, newer)
        draft = newer
    }
    LaunchedEffect(textEditRevision, draft.submission, hostActive, bottomBarMode) {
        if (!hostActive || draft.submission.isNotEmpty() || bottomBarMode != ChatBottomBarMode.Normal) {
            textEditRevision = 0
        }
        if (textEditRevision == 0 || draft.text.isBlank()) {
            cancelTyping()
            return@LaunchedEffect
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (typingDelayBeforeNextSend(now, lastTypingSentMs) == 0L) {
            lastTypingSentMs = now
            typingCallback?.invoke(true)
        }
        delay(6_000L)
        cancelTyping()
    }
    DisposableEffect(target) {
        onDispose { cancelTyping() }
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

    var positionRestored by remember(target, initialAnchorId) { mutableStateOf(false) }
    var returningToLatest by remember(target, initialAnchorId) { mutableStateOf(false) }
    val positionSettled = positionRestored && !returningToLatest && pendingJumpId == null && result?.isSuccess == true
    val chatInView = hostActive && LocalChatInView.current && viewer == null
    LaunchedEffect(target, scheduledProvider, hostActive, scheduledRefreshNonce) {
        if (scheduledProvider != null && hostActive) {
            runCatching { scheduledProvider.load() }.onSuccess { scheduledItems = it }
        }
    }
    val secretDialog = isSecretDialog(target.dialogId)
    // The newest message that was on the screen since the chat was opened. Everything before it counts as seen.
    var seen by remember(target) { mutableStateOf<CachedMessage?>(null) }
    NewestSeenEffect(displayItems, position, chatInView && positionSettled, secretDialog) { message ->
        if (seen.let { it == null || isNewerMessage(message.id, it.id, secretDialog) }) seen = message
    }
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
        SeenContentEffect(displayItems, position, chatInView && positionSettled) { onContentSeen(it, false) }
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
    var handoff by remember(target) { mutableStateOf("") }
    var sentHere by remember(target) { mutableIntStateOf(0) }
    val follow = remember(target) { FollowState() }
    val center = business?.notifications
    DisposableEffect(target, center) {
        var observed = DraftHandoff(draft)
        val observer = NotificationCenter.NotificationCenterDelegate { event, slot, args ->
            if (slot != target.account.slot) return@NotificationCenterDelegate
            if (event == NotificationCenter.messageReceivedByServer) {
                if (args.getOrNull(3) == target.dialogId && args.getOrNull(6) == true) scheduledRefreshNonce++
                return@NotificationCenterDelegate
            }
            if (event == NotificationCenter.didReceiveNewMessages && args.firstOrNull() == target.dialogId && args.getOrNull(2) != true &&
                (args.getOrNull(1) as? List<*>).orEmpty().any { it is MessageObject && it.id < 0 && it.messageOwner?.out == true }) {
                follow.sentHere = true
                sentHere++
            }
            if (event == NotificationCenter.newDraftReceived) {
                if (args.firstOrNull() == target.dialogId) cloudDraftNonce++
                return@NotificationCenterDelegate
            }
            val token = draft.submission
            if (token.isEmpty()) return@NotificationCenterDelegate
            if (observed.token != token) observed = DraftHandoff(draft)
            observed.observe(event, args, target)
            if (event == NotificationCenter.didReceiveNewMessages && args.firstOrNull() == target.dialogId && args.getOrNull(2) == true &&
                observed.complete) scheduledRefreshNonce++
            handoff = if (observed.complete) token else ""
        }
        val events = HANDOFF_EVENTS + intArrayOf(NotificationCenter.messageReceivedByServer, NotificationCenter.newDraftReceived)
        events.forEach { center?.addObserver(observer, it) }
        onDispose { events.forEach { center?.removeObserver(observer, it) } }
    }
    LaunchedEffect(messages, draft.submission, business, handoff, ChatDraftStore.submissionsEnded) {
        val token = draft.submission
        if (business == null || token.isEmpty()) return@LaunchedEffect
        runCatching {
            if (store.read(target).submission == token) {
                if (handoff != token && !draft.hasCachedHandoff(messages)) return@LaunchedEffect
                finishSubmission(target, token, store, business)
            }
            val next = store.read(target)
            if (next.composerText != draft.composerText) composerCursor.pendingSelection = TextRange(next.composerText.length)
            draft = next
        }.onFailure { actionError = it.message }
    }

    // A jump target that never shows up (deleted / inaccessible) must not stay pending forever.
    LaunchedEffect(pendingJumpId) {
        val waiting = pendingJumpId ?: return@LaunchedEffect
        delay(12_000)
        if (pendingJumpId == waiting) {
            pendingJumpId = null
            feedback = "目标消息已被删除或无法访问。"
        }
    }
    // Every jump ends here, if need be after history.open(msgId) loaded the target. Rows that load on the way move the
    // target, so they start the scroll again.
    LaunchedEffect(displayItems, hasNewer, pendingJumpId) {
        val jumpId = pendingJumpId ?: return@LaunchedEffect
        val idx = displayItems.indexOfFirst { jumpId in it.allIds }
        if (idx >= 0) {
            try {
                position.animateScrollToItem(idx)
            } catch (stopped: kotlinx.coroutines.CancellationException) {
                if (!isActive) throw stopped // Still active: a finger took the list over, and the jump is done.
            }
            highlightMessageId = jumpId
            pendingJumpId = null
        }
    }

    fun jumpToMessage(msgId: Int) {
        if (msgId == 0) return
        searchedMessageId = msgId
        pendingJumpId = null
        if (displayItems.any { msgId in it.allIds }) {
            pendingJumpId = msgId
        } else if (onJumpToMessage != null) {
            pendingJumpId = msgId
            if (onEnsureJumpTarget != null && msgId > 0) {
                scope.launch {
                    val found = runCatching { onEnsureJumpTarget(msgId) }.getOrDefault(false)
                    if (!isActive || pendingJumpId != msgId) return@launch
                    if (!found) {
                        pendingJumpId = null
                        feedback = "目标消息已被删除或无法访问。"
                    } else {
                        onJumpToMessage(msgId)
                    }
                }
            } else {
                onJumpToMessage(msgId)
            }
        } else {
            feedback = "原消息未缓存，可先拉取云端历史"
        }
    }

    val entityClickHandler: (MessageEntityClick) -> Unit = { click ->
        when (click) {
            is MessageEntityClick.Hashtag -> {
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
                if (onOpenUsername != null) onOpenUsername(click.username)
                else feedback = "已点击 @${click.username}"
            }
            is MessageEntityClick.Url -> {
                if (onOpenUrl != null) onOpenUrl(click.url)
                else feedback = "链接：${click.url}"
            }
            is MessageEntityClick.Email -> runCatching {
                composeContext.startActivity(android.content.Intent(android.content.Intent.ACTION_SENDTO, android.net.Uri.parse("mailto:${click.address}"))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { feedback = "没有可处理邮件的应用：${click.address}" }
            is MessageEntityClick.Phone -> runCatching {
                composeContext.startActivity(android.content.Intent(android.content.Intent.ACTION_DIAL, android.net.Uri.parse("tel:${click.number.filter { it.isDigit() || it == '+' }}"))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { feedback = "无法打开拨号：${click.number}" }
            is MessageEntityClick.MentionUser -> {
                if (onOpenUserProfile != null) onOpenUserProfile(click.userId)
                else feedback = "用户 ${click.userId}"
            }
            is MessageEntityClick.CopyCode -> {
                runCatching { copyTextToClipboard(composeContext, click.code) }
                feedback = "已复制代码块"
            }
        }
    }

    val reducedMotion = LocalReducedMotion.current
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

    val selectedMessages = remember(messages, selectedIds) { messages.filter { it.id in selectedIds } }
    val multiSelectMode = selectedIds.isNotEmpty()
    val showScrollToBottom by remember(position, hasNewer, waiting) {
        derivedStateOf { hasNewer || position.firstVisibleItemIndex > 2 || waiting > 0 && position.canScrollBackward }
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
    val searchedRow = remember(displayItems, searchedMessageId) { displayItems.indexOfFirst { searchedMessageId in it.allIds } }
    val focusedMatch = searchMatches.indexOf(searchedRow) // -1 while that message is not loaded, or when it is no match itself.
    val focusedMatchId = searchedMessageId.takeIf { focusedMatch >= 0 }
    fun stepMatch(older: Boolean) {
        val from = displayItems.indexOfFirst { searchedMessageId in it.allIds } // Not searchedRow: a quick second tap comes before the next composition.
        jumpToMessage(displayItems[nextSearchMatch(searchMatches, from, older)].lead.id)
    }
    // Only typing and stepping move the list. A reload, such as the one for a cloud result, must not pull it back to a match.
    LaunchedEffect(searchOpen, searchQuery) { searchMatches.firstOrNull()?.let { jumpToMessage(displayItems[it].lead.id) } }
    fun returnToLatest() {
        if (onLatest == null) return
        pendingJumpId = null
        highlightMessageId = null
        returningToLatest = true
        onLatest()
    }
    LaunchedEffect(sentHere) {
        if (sentHere == 0) return@LaunchedEffect
        dividerAfter = null
        if (hasNewer && positionRestored) returnToLatest()
    }
    LaunchedEffect(result, hasNewer, loading, returningToLatest, initialAnchorId) {
        if (loading || result?.isSuccess != true || displayItems.isEmpty()) return@LaunchedEffect
        if (returningToLatest) {
            if (hasNewer) return@LaunchedEffect
            position.scrollToItem(0)
            returningToLatest = false
            positionRestored = true
        } else if (!positionRestored) {
            val explicit = initialAnchorId > 0 && displayItems.any { initialAnchorId in it.allIds }
            val unread = if (explicit || !opening.atUnread) -1 else opening.unreadAfter?.let { firstUnreadRow(displayItems, it, secretDialog) } ?: -1
            if (unread >= 0) position.showFromTop(unread)
            else {
                val anchorId = if (explicit) initialAnchorId else draft.anchor
                val index = displayItems.indexOfFirst { anchorId in it.allIds }
                position.scrollToItem(index.coerceAtLeast(0), if (index < 0 || explicit) 0 else draft.offset)
            }
            if (explicit) highlightMessageId = initialAnchorId
            positionRestored = true
        }
    }
    val floatingDateLabel by remember(position, displayItems) {
        derivedStateOf {
            val topVisible = position.layoutInfo.visibleItemsInfo.lastOrNull { it.key is Int }
            displayItems.getOrNull(topVisible?.index ?: -1)?.lead?.date?.let(::formatChatDatePill).orEmpty()
        }
    }
    LaunchedEffect(position, positionSettled, hasNewer, autoMarkReadEnabled) {
        if (positionSettled) snapshotFlow {
            // Whoever leaves at the end of the chat comes back to its end, not to the message that was the last one then.
            if (autoMarkReadEnabled && !hasNewer && !position.canScrollBackward) return@snapshotFlow 0 to 0
            val visible = position.layoutInfo.visibleItemsInfo
            val first = visible.firstOrNull { it.index == position.firstVisibleItemIndex }
            val scrollOffset = position.firstVisibleItemScrollOffset
            if (first != null && first.size > 0 && scrollOffset > first.size / 2) {
                visible.firstOrNull { it.index == position.firstVisibleItemIndex + 1 }?.let { it.key to 0 }
                    ?: (first.key to scrollOffset)
            } else {
                first?.key to scrollOffset
            }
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
    val requestOlder by rememberUpdatedState(onOlder)
    val requestNewer by rememberUpdatedState(onNewer)
    // The next page is there before the reader is. What did not come, for want of a connection, is asked for again later.
    val nearOlder by remember(position) {
        derivedStateOf { position.layoutInfo.run { (visibleItemsInfo.lastOrNull()?.index ?: 0) + PREFETCH_ROWS >= totalItemsCount } }
    }
    val nearNewer by remember(position) { derivedStateOf { position.firstVisibleItemIndex < PREFETCH_ROWS } }
    var olderAskedAt by remember(target) { mutableIntStateOf(-1) }
    var newerAskedAt by remember(target) { mutableIntStateOf(-1) }
    LaunchedEffect(nearOlder, nearNewer, hasOlder, hasNewer, messages.size, positionSettled, loading, filling, olderAskedAt, newerAskedAt) {
        if (!positionSettled || loading || filling != null || messages.isEmpty()) return@LaunchedEffect
        val newer = nearNewer && hasNewer
        val older = nearOlder && hasOlder
        if (newer && newerAskedAt != messages.size) {
            newerAskedAt = messages.size
            requestNewer()
        } else if (older && olderAskedAt != messages.size) {
            olderAskedAt = messages.size
            requestOlder()
        } else if (newer || older) {
            delay(PAGE_RETRY_MS)
            newerAskedAt = -1
            olderAskedAt = -1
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
            onSaveToLocal = messageActions?.saveMedia,
            onShown = { if (autoMarkReadEnabled) onContentSeen?.invoke(listOf(it), true) }
        ) { viewer = null }
    }
    urlAuthPrompt?.let { (authMsgId, ask) ->
        var allowWrite by remember(ask) { mutableStateOf(ask.requestWrite) }
        var authBusy by remember(ask) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!authBusy) urlAuthPrompt = null },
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
                            .onFailure { actionError = formatExpressiveRpcError(it, "授权登录失败") }
                            .getOrNull()
                        authBusy = false
                        urlAuthPrompt = null
                        if (finalUrl != null) onOpenUrl?.invoke(finalUrl)
                    }
                }) { Text(if (authBusy) "登录中…" else "登录并打开") }
            },
            dismissButton = {
                Row {
                    TextButton(enabled = !authBusy, onClick = { urlAuthPrompt = null; onOpenUrl?.invoke(ask.url) }) { Text("仅打开链接") }
                    TextButton(enabled = !authBusy, onClick = { urlAuthPrompt = null }) { Text(Ex.cancel) }
                }
            }
        )
    }
    switchInlinePick?.let { queryText ->
        val pickTargets = remember(queryText) { messageActions?.forwardTargets?.invoke().orEmpty() }
        var pickFilter by remember(queryText) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { switchInlinePick = null },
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
                                    switchInlinePick = null
                                    onOpenDialogWithDraft?.invoke(t.dialogId, t.topicId, queryText)
                                }.padding(vertical = 10.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (pickTargets.isEmpty()) Text("暂无可选会话", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { switchInlinePick = null }) { Text(Ex.cancel) } }
        )
    }
    keyboardConfirm?.let { (keyboard, text) ->
        AlertDialog(
            onDismissRequest = { keyboardConfirm = null },
            title = { Text("发送到当前会话") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    business?.let { Text(it.destination(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    Text(text, maxLines = 6, overflow = TextOverflow.Ellipsis)
                    if (draft.replyId != 0) Text("回复消息 #${draft.replyId}", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { keyboardConfirm = null; sendKeyboardButton(keyboard, text) }) { Text("确认发送") } },
            dismissButton = { TextButton(onClick = { keyboardConfirm = null }) { Text(Ex.cancel) } }
        )
    }
    botCallbackAlert?.let { alertMsg ->
        AlertDialog(
            onDismissRequest = { botCallbackAlert = null },
            title = { Text("机器人提示") },
            text = { Text(alertMsg) },
            confirmButton = { TextButton(onClick = { botCallbackAlert = null }) { Text(Ex.ok) } }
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
    if (secretInfoOpen) {
        SecretChatInfoDialog(target.account.slot, target.dialogId, onFeedback = { feedback = it }, onDismiss = { secretInfoOpen = false })
    }
    if (pinnedListOpen) {
        PinnedMessagesDialog(key = target, onJump = { id -> jumpToMessage(id) }, onDismiss = { pinnedListOpen = false })
    }
    stickerSetInput?.let { input ->
        StickerSetLinkDialog(
            accountSlot = target.account.slot,
            shortName = (input as? org.telegram.tgnet.TLRPC.TL_inputStickerSetShortName)?.short_name.orEmpty(),
            emoji = false,
            onDismiss = { stickerSetInput = null },
            inputOverride = input
        )
    }
    if (messageActions != null) {
        val mediaCaptionLimit = serverCaptionLimit(target.account.slot)
        MessageActionDialogs(
            account = target.account,
            selectedMessage = actionTarget,
            actions = messageActions,
            canReply = draft.submission.isEmpty(),
            onReply = { save(draft.withReply(it.id)) },
            onFeedback = { feedback = it; actionError = null },
            onRefresh = onRefresh,
            onDismiss = { actionTarget = null },
            pinnedMessageId = pinnedMessageId,
            onEnterMultiSelect = { msg -> selectedIds = setOf(msg.id) },
            onQuoteReply = { msg, start, end ->
                save(draft.copy(replyId = msg.id, quoteReplyId = msg.id, quoteStart = start, quoteEnd = end))
            },
            mediaCaptionLimit = mediaCaptionLimit
        )
        if (batchForwardOpen && selectedMessages.isNotEmpty()) {
            AdvancedForwardDialog(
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
                        onClick = ::returnToLatest,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) { Text("最新消息") }
                }
                if (isSecretDialog(target.dialogId)) {
                    TextButton(onClick = { secretInfoOpen = true }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                        Text("🔒 加密信息")
                    }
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
                        enabled = cloudHistory?.loading != true,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Icon(ExpressiveIcons.Cloud, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("拉取云端")
                    }
                }
                TextButton(
                    onClick = onRefresh,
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
            ?: "置顶消息 #$pinnedMessageId"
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
                if (onJumpToMessage != null) {
                    TextButton(onClick = { pinnedListOpen = true }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) { Text("全部") }
                }
            }
        }
    }
    if (searchOpen) {
        val searchFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { if (searchQuery.isEmpty()) searchFocus.requestFocus() } // A tapped hashtag is complete.
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth().focusRequester(searchFocus),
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
                            when {
                                searchMatches.isEmpty() -> "无匹配消息"
                                focusedMatch < 0 -> "命中 ${searchMatches.size} 条"
                                else -> "命中 ${focusedMatch + 1} / ${searchMatches.size}"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            val canStep = searchMatches.size > if (focusedMatch < 0) 0 else 1
                            TextButton(
                                enabled = canStep,
                                onClick = { stepMatch(older = true) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                            ) { Text("更早一条") }
                            TextButton(
                                enabled = canStep,
                                onClick = { stepMatch(older = false) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                            ) { Text("较新一条") }
                        }
                    }
                    if (onJumpToMessage != null) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            val showingCloud = cloudQuery == searchQuery.trim() && cloudQuery.isNotEmpty()
                            Text(
                                when {
                                    cloudSearching -> "正在搜索云端历史…"
                                    showingCloud && cloudHits.isEmpty() -> "云端无匹配"
                                    showingCloud -> "云端 ${cloudCursor + 1} / ${cloudHits.size}：${cloudHits.getOrNull(cloudCursor)?.preview.orEmpty()}"
                                    else -> "未加载的历史可搜索云端"
                                },
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (showingCloud && cloudHits.size > 1) {
                                TextButton(
                                    enabled = cloudCursor < cloudHits.lastIndex,
                                    onClick = { cloudCursor = stepCloudCursor(cloudCursor, cloudHits.size, older = true); jumpToMessage(cloudHits[cloudCursor].id) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) { Text("上一条") }
                                TextButton(
                                    enabled = cloudCursor > 0,
                                    onClick = { cloudCursor = stepCloudCursor(cloudCursor, cloudHits.size, older = false); jumpToMessage(cloudHits[cloudCursor].id) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) { Text("下一条") }
                            } else {
                                TextButton(
                                    enabled = !cloudSearching,
                                    onClick = {
                                        val q = searchQuery.trim()
                                        cloudSearching = true
                                        scope.launch {
                                            try {
                                                cloudHits = nativeCloudSearch(target, q)
                                                cloudQuery = q
                                                cloudCursor = 0
                                                cloudHits.firstOrNull()?.let { jumpToMessage(it.id) }
                                            } catch (c: kotlinx.coroutines.CancellationException) { throw c }
                                            catch (e: Exception) { feedback = formatExpressiveRpcError(e, "云端搜索失败") }
                                            finally { cloudSearching = false }
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) { Text("云端搜索") }
                            }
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
                TextButton(onClick = { feedback = null }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) { Text(Ex.gotIt) }
            }
        }
    }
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
        CompositionLocalProvider(LocalChatMediaActive provides (LocalChatMediaActive.current && viewer == null)) {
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
                val startsUnread = item.key == dividerKey
                val groupedWithAbove = !item.oldestGap && !showDateDivider && !startsUnread && sameBubbleGroup(olderMsg, message)
                val groupedWithBelow = !message.service && displayItems.getOrNull(index - 1).let { it == null || it.key != dividerKey } && sameBubbleGroup(newerMsg, message)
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
                        focusedMatchId in item.allIds || highlightMessageId in item.allIds -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                        else -> null
                    }
                    val bubbleActions = remember(item, draft.submission, messageActions, isSelected) {
                        buildList {
                            if (message.replyable && draft.submission.isEmpty()) {
                                add(CustomAccessibilityAction("回复此消息") {
                                    save(draft.withReply(message.id))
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
                    val timeLabel = remember(message.date) { formatBubbleDateTime(message.date) }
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
                                    onOpenViewer = if (message.media?.file != null || message.media?.image != null) ({
                                        val set = stickerSetOfMessage(message.source)
                                        if (set != null) stickerSetInput = set else viewer = message.id
                                    }) else null,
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
                                    CachedAlbumGrid(items = item.items, onOpenItem = { openedId ->
                                        if (multiSelectMode && selectable) toggleSelection() else viewer = openedId
                                    })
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
                                                set != null -> stickerSetInput = set
                                                else -> viewer = message.id
                                            }
                                        },
                                        onLongPressMedia = if (selectable) ({ toggleSelection() }) else null,
                                        audioEnabled = viewer == null,
                                        onClickReply = ::jumpToMessage,
                                        onEntityClick = entityClickHandler,
                                        onVotePoll = messageActions?.votePoll?.let { vote ->
                                            { optionBytes ->
                                                scope.launch {
                                                    runCatching { vote(message, optionBytes) }
                                                        .onSuccess {
                                                            feedback = if (optionBytes.isEmpty()) "已撤回投票" else "已提交投票"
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
                                                        runCatching {
                                                            if (chip.reaction.isCustom && messageActions.setReactions != null) {
                                                                val nextList = toggleReactionSelection(
                                                                    nativeChosenReactions(message),
                                                                    chip.reaction,
                                                                    nativeMaxReactions(target.account.slot)
                                                                )
                                                                messageActions.setReactions.invoke(message, nextList)
                                                            } else {
                                                                messageActions.toggleReaction(message, chip.emoji)
                                                            }
                                                        }
                                                            .onSuccess {
                                                                feedback = if (chip.chosen) "已取消 ${chip.reaction.label} 反应" else "已添加 ${chip.reaction.label} 反应"
                                                                actionError = null
                                                                onRefresh()
                                                            }
                                                            .onFailure { actionError = it.message }
                                                    }
                                                }
                                            ) {
                                                ReactionText(
                                                    target.account,
                                                    listOf(chip.reaction to chip.count.toString()),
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
                                                formatOutgoingStatus(message.sendState, message.id, message.unread, encrypted = secretDialog),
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
                                                onClick = { save(draft.withReply(message.id)) },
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
                                if (business != null && message.isOutgoingSubmission(MessageObject.MESSAGE_SEND_STATE_SEND_ERROR)) {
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
                                    ) { Text(if (message.source?.grouped_id != 0L) "仅重试此项" else "重试原消息") }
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
                                        is InlineButtonAction.UrlAuth -> {
                                            val btnKey = "${message.id}:$rowIdx:$colIdx"
                                            pendingBotCallbackKey = btnKey
                                            scope.launch {
                                                when (val outcome = runCatching { nativeRequestUrlAuth(target, message.id, action.buttonId, action.url) }
                                                    .getOrElse { UrlAuthOutcome.Open(action.url) }) {
                                                    is UrlAuthOutcome.Open -> onOpenUrl?.invoke(outcome.url) ?: run { feedback = "链接：${outcome.url}" }
                                                    is UrlAuthOutcome.Ask -> urlAuthPrompt = message.id to outcome
                                                }
                                                pendingBotCallbackKey = null
                                            }
                                        }
                                        is InlineButtonAction.CopyText -> {
                                            runCatching { copyTextToClipboard(composeContext, action.copyText) }
                                                .onSuccess { feedback = "已复制内容" }
                                                .onFailure { actionError = it.message }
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
                                                switchInlinePick = queryText
                                            } else if (draft.submission.isEmpty()) {
                                                composerCursor.pendingSelection = TextRange(queryText.length)
                                                save(draft.copy(text = queryText, attachment = null, attachments = emptyList(), entitySpans = emptyList()))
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
            label = floatingDateLabel,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp)
        )
        if (result == null || cloudHistory?.loading == true || messages.isEmpty() && filling != null) {
            LinearProgressIndicator(Modifier.align(Alignment.TopCenter).fillMaxWidth())
        } else if (filling == HistoryPage.Newer) {
            LinearProgressIndicator(Modifier.align(Alignment.BottomCenter).fillMaxWidth())
        }
        if (showScrollToBottom) {
            Box(Modifier.align(Alignment.BottomEnd).padding(14.dp)) {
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
            if (tooLong) {
                val activeLimit = composerTextLimit(target.account.slot, draft.hasAttachments)
                Text("草稿最多 $activeLimit 字符，原内容已保留", Modifier.padding(horizontal = 16.dp, vertical = 2.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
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
                    onTextEdited = { textEditRevision++ },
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
                    cursorState = composerCursor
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
                CompositionLocalProvider(LocalChatMediaActive provides (LocalChatMediaActive.current && viewer == null)) {
                    ChatEmojiStickerPanel(
                        provider = stickerProvider,
                        onInsertEmoji = { emoji ->
                            val before = draft.composerText
                            val selection = if (business == null) TextRange(before.length) else composerCursor.selection
                            val (nextText, nextSel) = insertAtSelection(before, selection, emoji)
                            tooLong = nextText.length > composerTextLimit(target.account.slot, draft.hasAttachments && draft.submission.isEmpty())
                            if (!tooLong) {
                                composerCursor.pendingSelection = nextSel
                                if (nextText != before) textEditRevision++
                                save(draft.withComposerText(nextText))
                            }
                        },
                        onStickerSent = { msg ->
                            feedback = msg
                            if (draft.replyId != 0 && draft.submission.isEmpty()) save(draft.withReply(0))
                            onRefresh()
                        },
                        onClose = { emojiPanelOpen = false },
                        confirmBeforeSend = confirmBeforeSend,
                        replyToId = if (draft.submission.isEmpty()) draft.replyId else 0
                    )
                }
            } else if (replyKeyboardOpen && activeReplyKeyboard != null) {
                ReplyKeyboardPanel(
                    keyboard = activeReplyKeyboard,
                    enabled = draft.submission.isEmpty() && !keyboardSending,
                    onButtonTap = { btn ->
                        when {
                            !btn.isSupported -> feedback = btn.unsupportedHint ?: "暂不支持该快捷键盘按钮"
                            business == null -> save(draft.copy(text = btn.text.take(4096), entitySpans = emptyList()))
                            confirmBeforeSend -> keyboardConfirm = activeReplyKeyboard to btn.text
                            else -> sendKeyboardButton(activeReplyKeyboard, btn.text)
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
