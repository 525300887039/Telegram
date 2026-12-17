package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.graphics.Rect
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Where a chat opens, what counts as read in it and how its history stays complete, as parts of the "fixes" suite. Fixtures only. */

/** A chat in memory that is opened, read and marked the way CachedChat does it with the database and the server. */
private class FixtureChat(val key: ChatKey, server: Iterable<Int>, cached: Iterable<Int> = server, var holes: List<Pair<Int, Int>> = emptyList(), unread: Int = 0) {
    val server = server.toSortedSet()
    val cached = cached.toSortedSet()
    private val own = HashSet<Int>()
    private var sending: CachedMessage? = null
    var state by mutableStateOf(ChatReadState(unread, readUpTo = this.server.last() - unread))
    var online = true
    private var arrivals by mutableIntStateOf(0)
    val position = LazyListState()
    val events = NotificationCenter(key.account.slot)
    val history = CachedHistory({ read(it) }, { from, page -> fill(from, page) })

    private fun row(id: Int) = CachedMessage(id, "消息 $id", 1_700_000_000 + id * 60, id in own, true)
    private fun read(query: CacheQuery): List<CachedMessage> {
        val anchor = query.anchorId.takeIf { it in cached }
        val before = anchor ?: query.before?.id
        val inclusive = query.inclusive || anchor != null
        val rows = cached.filter { id ->
            (before == null || before < 0 || id < before || inclusive && id == before) && // A message on its way is the newest one.
                query.after.let { it == null || it.id > 0 && (id > it.id || inclusive && id == it.id) } && query.newerThan.let { it == null || id > it }
        }.map { id ->
            val older = cached.headSet(id).lastOrNull()
            row(id).copy(olderGap = older != null && holes.any { (start, end) -> maxOf(start, older) + 1 < minOf(end, id) })
        }
        val all = rows + listOfNotNull(sending?.takeIf { query.limit == null || query.after == null })
        return (if (query.ascending) all else all.reversed()).take(query.limit ?: all.size)
    }
    private fun fill(from: Int, page: HistoryPage): Boolean {
        if (!online) return false
        val answer = when (page) {
            HistoryPage.Older -> server.filter { from == 0 || it < from }.takeLast(100)
            HistoryPage.Latest -> server.toList().takeLast(20)
            HistoryPage.Newer -> server.filter { it > from }.take(100)
            HistoryPage.Around -> server.filter { it <= from }.takeLast(20) + server.filter { it > from }.take(80)
        }
        cached += answer
        if (answer.isNotEmpty()) {
            val start = if (page == HistoryPage.Newer) from else answer.first()
            val end = if (page == HistoryPage.Older && from > 0) from else answer.last()
            holes = holes.flatMap { (a, b) -> if (end <= a || start >= b) listOf(a to b) else listOf(a to start, end to b) }.filter { (a, b) -> b > a + 1 }
        }
        return true
    }
    /** Main thread, as everything below. */
    fun receive(count: Int) {
        repeat(count) { server += server.last() + 1; cached += server.last() }
        state = state.copy(unread = state.unread + count)
        arrivals++
    }
    fun send(text: String) {
        val message = TLRPC.TL_message().apply {
            id = -7; dialog_id = key.dialogId; out = true; send_state = MessageObject.MESSAGE_SEND_STATE_SENDING; message = text
            peer_id = TLRPC.TL_peerChannel().apply { channel_id = -key.dialogId }
        }
        sending = CachedMessage(-7, text, 1_800_000_000, true, true, source = message, sendState = message.send_state)
        events.postNotificationName(NotificationCenter.didReceiveNewMessages, key.dialogId, arrayListOf(MessageObject(key.account.slot, message, false, false)), false, 0)
        arrivals++
    }
    @Composable fun ColumnScope.Screen(store: ChatDraftStore) = key(this@FixtureChat) {
        val scope = rememberCoroutineScope()
        var opening by remember { mutableStateOf(ChatOpening()) }
        LaunchedEffect(Unit) { opening = history.openChat(state, store.read(key).anchor, marksRead = true, secret = false) }
        LaunchedEffect(arrivals) { if (arrivals > 0) history.refresh() }
        CachedChatBody(
            key, if (history.initialized) Result.success(history.messages) else null, store, loading = history.loading,
            hasOlder = history.hasOlder, hasNewer = history.hasNewer,
            onOlder = { scope.launch { history.older() } }, onNewer = { scope.launch { history.newer() } }, onLatest = { scope.launch { history.open() } },
            position = position, filling = history.filling, unreadCount = state.unread, readUpTo = state.readUpTo, opening = opening,
            business = remember { ChatBusiness({ NativeDraft() }, { null }, { _, _, _ -> }, {}, notifications = events) },
            autoMarkReadEnabled = true,
            onAutoMarkAsRead = { message, latest ->
                val read = history.messages.unreadAfter(checkNotNull(state.readUpTo), false, message.id)
                state = ChatReadState(if (latest) 0 else (state.unread - read).coerceAtLeast(0), readUpTo = message.id)
            },
            onRefresh = {}
        )
    }
    /** Ids of the rows that are in view with their whole height, newest first. */
    fun inView(): List<Int> = position.layoutInfo.run {
        visibleItemsInfo.filter { it.offset >= viewportStartOffset && it.offset + it.size <= viewportEndOffset }.mapNotNull { it.key as? Int }
    }
}

private const val NEW_MESSAGES = "以下为新消息"
private const val TO_THE_END = "滚动到底部"
private fun chatKey(id: Int) = ChatKey(DialogAccount(0, 101, 90), -9230L - id)

private fun ReadOnlyDialogsCheck.show(activity: Activity, chat: FixtureChat, store: ChatDraftStore) = show(activity) { with(chat) { Screen(store) } }
internal fun <T> ReadOnlyDialogsCheck.onMain(read: () -> T): T {
    var value: T? = null
    runOnMainSync { value = read() }
    @Suppress("UNCHECKED_CAST") return value as T
}
private fun ReadOnlyDialogsCheck.bounds(text: String) = Rect().also { nodes().first { node -> node.text?.toString() == text }.getBoundsInScreen(it) }

internal fun ReadOnlyDialogsCheck.checkChatOpening(activity: Activity, store: ChatDraftStore) {
    for (unread in listOf(1, 2, 3, 12, 60)) {
        val chat = FixtureChat(chatKey(unread), 1..300, unread = unread)
        val first = 301 - unread
        show(activity, chat, store)
        await("$unread new: opens at the first of them") { has(NEW_MESSAGES) && onMain { first in chat.inView() } }
        val line = bounds(NEW_MESSAGES)
        check(line.bottom <= bounds("消息 $first").top && (!has("消息 ${first - 1}") || bounds("消息 ${first - 1}").bottom <= line.top)) { "The line is not in front of message $first" }
        await("$unread new: what is in view is read") { onMain { chat.state.readUpTo!! >= chat.inView().first() } }
        SystemClock.sleep(READ_DWELL_MS * 3)
        val (read, newest, left) = onMain { Triple(chat.state.readUpTo!!, chat.position.layoutInfo.visibleItemsInfo.first { it.key is Int }.key as Int, chat.state.unread) }
        check(read <= newest && left == 300 - read) { "$unread new: read up to $read of which $newest is the last in view, $left left" }
        if (newest < 300) {
            check(has("$left")) { "$unread new: the button does not say that $left are left" }
            tapDescription(TO_THE_END)
            await("$unread new: the end") { onMain { 300 in chat.inView() && chat.state.unread == 0 } }
        }
        await("$unread new: nothing left") { onMain { chat.state.unread == 0 && chat.state.readUpTo == 300 } && !hasDescription(TO_THE_END) }
        check(has(NEW_MESSAGES) || newest < 300) { "The line went away while the chat is open" }
    }

    val chat = FixtureChat(chatKey(100), 1..300)
    show(activity, chat, store)
    await("nothing new: opens at the end") { onMain { 300 in chat.inView() } && !has(NEW_MESSAGES) }
    runOnMainSync { chat.position.requestScrollToItem(60, 9) }
    await("its place is kept") { store.read(chat.key).anchor == 240 }
    val place = onMain { chat.inView() }
    show(activity) {}
    settle()
    val again = FixtureChat(chat.key, 1..305, unread = 5)
    show(activity, again, store)
    await("left among older messages: opens where it was left") { onMain { again.inView() == place } && has("5") }
    SystemClock.sleep(READ_DWELL_MS * 3)
    check(onMain { again.state.unread } == 5) { "Reading older messages marked the new ones" }
    tapDescription(TO_THE_END)
    await("the button goes to the first new message") { onMain { 301 in again.inView() } && has(NEW_MESSAGES) }
    await("those in view are read") { onMain { again.state.unread < 5 } }
    runOnMainSync { again.position.requestScrollToItem(0) }
    await("all are read, and the place is the end now") { onMain { again.state.unread == 0 } && store.read(chat.key).anchor == 0 }

    // Of a long message, hardly anything may be in view.
    val long = FixtureChat(chatKey(101), 1..300)
    show(activity, long, store)
    await("the end of another chat") { onMain { 300 in long.inView() } }
    runOnMainSync { long.position.requestScrollToItem(60) }
    settle()
    val hidden = onMain { long.position.layoutInfo.visibleItemsInfo.first().size } * 3 / 4
    runOnMainSync { long.position.requestScrollToItem(60, hidden) }
    await("its place is the message that is mostly hidden") { store.read(long.key).let { it.anchor == 240 && it.offset == hidden } }
    fun FixtureChat.rows() = onMain { position.layoutInfo.visibleItemsInfo.map { it.key to it.offset } }
    val rows = long.rows()
    show(activity) {}
    settle()
    val back = FixtureChat(long.key, 1..300)
    show(activity, back, store)
    await("everything is where it was") { back.rows() == rows }
}

internal fun ReadOnlyDialogsCheck.checkFollowing(activity: Activity, store: ChatDraftStore) {
    val chat = FixtureChat(chatKey(200), 1..300)
    show(activity, chat, store)
    await("end") { onMain { 300 in chat.inView() } }
    SystemClock.sleep(READ_DWELL_MS * 2)
    runOnMainSync { chat.receive(1) }
    await("a new message comes into view and is read") { onMain { 301 in chat.inView() && chat.state.unread == 0 } }
    runOnMainSync { chat.receive(2) }
    await("two at once as well") { onMain { chat.inView().containsAll(listOf(302, 303)) && chat.state == ChatReadState(readUpTo = 303) } }
    runOnMainSync { chat.receive(40) }
    await("of many, the first is in view") { onMain { 304 in chat.inView() && 343 !in chat.inView() } }
    SystemClock.sleep(READ_DWELL_MS * 3)
    val left = onMain { chat.state.unread }
    check(left == 343 - onMain { chat.state.readUpTo!! } && left in 1..39 && onMain { 304 in chat.inView() } && has("$left")) { "Of 40 new messages $left are left" }
    tapDescription(TO_THE_END)
    await("the end again") { onMain { 343 in chat.inView() && chat.state.unread == 0 } }

    runOnMainSync { chat.position.requestScrollToItem(60) }
    settle()
    val place = onMain { chat.inView() }
    runOnMainSync { chat.receive(2) }
    await("somebody reading older messages hears of new ones") { has("2") }
    check(onMain { chat.inView() } == place) { "The list moved under the reader" }
    runOnMainSync { chat.send("我写的") }
    await("but goes to what they send") { has("我写的") && onMain { chat.position.firstVisibleItemIndex } == 0 }
}

internal fun ReadOnlyDialogsCheck.checkHistoryPages(activity: Activity, store: ChatDraftStore) {
    val chat = FixtureChat(chatKey(300), 1..400, (1..100) + (301..400), listOf(100 to 301))
    show(activity, chat, store)
    await("end") { onMain { 400 in chat.inView() } }
    for (step in 1..12) {
        if (onMain { 1 in chat.inView() }) break
        runOnMainSync { chat.position.requestScrollToItem(minOf(chat.position.layoutInfo.totalItemsCount - 1, chat.position.firstVisibleItemIndex + 60)) }
        settle()
        SystemClock.sleep(150)
    }
    await("the first message, without a tap on the way") { onMain { 1 in chat.inView() } }
    check(onMain { chat.history.messages.map { it.id } } == (400 downTo 1).toList()) { "Messages are missing from the list" }

    val offline = FixtureChat(chatKey(301), 1..400, (1..100) + (301..400), listOf(100 to 301)).apply { online = false }
    show(activity, offline, store)
    await("offline: end") { onMain { 400 in offline.inView() } }
    runOnMainSync { offline.position.requestScrollToItem(95) }
    await("offline: what is cached follows") { onMain { offline.history.messages.size == 200 } }
    runOnMainSync { offline.position.requestScrollToItem(99) }
    await("offline: the missing part is marked") { has("部分历史消息尚未缓存，可拉取云端历史加载") && has("消息 301") && has("消息 100") }

    val left = FixtureChat(chatKey(302), 1..400)
    store.write(left.key, LocalChatDraft(anchor = 100, offset = 0))
    show(activity, left, store)
    await("opens among older messages") { onMain { left.inView().firstOrNull() == 100 } }
    await("newer messages load by themselves") { onMain { left.history.messages.first().id > 100 } }
    SystemClock.sleep(500)
    check(onMain { left.inView().first() } == 100) { "The list jumped to ${onMain { left.inView() }}" }
    for (step in 1..12) {
        if (onMain { 400 in left.inView() }) break
        runOnMainSync { left.position.requestScrollToItem(maxOf(0, left.position.firstVisibleItemIndex - 60)) }
        settle()
        SystemClock.sleep(150)
    }
    await("up to the present") { onMain { 400 in left.inView() } }
    check(onMain { left.history.messages.map { it.id } } == (400 downTo 1).toList()) { "Messages are missing toward the present" }
}

/** The native storage closes the stretches of the history that an answer covers, and no others. */
internal fun checkHistoryRecord() {
    val key = ChatKey(DialogAccount(0, 0, UserConfig.getInstance(0).loginTime), -9240)
    val storage = MessagesStorage.getInstance(0)
    fun <T> onStorage(work: SQLiteDatabase.() -> T): T {
        var result: Result<T>? = null
        val done = CountDownLatch(1)
        storage.storageQueue.postRunnable { result = runCatching { storage.database.work() }; done.countDown() }
        check(done.await(10, TimeUnit.SECONDS)) { "The database is busy" }
        return checkNotNull(result).getOrThrow()
    }
    fun SQLiteDatabase.run(sql: String) = executeFast(sql).stepThis().dispose()
    fun clear() = onStorage {
        listOf("messages_v2 WHERE uid", "messages_holes WHERE uid", "media_holes_v2 WHERE uid", "dialogs WHERE did").forEach { run("DELETE FROM $it = ${key.dialogId}") }
    }
    fun answer(ids: IntRange, from: Int, page: HistoryPage) = runBlocking {
        val response = TLRPC.TL_messages_channelMessages().apply {
            count = 300
            ids.reversed().forEach { id ->
                messages.add(TLRPC.TL_message().apply {
                    this.id = id; date = 1_700_000_000 + id; message = "消息 $id"; flags = 256
                    peer_id = TLRPC.TL_peerChannel().apply { channel_id = 9240 }
                    from_id = TLRPC.TL_peerUser().apply { user_id = 7 }
                })
            }
        }
        storeHistoryPage(key, response, from, page)
    }
    fun holes() = onStorage {
        val cursor = queryFinalized("SELECT start, end FROM messages_holes WHERE uid = ? AND end > start + 1 ORDER BY start", key.dialogId)
        try { buildList { while (cursor.next()) add(cursor.intValue(0) to cursor.intValue(1)) } } finally { cursor.dispose() }
    }
    fun gaps() = runBlocking { loadCachedMessages(key, CacheQuery(limit = null)) }.filter { it.olderGap }.map { it.id }
    val open = Int.MAX_VALUE
    clear()
    try {
        check(gaps().isEmpty() && holes() == listOf(0 to open)) { "A chat that is not in the list: ${holes()}" }
        answer(281..300, 0, HistoryPage.Latest)
        check(holes() == listOf(0 to 281, 300 to open)) { "After the newest page: ${holes()}" }
        answer(101..200, 120, HistoryPage.Around)
        check(holes() == listOf(0 to 101, 200 to 281, 300 to open) && gaps() == listOf(281)) { "After a page in the middle: ${holes()}, gaps ${gaps()}" }
        answer(201..290, 200, HistoryPage.Newer)
        check(holes() == listOf(0 to 101, 300 to open) && gaps().isEmpty()) { "After the page that was missing: ${holes()}, gaps ${gaps()}" }
        answer(1..100, 101, HistoryPage.Older)
        answer(1..0, 1, HistoryPage.Older)
        check(holes() == listOf(300 to open)) { "After the first message: ${holes()}" }
        answer(331..350, 0, HistoryPage.Latest)
        check(holes() == listOf(300 to 331, 350 to open) && gaps() == listOf(331)) { "After a pause: ${holes()}, gaps ${gaps()}" }
        // The reader joins: from now on the native storage hears of every message.
        onStorage { run("INSERT INTO dialogs(did, date, unread_count, last_mid, inbox_max, outbox_max) VALUES(${key.dialogId}, 1700000350, 10, 350, 340, 0)") }
        check(gaps() == listOf(331) && holes() == listOf(300 to 331)) { "After joining: ${holes()}" }
        answer(251..350, 0, HistoryPage.Older)
        check(gaps().isEmpty() && holes().isEmpty()) { "After the newest page of a joined chat: ${holes()}" }
        val unread = onStorage {
            val cursor = queryFinalized("SELECT mid FROM messages_v2 WHERE uid = ? AND (read_state & 1) = 0 ORDER BY mid", key.dialogId)
            try { buildList { while (cursor.next()) add(cursor.intValue(0)) } } finally { cursor.dispose() }
        }
        check(unread == (341..350).toList()) { "Unread in the database: $unread" }
        check(runBlocking { loadChatReadState(key) } == ChatReadState(10, readUpTo = 340)) { "Read state: ${runBlocking { loadChatReadState(key) }}" }
    } finally { clear() }
}
