package org.telegram.ui.expressive

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.tgnet.TLRPC

/** Repairs found while reading real channels on 2026-12-15. */
class ExpressiveReadingFixesTest {
    private fun row(id: Int) = CachedMessage(id, "m$id", id, false, true)

    /** Stands in for the recomposer, which is what tells snapshotFlow about writes in the app. */
    private fun withSnapshots(test: suspend CoroutineScope.() -> Unit) = runBlocking {
        val pump = launch { while (isActive) { Snapshot.sendApplyNotifications(); delay(2) } }
        try { withTimeout(10_000) { test() } } finally { pump.cancel() }
    }

    private suspend fun waitUntil(condition: () -> Boolean) { while (!condition()) delay(2) }

    @Test
    fun sparseChat_firstPageIsPulledOnceAndReloadsDoNotInterruptIt() = withSnapshots {
        val cached = arrayListOf(row(1))
        val history = CachedHistory { query -> if (query.limit == 1) emptyList() else cached.toList() }
        var pulls = 0
        val answer = CompletableDeferred<Unit>()
        val loader = CloudHistoryLoader({ true }) { _, _ ->
            pulls++
            answer.await()
            cached.clear()
            (20 downTo 1).mapTo(cached, ::row)
            CloudFetchPage(20, false)
        }
        val pull = launch { loader.autoLoad(history, enough = 15) }
        delay(30)
        assertEquals("pulled before the cache was read", 0, pulls)
        history.open()
        waitUntil { pulls == 1 }
        repeat(3) { history.refresh() } // Chat info, pinned message and such arrive while the page is under way.
        assertTrue(pull.isActive)
        answer.complete(Unit)
        pull.join()
        assertEquals(20, history.messages.size)
        loader.autoLoad(history, enough = 100)
        assertEquals(1, pulls)
    }

    @Test
    fun sparseChat_aCancelledPullStartsOverAndAFullChatIsLeftAlone() = withSnapshots {
        val history = CachedHistory { query -> if (query.limit == 1) emptyList() else listOf(row(1)) }
        history.open()
        var pulls = 0
        val loader = CloudHistoryLoader({ true }) { _, _ -> if (++pulls == 1) CompletableDeferred<Unit>().await(); CloudFetchPage(1, true) }
        val left = launch { loader.autoLoad(history, enough = 15) }
        waitUntil { pulls == 1 }
        left.cancelAndJoin()
        loader.autoLoad(history, enough = 15)
        assertEquals(2, pulls)

        val full = CloudHistoryLoader({ true }) { _, _ -> error("pulled although enough is cached") }
        val waiting = launch { full.autoLoad(history, enough = 1) }
        delay(30)
        assertTrue(waiting.isActive)
        waiting.cancelAndJoin()
    }

    @Test
    fun replyHeader_thatOnlyNamesTheThreadIsNoQuote() {
        val account = DialogAccount(0, 101)
        val comments = ChatKey(account, -500, 70, isCommentThread = true)
        val topic = ChatKey(account, -500, 70)
        val chat = ChatKey(account, -500)
        fun header(build: TLRPC.TL_messageReplyHeader.() -> Unit) = TLRPC.TL_messageReplyHeader().apply(build)
        fun channel(id: Long) = TLRPC.TL_peerChannel().apply { channel_id = id }

        assertTrue(isThreadRootOnly(header { reply_to_msg_id = 70 }, comments))
        assertTrue("sent to people who have not joined the discussion", isThreadRootOnly(header { reply_to_msg_id = 70; reply_to_peer_id = channel(500) }, comments))
        assertTrue(isThreadRootOnly(header { reply_to_msg_id = 70; forum_topic = true }, topic))
        assertTrue("all topics in one list", isThreadRootOnly(header { reply_to_msg_id = 70; forum_topic = true }, chat))

        assertFalse("a reply to another comment", isThreadRootOnly(header { reply_to_msg_id = 71; reply_to_top_id = 70 }, comments))
        assertFalse("a reply inside a topic", isThreadRootOnly(header { reply_to_msg_id = 71; reply_to_top_id = 70; forum_topic = true }, topic))
        assertFalse("a passage of the post", isThreadRootOnly(header { reply_to_msg_id = 70; quote_text = "passage" }, comments))
        assertFalse("a message of another chat", isThreadRootOnly(header { reply_to_msg_id = 70; reply_to_peer_id = channel(9) }, comments))
        assertFalse("an ordinary reply in the group", isThreadRootOnly(header { reply_to_msg_id = 70 }, chat))
    }

    @Test
    fun searchInChat_stepsFromTheMessageTheListIsAt() {
        val matches = listOf(2, 5, 9) // Rows, newest first.
        assertEquals(5, nextSearchMatch(matches, from = 2, older = true))
        assertEquals("a cloud result that is no match itself", 9, nextSearchMatch(matches, from = 7, older = true))
        assertEquals(5, nextSearchMatch(matches, from = 7, older = false))
        assertEquals("around the end", 2, nextSearchMatch(matches, from = 9, older = true))
        assertEquals(9, nextSearchMatch(matches, from = 2, older = false))
        assertEquals("not loaded any more", 2, nextSearchMatch(matches, from = -1, older = true))
    }

    @Test
    fun dialogListPositions_areKeptForEachList() {
        val positions = hashMapOf("0:101:1/0" to LazyListState(37, 12), "0:101:1/-1" to LazyListState())
        val saved = with(dialogListPositionsSaver) { SaverScope { true }.save(positions) }
        val restored = checkNotNull(dialogListPositionsSaver.restore(checkNotNull(saved)))
        assertEquals(positions.keys, restored.keys)
        assertEquals(37 to 12, restored.getValue("0:101:1/0").let { it.firstVisibleItemIndex to it.firstVisibleItemScrollOffset })
        assertEquals(0 to 0, restored.getValue("0:101:1/-1").let { it.firstVisibleItemIndex to it.firstVisibleItemScrollOffset })
    }

    @Test
    fun customEmoji_hasNoNumberInPlainText() {
        val custom = ReactionOption(documentId = 5_368_324_170_671_202_286L)
        assertEquals(CUSTOM_EMOJI_FALLBACK, custom.label)
        assertEquals("👍", ReactionOption("👍").label)
        val message = TLRPC.TL_message().apply {
            reactions = TLRPC.TL_messageReactions().apply {
                results.add(TLRPC.TL_reactionCount().apply { reaction = custom.toTl(); count = 3 })
            }
        }
        assertEquals(listOf(custom), extractReactions(message).map { it.reaction })
    }
}
