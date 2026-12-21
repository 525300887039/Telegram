package org.telegram.ui.expressive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMessageSwipeTest {
    @Test fun replyRequiresReachingTheStartSideThresholdAtRelease() {
        for (rtl in listOf(true, false)) {
            val direction = if (rtl) 1f else -1f
            assertFalse(swipeReplyTriggered(direction * 63f, 64f, rtl))
            assertTrue(swipeReplyTriggered(direction * 64f, 64f, rtl))
            assertFalse(swipeReplyTriggered(-direction * 90f, 64f, rtl))
            assertFalse(swipeReplyTriggered(0f, 0f, rtl))
        }
    }
}
