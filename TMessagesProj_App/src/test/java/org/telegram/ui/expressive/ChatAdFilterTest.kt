package org.telegram.ui.expressive

import org.junit.Assert.*
import org.junit.Test
import org.telegram.messenger.AdFilterMatcher
import org.telegram.messenger.DialogObject
import org.telegram.messenger.LocalAdFilter
import org.telegram.messenger.LocalAdFilter.Visibility
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC

class ChatAdFilterTest {
    private fun row(id: Int, group: Long = 0, text: String = "", gap: Boolean = false) = CachedMessage(
        id, text, 1000 + id, mine = false, replyable = true, olderGap = gap,
        source = TLRPC.TL_message().also { it.id = id; it.message = text; it.grouped_id = group }
    )

    @Test fun albumIsEvaluatedOnceAndOrderIsPreserved() {
        val raw = listOf(row(6), row(5, 12), row(4, 12), row(3, 12, "#广告"), row(2), row(1))
        val calls = mutableListOf<List<Int>>()
        val window = filterVisibleChatMessages(raw) { group ->
            calls.add(group.map { it.id })
            group.any { it.text == "#广告" }
        }
        assertEquals(4, calls.size)
        assertTrue(calls.contains(listOf(5, 4, 3)))
        assertEquals(3, window.hiddenCount)
        assertEquals(listOf(6, 2, 1), window.visibleMessages.map { it.id })
        assertSame(raw, filterVisibleChatMessages(raw) { false }.visibleMessages)
    }

    @Test fun nonAdjacentGroupHidesTogetherAndGapReachesItsNewerNeighbor() {
        val raw = listOf(row(5), row(4, 13), row(3), row(2, 13, gap = true), row(1))
        val visible = filterVisibleChatMessages(raw) { group -> group.any { it.id == 4 } }.visibleMessages
        assertEquals(listOf(5, 3, 1), visible.map { it.id })
        assertEquals(listOf(3), visible.filter { it.olderGap }.map { it.id })
        assertFalse(raw[2].olderGap)
    }

    @Test fun gapAtNewestDoesNotMoveToOldestAndAllHiddenWindowIsEmpty() {
        val raw = listOf(row(3, gap = true), row(2), row(1))
        val shown = filterVisibleChatMessages(raw) { it.first().id == 3 }.visibleMessages
        assertTrue(shown.none { it.olderGap })
        val empty = filterVisibleChatMessages(raw) { true }
        assertTrue(empty.visibleMessages.isEmpty())
        assertEquals(3, empty.hiddenCount)
    }

    @Test fun readTargetIncludesHiddenTailOnlyAtTheKnownEnd() {
        val raw = listOf(row(5), row(4), row(3), row(2))
        val visible = raw.drop(2)
        assertSame(raw.first(), resolveEffectiveReadTarget(raw, visible, visible.first(), false, false))
        assertSame(visible.first(), resolveEffectiveReadTarget(raw, visible, visible.first(), true, false))
        assertSame(visible.last(), resolveEffectiveReadTarget(raw, visible, visible.last(), false, false))
        assertSame(raw.first(), resolveEffectiveReadTarget(raw, emptyList(), null, false, false))
        assertNull(resolveEffectiveReadTarget(raw, emptyList(), null, true, false))
        assertNull(resolveEffectiveReadTarget(raw, visible, null, false, false))
        assertSame("what was seen is hidden by now", raw.first(), resolveEffectiveReadTarget(raw, visible, raw[1], false, false))
    }

    @Test fun pagingGoesOnThroughHiddenMessagesButNotForever() {
        val pages = HiddenPages(most = 3)
        assertTrue(pages.goOn(100, 40))
        for (loaded in listOf(200, 300)) repeat(2) { assertTrue("the same page is counted once", pages.goOn(loaded, 40)) }
        assertFalse(pages.goOn(400, 40))
        assertFalse(pages.goOn(400, 40))
        pages.askedForMore()
        assertTrue(pages.goOn(400, 40))
        assertTrue(pages.goOn(500, 40))
        assertTrue("something to show", pages.goOn(600, 41))
        assertTrue(pages.goOn(800, 41))
        assertTrue(pages.goOn(900, 41))
        assertFalse(pages.goOn(1000, 41))
    }

    @Test fun rulesAreNamedByWhatTheyGoBy() {
        assertEquals("发送人 小王", adRuleName(AdFilterMatcher.KIND_SENDER, "小王"))
        assertEquals("相似文案 限时特惠…", adRuleName(AdFilterMatcher.KIND_TEXT_SIMILAR, "限时特惠…"))
        assertEquals("#广告", adRuleName(AdFilterMatcher.KIND_HASHTAG, "#广告"))
        assertEquals("代充", adRuleName(AdFilterMatcher.KIND_KEYWORD, "代充"))
        assertEquals("所有会话", adDialogTitle(0, 0L))
    }

    @Test fun secretReadTargetSkipsPendingSends() {
        val raw = listOf(row(-5).copy(sendState = 1), row(-4), row(-3))
        assertSame(raw[1], resolveEffectiveReadTarget(raw, listOf(raw.last()), raw.last(), false, true))
        assertSame(raw[1], resolveEffectiveReadTarget(raw, emptyList(), null, false, true))
    }

    @Test fun hiddenAnchorPicksTheClosestSurvivor() {
        val raw = (7 downTo 1).map { row(it) }
        val visible = raw.filter { it.id !in 2..4 }
        val items = buildChatDisplayItems(visible)
        assertEquals(2, adAwareAnchorIndex(4, raw, items))
        assertEquals(3, adAwareAnchorIndex(2, raw, items))
        assertEquals(-1, adAwareAnchorIndex(55, raw, items))
    }

    @Test fun masterAndWhitelistOverrideManualAndRuleMatches() {
        assertEquals(Visibility.VISIBLE, LocalAdFilter.visibility(false, false, true, true))
        assertEquals(Visibility.VISIBLE, LocalAdFilter.visibility(true, true, true, true))
        assertEquals(Visibility.VISIBLE, LocalAdFilter.visibility(true, true, false, true))
        assertEquals(Visibility.HIDDEN_MANUAL, LocalAdFilter.visibility(true, false, true, false))
        assertEquals(Visibility.HIDDEN_MANUAL, LocalAdFilter.visibility(true, false, true, true))
        assertEquals(Visibility.HIDDEN_RULE, LocalAdFilter.visibility(true, false, false, true))
        assertEquals(Visibility.VISIBLE, LocalAdFilter.visibility(true, false, false, false))
    }

    @Test fun secretPreviewsAreRedactedBeforePersistence() {
        val secret = DialogObject.makeEncryptedDialogId(42)
        assertEquals("", LocalAdFilter.redactPreview("private body", isSecretDialog(secret)))
        assertEquals("", LocalAdFilter.redactPreview(null, true))
        assertEquals("normal", LocalAdFilter.redactPreview(" normal ", false))
        assertEquals(180, LocalAdFilter.redactPreview("a".repeat(200), false).length)
    }

    @Test fun filterEventsReloadChatAndComments() {
        for (event in listOf(NotificationCenter.adFilterChanged, NotificationCenter.adFreeSettingsChanged)) {
            assertTrue(event in CHAT_OBSERVED_EVENTS)
            assertEquals(ChatEventKind.Reload, classifyChatEvent(event, emptyArray(), -23L))
        }
        assertFalse("an entry in the log changes nothing", NotificationCenter.adFilterLogged in CHAT_OBSERVED_EVENTS)
    }
}
