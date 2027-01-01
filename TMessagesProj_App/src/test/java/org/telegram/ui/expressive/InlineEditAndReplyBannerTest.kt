package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.DialogObject
import org.telegram.tgnet.TLRPC

class InlineEditAndReplyBannerTest {

    private fun sampleMessage(
        id: Int = 42,
        text: String = "hello world",
        entities: List<TLRPC.MessageEntity> = emptyList(),
        media: CachedMedia? = null
    ): CachedMessage {
        val tl = TLRPC.TL_message().apply {
            this.id = id
            this.message = text
            this.entities = ArrayList(entities)
        }
        return CachedMessage(
            id = id,
            text = text,
            date = 1_700_000_000,
            mine = true,
            replyable = true,
            sender = "我",
            media = media,
            source = tl
        )
    }

    @Test
    fun inlineEditState_tracksChangesAndCancelGuardsWithoutTouchingDraft() {
        val screen = ChatScreenState()
        val draft = LocalChatDraft(text = "unsent draft", replyId = 7)
        val bold = TLRPC.TL_messageEntityBold().apply { offset = 0; length = 5 }
        val msg = sampleMessage(id = 10, text = "hello world", entities = listOf(bold))

        screen.panel = ComposerPanel.Attach
        screen.startEditing(msg)
        assertTrue(screen.isEditing)
        assertNull(screen.panel)
        assertEquals("hello world", screen.editText)
        assertEquals(listOf(ComposerEntitySpan(0, 5, ComposerFormatStyle.Bold)), screen.editEntitySpans)
        assertFalse(screen.editChanged)

        // Cancelling unchanged edit clears immediately without prompt.
        screen.requestCancelEditing()
        assertFalse(screen.isEditing)
        assertFalse(screen.editDiscardPrompt)
        assertEquals(LocalChatDraft(text = "unsent draft", replyId = 7), draft)

        // Modifying text triggers discard prompt on cancel.
        screen.startEditing(msg)
        screen.updateEditText("hello big world")
        assertTrue(screen.editChanged)
        screen.requestCancelEditing()
        assertTrue(screen.isEditing)
        assertTrue(screen.editDiscardPrompt)

        // Confirming discard exits cleanly.
        screen.clearEditing()
        assertFalse(screen.isEditing)
        assertFalse(screen.editDiscardPrompt)
        assertEquals("", screen.editText)
    }

    @Test
    fun inlineEditState_formattingOnlyChangeCountsAsModified() {
        val screen = ChatScreenState()
        val msg = sampleMessage(id = 11, text = "hello world")
        screen.startEditing(msg)
        assertFalse(screen.editChanged)

        screen.toggleEditStyle(0, 5, ComposerFormatStyle.Bold)
        assertTrue(screen.editEntitiesModified)
        assertTrue(screen.editChanged)
        assertEquals(listOf(ComposerEntitySpan(0, 5, ComposerFormatStyle.Bold)), screen.editEntitySpans)

        // Toggling off restores original spans -> no longer changed.
        screen.toggleEditStyle(0, 5, ComposerFormatStyle.Bold)
        assertFalse(screen.editChanged)

        // Clearing formatting on a formatted message counts as changed.
        val formatted = sampleMessage(
            id = 12,
            text = "hello world",
            entities = listOf(TLRPC.TL_messageEntityItalic().apply { offset = 6; length = 5 })
        )
        screen.startEditing(formatted)
        assertFalse(screen.editChanged)
        screen.clearEditFormatting()
        assertTrue(screen.editChanged)
        assertTrue(screen.editEntitySpans.isEmpty())
    }

    @Test
    fun resolveEditEntities_serializesEditedSpansWithTrimShiftAndFallsBackWhenUnchanged() {
        val origBold = TLRPC.TL_messageEntityBold().apply { offset = 6; length = 5 }

        // Fallback when editedSpans == null uses adjustMessageEntitiesForEdit.
        val fallback = resolveEditEntities(
            originalText = "hello world",
            newText = "hello big world",
            originalEntities = listOf(origBold),
            editedSpans = null
        )
        assertEquals(1, fallback.size)
        assertTrue(fallback[0] is TLRPC.TL_messageEntityBold)
        assertEquals(10, fallback[0].offset)
        assertEquals(5, fallback[0].length)

        // Explicit ComposerEntitySpan serialization with leading whitespace trimmed.
        val editedSpans = listOf(
            ComposerEntitySpan(2, 7, ComposerFormatStyle.Italic),
            ComposerEntitySpan(8, 13, ComposerFormatStyle.Link, url = "https://t.me")
        )
        val serialized = resolveEditEntities(
            originalText = "hello world",
            newText = "  hello world  ",
            originalEntities = listOf(origBold),
            editedSpans = editedSpans
        )
        assertEquals(2, serialized.size)
        assertTrue(serialized[0] is TLRPC.TL_messageEntityItalic)
        assertEquals(0, serialized[0].offset)
        assertEquals(5, serialized[0].length)
        val link = serialized[1] as TLRPC.TL_messageEntityTextUrl
        assertEquals(6, link.offset)
        assertEquals(5, link.length)
        assertEquals("https://t.me", link.url)
        assertFalse(messageEntitiesEqual(serialized, listOf(origBold)))
    }

    @Test
    fun tlEntitiesToComposerSpans_roundTripsSupportedStyles() {
        val entities = listOf<TLRPC.MessageEntity>(
            TLRPC.TL_messageEntityBold().apply { offset = 0; length = 2 },
            TLRPC.TL_messageEntityItalic().apply { offset = 2; length = 2 },
            TLRPC.TL_messageEntityUnderline().apply { offset = 4; length = 2 },
            TLRPC.TL_messageEntityStrike().apply { offset = 6; length = 2 },
            TLRPC.TL_messageEntityCode().apply { offset = 8; length = 2 },
            TLRPC.TL_messageEntitySpoiler().apply { offset = 10; length = 2 },
            TLRPC.TL_messageEntityBlockquote().apply { offset = 12; length = 2 },
            TLRPC.TL_messageEntityTextUrl().apply { offset = 14; length = 3; url = "https://example.com" },
            TLRPC.TL_messageEntityMentionName().apply { offset = 17; length = 3; user_id = 12345L }
        )
        val spans = tlEntitiesToComposerSpans(entities)
        assertEquals(9, spans.size)
        assertEquals(ComposerFormatStyle.Bold, spans[0].style)
        assertEquals(ComposerFormatStyle.Link, spans[7].style)
        assertEquals("https://example.com", spans[7].url)
        assertEquals(ComposerFormatStyle.MentionName, spans[8].style)
        assertEquals(12345L, spans[8].userId)

        val rebuilt = buildTlMessageEntities("01234567890123456789", spans)
        assertTrue(messageEntitiesEqual(entities, rebuilt))
    }

    @Test
    fun supportsAdMarking_allowsOnlyNonSecretGroupsAndChannels() {
        assertFalse(supportsAdMarking(123456L)) // 1:1 DM or Saved Messages
        assertFalse(supportsAdMarking(0L))
        assertFalse(supportsAdMarking(DialogObject.makeEncryptedDialogId(42L))) // Secret chat
        assertTrue(supportsAdMarking(-1001234567890L)) // Channel / supergroup
        assertTrue(supportsAdMarking(-55555L)) // Basic group
    }

    @Test
    fun replyBannerFallbackText_formatsClickablePlaceholder() {
        assertEquals("回复消息 #1234 · 点此定位", replyBannerFallbackText(1234))
    }
}
