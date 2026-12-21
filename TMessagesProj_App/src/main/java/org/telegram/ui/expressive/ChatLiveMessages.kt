package org.telegram.ui.expressive

import android.os.SystemClock
import androidx.collection.LongSparseArray
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.telegram.messenger.MediaDataController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_update

// What happens to a message after it has arrived: reactions, votes, views and comments. Telegram says little about that by itself,
// so the chat asks about the messages that are on the screen.

private const val LOOK_AGAIN_MS = 1_500L

/** The official apps ask this often how the votes stand. */
private const val POLL_VOTES_MS = 30_000L
private const val ANSWER_TIMEOUT_MS = 15_000L

/** Keeps the messages in view up to date, and finds what the loaded ones reply to. */
@Composable
internal fun LiveMessagesEffect(items: List<ChatDisplayItem>, position: LazyListState, active: Boolean, actions: ChatMessageActions?) {
    val rows by rememberUpdatedState(items)
    val questions = remember(position, actions) {
        listOfNotNull(
            actions?.pollReactions?.let { ViewQuestion(REACTION_POLL_MS, { message -> !message.mine }, it) },
            actions?.pollVotes?.let { ViewQuestion(POLL_VOTES_MS, { message -> message.media?.poll?.closed == false }, it) },
            actions?.countViews?.let { ViewQuestion(Long.MAX_VALUE, CachedMessage::hasCounts, it) } // Each counts once.
        )
    }
    // One look at the screen serves every question.
    LaunchedEffect(position, active, questions) {
        if (!active || questions.isEmpty()) return@LaunchedEffect
        coroutineScope {
            while (true) {
                delay(LOOK_AGAIN_MS)
                val now = SystemClock.elapsedRealtime()
                val inView = position.layoutInfo.visibleItemsInfo
                    .flatMap { row -> rows.getOrNull(row.index)?.takeIf { it.key == row.key }?.messages.orEmpty() }
                    .filter { message -> message.id > 0 && !message.service }
                questions.forEach { it.askAbout(inView, now, this) }
            }
        }
    }
    MissingRepliesEffect(items, position, active, actions?.loadReplies)
}

/**
 * Hands the [wanted] messages in view to [ask], and those that stay there again after [interval] milliseconds. Nothing more
 * is asked until the answer has come.
 */
private class ViewQuestion(
    private val interval: Long,
    private val wanted: (CachedMessage) -> Boolean,
    private val ask: suspend (List<CachedMessage>) -> Unit
) {
    private val asked = HashMap<Int, Long>()
    private var answer: Job? = null

    fun askAbout(inView: List<CachedMessage>, now: Long, scope: CoroutineScope) {
        if (answer?.isActive == true) return
        val due = inView.filter { message -> wanted(message) && asked[message.id].let { it == null || now - it >= interval } }
        if (due.isEmpty()) return
        due.forEach { asked[it.id] = now }
        answer = scope.launch { ask(due) }
    }
}

// ---- Replies ----

/** As many messages as the server is asked for at once. */
private const val REPLIES_AT_ONCE = 100

/** Hands over the messages whose reply leads to one that this device does not have. */
@Composable
private fun MissingRepliesEffect(items: List<ChatDisplayItem>, position: LazyListState, active: Boolean, load: ((List<CachedMessage>) -> Unit)?) {
    val missing = remember(items, load != null) {
        if (load == null) emptyList() else buildList {
            for (item in items) when (item) {
                is ChatDisplayItem.Single -> if (item.message.replyMissing) add(item.message)
                is ChatDisplayItem.Album -> item.items.filterTo(this) { it.replyMissing }
            }
        }
    }
    val asked = remember(position) { HashSet<Int>() }
    LaunchedEffect(missing, active, load) {
        if (!active || load == null) return@LaunchedEffect
        asked.retainAll(missing.mapTo(HashSet()) { it.id }) // What was found and is lost again is asked for again.
        missing.filter { asked.add(it.id) }.takeIf { it.isNotEmpty() }?.let(load)
    }
}

/**
 * Asks the server for what [messages] reply to. The answer is kept with them in the database, and the chat hears of it as
 * [org.telegram.messenger.NotificationCenter.replyMessagesDidLoad].
 */
internal fun nativeLoadReplies(key: ChatKey, messages: List<CachedMessage>) {
    if (isSecretDialog(key.dialogId) || !permissionIdentityValid(key)) return
    messages.chunked(REPLIES_AT_ONCE).forEach { part ->
        val replies = part.mapNotNullTo(ArrayList()) { message -> message.source?.let { MessageObject(key.account.slot, it, false, false) } }
        MediaDataController.getInstance(key.account.slot).loadReplyMessagesForMessages(replies, key.dialogId, CHAT_MODE_DEFAULT, 0, null, 0, null)
    }
}

// ---- Votes ----

/** Whether [update] says something else about a poll than what is [shown]. Every update is written to the database and loads the chat again. */
internal fun pollChanged(shown: TLRPC.TL_messageMediaPoll, update: TL_update.TL_updateMessagePoll): Boolean {
    update.poll?.let { if (it.closed != shown.poll?.closed || it.hash != shown.poll?.hash) return true }
    val new = update.results ?: return false
    val old = shown.results
    fun votes(results: TLRPC.PollResults?) = results?.results.orEmpty().map { it.option?.toList() to it.voters }
    fun chosen(results: TLRPC.PollResults?) = results?.results.orEmpty().filter { it.chosen }.map { it.option?.toList() }
    if ((new.flags and 4) != 0 && new.total_voters != old?.total_voters) return true
    // Without the votes it only tells how many there are. A min answer says nothing about the own one.
    return (new.flags and 2) != 0 && (votes(new) != votes(old) || !new.min && chosen(new) != chosen(old))
}

/** Asks how the polls in [messages] stand. Without an answer they stay as they are until the next time. */
internal suspend fun nativePollVotes(key: ChatKey, messages: List<CachedMessage>) {
    if (isSecretDialog(key.dialogId) || !permissionIdentityValid(key)) return
    val controller = MessagesController.getInstance(key.account.slot)
    val inputPeer = controller.getInputPeer(key.dialogId)
    if (inputPeer == null || inputPeer is TLRPC.TL_inputPeerEmpty) return
    for (message in messages) {
        val shown = message.source?.media as? TLRPC.TL_messageMediaPoll ?: continue
        val request = TLRPC.TL_messages_getPollResults().apply {
            peer = inputPeer
            msg_id = message.id
            poll_hash = shown.poll?.hash ?: 0L
        }
        val answer = try { withTimeoutOrNull(ANSWER_TIMEOUT_MS) { sendExpressiveRpc(key.account.slot, request) } } catch (_: ExpressiveRpcException) { null }
        if (!permissionIdentityValid(key)) return
        val updates = answer as? TLRPC.Updates ?: continue
        updates.updates.removeAll { it is TL_update.TL_updateMessagePoll && !pollChanged(shown, it) }
        if (updates.updates.isNotEmpty()) controller.processUpdates(updates, false)
    }
}

// ---- Views and comments ----

/** Whether Telegram counts how often the message is seen, or how many comments it has. */
internal val CachedMessage.hasCounts: Boolean
    get() = source != null && ((source.flags and TLRPC.MESSAGE_FLAG_HAS_VIEWS) != 0 || source.replies != null)

/** Counts [messages] as seen, like every Telegram app. The answer has their views and comments, and goes to the database. */
internal fun nativeCountViews(key: ChatKey, messages: List<CachedMessage>) {
    if (isSecretDialog(key.dialogId) || !permissionIdentityValid(key)) return
    val controller = MessagesController.getInstance(key.account.slot)
    messages.forEach { message -> message.source?.let { controller.addToViewsQueue(MessageObject(key.account.slot, it, false, false)) } }
}

/** Whether a didUpdateMessagesViews event is about the chat: its views, forwards and replies each come sorted by chat. */
internal fun countsChanged(args: Array<out Any?>, dialogId: Long): Boolean =
    args.take(3).any { (it as? LongSparseArray<*>)?.containsKey(dialogId) == true }

/** 12345 is "1.2万": next to the time there is no room for more. */
internal fun shortCount(count: Int): String {
    fun tenths(value: Int) = if (value % 10 == 0) "${value / 10}" else "${value / 10}.${value % 10}"
    return when {
        count < 10_000 -> count.toString()
        count < 100_000_000 -> tenths(count / 1_000) + "万"
        else -> tenths(count / 10_000_000) + "亿"
    }
}
