package org.telegram.ui.expressive

import androidx.compose.ui.text.TextRange
import org.junit.Assert.*
import org.junit.Test
import org.telegram.tgnet.TLRPC

/** The delete key, the kinds of emoji, and what the composer says about files and messages. */
class ComposerPiecesTest {
    private fun of(vararg points: Int) = String(points, 0, points.size)
    private fun cut(text: String) = deleteBefore(text, TextRange(text.length)).first
    private fun file(name: String, kind: MediaKind) = DraftAttachment("path-$name", name, "", kind, 1)

    @Test fun deleteTakesWhatLooksLikeOneCharacter() {
        val whole = mapOf(
            "a letter" to "字",
            "an emoji" to of(0x1F600),
            "a colour of the skin" to of(0x1F44D, 0x1F3FD),
            "a family" to of(0x1F468, 0x200D, 0x1F469, 0x200D, 0x1F467),
            "a heart on fire" to of(0x2764, 0xFE0F, 0x200D, 0x1F525),
            "a waving hand of a person with a colour" to of(0x1F9D1, 0x1F3FE, 0x200D, 0x1F4BB),
            "a flag" to of(0x1F1E8, 0x1F1F3),
            "a flag with a name" to of(0x1F3F4, 0xE0067, 0xE0062, 0xE0065, 0xE006E, 0xE0067, 0xE007F),
            "a key" to of('1'.code, 0xFE0F, 0x20E3),
            "an accent" to of('e'.code, 0x0301),
        )
        for ((name, character) in whole) {
            assertEquals(name, "", cut(character))
            assertEquals(name, "你好", cut("你好$character"))
            // Of two in a row, one is left.
            assertEquals(name, character, cut(character + character))
        }
    }

    @Test fun deleteCountsFlagsFromTheFirstLetter() {
        val china = of(0x1F1E8, 0x1F1F3)
        val japan = of(0x1F1EF, 0x1F1F5)
        assertEquals(china, cut(china + japan))
        assertEquals("a letter without its flag", china + japan, cut(china + japan + of(0x1F1E8)))
    }

    @Test fun deleteStopsAtTheBeginningAndTakesASelection() {
        assertEquals("" to TextRange(0), deleteBefore("", TextRange(0)))
        assertEquals("abc" to TextRange(0), deleteBefore("abc", TextRange(0)))
        assertEquals("ac" to TextRange(1), deleteBefore("abc", TextRange(2)))
        assertEquals("aef" to TextRange(1), deleteBefore("abcdef", TextRange(4, 1)))
        // The text can have become shorter than where the cursor was.
        assertEquals("a" to TextRange(1), deleteBefore("ab", TextRange(9)))
    }

    @Test fun emojiOfTheCoreAreThereByKind() {
        val all = emojiSections { true }
        assertEquals(listOf("表情与人物", "动物与自然", "食物与饮料", "活动", "旅行与地点", "物品", "符号", "旗帜"), all.map { it.name })
        assertEquals(listOf(0x1F600, 0x1F436, 0x1F34F, 0x26BD, 0x1F697, 0x231A), all.take(6).map { it.emoji.first().codePointAt(0) })
        assertTrue("${all.sumOf { it.emoji.size }}", all.sumOf { it.emoji.size } > 1500)
        // What the font cannot draw is left out, and so is a kind with nothing left in it.
        val ball = all[3].emoji.first()
        assertEquals(listOf("活动" to listOf(ball)), emojiSections { it == ball }.map { it.name to it.emoji })
    }

    @Test fun moreThanThereIsRoomForIsSaid() {
        assertNull(tooManyPicked(10, 10))
        assertEquals("一次最多发送 10 个附件，已加入前 10 个。", tooManyPicked(12, 10))
        assertEquals("一次最多发送 10 个附件，已加入前 1 个。", tooManyPicked(2, 1))
    }

    @Test fun filesAreAddedToFilesOnly() {
        val files = LocalChatDraft("说明").withAttachments(listOf(file("a.txt", MediaKind.Document)))
        val pictures = LocalChatDraft("说明").withAttachments(listOf(file("a.png", MediaKind.Photo), file("b.mp4", MediaKind.Video)))
        val voice = LocalChatDraft().withAttachments(listOf(file("voice.ogg", MediaKind.Voice)))
        assertTrue(files.canAppendSelection(MediaKind.Document) && pictures.canAppendSelection(MediaKind.Photo))
        assertFalse(files.canAppendSelection(MediaKind.Photo) || pictures.canAppendSelection(MediaKind.Document))
        assertFalse(voice.canAppendSelection(MediaKind.Photo) || voice.canAppendSelection(MediaKind.Document))
    }

    @Test fun severalFilesNeedNoExplanation() {
        val none = emptyMap<String, PhotoQuality>()
        val files = listOf(file("a.txt", MediaKind.Document), file("b.txt", MediaKind.Document))
        assertNull(attachmentNote(files, none))
        val moving = listOf(file("a.png", MediaKind.Photo), file("b.gif", MediaKind.Gif))
        assertEquals("动图和很长的图片不能放进相册，会分成 2 条消息发送。", attachmentNote(moving, none))
    }

    @Test fun aMessageThatMayBeLostSaysWhatToDo() {
        val waiting = DispatchEntry(0)
        val attempted = DispatchEntry(0, localId = -1)
        assertNull("Nothing went out, so there is nothing to look for", SubmissionReview(listOf(waiting)).hint())
        val look = "先看看会话里有没有这条，避免重复发送。"
        assertEquals(look, SubmissionReview().hint())
        assertEquals(look, SubmissionReview(listOf(attempted)).hint())
        assertEquals(look + "其余 1 个附件会留在输入框里。", SubmissionReview(listOf(attempted, DispatchEntry(1))).hint())
        assertEquals("1 项发送失败，请在会话里的那条消息上重试。", SubmissionReview(listOf(attempted)).hint(listOf(SubmissionFailure.Ordinary)))
        val later = checkNotNull(SubmissionReview(listOf(attempted)).hint(listOf(SubmissionFailure.Scheduled)))
        assertTrue(later, later.startsWith("1 项定时发送失败") && "重试" !in later)
    }

    @Test fun waitingMessagesSayWhatTheyAre() {
        val text = TLRPC.TL_message().apply { id = 1; message = " 周报 " }
        val photo = TLRPC.TL_message().apply { id = 2; date = 1; media = TLRPC.TL_messageMediaPhoto() }
        val captioned = TLRPC.TL_message().apply { id = 3; date = 2; message = "合影"; media = TLRPC.TL_messageMediaPhoto() }
        val label = MediaKind.Photo.label
        assertEquals(listOf("周报", "[$label]", "[$label] 合影"), mapScheduledTlMessages(listOf(text, photo, captioned)).map { it.summary })
    }
}
