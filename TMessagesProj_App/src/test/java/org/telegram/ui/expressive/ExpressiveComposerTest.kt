package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the composer shows and keeps while a message is on its way, and when the cloud has a draft of its own. */
class ExpressiveComposerTest {
    private val photo = DraftAttachment("photo.jpg", "photo.jpg", "image/jpeg", MediaKind.Photo, 1)

    @Test
    fun nextMessageCanBeTypedWhileTheLastOneIsOnItsWay() {
        val sent = LocalChatDraft("第一条", replyId = 7, submission = "token").withAttachments(listOf(photo))
        assertEquals("", sent.composerText)

        val typed = sent.withComposerText("第二条")
        assertEquals("第二条", typed.composerText)
        assertEquals("第一条", typed.text)

        val next = typed.resetAfterSubmission()
        assertEquals("第二条", next.composerText)
        assertEquals(LocalChatDraft("第二条"), next)
    }

    @Test
    fun refusedMessageComesBackTogetherWithTheNextOne() {
        val sent = LocalChatDraft("第一条", replyId = 7, submission = "token", synced = true)
        assertEquals(LocalChatDraft("第一条", replyId = 7, synced = true), sent.resumeAfterFailure())
        assertEquals(LocalChatDraft("第一条\n第二条", replyId = 7), sent.withComposerText("第二条").resumeAfterFailure())

        val caption = LocalChatDraft(submission = "token").withAttachments(listOf(photo)).withComposerText("第二条").resumeAfterFailure()
        assertEquals("第二条", caption.text)
        assertEquals(listOf(photo), caption.allAttachments)
    }

    @Test
    fun formatMovesAlongWithTheText() {
        val bold = LocalChatDraft("粗体", entitySpans = listOf(ComposerEntitySpan(0, 2, ComposerFormatStyle.Bold)))
        assertEquals(listOf(ComposerEntitySpan(1, 3, ComposerFormatStyle.Bold)), bold.withComposerText("a粗体").entitySpans)
        // The format belongs to the message that was sent.
        assertEquals(bold.entitySpans, bold.copy(submission = "token").withComposerText("下一条").entitySpans)
    }

    @Test
    fun composerThatIsAFrameBehindChangesOnlyTheNextMessage() {
        val written = LocalChatDraft("第一条", anchor = 3)
        val sending = written.copy(submission = "token")
        assertEquals(sending.copy(nextText = "第二"), composerEdit(sending, sending.withComposerText("第二")))

        // It still shows the submission, but Telegram has taken that over.
        val free = LocalChatDraft(anchor = 3)
        assertEquals(free.copy(text = "第二"), composerEdit(free, sending.withComposerText("第二")))

        // It still shows the text, but that has just been sent.
        assertEquals(sending.copy(nextText = "，还有"), composerEdit(sending, written.withComposerText("第一条，还有")))
        assertEquals(sending, composerEdit(sending, written.withComposerText("第一")))

        // Whatever is not a matter of time is taken as it is.
        assertEquals(sending, composerEdit(sending, sending))
        assertEquals(written.copy(text = "改了"), composerEdit(written, written.withComposerText("改了")))
        assertEquals(listOf(photo), composerEdit(sending, written.withAttachments(listOf(photo))).allAttachments)
    }

    private var cloud = NativeDraft()
    private val uploads = ArrayList<String>()
    private val business = ChatBusiness({ cloud }, { null }, { _, _, _ -> }, {}, syncNativeDraft = { text, replyId ->
        uploads.add(text)
        cloud = NativeDraft(text, replyId, "upload ${uploads.size}")
    })

    @Test
    fun cloudDraftFillsAnEmptyComposer() {
        assertNull(business.newerDraft(LocalChatDraft()))
        cloud = NativeDraft("手机上写了一半", 9, "phone")
        assertEquals(LocalChatDraft("手机上写了一半", replyId = 9, anchor = 3, synced = true), business.newerDraft(LocalChatDraft(anchor = 3)))
        assertNull(business.newerDraft(LocalChatDraft("手机上写了一半", replyId = 9, synced = true)))
        assertTrue(uploads.isEmpty())
    }

    @Test
    fun cloudDraftLeavesOtherContentAlone() {
        cloud = NativeDraft("手机上写了一半", 0, "phone")
        assertNull(business.newerDraft(LocalChatDraft("这里写的")))
        assertNull(business.newerDraft(LocalChatDraft(replyId = 4)))
        assertNull(business.newerDraft(LocalChatDraft().withAttachments(listOf(photo))))
        assertNull(business.newerDraft(LocalChatDraft(submission = "token")))
        // Format, quotes and effects would be lost.
        cloud = cloud.copy(simple = false)
        assertNull(business.newerDraft(LocalChatDraft()))
    }

    @Test
    fun draftThatWasTheSameFollowsTheOtherDevice() {
        val here = LocalChatDraft("写了一半", synced = true)
        cloud = NativeDraft("写了一半，又加了一句", 0, "phone")
        assertEquals("写了一半，又加了一句", business.newerDraft(here)?.text)
        cloud = NativeDraft()
        assertEquals(LocalChatDraft(synced = true), business.newerDraft(here))
    }

    @Test
    fun editWaitingForItsUploadIsNotReplaced() {
        cloud = NativeDraft("写了一半", 0, "v1")
        val before = LocalChatDraft("写了一半", synced = true)
        val cleared = LocalChatDraft()
        business.draftChanged(before, cleared)
        assertNull(business.newerDraft(cleared))
        business.syncEditedDraft(cleared)
        assertEquals(listOf(""), uploads)
        assertNull(business.newerDraft(cleared))
        assertTrue(business.matchesCloud(cleared))
    }
}
