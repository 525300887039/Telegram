package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.telegram.messenger.UserConfig

/** Save even a quick departure before the draft store's debounced position write. Never retain the list after disposal. */
@Composable
internal fun TrackChatReadingPlace(visit: ChatVisit, target: ChatKey, position: LazyListState) {
    DisposableEffect(visit, target, position) {
        val reader: () -> ChatReadingPlace? = {
            val (key, offset) = position.readingPlace()
            (key as? Int)?.let { ChatReadingPlace(target, it, offset) }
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
        fun current() = request === attempt && target.account.isActive()
        try {
            val found = ensureMessageCached(target, id)
            ensureActive()
            if (!current()) return@LaunchedEffect
            if (found) history.open(id)
            ensureActive()
            if (!current()) return@LaunchedEffect
            if (found && history.failure != null) {
                failure = ExChat.couldnTReadLocalMessagePlease
            } else if (!found || history.messages.none { it.id == id }) {
                failure = if (request.restored == null) ExChat.originalMessageWasDeletedOrIs else ExChat.lastReadMessageIsNoLonger
            } else {
                opening = request.opening()
                visit.arrived = true
            }
        } catch (_: TimeoutCancellationException) {
            if (current()) failure = ExChat.couldnTLoadThisMessageCheck
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (current()) failure = ExChat.couldnTLoadOriginalMessageCheck
        }
    }
    if (opening == null) {
        val problem = failure
        // What is here at once comes without a word.
        var slow by remember(request) { mutableStateOf(false) }
        LaunchedEffect(request) { delay(300); slow = true }
        if (slow || problem != null) Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (problem == null) PageLoading() else PageNote(problem, onRetry = {
                failure = null
                attempt = ChatArrival(first.messageId, first.restored)
            })
            // Only this message is missing. The chat can be read.
            if (request.messageId != 0) TextButton(onClick = {
                failure = null
                attempt = ChatArrival(0)
            }) { Text(ExChat.openChatDirectly) }
        }
    }
    return opening
}

/** The return place is private to this visit. A new message link still highlights its own id at offset zero. */
internal fun ChatOpening.readingPlace(target: ChatKey, draft: LocalChatDraft): ChatReadingPlace =
    restored?.takeIf { it.key == target } ?: ChatReadingPlace(target, draft.anchor, draft.offset)
