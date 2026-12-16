package org.telegram.ui.expressive

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC

/** Everyday defects from the 2026-12-15 audit: bot keyboards, streamed video, badges and the block list. */
class ExpressiveEverydayFixesTest {
    private class Sent(val draft: LocalChatDraft, val token: String, val expected: NativeDraft, val options: SendOptions)

    private val cloudDraft = NativeDraft("没写完的话", 0, "cloud")

    private fun business(sent: MutableList<Sent>, restriction: String? = null) = ChatBusiness(
        { cloudDraft }, { restriction }, { _, _, _ -> error("expected the variant with options") }, {},
        sendWithOptions = { draft, token, expected, options -> sent += Sent(draft, token, expected, options) }
    )

    @Test
    fun keyboardButtonSendsItsTextAndLeavesTheDraftAlone() = runBlocking {
        val sent = ArrayList<Sent>()
        val business = business(sent)
        submitReplyKeyboardText(business, "是的", 42)
        submitReplyKeyboardText(business, "不是", 0)

        assertEquals(listOf("是的", "不是"), sent.map { it.draft.text })
        assertEquals(listOf(42, 0), sent.map { it.draft.replyId })
        sent.forEach {
            assertFalse(it.draft.hasAttachments)
            assertTrue(it.draft.entitySpans.isEmpty())
            // A failed message can only be retried when it carries a token.
            assertTrue(it.token.isNotBlank())
            assertEquals(it.token, it.draft.submission)
            assertEquals(cloudDraft, it.expected)
            // Not the composer's silent or scheduled options, and never at the cost of the cloud draft.
            assertEquals(SendOptions(keepDraft = true), it.options)
        }
        assertNotEquals(sent[0].token, sent[1].token)
    }

    @Test
    fun keyboardButtonIsHeldBackWhileSendingIsRestricted() {
        val sent = ArrayList<Sent>()
        val refusal = assertThrows(NotSubmitted::class.java) {
            runBlocking { submitReplyKeyboardText(business(sent, "慢速模式冷却中"), "是的", 0) }
        }
        assertEquals("慢速模式冷却中", refusal.message)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun onlyTheTextOfTheCloudDraftUsesItUp() {
        val photo = DraftAttachment("photo.jpg", "photo.jpg", "image/jpeg", MediaKind.Photo, 1)
        val same = LocalChatDraft(cloudDraft.text)
        assertFalse(SendOptions().leavesDraft(cloudDraft, same))
        assertTrue(SendOptions().leavesDraft(cloudDraft, same.withAttachments(listOf(photo))))
        assertTrue(SendOptions().leavesDraft(cloudDraft.copy(simple = false), same))
        assertTrue(SendOptions().leavesDraft(cloudDraft, LocalChatDraft("另一句话")))
        assertTrue(SendOptions().leavesDraft(cloudDraft, same.withReply(5)))
        assertTrue(SendOptions().leavesDraft(NativeDraft(), LocalChatDraft("另一句话")))
        assertTrue(SendOptions(keepDraft = true).leavesDraft(cloudDraft, same))
    }

    @Test
    fun streamedVideoStaysOnItsStreamAfterTheDownloadFinishes() {
        assertEquals("tg://video", keepPlaybackSource("tg://video", { true }) { "file:///video.mp4" })
        assertEquals("file:///video.mp4", keepPlaybackSource<String>(null, { true }) { "file:///video.mp4" })
        // A local file that was removed falls back to whatever can still be played.
        assertEquals("tg://video", keepPlaybackSource("file:///video.mp4", { false }) { "tg://video" })
        assertNull(keepPlaybackSource("file:///video.mp4", { false }) { null })
    }

    @Test
    fun blockListKnowsWhenMoreIsToCome() {
        fun footer(shown: Int, total: Int, endReached: Boolean = false, loading: Boolean = false) = blockedListFooter(shown, total, endReached, loading)
        assertEquals(BlockedListFooter.Loading, footer(0, -1, loading = true))
        assertEquals(BlockedListFooter.Retry, footer(0, -1))
        assertEquals(BlockedListFooter.Empty, footer(0, 0, endReached = true))
        assertEquals(BlockedListFooter.LoadMore, footer(20, 57))
        assertEquals(BlockedListFooter.Loading, footer(20, 57, loading = true))
        assertEquals(BlockedListFooter.None, footer(57, 57))
        // The server may count entries it no longer hands out.
        assertEquals(BlockedListFooter.None, footer(55, 57, endReached = true))
        // Everyone on the first page was unblocked while more are left on the server.
        assertEquals(BlockedListFooter.LoadMore, footer(0, 37))
        // Re-reading the first page does not put a spinner under a list that is complete.
        assertEquals(BlockedListFooter.None, footer(57, 57, loading = true))
    }

    @Test
    fun halfAMessageOnScreenIsEnoughToHaveSeenIt() {
        assertTrue(isSeenOnScreen(offset = 100, size = 200, viewportStart = 0, viewportEnd = 1000))
        assertTrue(isSeenOnScreen(offset = -100, size = 200, viewportStart = 0, viewportEnd = 1000))
        assertFalse(isSeenOnScreen(offset = -101, size = 200, viewportStart = 0, viewportEnd = 1000))
        assertFalse(isSeenOnScreen(offset = 950, size = 200, viewportStart = 0, viewportEnd = 1000))
        assertFalse(isSeenOnScreen(offset = 1000, size = 200, viewportStart = 0, viewportEnd = 1000))
        // Taller than the window: half of the window has to show it.
        assertTrue(isSeenOnScreen(offset = -2000, size = 2600, viewportStart = 0, viewportEnd = 1000))
        assertFalse(isSeenOnScreen(offset = -2000, size = 2400, viewportStart = 0, viewportEnd = 1000))
    }

    @Test
    fun onlyWhatStaysOnScreenCountsAsSeen() = runBlocking {
        val seen = ArrayList<Set<String>>()
        collectDwelled(flow {
            emit(setOf("stays", "leaves", "returns"))
            delay(60)
            emit(setOf("stays"))
            delay(60)
            emit(setOf("stays", "returns"))
        }, dwellMs = 300) { seen += it }
        // "returns" starts over when it comes back; "leaves" never makes it.
        assertEquals(listOf(setOf("stays"), setOf("returns")), seen)
    }

    private fun row(id: Int = 5, mine: Boolean = false, build: TLRPC.Message.() -> Unit) =
        CachedMessage(id, "", 100, mine, true, source = TLRPC.TL_message().apply { this.id = id; build() })

    private fun TLRPC.Message.unreadMention() { mentioned = true; media_unread = true }

    private fun TLRPC.Message.document(attribute: TLRPC.DocumentAttribute, ttl: Int = 0) {
        media = TLRPC.TL_messageMediaDocument().apply {
            ttl_seconds = ttl
            document = TLRPC.TL_document().apply {
                mime_type = if (attribute is TLRPC.TL_documentAttributeVideo) "video/mp4" else "audio/ogg"
                attributes.add(attribute)
            }
        }
    }

    @Test
    fun mentionsAreSeenOnSightUnlessTheyHaveToBePlayed() {
        assertEquals("mention:5", row { unreadMention() }.unseenMention())
        assertNull("already read", row { mentioned = true }.unseenMention())
        assertNull("not a mention", row { media_unread = true }.unseenMention())
        assertNull("own message", row(mine = true) { unreadMention() }.unseenMention())
        assertNull("not delivered yet", row(id = -5) { unreadMention() }.unseenMention())

        val voice = row { unreadMention(); document(TLRPC.TL_documentAttributeAudio().apply { voice = true }) }
        assertNull(voice.unseenMention())
        assertEquals("mention:5", voice.unseenMention(opened = true))

        val round = row { unreadMention(); document(TLRPC.TL_documentAttributeVideo().apply { round_message = true }) }
        assertNull(round.unseenMention())
        assertEquals("mention:5", round.unseenMention(opened = true))

        val selfDestructing = row { unreadMention(); document(TLRPC.TL_documentAttributeVideo(), ttl = 10) }
        assertNull(selfDestructing.unseenMention(opened = true))
    }

    @Test
    fun deletedMessagesKeptOnThisPhoneAreNeverReported() {
        val kept = row { unreadMention(); reactedBy(reaction(7, 100)) }
        assertEquals("mention:5", kept.unseenMention())
        assertNull(kept.copy(antiDeleted = true).unseenMention(opened = true))
        assertNull(kept.copy(antiDeleted = true).unseenReactions())
    }

    private fun reaction(user: Long, at: Int, isUnread: Boolean = true) = TLRPC.TL_messagePeerReaction().apply {
        peer_id = TLRPC.TL_peerUser().apply { user_id = user }
        date = at
        unread = isUnread
    }

    private fun TLRPC.Message.reactedBy(vararg items: TLRPC.MessagePeerReaction) {
        reactions = TLRPC.TL_messageReactions().apply { recent_reactions.addAll(items) }
    }

    @Test
    fun everyNewReactionIsReportedAgain() {
        assertNull(row(mine = true) { }.unseenReactions())
        assertNull(row(mine = true) { reactedBy(reaction(7, 100, isUnread = false)) }.unseenReactions())
        val first = row(mine = true) { reactedBy(reaction(7, 100)) }.unseenReactions()
        val reloaded = row(mine = true) { reactedBy(reaction(7, 100)) }.unseenReactions()
        val second = row(mine = true) { reactedBy(reaction(8, 160), reaction(7, 100, isUnread = false)) }.unseenReactions()
        assertEquals(first, reloaded)
        assertNotEquals(first, second)
    }

    @Test
    fun unseenContentIsKeyedLikeTheList() {
        val plain = row(id = 9) { message = "hi" }
        val mention = row(id = 8) { unreadMention() }
        val albumLead = row(id = 6, mine = true) { }
        val albumItem = row(id = 7, mine = true) { reactedBy(reaction(7, 100)) }
        val items = listOf(ChatDisplayItem.Single(plain), ChatDisplayItem.Single(mention), ChatDisplayItem.Album(1L, albumLead, listOf(albumLead, albumItem)))

        val unseen = unseenContent(items)
        assertEquals(setOf<Any>(8, 6), unseen.keys)
        assertEquals(listOf(mention), unseen.getValue(8).values.toList())
        assertEquals(listOf(albumItem), unseen.getValue(6).values.toList())
        assertTrue(unseenContent(listOf(ChatDisplayItem.Single(plain))).isEmpty())
    }

    @Test
    fun aRowWithOnlyMentionsOrReactionsCanBeMarkedAsRead() {
        val read = DialogRow(id = 1, name = "群", count = 0, marked = false)
        assertFalse(read.hasUnread)
        assertTrue(read.copy(count = 1).hasUnread)
        assertTrue(read.copy(marked = true).hasUnread)
        assertTrue(read.copy(mentions = 1).hasUnread)
        assertTrue(read.copy(unreadReactions = 1).hasUnread)
    }

    @Test
    fun contentReadElsewhereReloadsTheChat() {
        val event = NotificationCenter.messagesReadContent
        val ids = arrayListOf(5)
        assertTrue(event in CHAT_OBSERVED_EVENTS)
        assertEquals(ChatEventKind.Reload, classifyChatEvent(event, arrayOf(-100L, ids), -100L))
        assertEquals(ChatEventKind.Reload, classifyChatEvent(event, arrayOf(0L, ids), 77L))
        assertEquals(ChatEventKind.Ignore, classifyChatEvent(event, arrayOf(-200L, ids), -100L))
    }
}
