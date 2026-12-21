package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.NativeByteBuffer
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class CloudFetchPage(val fetchedCount: Int, val reachedEnd: Boolean)

/**
 * On-demand cloud history fetcher scoped to one chat lifetime.
 * Strictly read-only on Telegram servers (never marks messages as read).
 * Guarded by account/login/lock identity checks, timeout, cancellation, and disposal.
 */
internal class CloudHistoryLoader(
    private val current: () -> Boolean,
    private val fetch: suspend (offsetId: Int, limit: Int, page: HistoryPage) -> CloudFetchPage
) {
    var loading by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var exhausted by mutableStateOf(false); private set
    var lastLoadedCount by mutableStateOf(0); private set
    private var closed = false
    private var lastRequest: Pair<Int, Int>? = null

    suspend fun load(offsetId: Int = 0, limit: Int = 30, timeoutMillis: Long = 20_000): Boolean {
        if (closed || loading || !current()) return false
        loading = true
        error = null
        lastRequest = offsetId to limit
        return try {
            val page = withTimeout(timeoutMillis) { fetch(offsetId, limit, HistoryPage.Older) }
            currentCoroutineContext().ensureActive()
            if (!closed && current()) {
                lastLoadedCount = page.fetchedCount
                if (page.reachedEnd) exhausted = true
                true
            } else {
                false
            }
        } catch (timeout: TimeoutCancellationException) {
            if (!closed && current()) error = "云端历史拉取超时，请检查网络后重试。"
            false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!closed && current()) error = failure.message?.takeIf { it.isNotBlank() } ?: "云端历史拉取失败，请重试。"
            false
        } finally {
            loading = false
        }
    }

    /**
     * Gets what [CachedHistory] lacks next to message [from], or the newest messages for 0. Nobody asked for this by
     * hand, so a failure is only reported to the caller: the messages that are cached stay on the screen either way.
     */
    suspend fun fill(from: Int, page: HistoryPage): Boolean {
        if (closed || !current()) return false
        return try {
            // Opening a chat waits for the page around the first unread message, scrolling does not wait for the others.
            val result = withTimeout(if (page == HistoryPage.Around) 4_000 else 20_000) { fetch(from, if (page == HistoryPage.Latest) 20 else 100, page) }
            if (page == HistoryPage.Older && result.reachedEnd) exhausted = true
            !closed && current()
        } catch (timeout: TimeoutCancellationException) {
            false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            FileLog.e(failure)
            false
        }
    }

    suspend fun retry(timeoutMillis: Long = 20_000): Boolean {
        val (offsetId, limit) = lastRequest ?: (0 to 30)
        return load(offsetId, limit, timeoutMillis)
    }

    fun close() {
        closed = true
    }
}

/** The lookup before and after getReplies must use the same thread, even if the dialog contains other replies. */
internal suspend fun locateChatOrigin(
    key: ChatKey,
    msgId: Int,
    current: () -> Boolean,
    cached: suspend (ChatKey, Int) -> Boolean,
    fetch: suspend (ChatKey, Int) -> Unit
): Boolean {
    currentCoroutineContext().ensureActive()
    if (msgId == 0 || !current()) return false
    val found = cached(key, msgId)
    currentCoroutineContext().ensureActive()
    if (!current()) return false
    if (found) return true
    if (msgId < 0 || isSecretDialog(key.dialogId)) return false
    fetch(key, msgId)
    currentCoroutineContext().ensureActive()
    if (!current()) return false
    val available = cached(key, msgId)
    currentCoroutineContext().ensureActive()
    return available && current()
}

internal suspend fun ensureMessageCached(key: ChatKey, msgId: Int): Boolean = withTimeout(10_000) {
    locateChatOrigin(key, msgId,
        current = { permissionIdentityValid(key) && key.account.slot == UserConfig.selectedAccount },
        cached = { target, id -> loadCachedMessage(target, id)?.source != null },
        fetch = { target, id -> fetchNativeCloudHistory(target, id, 40, HistoryPage.Around) }
    )
}

/** How many of the messages [HistoryPage.Around] one come from before it, or are the message itself. */
private const val AROUND_OLDER = 20

/**
 * Gets [limit] messages into the database: those older or newer than message [from], or those around it. Without a
 * message it gets the newest ones.
 */
internal suspend fun fetchNativeCloudHistory(key: ChatKey, from: Int = 0, limit: Int = 30, page: HistoryPage = HistoryPage.Older): CloudFetchPage {
    require(limit in 1..100)
    // P2-B6: secret chat history only exists on the devices; there is no cloud copy to fetch.
    if (isSecretDialog(key.dialogId)) return CloudFetchPage(0, true)
    fun checkCurrent() { check(permissionIdentityValid(key)) { "账号或锁定状态已变化，请重新打开会话。" } }
    checkCurrent()
    val controller = MessagesController.getInstance(key.account.slot)
    val peer = controller.getInputPeer(key.dialogId)
    if (peer == null || peer is TLRPC.TL_inputPeerEmpty) {
        error("会话地址尚未就绪，请返回列表后重试。")
    }
    if (ConnectionsManager.getInstance(key.account.slot).connectionState == ConnectionsManager.ConnectionStateWaitingForNetwork) {
        error("当前没有网络，请联网后重试。")
    }
    // The server counts from the first message below offset_id. A negative offset moves the page toward the present.
    val newest = page == HistoryPage.Latest || page == HistoryPage.Older && from <= 0
    val offsetId = when {
        newest -> 0
        page == HistoryPage.Older -> from
        else -> from.coerceIn(0, Int.MAX_VALUE - 1) + 1
    }
    val addOffset = when (page) {
        HistoryPage.Newer -> -limit
        HistoryPage.Around -> -(limit - AROUND_OLDER).coerceAtLeast(limit / 2)
        else -> 0
    }
    val request: TLObject = if (key.topicId != 0L) {
        TLRPC.TL_messages_getReplies().apply {
            this.peer = peer
            this.msg_id = key.topicId.toInt()
            this.offset_id = offsetId
            this.add_offset = addOffset
            this.limit = limit
        }
    } else {
        TLRPC.TL_messages_getHistory().apply {
            this.peer = peer
            this.offset_id = offsetId
            this.add_offset = addOffset
            this.limit = limit
        }
    }
    val response = suspendCancellableCoroutine<TLRPC.messages_Messages> { continuation ->
        if (!permissionIdentityValid(key)) {
            continuation.cancel()
            return@suspendCancellableCoroutine
        }
        val manager = ConnectionsManager.getInstance(key.account.slot)
        val reqId = manager.sendRequest(request, { res, err ->
            AndroidUtilities.runOnUIThread {
                if (continuation.isActive) {
                    if (!permissionIdentityValid(key)) {
                        continuation.cancel()
                    } else if (err != null || res !is TLRPC.messages_Messages) {
                        val detail = err?.text?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                        continuation.resumeWithException(IllegalStateException("云端历史拉取失败$detail，请重试。"))
                    } else {
                        continuation.resume(res)
                    }
                }
            }
        })
        continuation.invokeOnCancellation { manager.cancelRequest(reqId, true) }
    }
    currentCoroutineContext().ensureActive()
    checkCurrent()
    controller.putUsers(response.users, false)
    controller.putChats(ArrayList(response.chats.filter { it !is TLRPC.TL_community }), false)
    storeHistoryPage(key, response, from, page)
    currentCoroutineContext().ensureActive()
    checkCurrent()
    val fetched = response.messages.size
    val reachedEnd = page == HistoryPage.Older && (fetched < limit || response is TLRPC.TL_messages_messages)
    return CloudFetchPage(fetched, reachedEnd)
}

/** Puts an answer of the server into the database, with a record of the stretch of the history that it completes. */
internal suspend fun storeHistoryPage(key: ChatKey, response: TLRPC.messages_Messages, from: Int, page: HistoryPage) = suspendCancellableCoroutine<Unit> { continuation ->
    val storage = MessagesStorage.getInstance(key.account.slot)
    val newest = page == HistoryPage.Latest || page == HistoryPage.Older && from <= 0
    storage.storageQueue.postRunnable {
        if (!continuation.isActive) return@postRunnable
        if (!key.account.isCurrent()) {
            continuation.cancel()
            return@postRunnable
        }
        runCatching { markUnread(storage.database, key, response.messages) }.onFailure { FileLog.e(it) }
        val originals = runCatching { fetchedOriginals(storage.database, key.dialogId, response.messages) }.onFailure { FileLog.e(it) }.getOrDefault(emptyList())
        val type = when {
            // This chat may grow without the database hearing of it, so what comes after the answer stays unknown.
            newest && runCatching { missesUpdates(storage.database, key) }.getOrDefault(false) -> MessagesController.LOAD_AROUND_MESSAGE
            newest || page == HistoryPage.Older -> MessagesController.LOAD_BACKWARD
            page == HistoryPage.Newer -> MessagesController.LOAD_FORWARD
            else -> MessagesController.LOAD_AROUND_MESSAGE
        }
        storage.putMessages(response, key.dialogId, type, if (newest) Int.MAX_VALUE else from, false, CHAT_MODE_DEFAULT, key.topicId)
        // putMessages queued its own work: wait for it before anybody reads the cache.
        storage.storageQueue.postRunnable {
            runCatching { restoreOriginals(storage.database, key.dialogId, originals) }.onFailure { FileLog.e(it) }
            AndroidUtilities.runOnUIThread { if (continuation.isActive) continuation.resume(Unit) }
        }
    }
}

/** The message with [originalId], to which the message [id] replies, as [nativeLoadReplies] got it. */
private class FetchedOriginal(val id: Int, val originalId: Int, val data: NativeByteBuffer)

/** What [messages] reply to, as far as it was asked for. An answer of the server does not have it, and replaces their rows in the database. */
private fun fetchedOriginals(database: SQLiteDatabase, dialogId: Long, messages: List<TLRPC.Message>): List<FetchedOriginal> {
    val replies = messages.filter { it.reply_to != null }.joinToString(",") { it.id.toString() }
    if (replies.isEmpty()) return emptyList()
    val cursor = database.queryFinalized("SELECT mid, reply_to_message_id, replydata FROM messages_v2 WHERE uid = ? AND mid IN($replies) AND replydata IS NOT NULL", dialogId)
    return try {
        buildList { while (cursor.next()) cursor.byteBufferValue(2)?.let { add(FetchedOriginal(cursor.intValue(0), cursor.intValue(1), it)) } }
    } finally { cursor.dispose() }
}

private fun restoreOriginals(database: SQLiteDatabase, dialogId: Long, originals: List<FetchedOriginal>) {
    if (originals.isEmpty()) return
    try {
        for (table in listOf("messages_v2", "messages_topics")) {
            val state = database.executeFast("UPDATE $table SET replydata = ?, reply_to_message_id = ? WHERE mid = ? AND uid = ?")
            try {
                for (original in originals) {
                    state.requery()
                    state.bindByteBuffer(1, original.data)
                    state.bindInteger(2, original.originalId)
                    state.bindInteger(3, original.id)
                    state.bindLong(4, dialogId)
                    state.step()
                }
            } finally { state.dispose() }
        }
    } finally { originals.forEach { it.data.reuse() } }
}

/**
 * The server does not say which messages of a history are unread, and the unread counts are kept by these flags. Nothing
 * counts as unread in a chat that is not in the chat list: it would be taken off the count once the chat was joined.
 * Storage queue only.
 */
private fun markUnread(database: SQLiteDatabase, key: ChatKey, messages: List<TLRPC.Message>) {
    val topic = key.topicId != 0L && !key.isCommentThread
    val cursor = if (topic) database.queryFinalized("SELECT max_read_id, read_outbox FROM topics WHERE did = ? AND topic_id = ?", key.dialogId, key.topicId)
    else database.queryFinalized("SELECT inbox_max, outbox_max FROM dialogs WHERE did = ?", key.dialogId)
    val (inbox, outbox) = try { if (cursor.next()) cursor.intValue(0) to cursor.intValue(1) else Int.MAX_VALUE to Int.MAX_VALUE } finally { cursor.dispose() }
    for (message in messages) {
        message.unread = (if (message.out) outbox else inbox) < message.id &&
            message.action !is TLRPC.TL_messageActionChatMigrateTo && message.action !is TLRPC.TL_messageActionChannelCreate
    }
}

/** The cached messages of [key], which [loader] completes. The server has no copy of a secret chat. */
internal fun nativeCachedHistory(key: ChatKey, loader: CloudHistoryLoader): CachedHistory {
    val exists: suspend (CacheQuery) -> Boolean = { cachedMessagesExist(key, it) }
    return if (isSecretDialog(key.dialogId)) CachedHistory({ loadCachedMessages(key, it) }, exists = exists)
    else CachedHistory({ loadCachedMessages(key, it) }, { from, page -> loader.fill(from, page) }, exists)
}

private const val SYNC_INTERVAL_MS = 60_000L
private const val SYNC_RETRY_MS = 5_000L

/**
 * Gets the newest messages where nothing else brings them: once for a chat that is not in the chat list or has nothing
 * cached, and again and again while a channel or group is open that was not joined.
 */
@Composable
internal fun SyncHistoryEffect(
    key: ChatKey,
    history: CachedHistory,
    position: androidx.compose.foundation.lazy.LazyListState,
    active: Boolean,
    opening: ChatOpening = ChatOpening()
) {
    LaunchedEffect(history, active) {
        if (!active || isSecretDialog(key.dialogId)) return@LaunchedEffect
        snapshotFlow { history.initialized }.first { it }
        if (history.messages.isNotEmpty() && !readStorage(key, false) { missesUpdates(it, key) }) return@LaunchedEffect
        while (true) {
            // Index zero can also be the start of a window around an old link with no newer rows cached.
            val first = history.messages.firstOrNull()?.id
            val anchor = opening.restored?.messageId ?: opening.anchorId
            val answered = history.sync {
                history.messages.firstOrNull()?.id == first && (anchor == 0 || first != anchor) &&
                    position.firstVisibleItemIndex == 0 && position.firstVisibleItemScrollOffset == 0
            }
            val chat = MessagesController.getInstance(key.account.slot).getChat(-key.dialogId)
            if (answered && (chat == null || !ChatObject.isNotInChat(chat))) break
            delay(if (answered) SYNC_INTERVAL_MS else SYNC_RETRY_MS)
        }
    }
}

@Composable
internal fun CloudHistoryStatus(loader: CloudHistoryLoader, onRetry: () -> Unit) {
    if (loader.loading) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
            Row(
                Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Text("正在从云端拉取历史消息…", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    loader.error?.let { message ->
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onRetry) { Text("重试云端拉取") }
            }
        }
    }
}
