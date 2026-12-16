package org.telegram.ui.expressive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where a chat opens, what counts as read in it, and how its history stays complete. */
class ExpressiveReadPositionTest {
    private fun row(id: Int, mine: Boolean = false, sendState: Int = 0) = CachedMessage(id, "m$id", if (id < 0) -id else id, mine, true, sendState = sendState)
    private fun items(vararg rows: CachedMessage): List<ChatDisplayItem> = rows.map { ChatDisplayItem.Single(it) }

    /** A chat on the server, the part of it that is cached, and the stretches that are known to be missing. */
    private inner class Chat(var server: List<Int>, cached: Iterable<Int>, vararg holes: Pair<Int, Int>) {
        val cached = cached.toSortedSet()
        var holes = holes.toList()
        val asked = ArrayList<Pair<Int, HistoryPage>>()
        var online = true
        var delayed: CompletableDeferred<Unit>? = null
        val history = CachedHistory({ read(it) }, { from, page -> fill(from, page) })
        val ids get() = history.messages.map { it.id }
        val gaps get() = history.messages.filter { it.olderGap }.map { it.id }

        private fun read(query: CacheQuery): List<CachedMessage> {
            val anchor = query.anchorId.takeIf { it in cached }
            val before = anchor ?: query.before?.id
            val inclusive = query.inclusive || anchor != null
            val rows = cached.filter { id ->
                (before == null || id < before || inclusive && id == before) &&
                    query.after.let { it == null || id > it.id || inclusive && id == it.id } &&
                    query.newerThan.let { it == null || id > it }
            }
            return (if (query.ascending) rows else rows.reversed()).take(query.limit ?: rows.size).map { id ->
                val older = cached.headSet(id).lastOrNull()
                row(id).copy(olderGap = older != null && holes.any { (start, end) -> maxOf(start, older) + 1 < minOf(end, id) })
            }
        }

        private suspend fun fill(from: Int, page: HistoryPage): Boolean {
            asked += from to page
            delayed?.await()
            if (!online) return false
            val answer = when (page) {
                HistoryPage.Older -> server.filter { from == 0 || it < from }.takeLast(100)
                HistoryPage.Latest -> server.takeLast(20)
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
    }

    private fun chat(server: List<Int>, cached: Iterable<Int>, vararg holes: Pair<Int, Int>, test: suspend Chat.() -> Unit) =
        runBlocking { Chat(server, cached, *holes).test() }

    @Test
    fun older_messagesMissingFromTheCacheAreAskedForBeforeTheListGoesOn() = chat((1..400).toList(), (1..100) + (301..400), 100 to 301) {
        history.open()
        assertEquals("ends in front of the hole", (400 downTo 301).toList(), ids)
        assertTrue(history.hasOlder)
        assertEquals(emptyList<Any>(), asked)
        history.older()
        assertEquals((400 downTo 201).toList(), ids)
        history.older()
        assertEquals(listOf(301 to HistoryPage.Older, 201 to HistoryPage.Older), asked)
        history.older()
        assertEquals("the rest is cached", (400 downTo 1).toList(), ids)
        assertEquals(2, asked.size)
        assertEquals(emptyList<Int>(), gaps)
        assertTrue("only the server knows that this is the first message", history.hasOlder)
        history.older()
        assertEquals(1 to HistoryPage.Older, asked.last())
        assertFalse(history.hasOlder)
        history.refresh()
        assertFalse(history.hasOlder)
    }

    @Test
    fun older_withoutAnAnswerWhatIsCachedBeyondTheHoleIsShownAndMarked() = chat((1..400).toList(), (1..100) + (301..400), 100 to 301) {
        online = false
        history.open()
        history.older()
        assertEquals((400 downTo 301) + (100 downTo 1), ids)
        assertEquals(listOf(301), gaps)
        assertTrue(history.hasOlder)
        history.older()
        assertEquals("asks in vain at the start", 1 to HistoryPage.Older, asked.last())
        assertTrue("and may ask again", history.hasOlder)
        online = true
        history.refresh()
        assertEquals("a reload keeps the place of the reader", listOf(301), gaps)
        history.older()
        assertFalse(history.hasOlder)
    }

    @Test
    fun newer_goesTowardThePresentWithoutLeavingAnythingOut() = chat((1..400).toList(), (1..100) + (301..400), 100 to 301) {
        history.open(50)
        assertEquals((50 downTo 1).toList(), ids)
        assertTrue(history.hasNewer)
        history.newer()
        assertEquals((100 downTo 1).toList(), ids)
        assertEquals(emptyList<Any>(), asked)
        assertTrue(history.hasNewer)
        history.newer()
        assertEquals(listOf(100 to HistoryPage.Newer), asked)
        assertEquals((200 downTo 1).toList(), ids)
        history.newer()
        history.newer()
        assertEquals((400 downTo 1).toList(), ids)
        assertFalse(history.hasNewer)
        assertEquals("the second half of the hole was asked for once", 2, asked.size)
    }

    @Test
    fun newer_aHoleThatTheServerCannotFillDoesNotStopTheReader() = chat((1..100) + (200..210), (1..100) + (200..210), 100 to 200) {
        history.open(100)
        history.newer()
        assertEquals((210 downTo 200) + (100 downTo 1), ids)
        assertEquals(emptyList<Int>(), gaps)
    }

    @Test
    fun openAfter_startsAtTheFirstUnreadMessageEvenIfOnlyTheLastOneIsCached() = chat((1..400).toList(), (1..100) + 400, 100 to 400) {
        history.openAfter(100)
        assertEquals(listOf(100 to HistoryPage.Around), asked)
        assertEquals((180 downTo 1).toList(), ids)
        assertEquals(101, history.messages[firstUnreadRow(history.messages.map { ChatDisplayItem.Single(it) }, 100, false)].id)
        assertTrue(history.hasNewer && history.hasOlder)
    }

    @Test
    fun openAfter_offlineShowsWhatThereIs() = chat((1..400).toList(), (1..100) + 400, 100 to 400) {
        online = false
        history.openAfter(100)
        assertEquals(listOf(400), ids)
        assertTrue(history.initialized && history.hasOlder && !history.hasNewer)
        history.older()
        assertEquals(listOf(400) + (100 downTo 1), ids)
        assertEquals(listOf(400), gaps)
    }

    @Test
    fun openAfter_asksForNothingThatIsCached() = chat((1..300).toList(), 1..300) {
        history.openAfter(150)
        assertEquals((250 downTo 51).toList(), ids)
        assertTrue(history.hasNewer && history.hasOlder)
        assertEquals(emptyList<Any>(), asked)
        history.openAfter(300)
        assertEquals("nothing is unread after all", 300, ids.first())
        assertFalse(history.hasNewer)
    }

    @Test
    fun refresh_newMessagesJoinTheListOnlyIfNothingIsMissingInBetween() = chat((1..100).toList(), 1..100) {
        history.open()
        cached += 101
        history.refresh()
        assertEquals(101, ids.first())
        cached += 500; holes = listOf(101 to 500); server = (1..500).toList()
        history.refresh()
        assertEquals(101, ids.first())
        assertTrue(history.hasNewer)
        history.newer()
        assertEquals((201 downTo 1).toList(), ids)
    }

    @Test
    fun slowAnswer_doesNotHoldUpNewMessagesOrAnotherPlace() = runBlocking {
        Chat((1..400).toList(), (1..100) + (301..400), 100 to 301).run {
            history.open()
            delayed = CompletableDeferred()
            val page = launch(start = CoroutineStart.UNDISPATCHED) { history.older() }
            assertEquals(HistoryPage.Older, history.filling)
            cached += 401
            history.refresh()
            assertEquals("a message arrives meanwhile", 401, ids.first())
            history.older()
            assertEquals("the page is asked for once", 1, asked.size)
            history.open(50)
            delayed?.complete(Unit)
            page.join()
            assertEquals("the answer does not move a list that has left", (50 downTo 1).toList(), ids)
            assertNull(history.filling)

            delayed = CompletableDeferred()
            history.open()
            val left = launch(start = CoroutineStart.UNDISPATCHED) { history.older() }
            left.cancelAndJoin()
            assertNull(history.filling)
            delayed = null
            history.older()
            assertFalse("starts over after it was cancelled", ids.size == 100)
        }
    }

    @Test
    fun sync_bringsTheNewestMessagesOfAChatThatIsNotFollowed() = chat((1..400).toList(), emptyList(), 0 to Int.MAX_VALUE) {
        history.open()
        assertTrue(history.initialized && history.hasOlder && ids.isEmpty())
        assertTrue(history.sync { true })
        assertEquals((400 downTo 301).toList(), ids)
        server = (1..900).toList()
        assertTrue(history.sync { false })
        assertEquals("somebody reading older messages stays there", 400, ids.first())
        assertTrue(history.hasNewer)
        history.open()
        assertEquals((900 downTo 881).toList(), ids)
        server = (1..1000).toList()
        assertTrue(history.sync { true })
        assertEquals("the end of the chat is where the newest messages are", (1000 downTo 981).toList(), ids)
        server = (1..1003).toList()
        assertTrue(history.sync { true })
        assertEquals((1003 downTo 981).toList(), ids)
        online = false
        assertFalse(history.sync { true })
        assertEquals(1003, ids.first())
    }

    @Test
    fun loader_fillsQuietlyAndKnowsTheEnd() = runBlocking {
        var limit = 0
        val loader = CloudHistoryLoader({ true }) { from, count, page ->
            limit = count
            if (from == 7) throw IllegalStateException("offline")
            CloudFetchPage(count, page == HistoryPage.Older && from == 1)
        }
        assertTrue(loader.fill(50, HistoryPage.Older))
        assertEquals(100, limit)
        assertFalse(loader.exhausted)
        assertTrue(loader.fill(0, HistoryPage.Latest))
        assertEquals(20, limit)
        assertTrue(loader.fill(1, HistoryPage.Older))
        assertTrue(loader.exhausted)
        loader.close()
        assertFalse(loader.fill(50, HistoryPage.Older))
    }

    @Test
    fun firstUnread_isTheOldestMessageOfOthersAfterTheLastReadOne() {
        val rows = items(row(-5, mine = true), row(12), row(11, mine = true), row(10), row(9, mine = true), row(8), row(7))
        assertEquals(3, firstUnreadRow(rows, 8, secret = false))
        assertEquals("the reader wrote in between", 3, firstUnreadRow(rows, 9, secret = false))
        assertEquals(1, firstUnreadRow(rows, 10, secret = false))
        assertEquals(-1, firstUnreadRow(rows, 12, secret = false))
        val album = ChatDisplayItem.Album(1L, row(20), listOf(row(20), row(21), row(22)))
        assertEquals("partly read albums", 0, firstUnreadRow(listOf(album) + rows, 21, secret = false))
        // Ids fall in a secret chat.
        val secret = items(row(-14), row(-13), row(-12, mine = true), row(-11), row(-10))
        assertEquals(1, firstUnreadRow(secret, -11, secret = true))
        assertEquals(4, firstUnreadRow(secret, 0, secret = true))
    }

    @Test
    fun unreadMessages_areCountedWithoutTheReadersOwn() {
        val rows = listOf(row(-5, mine = true, sendState = 1), row(12), row(11, mine = true), row(10), row(9), row(8))
        assertEquals(3, rows.unreadAfter(8, secret = false))
        assertEquals(2, rows.unreadAfter(8, secret = false, upTo = 11))
        assertEquals(9, rows.readUpToBefore(2, secret = false))
        assertNull("more are unread than loaded", rows.readUpToBefore(5, secret = false))
        assertEquals(12, rows.newestReadable(secret = false)?.id)
        val pending = row(-30, mine = true, sendState = 1)
        val delivered = row(-29, mine = true)
        assertEquals(delivered, listOf(pending, delivered).newestReadable(secret = true))
    }

    @Test
    fun chatOpens_atTheFirstUnreadMessageOrWhereItWasLeft() {
        val unread = ChatReadState(unread = 5, readUpTo = 100)
        assertTrue("left at its end", opensAtUnread(unread, 0, marksRead = true, secret = false))
        assertTrue("left at the message that was the last one then", opensAtUnread(unread, 100, marksRead = true, secret = false))
        assertFalse("left among older messages", opensAtUnread(unread, 60, marksRead = true, secret = false))
        assertFalse("seen messages stay unread, so the place counts", opensAtUnread(unread, 104, marksRead = false, secret = false))
        assertTrue(opensAtUnread(unread, 0, marksRead = false, secret = false))
        assertFalse(opensAtUnread(unread.copy(unread = 0), 0, marksRead = true, secret = false))
        assertFalse("a forum has a position for each topic", opensAtUnread(unread.copy(readUpTo = null), 0, marksRead = true, secret = false))
        assertFalse(opensAtUnread(ChatReadState(2, readUpTo = -20), -10, marksRead = true, secret = true))
        assertTrue(opensAtUnread(ChatReadState(2, readUpTo = -20), -20, marksRead = true, secret = true))
    }

    @Test
    fun onlyWhatWasSeenIsMarkedAsRead() {
        val state = ChatReadState(unread = 12, readUpTo = 100)
        assertFalse("nothing was on the screen yet", shouldMarkRead(state, 0, latest = false, secret = false))
        assertFalse("older messages change nothing", shouldMarkRead(state, 90, latest = false, secret = false))
        assertTrue(shouldMarkRead(state, 103, latest = false, secret = false))
        assertFalse(shouldMarkRead(state.copy(unread = 0), 103, latest = true, secret = false))
        assertTrue("marked as unread by hand", shouldMarkRead(ChatReadState(0, marked = true, readUpTo = 103), 103, latest = true, secret = false))
        assertFalse(shouldMarkRead(ChatReadState(0, marked = true, readUpTo = 103), 90, latest = false, secret = false))
        assertFalse("without a position only the end counts", shouldMarkRead(state.copy(readUpTo = null), 103, latest = false, secret = false))
        assertTrue(shouldMarkRead(state.copy(readUpTo = null), 112, latest = true, secret = false))
        assertTrue("the count was wrong", shouldMarkRead(state.copy(readUpTo = 112), 112, latest = true, secret = false))
    }
}
