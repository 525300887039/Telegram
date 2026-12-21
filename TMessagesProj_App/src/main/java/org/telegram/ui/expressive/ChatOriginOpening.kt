package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import org.telegram.messenger.UserConfig

/** Save even a quick departure before the draft store's debounced position write. Never retain the list after disposal. */
@Composable
internal fun TrackChatReadingPlace(visit: ChatVisit, target: ChatKey, position: LazyListState) {
    DisposableEffect(visit, target, position) {
        val reader: () -> ChatReadingPlace? = {
            val first = position.layoutInfo.visibleItemsInfo.firstOrNull { it.index == position.firstVisibleItemIndex }
            (first?.key as? Int)?.let { ChatReadingPlace(target, it, position.firstVisibleItemScrollOffset) }
        }
        visit.selectedKey = target
        visit.reader = reader
        onDispose {
            if (visit.reader === reader) {
                reader()?.let { visit.place = it }
                visit.reader = null
            }
        }
    }
}

/** Each attempt owns the list until the requested window is available or the reader cancels. */
internal class ChatArrival(val messageId: Int, val restored: ChatReadingPlace? = null) {
    fun opening() = ChatOpening(restored = restored, anchorId = if (restored == null) messageId else 0)
}

/** An ordinary visit can display the composer immediately. Only exact links and returns need a verified window. */
@Composable
internal fun rememberChatOpening(
    target: ChatKey,
    visit: ChatVisit,
    history: CachedHistory,
    position: LazyListState,
    store: ChatDraftStore,
    requestedId: Int,
    autoMarkRead: Boolean,
    skipUnread: Boolean = false
): ChatOpening? {
    TrackChatReadingPlace(visit, target, position)
    val first = remember(history, visit) {
        val place = visit.placeFor(target)
        when {
            !visit.arrived && requestedId > 0 -> ChatArrival(requestedId)
            place != null -> ChatArrival(place.messageId, place)
            else -> ChatArrival(0)
        }
    }
    var attempt by remember(first) { mutableStateOf(first) }
    var opening by remember(first) { mutableStateOf<ChatOpening?>(if (first.messageId == 0) ChatOpening() else null) }
    var failure by remember(first) { mutableStateOf<String?>(null) }
    val request = attempt
    LaunchedEffect(request) {
        val id = request.messageId
        if (id == 0) {
            val saved = runCatching { store.read(target).anchor }.getOrDefault(0)
            if (target.isCommentThread) {
                history.open(if (visit.arrived) saved else 0)
                opening = ChatOpening()
            } else {
                val state = if (skipUnread || visit.placeFor(target) != null) ChatReadState() else loadChatReadState(target)
                ensureActive()
                if (request !== first || !history.initialized && !history.loading) {
                    opening = history.openChat(state, saved, autoMarkRead, isSecretDialog(target.dialogId))
                } else opening = ChatOpening()
            }
            visit.arrived = true
            return@LaunchedEffect
        }
        fun current() = request === attempt && target.account.slot == UserConfig.selectedAccount && permissionIdentityValid(target)
        try {
            val found = ensureMessageCached(target, id)
            ensureActive()
            if (!current()) return@LaunchedEffect
            if (found) history.open(id)
            ensureActive()
            if (!current()) return@LaunchedEffect
            if (found && history.failure != null) {
                failure = "无法读取本机消息，请重试。"
            } else if (!found || history.messages.none { it.id == id }) {
                failure = if (request.restored == null) "原消息已删除或无权访问。" else "上次阅读的消息已失效。"
            } else {
                opening = request.opening()
                visit.arrived = true
            }
        } catch (_: TimeoutCancellationException) {
            if (current()) failure = "定位消息超时，请检查网络后重试。"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (current()) failure = "无法加载原消息，请检查网络和访问权限后重试。"
        }
    }
    if (opening == null) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (failure == null) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text(failure ?: "正在定位消息…", style = MaterialTheme.typography.bodyMedium)
            }
            Row {
                if (failure != null) TextButton(onClick = {
                    failure = null
                    attempt = ChatArrival(first.messageId, first.restored)
                }) { Text(Ex.retry) }
                if (request.messageId != 0) TextButton(onClick = {
                    failure = null
                    attempt = ChatArrival(0)
                }) { Text(if (failure == null) "取消定位" else "继续浏览") }
            }
        }
    }
    return opening
}

/** The return place is private to this visit. A new message link still highlights its own id at offset zero. */
internal fun ChatOpening.readingPlace(target: ChatKey, draft: LocalChatDraft): ChatReadingPlace =
    restored?.takeIf { it.key == target } ?: ChatReadingPlace(target, draft.anchor, draft.offset)
