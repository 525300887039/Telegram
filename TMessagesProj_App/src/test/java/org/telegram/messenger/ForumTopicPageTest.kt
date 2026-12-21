package org.telegram.messenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.tgnet.TLRPC

class ForumTopicPageTest {
    private fun topic(id: Int, top: Int = 100 + id, read: Int = 80, unread: Int = 0, mentions: Int = 0, reactions: Int = 0) =
        TLRPC.TL_forumTopic().apply {
            this.id = id
            top_message = top
            read_inbox_max_id = read
            unread_count = unread
            unread_mentions_count = mentions
            unread_reactions_count = reactions
        }

    @Test
    fun delayedStorageReadMustMatchBothTheCursorAndTheTopThatWasCounted() {
        val local = topic(7, top = 110, read = 100, unread = 5, mentions = 3)
        val page = topic(7, top = 110, read = 105, unread = 2, mentions = 1, reactions = 1)
        assertTrue(TopicsController.TopicSnapshot(local).merge(local, page, null))
        assertFalse(TopicsController.applyRead(local, 110, 102, 4, 3))
        assertFalse(TopicsController.applyRead(local, 110, 105, 4, 3))
        assertFalse(TopicsController.applyRead(local, 109, 106, 0, 0))
        local.topMessage = TLRPC.TL_message().apply { id = 111 }
        assertFalse(TopicsController.applyRead(local, 110, 106, 0, 0))
        assertEquals(listOf(105, 2, 1, 1), listOf(local.read_inbox_max_id, local.unread_count,
            local.unread_mentions_count, local.unread_reactions_count))
        local.topMessage.id = 110
        assertTrue(TopicsController.applyRead(local, 110, 108, 1, -1))
        assertEquals(listOf(108, 1, 1), listOf(local.read_inbox_max_id, local.unread_count, local.unread_mentions_count))
    }

    @Test
    fun pageArrivesBetweenTheReadAndItsCallback() {
        val local = topic(7, top = 110, read = 100, unread = 2, mentions = 1)
        val remote = topic(7, top = 111, read = 100, unread = 3, mentions = 2, reactions = 1)
        val next = TLRPC.TL_message().apply { id = 111 }
        assertTrue(TopicsController.TopicSnapshot(local).merge(local, remote, next))
        val submitted = TopicsController.TopicSnapshot(local)
        assertTrue(TopicsController.applyRead(local, 110, 110, 0, 0))
        assertSame(next, local.topMessage)
        assertTrue(next.unread)
        assertEquals(listOf(111, 110, 1, 2, 1), listOf(local.top_message, local.read_inbox_max_id,
            local.unread_count, local.unread_mentions_count, local.unread_reactions_count))
        assertFalse(TopicsController.applyRead(local, 110, 110, 0, 0))
        assertFalse(TopicsController.applyRead(local, 110, 109, 2, 1))
        assertFalse(submitted.merge(local, remote, next))
        val saved = topic(7, top = 111, read = 110, unread = 1, mentions = 2)
        assertTrue(submitted.reconcile(local, saved, false))
        assertTrue(TopicsController.applyRead(local, 111, 111, 0, -1))
        submitted.reconcile(local, saved, false)
        assertEquals(listOf(111, 0, 2), listOf(local.read_inbox_max_id, local.unread_count, local.unread_mentions_count))
    }

    @Test
    fun mentionReceiptOnlyOwnsItsCountedTopAndConsumedMessageIds() {
        val local = topic(7, top = 110, read = 100, unread = 1, mentions = 1, reactions = 3)
        val consumed = hashSetOf(110)
        val newer = topic(7, top = 111, read = 100, unread = 2, mentions = 2, reactions = 3)
        val next = TLRPC.TL_message().apply { id = 111; mentioned = true; media_unread = true }
        assertTrue(TopicsController.TopicSnapshot(local).merge(local, newer, next))
        val submitted = TopicsController.TopicSnapshot(local)
        assertFalse(TopicsController.applyMentionReceipt(local, 110, 0, consumed))
        assertEquals(2, local.unread_mentions_count)
        assertTrue(next.media_unread)
        val saved = topic(7, top = 111, read = 100, unread = 2, mentions = 1, reactions = 3)
        assertTrue(submitted.reconcile(local, saved, false))
        assertFalse(TopicsController.applyMentionReceipt(local, 110, 0, consumed))
        assertEquals(1, local.unread_mentions_count)
        assertTrue(TopicsController.applyMentionReceipt(local, 111, 0, hashSetOf(111)))
        assertFalse(next.media_unread)
        assertFalse(TopicsController.applyMentionReceipt(local, 111, 1, consumed))
        assertTrue(submitted.reconcile(local, saved, false))
        assertEquals(listOf(111, 100, 2, 0, 3), listOf(local.top_message, local.read_inbox_max_id,
            local.unread_count, local.unread_mentions_count, local.unread_reactions_count))
    }

    @Test
    fun sameTopReceiptCannotReplaceAnotherTotalOrConsumeAnUnrelatedMessage() {
        val local = topic(7, top = 110, mentions = 3)
        local.topMessage = TLRPC.TL_message().apply { id = 110; media_unread = true }
        assertFalse(TopicsController.applyMentionReceipt(local, 110, 0, hashSetOf(109)))
        assertEquals(3, local.unread_mentions_count)
        assertTrue(TopicsController.applyMentionReceipt(local, 110, 2, hashSetOf(109)))
        assertTrue(local.topMessage.media_unread)
        assertTrue(TopicsController.applyMentionReceipt(local, 110, 2, hashSetOf(109)))
        assertEquals(2, local.unread_mentions_count)
    }

    @Test
    fun sparseIdsNeedStorageEvidenceAndAnOutgoingTopConsumesNoUnreadSlot() {
        val local = topic(7, top = 117, read = 100, unread = 3, mentions = 2)
        local.topMessage = TLRPC.TL_message().apply { id = 117; media_unread = true }
        val submitted = TopicsController.TopicSnapshot(local)
        assertTrue(TopicsController.applyRead(local, 110, 110, 0, -1))
        assertEquals(3, local.unread_count)
        val saved = topic(7, top = 117, read = 110, unread = 1, mentions = 1)
        assertFalse(submitted.reconcile(topic(7, top = 117), saved, true))
        local.unread_mentions_count = 0
        assertTrue(submitted.reconcile(local, saved, true))
        assertEquals(1, local.unread_count)
        assertEquals(0, local.unread_mentions_count)
        assertFalse(local.topMessage.media_unread)
        local.top_message = 118
        local.topMessage = TLRPC.TL_message().apply { id = 118; out = true }
        assertFalse(submitted.reconcile(local, saved, true))
        assertTrue(TopicsController.applyRead(local, 117, 117, 0, -1))
        assertEquals(0, local.unread_count)
    }

    @Test
    fun reconnectRequiresANewFirstPageEvenWhenTheServerCountIsUnchanged() {
        val old = (1..100).map { topic(it) }
        val fresh = old.drop(1) + topic(102, mentions = 1)
        val tail = topic(101)
        val pages = TopicsController.ForumPages()
        assertTrue(pages.begin(true, 101, 30))
        old.forEach { pages.record(it, true) }
        assertFalse(pages.needsFirstPage())
        pages.invalidate()
        assertTrue(pages.needsFirstPage())
        assertFalse(pages.begin(false, 101, 32))
        assertFalse(pages.reachedEnd())
        assertFalse(pages.complete(old + tail))
        assertTrue(pages.begin(true, 101, 33))
        fresh.forEach { pages.record(it, true) }
        assertFalse(pages.reachedEnd())
        assertTrue(pages.begin(false, 101, 39))
        pages.record(tail, true)
        assertTrue(pages.complete(fresh + tail))
        assertFalse(pages.complete(old + tail))
        assertFalse(pages.complete(old + fresh.last() + tail))
        pages.invalidate()
        assertFalse(pages.complete(fresh + tail))
    }

    @Test
    fun reconnectRefreshesExistingObjectsAndRequiresEveryServerId() {
        val a = topic(1, unread = 4, mentions = 2)
        val b = topic(7, unread = 2, reactions = 3)
        val c = topic(19, unread = 5, mentions = 1, reactions = 2)
        val loaded = listOf(a, b, c)
        val pages = TopicsController.ForumPages()
        assertTrue(pages.begin(true, 3, 10))
        pages.record(c, true)
        pages.record(c, true)
        assertFalse(pages.reachedEnd())
        assertFalse(pages.complete(loaded))
        assertTrue(pages.begin(false, 3, 11))
        for (local in listOf(a, b)) {
            val applied = TopicsController.TopicSnapshot(local).merge(local, topic(local.id, read = local.top_message), null)
            assertTrue(applied)
            pages.record(local, applied)
            assertEquals(local.top_message, local.read_inbox_max_id)
            assertEquals(0, local.unread_count)
            assertEquals(0, local.unread_mentions_count)
            assertEquals(0, local.unread_reactions_count)
        }
        assertTrue(pages.reachedEnd())
        assertTrue(pages.complete(loaded))
        assertFalse(pages.complete(listOf(a, b, topic(19))))
        assertFalse(pages.begin(true, 3, 9))
        assertTrue(pages.complete(loaded))
        assertTrue(pages.begin(true, 3, 12))
        assertFalse(pages.complete(loaded))
    }

    @Test
    fun latePageCannotUndoReadsOrHideNewMessagesAndReactions() {
        val late = topic(1, unread = 3, mentions = 1, reactions = 1)
        for (change in listOf<(TLRPC.TL_forumTopic) -> Unit>(
            { it.read_inbox_max_id = 101; it.unread_count = 0 },
            { it.top_message = 120; it.unread_count = 4 },
            { it.unread_mentions_count = 0 },
            { it.unread_reactions_count = 0 },
            { it.unread_reactions_count = 2 }
        )) {
            val local = topic(1, unread = 3, mentions = 1, reactions = 1)
            val before = TopicsController.TopicSnapshot(local)
            change(local)
            fun state() = listOf(local.top_message, local.read_inbox_max_id, local.unread_count,
                local.unread_mentions_count, local.unread_reactions_count)
            val current = state()
            val pages = TopicsController.ForumPages()
            pages.begin(true, 1, 42)
            val applied = before.merge(local, late, null)
            pages.record(local, applied)
            assertFalse(applied)
            assertEquals(current, state())
            assertTrue(pages.reachedEnd())
            assertFalse(pages.complete(listOf(local)))
        }
    }

    @Test
    fun monotonicCursorsAndMatchedTopMessageAreRequiredForReplacement() {
        val local = topic(1, read = 95, unread = 2, mentions = 1, reactions = 1).apply { read_outbox_max_id = 98 }
        val snapshot = TopicsController.TopicSnapshot(local)
        val remote = topic(1, top = 123, read = 101, unread = 1, mentions = 2, reactions = 3)
        assertFalse(snapshot.merge(local, topic(1, top = 100, read = 99), null))
        assertFalse(snapshot.merge(local, topic(1, read = 94), null))
        assertFalse(snapshot.merge(local, topic(1, read = Int.MAX_VALUE), null))
        assertFalse(snapshot.merge(local, topic(1, read = 95).apply { isShort = true }, null))
        assertFalse(snapshot.merge(local, remote, null))
        assertFalse(snapshot.merge(local, remote, TLRPC.TL_message().apply { id = 124 }))
        assertEquals(101, local.top_message)
        assertEquals(95, local.read_inbox_max_id)
        val top = TLRPC.TL_message().apply { id = 123 }
        assertTrue(snapshot.merge(local, remote, top))
        assertSame(top, local.topMessage)
        assertEquals(123, local.top_message)
        assertEquals(101, local.read_inbox_max_id)
        assertEquals(98, local.read_outbox_max_id)
        assertEquals(1, local.unread_count)
        assertEquals(2, local.unread_mentions_count)
        assertEquals(3, local.unread_reactions_count)
    }
}
