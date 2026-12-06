package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.tgnet.TLRPC

class ExpressiveDialogModelsTest {

    @Test
    fun dialogFolderAndRowPreserveExpectedDefaults() {
        val folder = DialogFolder(id = ARCHIVE_FOLDER_ID, title = "已归档", unreadCount = 12, isArchive = true)
        assertEquals(-1, folder.id)
        assertTrue(folder.isArchive)

        val row = DialogRow(id = 777000L, name = "Telegram", count = 3, marked = false)
        assertFalse(row.pinned)
        assertFalse(row.muted)
        assertEquals(PeerKind.User, row.kind)
        assertFalse(row.archived)
    }

    @Test
    fun extractReactionsIgnoresNonPositiveAndBlankEmoji() {
        val message = TLRPC.TL_message().apply {
            reactions = TLRPC.TL_messageReactions().apply {
                results.add(TLRPC.TL_reactionCount().apply {
                    reaction = TLRPC.TL_reactionEmoji().apply { emoticon = "👍" }
                    count = 5
                    chosen = true
                })
                results.add(TLRPC.TL_reactionCount().apply {
                    reaction = TLRPC.TL_reactionEmoji().apply { emoticon = "🔥" }
                    count = 0
                })
                results.add(TLRPC.TL_reactionCount().apply {
                    reaction = TLRPC.TL_reactionEmoji().apply { emoticon = "   " }
                    count = 2
                })
            }
        }
        val chips = extractReactions(message)
        assertEquals(1, chips.size)
        assertEquals("👍", chips[0].emoji)
        assertEquals(5, chips[0].count)
        assertTrue(chips[0].chosen)
    }

    @Test
    fun formatDialogPreviewHandlesNormalTextEmptyAndRestrictedMessages() {
        val textMsg = TLRPC.TL_message().apply {
            id = 10
            date = 1700000000
            out = true
            message = "  第一行\n第二行  "
        }
        assertEquals("第一行 第二行", formatDialogPreview(textMsg))

        val ttlMsg = TLRPC.TL_message().apply {
            id = 11
            date = 1700000001
            ttl_period = 30
            message = "secret"
        }
        assertEquals("限时消息，请在原会话查看", formatDialogPreview(ttlMsg))

        val emptyMsg = TLRPC.TL_messageEmpty().apply {
            id = 12
        }
        assertEquals("消息不可用", formatDialogPreview(emptyMsg))
    }
}
