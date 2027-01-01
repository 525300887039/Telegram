package org.telegram.ui.expressive

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.MessageObject
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC

/** Everyday defects of the chat list, of messages that could not be sent, and of playback. */
class ExpressiveListsAndPlaybackTest {
    private fun draft(text: String, at: Int) = TLRPC.TL_draftMessage().apply { message = text; date = at }

    @Test
    fun aDraftMakesWayForSomethingNewerThatIsUnread() {
        val written = draft("没写完的话", 100)
        assertEquals(written, shownDraft(written, lastDate = 50, unread = 3, chat = null))
        assertEquals("read already", written, shownDraft(written, lastDate = 200, unread = 0, chat = null))
        assertNull(shownDraft(written, lastDate = 200, unread = 1, chat = null))
        assertNull(shownDraft(draft("", 100), lastDate = 50, unread = 0, chat = null))
        assertNull(shownDraft(null, lastDate = 50, unread = 0, chat = null))
    }

    @Test
    fun aDraftIsOnlyShownWhereItCouldBeSent() {
        val written = draft("没写完的话", 100)
        fun shown(chat: TLRPC.Chat) = shownDraft(written, lastDate = 50, unread = 0, chat = chat)
        assertNotNull(shown(TLRPC.TL_chat()))
        assertNotNull(shown(TLRPC.TL_channel().apply { megagroup = true }))
        assertNull("left", shown(TLRPC.TL_channel().apply { megagroup = true; left = true }))
        assertNull("every topic has its own", shown(TLRPC.TL_channel().apply { megagroup = true; forum = true }))
        assertNull("readers of a channel do not write", shown(TLRPC.TL_channel()))
        assertNotNull(shown(TLRPC.TL_channel().apply { creator = true }))
        assertNotNull(shown(TLRPC.TL_channel().apply { admin_rights = TLRPC.TL_chatAdminRights().apply { post_messages = true } }))
        assertNull(shown(TLRPC.TL_channel().apply { admin_rights = TLRPC.TL_chatAdminRights() }))
    }

    @Test
    fun oneTooManyPinnedChatsIsNotPassedOverInSilence() {
        assertNull(pinLimitError(pinned = 4, limit = 5))
        assertEquals("最多置顶 5 个会话，请先取消一些置顶。", pinLimitError(pinned = 5, limit = 5))
        assertNotNull(pinLimitError(pinned = 7, limit = 5))
    }

    @Test
    fun unreadMentionsAreVisitedFromTheOldestOn() {
        val visited = HashSet<Int>()
        assertEquals(3, nextUnreadJump(listOf(9, 3, 7), visited))
        assertEquals(7, nextUnreadJump(listOf(9, 3, 7), visited))
        // One that arrived meanwhile is later in the round, not at its beginning.
        assertEquals(9, nextUnreadJump(listOf(12, 9, 7), visited))
        assertEquals(12, nextUnreadJump(listOf(12, 9), visited))
        assertEquals("the round starts again", 9, nextUnreadJump(listOf(12, 9), visited))
        assertEquals(12, nextUnreadJump(listOf(12, 9), visited))
        assertNull(nextUnreadJump(emptyList(), visited))
        assertNull("not at the server yet", nextUnreadJump(listOf(-4), HashSet()))
    }

    @Test
    fun onlyALostConnectionIsWorthANote() {
        assertNull(connectionNote(ConnectionsManager.ConnectionStateConnected))
        val notes = listOf(
            ConnectionsManager.ConnectionStateWaitingForNetwork, ConnectionsManager.ConnectionStateConnecting,
            ConnectionsManager.ConnectionStateConnectingToProxy, ConnectionsManager.ConnectionStateUpdating
        ).map(::connectionNote)
        assertTrue(notes.none { it.isNullOrBlank() })
        assertEquals(4, notes.toSet().size)
    }

    @Test
    fun backUndoesWhatTheListWasNarrowedDownTo() {
        val view = DialogListView(folderId = 4, query = "猫", unread = true)
        view.selectedIds = setOf(1L, 2L)
        assertTrue(view.cancelSelection())
        assertTrue(view.selectedIds.isEmpty())
        assertFalse(view.cancelSelection())
        assertTrue("the field is there for a query that was kept", view.searching)
        assertTrue(view.stepBack())
        assertEquals("" to false, view.query to view.searching)
        assertTrue(view.unread)
        assertTrue(view.stepBack())
        assertEquals(false to 4, view.unread to view.folderId)
        assertTrue(view.stepBack())
        assertEquals(0, view.folderId)
        assertFalse("now back leaves the app", view.stepBack())
        view.searching = true
        assertTrue("an empty search is closed as well", view.stepBack())
        assertFalse(view.searching)
    }

    @Test
    fun theLastMessageOfATopicIsWaitedForUntilItWasSeen() {
        val rows = listOf(9, 8, 7).map { id -> CachedMessage(id, "消息 $id", 100 + id, false, true, source = TLRPC.TL_message().apply { this.id = id }) }
        val items = rows.map { ChatDisplayItem.Single(it) }
        assertTrue(unseenContent(items).isEmpty())
        val unseen = unseenContent(items, topicEnds = setOf(8, 3))
        assertEquals(setOf<Any>(items[1].key), unseen.keys)
        assertEquals(listOf(rows[1]), unseen.getValue(items[1].key).values.toList())
    }

    private fun own(id: Int, state: Int, random: Long = 77, build: TLRPC.Message.() -> Unit = {}) = CachedMessage(
        id, "", 100, true, true, sendState = state,
        source = TLRPC.TL_message().apply { this.id = id; random_id = random; params = HashMap(); build() }
    )

    @Test
    fun whateverCouldNotBeSentCanBeTriedAgain() {
        val failed = MessageObject.MESSAGE_SEND_STATE_SEND_ERROR
        // A sticker or a forward does not carry the token of the composer.
        assertTrue(own(-5, failed).isOutgoingSubmission(failed))
        assertTrue(own(-5, failed) { params["expressive_submission"] = "token" }.isOutgoingSubmission(failed))
        assertFalse("still on its way", own(-5, MessageObject.MESSAGE_SEND_STATE_SENDING).isOutgoingSubmission(failed))
        assertFalse("nothing to send it by", own(-5, failed, random = 0).isOutgoingSubmission(failed))
        assertFalse("somebody else's", own(-5, failed).copy(mine = false).isOutgoingSubmission(failed))
        assertFalse("at the server", own(5, failed).isOutgoingSubmission(failed))
    }

    @Test
    fun aMessageInASecretChatIsNotUnsentForItsNumber() {
        assertTrue(own(-5, MessageObject.MESSAGE_SEND_STATE_SENDING).unsent)
        assertTrue(own(-5, MessageObject.MESSAGE_SEND_STATE_SEND_ERROR).unsent)
        assertFalse(own(-5, MessageObject.MESSAGE_SEND_STATE_SENT).unsent)
        assertFalse(own(5, MessageObject.MESSAGE_SEND_STATE_SENT).unsent)
        assertFalse(own(-5, MessageObject.MESSAGE_SEND_STATE_SEND_ERROR).copy(mine = false).unsent)
    }

    @Test
    fun onlyAFileOfThisDeviceIsUploaded() {
        fun file(number: Long) = TLRPC.TL_message().apply {
            media = TLRPC.TL_messageMediaDocument().apply { document = TLRPC.TL_document().apply { id = number } }
        }
        assertTrue(hasUpload(file(0)))
        assertFalse("a sticker or a forward", hasUpload(file(4_000)))
        assertFalse(hasUpload(TLRPC.TL_message()))
        assertTrue(hasUpload(TLRPC.TL_message().apply { params = hashMapOf("expressive_submission" to "token") }))
    }

    private fun voice(id: Int, ttl: Int = 0, kind: MediaKind = MediaKind.Voice, sendState: Int = 0, mine: Boolean = false) = CachedMessage(
        id, "", 100, mine, true, source = TLRPC.TL_message().apply { this.id = id }, sendState = sendState,
        media = CachedMedia(kind, "语音", secretTtlSeconds = ttl)
    )

    @Test
    fun voiceMessagesPlayOnToTheNewestOne() {
        // A chat begins with its newest message.
        val rows = listOf(
            voice(-3, mine = true, sendState = MessageObject.MESSAGE_SEND_STATE_SENDING), voice(9), voice(8, kind = MediaKind.Photo),
            voice(7, ttl = 10), voice(6), voice(5), voice(4)
        )
        assertEquals(listOf(6, 9), voicesAfter(5, rows).map { it.id })
        assertEquals(listOf(5, 6, 9), voicesAfter(4, rows).map { it.id })
        assertTrue(voicesAfter(9, rows).isEmpty())
        assertTrue("not in this list", voicesAfter(77, rows).isEmpty())
        // The numbers of a secret chat fall.
        assertEquals(listOf(-11, -12), voicesAfter(-10, listOf(voice(-12), voice(-11), voice(-10), voice(-9))).map { it.id })
    }

    @Test
    fun backCollapsesExpandedFilterStripAfterClearingFilters() {
        val view = DialogListView(folderId = ARCHIVE_FOLDER_ID, unread = true)
        view.filtersOpen = true
        assertTrue(view.stepBack())
        assertFalse(view.unread)
        assertEquals(ARCHIVE_FOLDER_ID, view.folderId)
        assertTrue(view.filtersOpen)

        assertTrue(view.stepBack())
        assertEquals(0, view.folderId)
        assertTrue(view.filtersOpen)

        assertTrue("back collapses an expanded inactive filter strip", view.stepBack())
        assertFalse(view.filtersOpen)
        assertFalse("now back leaves the app", view.stepBack())

        view.filtersOpen = true
        view.search()
        assertFalse("opening search closes an unpinned filter strip", view.filtersOpen)
        assertTrue(view.searching)
    }

    @Test
    fun pulledRowToggleOpenCloseAndNoPullCollision() = runBlocking {
        var now = 0L
        val clock = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (frameTimeNanos: Long) -> R): R {
                now += 100_000_000L
                return onFrame(now)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + clock)
        try {
            val state = PulledRowState(LazyListState(), scope, pullToReveal = false)
            state.onMeasured(120)
            assertFalse(state.isOpen)
            assertEquals(0f, state.shown, 0.01f)

            // With pullToReveal = false, downward pull does not consume scroll or open the row.
            assertEquals(Offset.Zero, state.onPostScroll(Offset.Zero, Offset(0f, 80f), NestedScrollSource.UserInput))
            assertFalse(state.isOpen)
            assertEquals(0f, state.shown, 0.01f)

            // Programmatic toggle opens and closes the row.
            state.toggle()
            assertTrue(state.isOpen)
            assertEquals(120f, state.shown, 0.01f)

            state.toggle()
            assertFalse(state.isOpen)
            assertEquals(0f, state.shown, 0.01f)

            // While held (a filter is active), close/toggle keep the row pinned open.
            state.hold(true)
            assertTrue(state.isOpen)
            state.close()
            assertTrue(state.isOpen)
            state.toggle()
            assertTrue(state.isOpen)

            // When unheld at top of list, row stays open until closed.
            state.hold(false)
            assertTrue(state.isOpen)
            state.close()
            assertFalse(state.isOpen)
            assertEquals(0f, state.shown, 0.01f)
        } finally {
            scope.cancel()
        }
    }
}
