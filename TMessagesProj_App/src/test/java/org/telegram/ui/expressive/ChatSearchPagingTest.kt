package org.telegram.ui.expressive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.telegram.messenger.DialogObject
import org.telegram.tgnet.SerializedData
import org.telegram.tgnet.TLRPC
import java.util.Calendar
import java.util.TimeZone

class ChatSearchPagingTest {
    private val key = ChatKey(DialogAccount(0, 701, 33), -830L, 75L)
    private fun hit(id: Int) = CloudSearchHit(id, 1_700_000_000, "字 $id")
    private suspend fun ChatSearchState.answer(page: ChatSearchPage) = load(checkNotNull(pending)) { page }

    @Test fun oneCharacterStepsToHit51AfterARetryWithoutMovingPastTheEnd() = runBlocking {
        val state = ChatSearchState()
        var shown = 0
        fun found() = findMessages(key, emptyList(), "字", state, shown)
        fun count() = searchCount(state, found(), secret = false)
        fun step(older: Boolean): Int? = found().next(older)?.also { shown = it }
        state.request(key, " 字 ")
        val first = checkNotNull(state.pending)
        assertEquals("字", first.query)
        assertEquals(50, first.limit)
        assertEquals(0, first.offsetId)
        assertNull("nothing to say while it is on its way", count())
        state.request(key, "字")
        assertSame(first, state.pending)
        assertEquals(200, state.answer(ChatSearchPage((200 downTo 151).map(::hit), total = 51)))
        assertEquals("51 条", count())
        repeat(50) { assertEquals(200 - it, step(older = true)) }
        assertEquals("50 / 51", count())
        assertNull(found().next(older = true))
        assertTrue("the server knows more", state.leavesOut(null))
        state.goesOn = true
        state.request(key, "字")
        val second = checkNotNull(state.pending)
        assertEquals(151, second.offsetId)
        assertNull(state.load(second) { error("连接中断") })
        assertTrue(state.error.orEmpty().contains("连接中断"))
        assertEquals("50 / 51", count())
        assertEquals(50, state.hits.size)
        state.request(key, "字")
        assertEquals(second.offsetId, state.pending?.offsetId)
        assertNull(state.error)
        assertTrue("a second try still leads there", state.goesOn)
        assertEquals(150, state.answer(ChatSearchPage(listOf(hit(151), hit(150), hit(150)), total = 51)))
        assertEquals((200 downTo 150).toList(), state.hits.map { it.id })
        assertFalse(state.hasMore)
        assertFalse(state.leavesOut(null))
        assertEquals(150, step(older = true))
        assertEquals("51 / 51", count())
        assertNull(step(older = true))
        assertEquals(151, step(older = false))
        state.request(key, "字")
        assertNull(state.pending)
        state.cancel()
        assertFalse(state.goesOn)
    }

    @Test fun whatIsLoadedAndWhatTheServerSaysIsOneList() = runBlocking {
        fun said(id: Int, text: String = "字") = CachedMessage(id, text, 1_700_000_000 + id, mine = false, replyable = true, senderId = 43, sender = "字先生")
        // One that did not go out yet, one that only this phone finds, one that does not match, an album and one from before what the server has told of.
        val album = ChatDisplayItem.Album(5, said(81, ""), listOf(said(80), said(81, "")))
        val rows = listOf(said(-3), said(90), said(85, "别的")).map { ChatDisplayItem.Single(it) } + album + ChatDisplayItem.Single(said(60))
        val state = ChatSearchState()
        fun found(shown: Int) = findMessages(key, rows, "字", state, shown)
        assertEquals("a name is no match", listOf(90, 81, 60), found(0).ids)
        assertEquals(90, found(0).next(older = true))
        assertEquals("3 条", searchCount(state, found(0), secret = false))
        assertEquals("2 / 3", searchCount(state, found(80), secret = false))
        state.request(key, "字")
        state.answer(ChatSearchPage(listOf(hit(100), hit(80), hit(70)), total = 5))
        assertEquals("the server names the picture with the words", listOf(100, 90, 80, 70, 60), found(0).ids)
        assertEquals("the reader stays where he is", "3 / 5", searchCount(state, found(81), secret = false))
        assertEquals(70, found(81).next(older = true))
        assertFalse(state.leavesOut(70))
        assertEquals(60, found(70).next(older = true))
        assertTrue("there can be others before that one", state.leavesOut(60))
        assertEquals("so nobody knows its place", "5 条", searchCount(state, found(60), secret = false))
        assertEquals("a quote led to a message that is none of them", 80, found(85).next(older = true))
        assertEquals(90, found(85).next(older = false))
    }

    @Test fun aSearchThatFindsNothingSaysSo() = runBlocking {
        val state = ChatSearchState()
        fun count(secret: Boolean) = searchCount(state, findMessages(key, emptyList(), "字", state, 0), secret)
        assertNull("the server was not asked yet", count(secret = false))
        assertEquals("已加载的消息里没有", count(secret = true))
        state.request(key, "字")
        state.answer(ChatSearchPage(emptyList(), total = 0))
        assertEquals("没有找到", count(secret = false))
    }

    @Test fun pin101AppendsWithoutJumpingTheChat() = runBlocking {
        val state = ChatSearchState()
        state.request(key, "", pinnedOnly = true)
        val first = checkNotNull(state.pending)
        assertTrue(first.pinnedOnly)
        assertEquals(100, first.limit)
        val method = chatSearchMethod(first, TLRPC.TL_inputPeerChannel(), null)
        assertTrue(method.filter is TLRPC.TL_inputMessagesFilterPinned)
        assertEquals(75, method.top_msg_id)
        assertNull(state.answer(ChatSearchPage((300 downTo 201).map(::hit))))
        assertTrue(state.hasMore)
        state.request(key, "", pinnedOnly = true)
        assertEquals(201, state.pending?.offsetId)
        assertNull(state.answer(ChatSearchPage(listOf(hit(201), hit(200)))))
        assertEquals(101, state.hits.size)
        assertEquals(200, state.hits[state.cursor].id)
        assertFalse(state.hasMore)
    }

    @Test fun rawOffsetSurvivesFilteringAndStopsOnARepeatedPageOrAnExactCount() = runBlocking {
        val state = ChatSearchState()
        state.request(key, "字")
        val raw = (130 downTo 81).toList()
        assertNull(state.answer(ChatSearchPage(emptyList(), raw)))
        state.request(key, "字")
        assertEquals(81, state.pending?.offsetId)
        assertNull(state.answer(ChatSearchPage(raw.map(::hit), raw, total = 200)))
        assertFalse(state.hasMore)
        state.reset()
        state.request(key, "字")
        state.answer(ChatSearchPage(raw.map(::hit), total = 50))
        assertFalse(state.hasMore)
        state.reset()
        state.request(key, "字")
        state.answer(ChatSearchPage(emptyList(), total = 90))
        assertFalse(state.hasMore)
    }

    @Test fun fullPagesSurviveShrinkingOrInexactTotalsForBothSearchAndPins() = runBlocking {
        for (pins in listOf(false, true)) {
            val limit = if (pins) 100 else 50
            val boundary = 2 * limit
            for ((first, second) in listOf(boundary + 1 to boundary, null to boundary, boundary + 1 to null,
                null to null, boundary to boundary)) {
                val state = ChatSearchState()
                fun request() = state.request(key, if (pins) "" else "字", pinnedOnly = pins)
                request()
                state.answer(ChatSearchPage((500 downTo 501 - limit).map(::hit), total = first))
                request()
                assertEquals(501 - limit, state.pending?.offsetId)
                state.answer(ChatSearchPage((500 - limit downTo 501 - boundary).map(::hit), total = second))
                if (first == boundary && second == boundary) {
                    assertFalse(state.hasMore)
                    continue
                }
                assertTrue(state.hasMore)
                request()
                assertEquals(501 - boundary, state.pending?.offsetId)
                val last = 500 - boundary
                val jump = state.answer(ChatSearchPage(listOf(hit(last + 1), hit(last), hit(last)), total = second))
                if (pins) assertNull(jump) else assertEquals(last, jump)
                assertEquals((500 downTo last).toList(), state.hits.map { it.id })
                assertFalse(state.hasMore)
            }
        }
    }

    @Test fun aChangedCountStaysUnreliableAndARepeatedFullPageStillStops() = runBlocking {
        val state = ChatSearchState()
        for ((index, total) in listOf(151, 150, 150).withIndex()) {
            val start = 500 - index * 50
            state.request(key, "字")
            state.answer(ChatSearchPage((start downTo start - 49).map(::hit), total = total))
            assertTrue(state.hasMore)
        }
        state.request(key, "字")
        assertEquals(351, state.pending?.offsetId)
        assertNull(state.answer(ChatSearchPage((400 downTo 351).map(::hit), total = null)))
        assertEquals(150, state.hits.size)
        assertFalse(state.hasMore)
    }

    @Test fun successiveImeEditsAdvanceOnlyTheInputCallbackBeforeRecomposition() = runBlocking {
        val state = ChatSearchState()
        var query = "旧"
        val changes = mutableListOf<String>()
        fun controls() = ChatSearchActions(key, state, query, { text, filters ->
            changes.add(text)
            state.reset(filters)
            query = text
        }, {})
        val old = controls()
        val inputs = listOf("n", "ni", "你", "你h", "你hao", "你好")
        inputs.forEach(old::input)
        assertEquals(inputs, changes)
        assertNotSame(old.generation, state.generation)
        old.load()
        old.filter(ChatSearchFilters(sender = ChatSearchSender(43, "甲")))
        old.perform { fail("旧按钮关闭了新搜索") }
        assertNull(state.pending)
        assertEquals("你好", query)
        assertFalse(state.filters.active)
        controls().load()
        val replacement = checkNotNull(state.pending)
        assertEquals("你好", replacement.query)
        old.load()
        old.perform { fail("旧按钮移动了列表") }
        assertSame(replacement, state.pending)
        state.answer(ChatSearchPage(listOf(hit(99), hit(98))))
        var steps = 0
        controls().perform { steps++ }
        assertEquals(1, steps)
    }

    @Test fun aFilterChangeRetiresRetryAndInputAndFocusLossCanCommitANewerEdit() = runBlocking {
        val state = ChatSearchState()
        var query = "字"
        fun controls(hide: () -> Unit = {}) = ChatSearchActions(key, state, query, { text, filters ->
            state.reset(filters)
            query = text
        }, hide)
        controls().load()
        state.load(checkNotNull(state.pending)) { error("断线") }
        val retry = controls()
        val next = ChatSearchFilters(sender = ChatSearchSender(43, "甲"))
        retry.filter(next)
        retry.load()
        retry.input("过期")
        retry.filter(ChatSearchFilters())
        assertNull(state.pending)
        assertEquals("字", query)
        assertEquals(next, state.filters)
        lateinit var commit: ChatSearchActions
        commit = controls { commit.input("文字") }
        commit.load()
        assertNull("失焦提交后仍发起旧搜索", state.pending)
        controls().load()
        assertEquals("文字", state.pending?.query)
        assertEquals(next, state.pending?.filters)
    }

    @Test fun replacedSearchAndCancelledRequestsRejectTheirPreviousButtons() {
        for (target in listOf(key, key.copy(topicId = 76), key.copy(dialogId = -831),
            key.copy(account = key.account.copy(loginTime = 34)))) {
            val state = ChatSearchState()
            fun controls(chat: ChatKey) = ChatSearchActions(chat, state, "字", { _, _ -> fail("过期输入") }, {})
            val old = controls(key)
            state.reset() // Close, then reopen even the same text in the same frame.
            old.load()
            old.input("旧")
            assertNull(state.pending)
            val current = controls(target)
            assertNotSame(old.generation, current.generation)
            current.load()
            assertEquals(target, state.pending?.key)
            state.cancel()
            controls(target).load()
            val replacement = checkNotNull(state.pending)
            old.load()
            current.load()
            old.perform { fail("旧账号或话题仍可步进") }
            assertSame(replacement, state.pending)
        }
    }

    @Test fun obsoleteAnswersCannotJumpOrFinishEvenAnIdenticalReplacement() = runBlocking {
        for ((target, text) in listOf(key to "新词", key to "字", key.copy(topicId = 76) to "字",
            key.copy(account = key.account.copy(loginTime = 34)) to "字")) {
            val state = ChatSearchState()
            val delayed = CompletableDeferred<Unit>()
            val jumps = mutableListOf<Int>()
            state.request(key, "字")
            val old = checkNotNull(state.pending)
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                state.load(old) { delayed.await(); ChatSearchPage(listOf(hit(88))) }?.let { jumps.add(it) }
            }
            state.reset()
            state.request(target, text)
            val current = checkNotNull(state.pending)
            delayed.complete(Unit)
            job.join()
            assertTrue(jumps.isEmpty())
            assertTrue(state.hits.isEmpty())
            assertSame(current, state.pending)
            assertEquals(77, state.answer(ChatSearchPage(listOf(hit(77)))))
        }
    }

    @Test fun closeAndCancellationCannotExposeLateErrorsOrLeaveTheLoaderBusy() = runBlocking {
        val state = ChatSearchState()
        state.request(key, "字")
        val closing = checkNotNull(state.pending)
        assertNull(state.load(closing) { state.reset(); error("晚到的失败") })
        assertNull(state.error)
        assertNull(state.pending)
        state.request(key, "字")
        val waiting = CompletableDeferred<ChatSearchPage>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { state.load(checkNotNull(state.pending)) { waiting.await() } }
        job.cancelAndJoin()
        assertNull(state.pending)
        assertTrue(state.hasMore)
    }

    @Test fun localCalendarAndSenderFiltersWorkWithoutTextAndKeepSingleCharacterAndTagMatches() {
        val zone = TimeZone.getTimeZone("America/New_York")
        val day = chatSearchDay(2026, Calendar.MARCH, 8, zone)
        assertEquals(23 * 3600, day.endExclusive - day.start)
        val fall = chatSearchDay(2026, Calendar.NOVEMBER, 1, zone)
        assertEquals(25 * 3600, fall.endExclusive - fall.start)
        val filters = ChatSearchFilters(day, ChatSearchSender(43, "同名"))
        fun row(id: Int, time: Int, from: Long) = ChatDisplayItem.Single(
            CachedMessage(id, "单字 #Tag", time, mine = false, replyable = true, senderId = from, sender = "同名")
        )
        val rows = listOf(row(8, day.endExclusive, 43), row(7, day.endExclusive - 1, 43),
            row(6, day.start, 44), row(5, day.start, 43), row(4, day.start - 1, 43))
        for (text in listOf("", "字", "#tag")) assertEquals(listOf(1, 3), localChatMatches(key, rows, text, filters))
        assertEquals(listOf(1, 2, 3), localChatMatches(key, rows, "", filters.copy(sender = null)))
        assertEquals(listOf(0, 1, 3, 4), localChatMatches(key, rows, "", filters.copy(day = null)))
        assertTrue(localChatMatches(key, rows, "", ChatSearchFilters()).isEmpty())
        assertEquals(701L, searchSenderId(key, 0, mine = true, post = false))
        assertEquals(-830L, searchSenderId(key, 0, mine = true, post = true))
        assertEquals(-900L, searchSenderId(key, -900, mine = true, post = false))
        assertEquals(43L, searchSenderId(key.copy(dialogId = 43, topicId = 0), 0, mine = false, post = false))
    }

    @Test fun filterOnlyRequestsCarryTheExactSenderLocalDayAndThreadOnEveryPage() = runBlocking {
        val filters = ChatSearchFilters(ChatSearchDay(1200, 1600), ChatSearchSender(43, "同名"))
        val from = TLRPC.TL_inputPeerUser().apply { user_id = 43 }
        val peer = TLRPC.TL_inputPeerChannel().apply { channel_id = 830 }
        for (target in listOf(key, key.copy(isCommentThread = true))) {
            val state = ChatSearchState()
            state.reset(filters)
            state.request(target, "")
            val request = checkNotNull(state.pending)
            assertTrue(runCatching { chatSearchMethod(request, peer, null) }.isFailure)
            assertEquals(95, state.answer(ChatSearchPage(listOf(
                hit(97).copy(date = 1600, senderId = 43), hit(96).copy(date = 1300, senderId = 44),
                hit(95).copy(date = 1200, senderId = 43)), total = 5)))
            state.request(target, "")
            val method = chatSearchMethod(checkNotNull(state.pending), peer, from)
            assertEquals(3, method.flags and 3)
            assertSame(from, method.from_id)
            assertEquals(75, method.top_msg_id)
            assertEquals(1199, method.min_date)
            assertEquals(1600, method.max_date)
            assertEquals(95, method.offset_id)
            assertEquals("", method.q)
            assertEquals(50, method.limit)
        }
    }

    @Test fun serializedSearchFlagsAndOptionalFieldsMatchTheActualWireOrder() {
        val peer = TLRPC.TL_inputPeerChannel().apply { channel_id = 830; access_hash = 777L }
        for (flags in 0..3) {
            val topic = flags and 2 != 0
            val target = if (topic) key else key.copy(topicId = 0)
            val sender = if (flags and 1 == 0) null else TLRPC.TL_inputPeerUser().apply { user_id = 43; access_hash = 888L }
            val pins = flags == 2
            val filters = if (pins) ChatSearchFilters() else ChatSearchFilters(
                ChatSearchDay(1200, 1600), sender?.let { ChatSearchSender(it.user_id, "同名") }
            )
            val request = ChatSearchRequest(target, if (pins) "" else "字", filters, pinnedOnly = pins, offsetId = 95)
            val method = chatSearchMethod(request, peer, sender)
            val input = SerializedData(SerializedData().also { method.serializeToStream(it) }.toByteArray())
            assertEquals(TLRPC.TL_messages_search.constructor, input.readInt32(true))
            assertEquals(flags, input.readInt32(true)) // Includes absence of saved_peer_id and saved_reaction.
            fun readPeer() = TLRPC.InputPeer.TLdeserialize(input, input.readInt32(true), true)
            assertEquals(830L, readPeer().channel_id)
            assertEquals(request.query, input.readString(true))
            if (sender != null) assertEquals(43L, readPeer().user_id)
            if (topic) assertEquals(75, input.readInt32(true))
            val filter = if (pins) TLRPC.TL_inputMessagesFilterPinned.constructor else TLRPC.TL_inputMessagesFilterEmpty.constructor
            assertEquals(filter, input.readInt32(true))
            assertEquals(if (pins) 0 else 1199, input.readInt32(true))
            assertEquals(if (pins) 0 else 1600, input.readInt32(true))
            assertEquals(95, input.readInt32(true))
            assertEquals(0, input.readInt32(true))
            assertEquals(if (pins) 100 else 50, input.readInt32(true))
            assertEquals(0, input.readInt32(true))
            assertEquals(0, input.readInt32(true))
            assertEquals(0L, input.readInt64(true))
            assertEquals(0, input.remaining())
        }
    }

    @Test fun commentsMustBelongToTheRightChatAndRootEvenWithCollidingIds() {
        val comments = key.copy(isCommentThread = true)
        fun channel(id: Long) = TLRPC.TL_peerChannel().apply { channel_id = id }
        fun comment(top: Int, direct: Int, peer: Long = 830L) = TLRPC.TL_message().apply {
            id = 91
            peer_id = channel(peer)
            reply_to = TLRPC.TL_messageReplyHeader().apply { reply_to_top_id = top; reply_to_msg_id = direct }
        }
        assertTrue(inChatSearchScope(comments, comment(0, 75)))
        assertTrue(inChatSearchScope(comments, comment(75, 82)))
        assertFalse(inChatSearchScope(comments, comment(76, 75)))
        assertFalse(inChatSearchScope(comments, comment(75, 84, peer = 831)))
        assertFalse(inChatSearchScope(comments, comment(0, 75).apply { reply_to.reply_to_peer_id = channel(831) }))
        assertFalse(inChatSearchScope(comments, comment(0, 76)))
    }

    @Test fun secretsNeverStartTheLoaderOrBuildASearchMethod() {
        val secret = ChatKey(key.account, DialogObject.makeEncryptedDialogId(44))
        for (pins in listOf(true, false)) {
            val state = ChatSearchState()
            state.request(secret, "字", pins)
            assertNull(state.pending)
            val request = ChatSearchRequest(secret, "字", pinnedOnly = pins)
            assertTrue(runCatching { chatSearchMethod(request, TLRPC.TL_inputPeerUser(), null) }.isFailure)
        }
    }
}