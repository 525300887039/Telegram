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
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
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
    private val fetch: suspend (offsetId: Int, limit: Int) -> CloudFetchPage
) {
    var loading by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var exhausted by mutableStateOf(false); private set
    var lastLoadedCount by mutableStateOf(0); private set
    private var autoLoaded = false
    private var closed = false
    private var lastRequest: Pair<Int, Int>? = null

    suspend fun load(offsetId: Int = 0, limit: Int = 30, timeoutMillis: Long = 20_000): Boolean {
        if (closed || loading || !current()) return false
        loading = true
        error = null
        lastRequest = offsetId to limit
        return try {
            val page = withTimeout(timeoutMillis) { fetch(offsetId, limit) }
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
     * Pulls the newest page once when hardly anything of the chat is cached. Reloads of [history] do not interrupt it,
     * and only a try that ran to its end counts: one that was cancelled with the screen starts over on the way back.
     */
    suspend fun autoLoad(history: CachedHistory, enough: Int) {
        if (autoLoaded) return
        snapshotFlow {
            history.initialized && !history.loading && !loading && !history.hasOlder && history.messages.size < enough
        }.first { it }
        if (closed || !current()) return
        if (load()) history.refresh()
        autoLoaded = true
    }

    suspend fun retry(timeoutMillis: Long = 20_000): Boolean {
        val (offsetId, limit) = lastRequest ?: (0 to 30)
        return load(offsetId, limit, timeoutMillis)
    }

    fun close() {
        closed = true
    }
}

/**
 * P1-2: makes sure [msgId] is in the local cache, fetching the page around it from the server when needed.
 * Returns false when the message no longer exists (deleted / inaccessible).
 */
internal suspend fun ensureMessageCached(key: ChatKey, msgId: Int): Boolean {
    if (msgId <= 0) return false
    suspend fun cached() = loadCachedMessage(key, msgId) != null
    if (cached()) return true
    if (!permissionIdentityValid(key)) return false
    runCatching { fetchNativeCloudHistory(key, msgId + 1, 30, addOffset = -15) }
    return runCatching { cached() }.getOrDefault(false)
}

internal suspend fun fetchNativeCloudHistory(key: ChatKey, offsetId: Int = 0, limit: Int = 30, addOffset: Int = 0): CloudFetchPage {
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
    val storage = MessagesStorage.getInstance(key.account.slot)
    val around = addOffset != 0 && offsetId > 0
    val maxId = if (around) offsetId - 1 else if (offsetId > 0) offsetId else Integer.MAX_VALUE
    storage.putMessages(response, key.dialogId, if (around) MessagesController.LOAD_AROUND_MESSAGE else MessagesController.LOAD_BACKWARD, maxId, false, CHAT_MODE_DEFAULT, key.topicId)
    // Wait on storageQueue barrier so SQLite writes finish before CachedHistory refreshes.
    suspendCancellableCoroutine<Unit> { continuation ->
        storage.storageQueue.postRunnable {
            AndroidUtilities.runOnUIThread {
                if (continuation.isActive) continuation.resume(Unit)
            }
        }
    }
    currentCoroutineContext().ensureActive()
    checkCurrent()
    val fetched = response.messages.size
    val reachedEnd = !around && (fetched < limit || response is TLRPC.TL_messages_messages)
    return CloudFetchPage(fetched, reachedEnd)
}

internal fun nativeDialogUnreadState(key: ChatKey): Pair<Int, Boolean> {
    if (!key.account.isCurrent()) return 0 to false
    val controller = MessagesController.getInstance(key.account.slot)
    if (key.topicId != 0L && key.dialogId < 0) {
        val topic = controller.topicsController.findTopic(-key.dialogId, key.topicId)
        return (topic?.unread_count ?: 0) to false
    }
    val dialog = controller.dialogs_dict.get(key.dialogId) ?: return 0 to false
    return dialog.unread_count to dialog.unread_mark
}

internal fun nativeMarkDialogAsRead(key: ChatKey, newestMessageId: Int, newestDate: Int, automatic: Boolean = false) {
    check(permissionIdentityValid(key)) { "账号或锁定状态已变化，请重新打开会话。" }
    check(UserConfig.selectedAccount == key.account.slot) { "请先在 Telegram 主界面切换到此账号，再标记已读。" }
    val controller = MessagesController.getInstance(key.account.slot)
    val dialog = controller.dialogs_dict.get(key.dialogId)
    if (automatic) check(newestMessageId != 0)
    val maxDate = if (automatic) newestDate else maxOf(newestDate, dialog?.last_message_date ?: 0)
    if (isSecretDialog(key.dialogId)) {
        val dlgTopNeg = dialog?.top_message?.takeIf { !automatic && it < 0 } ?: 0
        val argNeg = newestMessageId.takeIf { it < 0 } ?: 0
        val maxNegativeId = when {
            dlgTopNeg < 0 && argNeg < 0 -> minOf(dlgTopNeg, argNeg)
            argNeg < 0 -> argNeg
            dlgTopNeg < 0 -> dlgTopNeg
            else -> 0
        }
        check(maxNegativeId < 0 || maxDate > 0) { "尚无可标记已读的消息。" }
        controller.markDialogAsRead(key.dialogId, 0, maxNegativeId, maxDate, false, 0L, 0, true, 0)
        return
    }
    val topic = if (key.topicId != 0L && key.dialogId < 0) controller.topicsController.findTopic(-key.dialogId, key.topicId) else null
    val topId = when {
        automatic -> newestMessageId
        key.topicId != 0L -> maxOf(newestMessageId, topic?.top_message ?: 0)
        else -> maxOf(newestMessageId, dialog?.top_message ?: 0)
    }
    check(topId > 0) { "尚无可标记已读的消息。" }
    controller.markDialogAsRead(key.dialogId, topId, topId, maxDate, false, key.topicId, 0, true, 0)
    if (!automatic) clearMentionAndReactionBadges(key.account.slot, key.dialogId, key.topicId)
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
