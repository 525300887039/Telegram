package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class DiscussionAnchor(
    val discussionDialogId: Long,
    val rootMessageId: Int,
    val postPreview: String = ""
)

internal class ChannelCommentsLoader(
    val resolveDiscussion: suspend (ChatSelection, Int) -> DiscussionAnchor
)

internal fun nativeChannelCommentsLoader(): ChannelCommentsLoader = ChannelCommentsLoader { selection, channelMessageId ->
    val key = ChatKey(selection.account, selection.dialogId)
    check(permissionIdentityValid(key)) { "账号或锁定状态已变化，请重新打开评论区。" }
    val controller = MessagesController.getInstance(selection.account.slot)
    val peer = controller.getInputPeer(selection.dialogId)
    check(peer != null && peer !is TLRPC.TL_inputPeerEmpty) { "频道地址尚未就绪。" }
    val req = TLRPC.TL_messages_getDiscussionMessage().apply {
        this.peer = peer
        this.msg_id = channelMessageId
    }
    val response = try {
        withTimeout(20_000) {
            suspendCancellableCoroutine<TLRPC.TL_messages_discussionMessage> { continuation ->
                if (!permissionIdentityValid(key)) {
                    continuation.cancel()
                    return@suspendCancellableCoroutine
                }
                val manager = ConnectionsManager.getInstance(selection.account.slot)
                val reqId = manager.sendRequest(req, { res, err ->
                    AndroidUtilities.runOnUIThread {
                        if (continuation.isActive) {
                            if (!permissionIdentityValid(key)) continuation.cancel()
                            else if (err != null || res !is TLRPC.TL_messages_discussionMessage) {
                                val detail = err?.text?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                                continuation.resumeWithException(IllegalStateException("评论区加载失败$detail，请重试。"))
                            } else {
                                continuation.resume(res)
                            }
                        }
                    }
                })
                continuation.invokeOnCancellation { manager.cancelRequest(reqId, true) }
            }
        }
    } catch (_: TimeoutCancellationException) {
        error("评论区加载超时，请重试。")
    } catch (c: CancellationException) { throw c }
    currentCoroutineContext().ensureActive()
    check(permissionIdentityValid(key)) { "账号或锁定状态已变化。" }
    controller.putUsers(response.users, false)
    controller.putChats(ArrayList(response.chats.filter { it !is TLRPC.TL_community }), false)
    val root = response.messages.firstOrNull { it !is TLRPC.TL_messageEmpty && it.id > 0 }
        ?: error("未找到关联讨论消息，原帖可能已删除。")
    val discussionDialogId = DialogObject.getPeerDialogId(root.peer_id)
    check(discussionDialogId != 0L) { "关联讨论群地址无效。" }
    val safe = cachedMessage(root, root.id, root.date, root.out, root.ttl_period, ignoredRestrictionReasonsForAccount(selection.account.slot))
    DiscussionAnchor(
        discussionDialogId = discussionDialogId,
        rootMessageId = root.id,
        postPreview = safe.text.replace('\n', ' ').trim()
    )
}

@Composable
internal fun ColumnScope.ChannelCommentsScreen(
    destination: ExpressiveDestination.ChannelComments,
    store: ChatDraftStore,
    loader: ChannelCommentsLoader = remember { nativeChannelCommentsLoader() },
    onOpenUsername: ((String) -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    onOpenPeer: ((dialogId: Long, messageId: Int) -> Unit)? = null,
    onCancelPendingOrigin: () -> Unit = {},
    originPending: () -> Boolean = { false },
    onRegisterBackHandler: ((() -> Boolean)?) -> Unit = {},
    onAccountGone: () -> Unit = {}
) {
    var anchor by remember(destination) { mutableStateOf<DiscussionAnchor?>(null) }
    var loading by remember(destination) { mutableStateOf(true) }
    var error by remember(destination) { mutableStateOf<String?>(null) }
    var reloadEpoch by remember(destination) { mutableIntStateOf(0) }

    LaunchedEffect(destination, reloadEpoch) {
        loading = true
        error = null
        try {
            val account = destination.selection.account
            val channel = ChatKey(account, destination.selection.dialogId)
            fun current() = account.slot == UserConfig.selectedAccount && permissionIdentityValid(channel)
            check(current()) { "账号或锁定状态已变化，请重新打开评论区。" }
            // A return to these comments also works offline. A new visit resolves the association afresh.
            val resolved = destination.visit.discussion ?: loader.resolveDiscussion(destination.selection, destination.channelMessageId)
            currentCoroutineContext().ensureActive()
            check(current()) { "账号或锁定状态已变化，请重新打开评论区。" }
            check(resolved.matches(destination)) { "关联讨论已变化或原帖已失效，请从频道重新打开。" }
            destination.visit.discussion = resolved
            anchor = resolved
        } catch (c: CancellationException) { throw c }
        catch (e: Exception) { error = e.message ?: "无法加载评论区，请重试。" }
        finally { loading = false }
    }

    val previewText = anchor?.postPreview?.takeIf { it.isNotBlank() }
        ?: destination.postPreview.ifBlank { "频道消息 #${destination.channelMessageId}" }

    val post = CommentPost(destination.selection.dialogId, destination.channelMessageId, previewText)
    if (loading || error != null) CommentPostHeader(post, onOpenPeer)

    if (loading) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            Text("正在连接关联讨论评论区…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }

    error?.let { err ->
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(err, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { reloadEpoch++ }) { Text(Ex.retry) }
            }
        }
        return
    }

    val resolved = anchor ?: return
    // P0-6: the discussion group is not a forum; rootMessageId is a comment thread id, not a topic id.
    val target = ChatKey(destination.selection.account, resolved.discussionDialogId, resolved.rootMessageId.toLong(), isCommentThread = true)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cloudHistory = remember(target) {
        CloudHistoryLoader({ permissionIdentityValid(target) }) { from, limit, page -> fetchNativeCloudHistory(target, from, limit, page) }
    }
    val history = remember(target) { nativeCachedHistory(target, cloudHistory) }
    val position = remember(target) { LazyListState() }
    val metadata = remember(target) { PermissionMetadata() }
    val permissions = rememberChatPermissions(target, metadata)
    var mediaRevision by remember(target) { mutableIntStateOf(0) }
    var generation by rememberChatNotificationGeneration(target.account, target.dialogId) { mediaRevision++ }
    val active = remember(generation, destination.selection.account) { destination.selection.account.isCurrent() }
    if (!active) { LaunchedEffect(Unit) { onAccountGone() }; return }
    val mediaActive = LocalChatMediaActive.current
    ChatPermissionEffect(target, permissions, mediaActive)
    DisposableEffect(permissions) { onDispose { permissions.close() } }
    DisposableEffect(cloudHistory) { onDispose { cloudHistory.close() } }
    val livePrefs = rememberExpressivePreferences()
    val opening = rememberChatOpening(target, destination.visit, history, position, store,
        destination.commentId, livePrefs.autoMarkRead) ?: return
    LaunchedEffect(generation) {
        if (generation > 0 && history.initialized) history.refresh()
    }
    LaunchedEffect(mediaRevision) {
        if (mediaRevision > 0 && history.initialized) history.remapMedia(target.account.slot)
    }
    SyncHistoryEffect(target, history, position, mediaActive, opening)
    PermissionStatus(permissions)
    CloudHistoryStatus(cloudHistory) {
        scope.launch { if (cloudHistory.retry()) history.refresh() }
    }
    val seenContent = remember(target) { SeenContentReporter(target) }
    CachedChatBody(
        target = target,
        result = if (!history.initialized && history.failure == null) null else history.failure?.let { Result.failure(it) } ?: Result.success(history.messages),
        store = store,
        loading = history.loading || cloudHistory.loading,
        hasOlder = history.hasOlder,
        hasNewer = history.hasNewer,
        onOlder = { scope.launch { history.older() } },
        onNewer = { scope.launch { history.newer() } },
        onRetry = { scope.launch { history.retry() } },
        onLatest = { history.open() },
        position = position,
        business = remember(target, destination.channelMessageId) {
            nativeChatBusiness(target, metadata, permissions,
                commentPost = "${destination.selection.name} · 帖子 #${destination.channelMessageId}\n${previewText.take(96)}")
        },
        cloudHistory = cloudHistory,
        onLoadCloudLatest = { scope.launch { if (cloudHistory.load(0, 100)) history.refresh() } },
        onLoadCloudOlder = { offsetId -> scope.launch { if (cloudHistory.load(offsetId, 100)) history.refresh() } },
        filling = history.filling,
        messageActions = remember(target) { nativeChatMessageActions(target, context) },
        onOpenUsername = onOpenUsername,
        onOpenUrl = onOpenUrl,
        onOpenPeer = onOpenPeer,
        commentPost = post,
        onCancelPendingOrigin = onCancelPendingOrigin,
        originPending = originPending,
        stickerProvider = remember(target) { nativeStickerPanelProvider(target, metadata, permissions) },
        onOpenDialogWithDraft = null,
        onEnsureJumpTarget = { id -> ensureMessageCached(target, id) },
        onJumpToMessage = { id -> history.openForJump(id) },
        opening = opening,
        initialAnchorId = opening.anchorId,
        onRegisterBackHandler = onRegisterBackHandler,
        confirmBeforeSend = livePrefs.confirmBeforeSend,
        autoMarkReadEnabled = livePrefs.autoMarkRead,
        onContentSeen = seenContent::report,
        onRefresh = { generation++ }
    )
}

internal data class CommentPost(val dialogId: Long, val id: Int, val preview: String)

@Composable
internal fun CommentPostHeader(post: CommentPost, onOpenPeer: ((Long, Int) -> Unit)?) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
            .clickable(enabled = onOpenPeer != null && post.id > 0, onClickLabel = "查看频道原帖") {
                onOpenPeer?.invoke(post.dialogId, post.id)
            }
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("频道原帖", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            Text(post.preview, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
