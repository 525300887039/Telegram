package org.telegram.ui.expressive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.DialogObject

class ChatOriginNavigationTest {
    private val account = DialogAccount(0, 1001, 7)
    private val channel = ChatSelection(account, -100, "示例频道", PeerKind.Channel)
    private val thread = ChatKey(account, -200, 71, isCommentThread = true)
    private val discussion = DiscussionAnchor(-200, 71, "原帖")
    private fun comments() = ExpressiveDestination.ChannelComments(channel, 42, thread.dialogId, commentId = 94).also {
        it.visit.discussion = discussion
    }

    @Test fun nameAndQuoteCanPointToTheSameUser() = runBlocking {
        val source = comments()
        val user = ChatSelection(account, 201, "成员")
        suspend fun resolve(id: Int) = ChatOriginRequest(source, PeerLink(user.dialogId, id)).resolve { acc, peer ->
            assertEquals(account, acc)
            assertEquals(user.dialogId, peer)
            user
        }
        assertEquals(ExpressiveDestination.Profile(user), resolve(0))
        val original = resolve(91) as ExpressiveDestination.Chat
        assertEquals(user.dialogId, original.selection.dialogId)
        assertEquals(91, original.initialAnchorId)
        assertEquals(91, original.selection.initialAnchorId)
        val missing = ChatOriginRequest(source, PeerLink(201, 91))
        assertNull(missing.resolve { _, _ -> null })
        assertNull(missing.resolve { _, _ -> user.copy(account = account.copy(loginTime = 8)) })
        assertNull(missing.resolve { _, _ -> user.copy(dialogId = 202) })
    }

    @Test fun discussionRootIsThePostAndAnotherReplyHasItsOwnReturnPlace() = runBlocking {
        val source = comments()
        val nav = ExpressiveNavState()
        nav.push(source)
        val place = ChatReadingPlace(thread, 93, 27)
        source.visit.place = place
        suspend fun follow(id: Int) = ChatOriginRequest(source, PeerLink(thread.dialogId, id)).resolve { _, _ ->
            error("the discussion is already known")
        }
        val post = follow(71) as ExpressiveDestination.Chat
        assertEquals(channel.dialogId, post.selection.dialogId)
        assertEquals(42, post.initialAnchorId)
        val reply = follow(82) as ExpressiveDestination.ChannelComments
        assertEquals(82, reply.commentId)
        assertEquals(42, reply.channelMessageId)
        assertSame(discussion, reply.visit.discussion)
        assertNotSame(source.visit, reply.visit)
        nav.push(reply)
        reply.visit.place = ChatReadingPlace(thread, 82, 4)
        assertTrue(nav.pop())
        assertSame(source, nav.current)
        assertEquals(place, source.visit.placeFor(thread))
        val opening = ChatArrival(place.messageId, place).opening()
        assertEquals(0, opening.anchorId)
        assertEquals(place, opening.readingPlace(thread, LocalChatDraft(anchor = 82, offset = 4)))
        assertNull(source.visit.placeFor(thread.copy(topicId = 72)))
        assertNull(source.visit.placeFor(thread.copy(isCommentThread = false)))
        assertFalse(discussion.copy(discussionDialogId = -300).matches(source))
        assertFalse(discussion.copy(rootMessageId = 0).matches(source))
    }

    @Test fun publicAndPrivatePostsAndCommentsKeepThePreviousVisits() = runBlocking {
        val source = comments()
        val below = ExpressiveDestination.Chat(channel)
        val nav = ExpressiveNavState().also { it.push(below); it.push(source) }
        val place = ChatReadingPlace(thread, 93, 27)
        source.visit.place = place
        suspend fun follow(url: String): ExpressiveDestination {
            val action = checkNotNull(parseExpressiveTelegramUrl(url))
            val request = ChatOriginRequest(source, action = action)
            val page = request.resolve(byName = { acc, name ->
                assertEquals(account, acc)
                assertEquals("news", name)
                channel
            }) { _, _ -> error("the channel is already known") }
            assertTrue(request.current(nav.current, account))
            nav.push(checkNotNull(page))
            assertTrue(nav.pop())
            assertSame(source, nav.current)
            assertSame(below, nav.backStack[1])
            assertEquals(place, source.visit.placeFor(thread))
            return page
        }
        for (url in listOf("https://t.me/news/42", "https://t.me/c/100/42", "tg://openmessage?chat_id=100&message_id=42")) {
            val post = follow(url) as ExpressiveDestination.Chat
            assertEquals(channel.dialogId, post.selection.dialogId)
            assertEquals(42, post.selection.initialAnchorId)
            assertEquals(42, post.initialAnchorId)
            assertNotSame(below.visit, post.visit)
        }
        for (url in listOf("https://t.me/news/42?comment=88", "tg://privatepost?channel=100&post=42&comment=88")) {
            val reply = follow(url) as ExpressiveDestination.ChannelComments
            assertEquals(42, reply.channelMessageId)
            assertEquals(88, reply.commentId)
            assertSame(discussion, reply.visit.discussion)
            assertNotSame(source.visit, reply.visit)
        }
        val another = follow("https://t.me/c/100/43?comment=88") as ExpressiveDestination.ChannelComments
        assertEquals(43, another.channelMessageId)
        assertNull(another.visit.discussion)
        assertEquals(0L, another.discussionDialogId)
        val topic = follow("https://t.me/c/100/19/55") as ExpressiveDestination.Chat
        assertEquals(19L, topic.selection.initialTopicId)
        assertEquals(55, topic.initialAnchorId)
        val bot = follow("tg://resolve?domain=news&start=read") as ExpressiveDestination.Chat
        assertEquals("read", bot.selection.botStartParam)
        assertEquals(0, bot.initialAnchorId)
    }

    @Test fun linksRejectWrongLoginsSecretsAndInvalidComments() = runBlocking {
        val source = comments()
        val link = ExpressiveIncomingAction.OpenUsername("news", 42, commentId = 88)
        val request = ChatOriginRequest(source, action = link)
        assertNull(request.resolve(byName = { _, _ -> null }))
        assertNull(request.resolve(byName = { _, _ -> channel.copy(account = account.copy(loginTime = 8)) }))
        assertNull(request.resolve(byName = { _, _ -> ChatSelection(account, 201, "成员") }))
        val secret = channel.copy(dialogId = DialogObject.makeEncryptedDialogId(7))
        assertNull(request.resolve(byName = { _, _ -> secret }))
        assertNull(ChatOriginRequest(ExpressiveDestination.Chat(secret), action = link).resolve(
            byName = { _, _ -> error("no post lookup from a secret chat") }))
        val otherSlot = ExpressiveIncomingAction.OpenChatById(1, -300, 55)
        assertNull(ChatOriginRequest(source, action = otherSlot).resolve { _, _ -> error("wrong account") })
        val missing = ExpressiveIncomingAction.OpenPrivateChannelPost(300, 55)
        assertNull(ChatOriginRequest(source, action = missing).resolve { _, _ -> null })
    }

    @Test fun localJumpCancelsBeforeTheListMovesAndASecondTapWins() = runBlocking {
        val source = comments()
        val position = ChatReadingPlace(thread, 93, 27)
        source.visit.reader = { position }
        val origins = ChatOriginNavigation(source)
        origins.openUsername("news")
        val first = checkNotNull(origins.pending)
        val started = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<ChatSelection>()
        var delivered = false
        val task = launch {
            val result = first.resolve(byName = { _, _ -> started.complete(Unit); reply.await() })
            delivered = result != null && origins.current(first, source, account)
        }
        started.await()
        assertTrue(origins.current(first, source, account))
        origins.cancel()
        assertFalse(origins.current(first, source, account))
        origins.openPeer(201, 91)
        val second = checkNotNull(origins.pending)
        reply.complete(channel)
        task.join()
        assertFalse(delivered)
        assertTrue(origins.current(second, source, account))
        assertFalse(origins.current(second, source, account.copy(loginTime = 8)))
        assertFalse(origins.current(second, ExpressiveDestination.Profile(channel), account))
    }

    @Test fun emptyTopicKeepsItsSelectionAcrossAProfileVisit() {
        val forum = channel.copy(kind = PeerKind.Group, initialTopicId = 11)
        val page = ExpressiveDestination.Chat(forum)
        val nav = ExpressiveNavState().also { it.push(page) }
        val first = ChatKey(account, forum.dialogId, 11)
        val second = first.copy(topicId = 22)
        page.visit.selectedKey = first
        page.visit.place = ChatReadingPlace(first, 55, 13)
        page.visit.reader = { null }
        val request = ChatOriginRequest(page, PeerLink(201, 91))
        page.visit.selectedKey = second
        assertFalse(request.current(page, account))
        nav.push(ExpressiveDestination.Profile(forum))
        assertTrue(nav.pop())
        assertSame(page, nav.current)
        assertEquals(22L, page.visit.topicFor(forum))
        assertEquals(22L, nav.topicFor(forum))
        assertNull(page.visit.placeFor(second))
        assertEquals(11L, page.visit.topicFor(forum.copy(account = account.copy(loginTime = 8))))
        page.visit.selectedKey = second.copy(topicId = 0)
        assertEquals(0L, page.visit.topicFor(forum))
    }

    @Test fun lateResolutionCannotLeaveAnotherPageTopicOrLogin() {
        val source = ExpressiveDestination.Chat(channel)
        val key = ChatKey(account, channel.dialogId, 19)
        var place = ChatReadingPlace(key, 55, 13)
        source.visit.reader = { place }
        source.visit.selectedKey = key
        source.visit.place = place
        assertEquals(19L, source.visit.topicFor(channel))
        assertEquals(0L, source.visit.topicFor(channel.copy(dialogId = -301)))
        val request = ChatOriginRequest(source, PeerLink(201, 91))
        assertTrue(request.current(source, account))
        assertFalse(request.current(source.copy(), account))
        assertFalse(request.current(source, account.copy(loginTime = 8)))
        place = place.copy(offset = 14)
        assertFalse(request.current(source, account))
        place = place.copy(offset = 13)
        source.visit.reader = { place }
        assertFalse(request.current(source, account))
    }

    @Test fun fetchChecksTheExactThreadAgainAndNeverUsesTheCloudForSecrets() = runBlocking {
        val rows = mutableSetOf(thread.copy(topicId = 99) to 81)
        val requests = mutableListOf<Pair<ChatKey, Int>>()
        suspend fun locate(key: ChatKey, id: Int) = locateChatOrigin(key, id, { true },
            cached = { k, n -> (k to n) in rows },
            fetch = { k, n -> requests += k to n; if (n == 81) rows += k to n })
        assertTrue(locate(thread, 81))
        assertTrue(locate(thread, 81))
        assertFalse(locate(thread, 83))
        assertFalse(locate(thread, 0))
        val secret = ChatKey(account, DialogObject.makeEncryptedDialogId(7))
        assertFalse(locate(secret, 91))
        assertFalse(locate(secret, -3))
        rows += secret to -3
        assertTrue(locate(secret, -3))
        assertEquals(listOf(thread to 81, thread to 83), requests)
    }

    @Test fun cancellationAndAccountChangesDoNotDeliverAnOldLookup() = runBlocking {
        var current = true
        var reads = 0
        assertFalse(locateChatOrigin(thread, 83, { current }, { _, _ -> reads++; false }, { _, _ -> current = false }))
        assertEquals(1, reads)
        val started = CompletableDeferred<Unit>()
        val waiting = CompletableDeferred<Unit>()
        var delivered = false
        var cancelled = false
        val task = launch {
            try {
                locateChatOrigin(thread, 81, { true }, { _, _ -> false }, { _, _ -> started.complete(Unit); waiting.await() })
                delivered = true
            } catch (stop: CancellationException) {
                cancelled = true
                throw stop
            }
        }
        started.await()
        task.cancel()
        task.join()
        assertTrue(cancelled)
        assertFalse(delivered)
    }
}
