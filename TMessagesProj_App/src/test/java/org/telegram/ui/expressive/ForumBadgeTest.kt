package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.DialogObject
import org.telegram.tgnet.TLRPC

class ForumBadgeTest {
    private fun topic(id: Int, unread: Int = 0, mentions: Int = 0, reactions: Int = 0) =
        TLRPC.TL_forumTopic().apply {
            this.id = id
            top_message = 100 + id
            unread_count = unread
            unread_mentions_count = mentions
            unread_reactions_count = reactions
        }

    @Test
    fun twoLoadedTopicsKeepTheThirdUntilItArrives() {
        val a = topic(1, unread = 4, mentions = 2)
        val b = topic(7, unread = 2, reactions = 3)
        val c = topic(19, unread = 5, mentions = 1, reactions = 2)
        val totals = DialogBadges(11, 3, 5)
        val page = listOf(a, b)
        assertEquals(totals.copy(unit = DialogBadgeUnit.UnknownTopics), forumBadges(totals, null, false))
        assertEquals(totals.copy(unit = DialogBadgeUnit.UnknownTopics), forumBadges(totals, emptyList(), true))
        assertEquals(totals.copy(unit = DialogBadgeUnit.UnknownTopics), forumBadges(totals, page, false))
        assertEquals(DialogBadges(3, 2, 2, unit = DialogBadgeUnit.Topics), forumBadges(totals, page + c, true))

        // The other device reads the loaded topics. All remaining badges belong to C.
        val read = listOf(topic(1), topic(7))
        val remaining = DialogBadges(5, 1, 2)
        assertEquals(remaining.copy(unit = DialogBadgeUnit.UnknownTopics), forumBadges(remaining, read, false))
        assertEquals(DialogBadges(1, 1, 1, unit = DialogBadgeUnit.Topics), forumBadges(remaining, read + c, true))
        assertEquals(DialogBadges(unit = DialogBadgeUnit.Topics), forumBadges(remaining, read + topic(19), true))
    }

    @Test
    fun partialCountersOverlapAndMutedMessagesStillCount() {
        val muted = topic(1, unread = 4, reactions = 3).apply {
            notify_settings = TLRPC.TL_peerNotifySettings().apply { mute_until = Int.MAX_VALUE }
        }
        val b = topic(7, unread = 2, mentions = 1)
        val page = listOf(muted, b, muted)
        val totals = DialogBadges(1, 4, 0)
        assertEquals(DialogBadges(6, 4, 3, DialogBadgeUnit.UnknownTopics), forumBadges(totals, page, false))
        assertEquals(DialogBadges(2, 1, 1, unit = DialogBadgeUnit.Topics), forumBadges(totals, page, true))
        val stub = topic(19).apply { isShort = true }
        assertEquals(DialogBadges(6, 4, 3, DialogBadgeUnit.UnknownTopics), forumBadges(totals, page + stub, true))
    }

    @Test
    fun oneChatPerFolderEvenWhenOnlyAReactionRemains() {
        val d = TLRPC.TL_dialog().apply { id = -120L }
        val page = listOf(topic(1), topic(7))
        val badges = forumBadges(DialogBadges(reactions = 2), page, false)
        assertTrue(hasExtraForumUnread(badges))
        val other = TLRPC.TL_dialog().apply { id = -121L }
        val combined = listOf(d, d, other)
        fun count() = unreadFolderCount(combined) {
            it.unread_mark || hasExtraForumUnread(if (it.id == d.id) badges else null)
        }
        assertEquals(1, count())
        d.unread_mark = true
        assertEquals(1, count())
        other.unread_mark = true
        assertEquals(2, count())
    }

    @Test
    fun onlyForumGapsAndReactionsSupplementTheNativeReadFilter() {
        val page = listOf(topic(1), topic(7))
        assertTrue(hasExtraForumUnread(forumBadges(DialogBadges(unread = 3), page, false)))
        assertTrue(hasExtraForumUnread(forumBadges(DialogBadges(mentions = 1), page, false)))
        assertFalse(hasExtraForumUnread(forumBadges(DialogBadges(unread = 3), page, true)))
        assertFalse(hasExtraForumUnread(DialogBadges(1, 1, unit = DialogBadgeUnit.Topics)))
        assertTrue(hasExtraForumUnread(DialogBadges(reactions = 2, unit = DialogBadgeUnit.Topics)))
        assertFalse(hasExtraForumUnread(DialogBadges()))
        assertFalse(hasExtraForumUnread(null))
    }

    @Test
    fun unknownTopicCountsNeverBecomeExactLabelsOrInventUnread() {
        val page = listOf(topic(1), topic(7))
        val empty = forumBadges(DialogBadges(), page, false)
        assertEquals(DialogBadgeUnit.UnknownTopics, empty.unit)
        assertFalse(hasExtraForumUnread(empty))
        val row = DialogRow(-120L, "群", 11, false, mentions = 3, unreadReactions = 5, badgeUnit = empty.unit)
        assertTrue(row.hasUnread)
        assertFalse(row.copy(count = 0, mentions = 0, unreadReactions = 0).hasUnread)
        assertEquals("未读", row.unreadBadgeText)
        assertEquals("有未读消息，话题尚未加载完整", row.unreadBadgeDescription)
        assertEquals("有消息提到你，话题尚未加载完整", row.mentionBadgeDescription)
        assertEquals("有新回应，话题尚未加载完整", row.reactionBadgeDescription)
        assertEquals("3 个话题未读", row.copy(count = 3, badgeUnit = DialogBadgeUnit.Topics).unreadBadgeDescription)
        assertEquals("11 条未读", row.copy(badgeUnit = DialogBadgeUnit.Items).unreadBadgeDescription)
    }

    @Test
    fun partialEvidenceIsMergedByKindAndIgnoredAfterServerConfirmation() {
        val page = listOf(topic(1, 3, 1), topic(7, 2, reactions = 2))
        val dialog = DialogBadges(2, 4, 0)
        val stored = DialogBadges(4, 1, 5)
        assertEquals(DialogBadges(5, 4, 5, DialogBadgeUnit.UnknownTopics), forumBadges(dialog, page, false, stored))
        assertEquals(DialogBadges(4, 4, 5, DialogBadgeUnit.UnknownTopics), forumBadges(dialog, null, false, stored))
        for (evidence in listOf(DialogBadges(1), DialogBadges(mentions = 1), DialogBadges(reactions = 1))) {
            assertTrue(hasExtraForumUnread(forumBadges(DialogBadges(), emptyList(), false, evidence)))
        }
        val afterRead = listOf(topic(1), topic(7), topic(19, mentions = 1))
        assertEquals(DialogBadges(0, 1, 0, DialogBadgeUnit.Topics), forumBadges(dialog, afterRead, true, stored))
        assertEquals(DialogBadges(unit = DialogBadgeUnit.Topics), forumBadges(dialog, afterRead.dropLast(1), true, stored))
    }

    @Test
    fun invalidOrCoveredCountersCannotMakeACompleteBadgeOrReadBoundary() {
        val covered = topic(1, 3, 1, 2).apply { read_inbox_max_id = top_message }
        val invalid = topic(7, mentions = -1).apply { top_message = 0 }
        assertEquals(DialogBadges(0, 1, 2, DialogBadgeUnit.UnknownTopics),
            forumBadges(DialogBadges(), listOf(covered), true))
        assertEquals(DialogBadgeUnit.UnknownTopics, forumBadges(DialogBadges(), listOf(invalid), true).unit)
        assertTrue(unreadTopicEnds(listOf(covered, invalid)).isEmpty())
    }

    @Test
    fun encryptedDialogsUseThePartnerForMembershipButKeepDistinctRows() {
        val first = TLRPC.TL_dialog().apply { id = DialogObject.makeEncryptedDialogId(51L) }
        val second = TLRPC.TL_dialog().apply { id = DialogObject.makeEncryptedDialogId(52L) }
        val direct = TLRPC.TL_dialog().apply { id = 9L }
        val dialogs = listOf(first, first, second, direct)
        val partners = mapOf(51 to 9L, 52 to 9L)
        assertEquals(3, unreadFolderCount(dialogs) { folderPeerId(it.id, partners::get) == 9L })
        assertEquals(null, folderPeerId(first.id) { null })
        assertEquals(null, folderPeerId(second.id) { 0L })
        assertEquals(-100L, folderPeerId(-100L) { error("普通群不查密聊") })
        assertEquals(DialogObject.makeEncryptedDialogId(51L), first.id)
        assertEquals(DialogObject.makeEncryptedDialogId(52L), second.id)
    }

    @Test
    fun aggregateCountersCannotCreateReadReceipts() {
        val a = topic(1, unread = 4)
        val b = topic(7, unread = 2)
        val page = listOf(a, b)
        forumBadges(DialogBadges(11, 3, 5), page, false)
        assertEquals(listOf(101, 107), unreadTopicEnds(page).map { it.top_message })
        assertEquals(0, b.read_inbox_max_id)
        a.read_inbox_max_id = a.top_message
        val stub = topic(8, 1).apply { isShort = true }
        val missing = topic(9, 1).apply { top_message = 0 }
        val invalid = topic(10, 1).apply { top_message = Int.MAX_VALUE }
        val mentionOnly = topic(11, mentions = 1)
        assertEquals(listOf(b), unreadTopicEnds(page + listOf(stub, missing, invalid, mentionOnly)))
    }
}
