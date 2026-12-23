package org.telegram.ui.expressive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.ChannelReactionRankController
import org.telegram.tgnet.TLRPC
import java.io.File

class ExpressiveAuditP1Test {

    // ---- P1-1 read receipts ----
    @Test
    fun outgoingRead_usesReadStateBitOrOutboxMax() {
        assertTrue(isOutgoingMessageRead(10, 1, 0))
        assertTrue(isOutgoingMessageRead(10, 0, 12))
        assertFalse(isOutgoingMessageRead(13, 0, 12))
        assertFalse(isOutgoingMessageRead(-5, 1, 100))
    }

    // ---- P1-2 edit entities ----
    @Test
    fun editEntities_shiftAfterInsertionAndKeepBefore() {
        val bold = TLRPC.TL_messageEntityBold().apply { offset = 6; length = 5 }
        val italic = TLRPC.TL_messageEntityItalic().apply { offset = 0; length = 5 }
        val out = adjustMessageEntitiesForEdit("hello world", "hello big world", listOf(italic, bold))
        val shiftedBold = out.first { it is TLRPC.TL_messageEntityBold }
        val keptItalic = out.first { it is TLRPC.TL_messageEntityItalic }
        assertEquals(10, shiftedBold.offset)
        assertEquals(5, shiftedBold.length)
        assertEquals(0, keptItalic.offset)
    }

    // ---- P1-3 merged ordering ----
    @Test
    fun sortCachedNewestFirst_ordersByDateThenId() {
        val rows = listOf(
            CachedMessage(1, "a", 100, false, true),
            CachedMessage(3, "c", 200, false, true),
            CachedMessage(2, "b", 200, false, true)
        )
        assertEquals(listOf(3, 2, 1), sortCachedNewestFirst(rows).map { it.id })
    }

    // ---- P1-5 links ----
    @Test
    fun telegramPath_phoneForumCommentAndStickers() {
        val phone = parseTelegramPathSegments(listOf("+8613800138000"), emptyMap())
        assertTrue(phone is ExpressiveIncomingAction.ResolvePhone)
        assertEquals("8613800138000", (phone as ExpressiveIncomingAction.ResolvePhone).phone)

        val invite = parseTelegramPathSegments(listOf("+AbCdEf_12"), emptyMap())
        assertTrue(invite is ExpressiveIncomingAction.JoinInviteHash)

        val forum = parseTelegramPathSegments(listOf("c", "123456", "77", "901"), emptyMap()) as ExpressiveIncomingAction.OpenPrivateChannelPost
        assertEquals(123456L, forum.channelId)
        assertEquals(901, forum.anchorMessageId)
        assertEquals(77L, forum.topicId)

        val comment = parseTelegramPathSegments(listOf("durov", "42"), mapOf("comment" to "9")) as ExpressiveIncomingAction.OpenUsername
        assertEquals(42, comment.anchorMessageId)
        assertEquals(9, comment.commentId)

        val stickers = parseTelegramPathSegments(listOf("addstickers", "Animals"), emptyMap()) as ExpressiveIncomingAction.OpenStickerSet
        assertEquals("Animals", stickers.shortName)
        assertFalse(stickers.emoji)
    }

    @Test
    fun normalizeEntityUrl_addsSchemeEncodesAndRejectsUnsafe() {
        assertEquals("https://example.com/a", normalizeEntityUrl("example.com/a"))
        assertEquals("https://example.com/%E4%B8%AD", normalizeEntityUrl("https://example.com/中"))
        assertNull(normalizeEntityUrl("javascript://alert(1)"))
        assertNull(normalizeEntityUrl("   "))
    }

    // ---- P1-6 poll state machine ----
    private fun poll(
        multiple: Boolean = false,
        quiz: Boolean = false,
        closed: Boolean = false,
        revotingDisabled: Boolean = false,
        chosen: Boolean = false
    ) = CachedPoll(
        question = "q", isQuiz = quiz, closed = closed, multipleChoice = multiple, revotingDisabled = revotingDisabled,
        totalVoters = 3,
        options = listOf(
            CachedPollOption("a", byteArrayOf(0), 1, chosen, correct = true),
            CachedPollOption("b", byteArrayOf(1), 2, false, correct = false)
        )
    )

    @Test
    fun pollInteraction_multiSubmitRetractAndQuizLock() {
        val multi = pollInteraction(poll(multiple = true), canAct = true)
        assertTrue(multi.canSelect && multi.needsSubmit && !multi.showResults)

        val voted = pollInteraction(poll(chosen = true), canAct = true)
        assertTrue(voted.canRetract && voted.showResults && !voted.canSelect)

        val quizVoted = pollInteraction(poll(quiz = true, chosen = true), canAct = true)
        assertFalse(quizVoted.canRetract)
        assertFalse(quizVoted.canSelect)

        val closed = pollInteraction(poll(closed = true), canAct = true)
        assertTrue(closed.showResults && !closed.canSelect)
    }

    @Test
    fun validatePollVote_rules() {
        assertNull(validatePollVote(poll(multiple = true), listOf(byteArrayOf(0), byteArrayOf(1))))
        assertNotNull(validatePollVote(poll(), listOf(byteArrayOf(0), byteArrayOf(1))))
        assertNull(validatePollVote(poll(chosen = true), emptyList()))
        assertNotNull(validatePollVote(poll(quiz = true, chosen = true), emptyList()))
        assertNotNull(validatePollVote(poll(revotingDisabled = true, chosen = true), emptyList()))
        assertNotNull(validatePollVote(poll(closed = true), listOf(byteArrayOf(0))))
        assertNotNull(validatePollVote(poll(), emptyList()))
    }

    @Test
    fun inlineAssist_botGatingReplyToAndSwitchInline() {
        assertNull(inlineBotQueryDelayMs(false))
        assertEquals(350L, inlineBotQueryDelayMs(true))
        assertEquals(600L, inlineBotQueryDelayMs(null))

        assertNull(buildAssistReplyTo(0, 1L, false)) // General topic: no reply_to
        val topic = buildAssistReplyTo(0, 55L, false)!!
        assertEquals(55, topic.reply_to_msg_id)
        assertEquals(55, topic.top_msg_id)
        val reply = buildAssistReplyTo(9, 55L, false)!!
        assertEquals(9, reply.reply_to_msg_id)
        val comment = buildAssistReplyTo(0, 300L, true)!!
        assertEquals(300, comment.reply_to_msg_id)
        assertEquals(0, comment.flags and 1)

        assertEquals("@gif cats", buildSwitchInlineQuery("gif", "cats"))
        assertEquals("cats", buildSwitchInlineQuery(null, "cats"))
    }

    // ---- P1-7 previews / streaming ----
    @Test
    fun panelPreview_classifiesByMagicThenExtension() {
        val gzip = byteArrayOf(0x1f, 0x8b.toByte(), 0, 0)
        val mp4 = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        val webm = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
        assertEquals(PanelPreviewKind.Lottie, classifyPanelPreview("x.bin", gzip))
        assertEquals(PanelPreviewKind.Video, classifyPanelPreview("x.bin", mp4))
        assertEquals(PanelPreviewKind.Video, classifyPanelPreview("x.bin", webm))
        assertEquals(PanelPreviewKind.Video, classifyPanelPreview("gif.mp4", ByteArray(0)))
        assertEquals(PanelPreviewKind.Image, classifyPanelPreview("thumb.jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte())))
    }

    private fun box(type: String, payload: Int): ByteArray {
        val size = 8 + payload
        return byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()) +
            type.toByteArray(Charsets.ISO_8859_1) + ByteArray(payload)
    }

    @Test
    fun mp4FastStart_detectsMoovBeforeMdat() {
        val fast = File.createTempFile("fast", ".mp4").apply { writeBytes(box("ftyp", 8) + box("moov", 16) + box("mdat", 32)); deleteOnExit() }
        val slow = File.createTempFile("slow", ".mp4").apply { writeBytes(box("ftyp", 8) + box("mdat", 32) + box("moov", 16)); deleteOnExit() }
        assertEquals(listOf("ftyp", "moov", "mdat"), readMp4TopLevelBoxes(fast))
        assertTrue(isMp4FastStart(fast))
        assertFalse(isMp4FastStart(slow))
        assertFalse(mp4BoxesAreFastStart(listOf("ftyp", "mdat")))
    }

    // ---- P1-8 export ----
    @Test
    fun exportMime_isAlwaysConcrete() {
        assertEquals("image/jpeg", resolveExportMime("photo", "image/*", MediaKind.Photo))
        assertEquals("audio/ogg", resolveExportMime("voice", "", MediaKind.Voice))
        assertEquals("audio/mp4", resolveExportMime("song.m4a", "", MediaKind.Audio))
        assertEquals("application/x-tgsticker", resolveExportMime("s.tgs", "", MediaKind.Sticker))
        assertEquals("application/octet-stream", resolveExportMime("blob", "*/*", MediaKind.Document))
        assertEquals("video/mp4", resolveExportMime("clip", "video/mp4", MediaKind.Video))
    }

    @Test
    fun exportFallbackExt_byKindAndStickerMagic() {
        assertEquals("ogg", exportFallbackExt(MediaKind.Voice, "", ByteArray(0)))
        assertEquals("m4a", exportFallbackExt(MediaKind.Audio, "audio/mp4", ByteArray(0)))
        assertEquals("tgs", exportFallbackExt(MediaKind.Sticker, "", byteArrayOf(0x1f, 0x8b.toByte())))
        assertEquals("webm", exportFallbackExt(MediaKind.Sticker, "", byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())))
        val webp = "RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WEBP".toByteArray()
        assertEquals("webp", exportFallbackExt(MediaKind.Sticker, "", webp))
        assertEquals("pdf", exportFallbackExt(MediaKind.Document, "application/pdf", ByteArray(0)))
    }

    @Test
    fun secretMedia_consumedOnlyForIncomingWithoutRepeat() {
        assertTrue(shouldConsumeSecretMedia(Int.MAX_VALUE, outgoing = false, repeatViewOnceEnabled = false))
        assertFalse(shouldConsumeSecretMedia(Int.MAX_VALUE, outgoing = true, repeatViewOnceEnabled = false))
        assertFalse(shouldConsumeSecretMedia(10, outgoing = false, repeatViewOnceEnabled = true))
        assertFalse(shouldConsumeSecretMedia(0, outgoing = false, repeatViewOnceEnabled = false))
    }

    // ---- P1-10 auth ----
    @Test
    fun authMigrate_parsesAllKinds() {
        assertEquals(4, parseAuthMigrateDc("PHONE_MIGRATE_4"))
        assertEquals(2, parseAuthMigrateDc("USER_MIGRATE_2"))
        assertEquals(5, parseAuthMigrateDc("NETWORK_MIGRATE_5"))
        assertNull(parseAuthMigrateDc("FLOOD_WAIT_5"))
        assertNull(parseAuthMigrateDc("PHONE_MIGRATE_x"))
    }

    @Test
    fun sentCodeTypes_haveHints() {
        val email = TLRPC.TL_auth_sentCodeTypeEmailCode().apply { length = 6; email_pattern = "a***@x.com" }
        assertTrue(describeSentCodeType(email).first.contains("a***@x.com"))
        assertEquals(6, describeSentCodeType(email).second)
        val missed = TLRPC.TL_auth_sentCodeTypeMissedCall().apply { length = 4 }
        assertEquals(4, describeSentCodeType(missed).second)
        assertTrue(describeSentCodeType(TLRPC.TL_auth_sentCodeTypeSetUpEmailRequired()).first.contains("邮箱"))
    }

    @Test
    fun qrPolling_backoffFloodAndExpiry() {
        assertEquals(30_000L, computeQrPollDelayMs(0, 0, consecutiveErrors = 1, floodWaitSec = 30))
        assertEquals(3_000L, computeQrPollDelayMs(0, 0, consecutiveErrors = 1, floodWaitSec = 0))
        assertEquals(12_000L, computeQrPollDelayMs(0, 0, consecutiveErrors = 3, floodWaitSec = 0))
        assertEquals(60_000L, computeQrPollDelayMs(0, 0, consecutiveErrors = 9, floodWaitSec = 0))
        assertEquals(2_000L, computeQrPollDelayMs(1002, 1000, 0, 0))
        assertEquals(3_000L, computeQrPollDelayMs(1100, 1000, 0, 0))
        assertEquals(1_000L, computeQrPollDelayMs(999, 1000, 0, 0))
    }

    // ---- P1-11 dialog list ----
    @Test
    fun autoPrefetch_isBounded() {
        assertTrue(shouldAutoPrefetchDialogs(true, true, false, 0, false))
        assertFalse(shouldAutoPrefetchDialogs(true, true, false, MAX_AUTO_PREFETCH_PAGES, false))
        assertFalse(shouldAutoPrefetchDialogs(false, true, false, 0, false))
        assertFalse(shouldAutoPrefetchDialogs(true, true, true, 0, false))
        assertFalse(shouldAutoPrefetchDialogs(true, true, false, 0, true))
    }

    @Test
    fun folderOrdering_pinsFirstThenDate() {
        val order = orderFolderDialogIds(
            listOf(1L to 100, 2L to 300, 3L to 200, 4L to 50),
            pinnedRank = mapOf(4L to 0, 3L to 1)
        )
        assertEquals(listOf(4L, 3L, 2L, 1L), order)
        assertEquals(listOf(9L, 1L, 2L), updateFolderPinnedIds(listOf(1L, 2L), 9L, pin = true))
        assertEquals(listOf(2L), updateFolderPinnedIds(listOf(1L, 2L), 1L, pin = false))
    }

    // ---- P1-12 profile / rank ----
    @Test
    fun profileLinks_urlsAndMentions() {
        val spans = extractProfileLinks("Hi @durov see t.me/telegram and https://a.b/c.")
        assertEquals(listOf("https://t.me/durov", "https://t.me/telegram", "https://a.b/c"), spans.map { it.target })
        assertTrue(extractProfileLinks("mail me: a@b.com").none { it.target.contains("b.com") && it.target.startsWith("https://t.me") })
    }

    @Test
    fun reactionRank_showsEachKindOfReaction() {
        fun ranked(reaction: TLRPC.Reaction) = rankedReaction(ChannelReactionRankController.ReactionKey.fromReaction(reaction))
        assertEquals(ReactionOption(documentId = 5_000_123L), ranked(TLRPC.TL_reactionCustomEmoji().apply { document_id = 5_000_123L }))
        assertEquals(ReactionOption("🔥"), ranked(TLRPC.TL_reactionEmoji().apply { emoticon = "🔥" }))
        assertEquals(ReactionOption("⭐"), ranked(TLRPC.TL_reactionPaid()))
        // Whatever is chosen, all of the channel is counted, and not only the messages that happen to be here.
        assertTrue(RankRange.entries.none { it.spec(14).isLoadedOnly })
    }

    @Test
    fun loginToken_decodesFromTgLink() {
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), decodeBase64Url("AQIDBA"))
        assertNull(decodeBase64Url("A"))
    }
}
