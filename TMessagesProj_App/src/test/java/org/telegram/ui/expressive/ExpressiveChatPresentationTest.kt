package org.telegram.ui.expressive

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpressiveChatPresentationTest {

    @Test
    fun chatKeyAndLocalDraftTrackMultiAttachmentsCorrectly() {
        val account = DialogAccount(slot = 1, userId = 42L, loginTime = 1700)
        val key = ChatKey(account = account, dialogId = -100123L, topicId = 9L)
        assertEquals("1:42:1700:-100123:9", key.storageKey)

        val emptyDraft = LocalChatDraft()
        assertFalse(emptyDraft.hasAttachments)
        assertNull(emptyDraft.primaryAttachment)

        val a1 = DraftAttachment("/tmp/a.jpg", "a.jpg", "image/jpeg", MediaKind.Photo, 1200L)
        val a2 = DraftAttachment("/tmp/b.png", "b.png", "image/png", MediaKind.Photo, 2400L)
        val populated = emptyDraft.withAttachments(listOf(a1, a2))
        assertTrue(populated.hasAttachments)
        assertEquals(2, populated.allAttachments.size)
        assertEquals(a1, populated.primaryAttachment)
        assertEquals(a1, populated.attachment)
    }

    @Test
    fun formatGifDurationAndHeaderSubtitlesHandleAllPeerKinds() {
        assertEquals("GIF", formatGifDuration(0))
        assertEquals("GIF · 4s", formatGifDuration(4))

        val typing = formatChatHeaderSubtitle(kind = PeerKind.User, printing = "  正在输入… ", userStatus = "在线")
        assertTrue(typing.highlighted)
        assertEquals("正在输入…", typing.text)

        assertEquals("个人云端收藏", formatChatHeaderSubtitle(kind = PeerKind.Self).text)
        assertEquals("机器人", formatChatHeaderSubtitle(kind = PeerKind.User, isBot = true, userStatus = "在线").text)
        assertEquals("在线", formatChatHeaderSubtitle(kind = PeerKind.User, userStatus = "在线").text)
        assertEquals("120 位订阅者", formatChatHeaderSubtitle(kind = PeerKind.Channel, membersCount = 120).text)
        assertEquals("50 位成员 · 8 人在线", formatChatHeaderSubtitle(kind = PeerKind.Group, membersCount = 50, onlineCount = 8).text)
        assertEquals("群组", formatChatHeaderSubtitle(kind = PeerKind.Group).text)
    }

    @Test
    fun adaptiveWindowClassificationMatchesBreakpoints() {
        assertEquals(ExpressiveWindowClass.Compact, expressiveWindowClass(411.dp))
        assertEquals(ExpressiveWindowClass.Medium, expressiveWindowClass(600.dp))
        assertEquals(ExpressiveWindowClass.Expanded, expressiveWindowClass(840.dp))

        assertEquals(320.dp, expressiveBubbleMaxWidth(ExpressiveWindowClass.Compact))
        assertEquals(440.dp, expressiveBubbleMaxWidth(ExpressiveWindowClass.Medium))
        assertEquals(520.dp, expressiveBubbleMaxWidth(ExpressiveWindowClass.Expanded))
    }
}
