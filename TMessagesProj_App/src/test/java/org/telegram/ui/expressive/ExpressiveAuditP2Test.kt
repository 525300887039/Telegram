package org.telegram.ui.expressive

import androidx.media3.common.Player
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.DialogObject
import org.telegram.tgnet.TLRPC
import java.util.Calendar
import java.util.TimeZone

class ExpressiveAuditP2Test {

    @Test
    fun cameraRecoveryIsBoundToLoginAndThread() {
        val key = ChatKey(DialogAccount(1, 23, 45), -50, 67)
        assertEquals(key.cameraTarget, key.copy().cameraTarget)
        assertFalse(key.cameraTarget == key.copy(topicId = 68).cameraTarget)
        assertFalse(key.cameraTarget == key.copy(isCommentThread = true).cameraTarget)
        assertFalse(key.cameraTarget == key.copy(account = key.account.copy(loginTime = 46)).cameraTarget)
        assertFalse(key.cameraTarget == key.copy(account = key.account.copy(userId = 24)).cameraTarget)
    }

    @Test
    fun cameraDoesNotReplaceAnIncompatibleOrFullDraft() {
        val photo = DraftAttachment("a", "photo.jpg", "image/jpeg", MediaKind.Photo, 1)
        val draft = LocalChatDraft(attachment = photo)
        assertTrue(draft.canAddCapture())
        assertTrue(draft.withAttachments(listOf(photo, photo.copy(kind = MediaKind.Video))).canAddCapture())
        assertFalse(draft.withAttachments(List(MAX_DRAFT_ATTACHMENTS) { photo }).canAddCapture())
        assertFalse(draft.withAttachments(listOf(photo.copy(kind = MediaKind.Document))).canAddCapture())
        assertFalse(draft.copy(submission = "pending").canAddCapture())
    }

    // ---- P2-A3 / A4 / A5 ----
    @Test
    fun typingThrottle_fourSecondWindow() {
        assertEquals(0L, typingDelayBeforeNextSend(10_000L, 0L))
        assertEquals(0L, typingDelayBeforeNextSend(14_000L, 10_000L))
        assertEquals(1_000L, typingDelayBeforeNextSend(13_000L, 10_000L))
        assertEquals(0L, typingDelayBeforeNextSend(5_000L, 10_000L)) // clock went backwards
        assertEquals(4_000L, TYPING_SEND_INTERVAL_MS)
    }

    @Test
    fun prunableAttachments_onlyOldAndUnreferenced() {
        val now = 100L * 24 * 3600 * 1000
        val files = listOf("a" to now - ATTACHMENT_MAX_AGE_MS - 1, "b" to now - 1000, "c" to now - ATTACHMENT_MAX_AGE_MS * 2)
        assertEquals(listOf("a"), selectPrunableAttachments(files, setOf("c"), now, ATTACHMENT_MAX_AGE_MS))
    }

    @Test
    fun rotatedFitScale_onlyForQuarterTurns() {
        assertEquals(1f, rotatedFitScale(400, 200, 0f, 400f, 400f), 0.001f)
        assertEquals(1f, rotatedFitScale(400, 200, 180f, 400f, 400f), 0.001f)
        // 400x200 fitted into 400x400 -> 400x200; rotated it is 200x400 → fits with scale 1
        assertEquals(1f, rotatedFitScale(400, 200, 90f, 400f, 400f), 0.001f)
        // fitted 400x200 into 400x200 box; rotated needs min(400/200, 200/400) = 0.5
        assertEquals(0.5f, rotatedFitScale(400, 200, 270f, 400f, 200f), 0.001f)
        assertEquals(1f, rotatedFitScale(0, 0, 90f, 100f, 100f), 0.001f)
    }

    // ---- P2-B1 QR login ----
    @Test
    fun loginToken_base64UrlDecoding() {
        val token = byteArrayOf(0xFB.toByte(), 0xFF.toByte(), 0x01, 0x7E)
        assertArrayEquals(token, parseLoginTokenFromQr("tg://login?token=-_8Bfg"))
        assertArrayEquals(token, parseLoginTokenFromQr("  TG://login?foo=1&token=-_8Bfg==  "))
        assertNull(parseLoginTokenFromQr("https://example.com/login?token=-_8Bfg"))
        assertNull(parseLoginTokenFromQr("tg://login?nothing=1"))
        assertArrayEquals(byteArrayOf(1, 2, 3), decodeBase64Url("AQID"))
    }

    // ---- P2-B2 audio ----
    @Test
    fun playbackSpeeds_cycleAndFormat() {
        assertEquals(1.5f, nextPlaybackSpeed(1f), 0.001f)
        assertEquals(2f, nextPlaybackSpeed(1.5f), 0.001f)
        assertEquals(1f, nextPlaybackSpeed(2f), 0.001f)
        assertEquals(1f, nextPlaybackSpeed(3.3f), 0.001f)
        assertEquals("1x", formatPlaybackSpeed(1f))
        assertEquals("1.5x", formatPlaybackSpeed(1.5f))
    }

    @Test
    fun recordGesture_lockUpCancelLeft() {
        assertEquals(RecordGesture.Lock, classifyRecordGesture(-10f, -120f, 100f, 150f))
        assertEquals(RecordGesture.Cancel, classifyRecordGesture(-200f, -20f, 100f, 150f))
        assertEquals(RecordGesture.None, classifyRecordGesture(-50f, -50f, 100f, 150f))
    }

    // ---- P2-B3 video / viewer ----
    @Test
    fun bufferingPlaybackCanStillBePaused() {
        assertTrue(canPauseVideo(true, Player.STATE_BUFFERING))
        assertTrue(canPauseVideo(true, Player.STATE_READY))
        assertFalse(canPauseVideo(false, Player.STATE_BUFFERING))
        assertFalse(canPauseVideo(false, Player.STATE_READY))
        assertFalse(canPauseVideo(true, Player.STATE_ENDED))
        assertFalse(canPauseVideo(true, Player.STATE_IDLE))
    }

    @Test
    fun videoTime_formatsHours() {
        assertEquals("0:00", formatVideoTime(-5))
        assertEquals("1:05", formatVideoTime(65_000))
        assertEquals("1:01:01", formatVideoTime(3_661_000))
    }

    @Test
    fun viewerItems_pagesThroughAllVisualMedia() {
        fun msg(id: Int, kind: MediaKind?, date: Int = id) =
            CachedMessage(id, "", date, false, true, media = kind?.let { CachedMedia(it, it.label) })
        val list = listOf(msg(3, MediaKind.Photo), msg(1, MediaKind.Video), msg(2, MediaKind.Document), msg(4, null), msg(5, MediaKind.Gif))
        assertEquals(listOf(1, 3, 5), viewerItems(list, 3).map { it.id })
        assertEquals(listOf(2), viewerItems(list, 2).map { it.id })
        assertTrue(viewerItems(list, 99).isEmpty())
    }

    @Test
    fun albumPlace_countsOnlyTheAlbum() {
        fun msg(id: Int, album: Long) = CachedMessage(
            id, "", id, false, true, source = TLRPC.TL_message().apply { this.id = id; grouped_id = album }, media = CachedMedia(MediaKind.Photo, "图")
        )
        val items = listOf(msg(1, 0), msg(2, 7), msg(3, 7), msg(4, 7), msg(5, 8), msg(6, 0))
        assertEquals(listOf(null, "1 / 3", "2 / 3", "3 / 3", null, null), items.map { albumPlace(items, it) })
        assertNull(albumPlace(items, null))
    }

    // ---- P1-10 / QR polling ----
    @Test
    fun qrPollDelay_backsOffOnErrors() {
        val ok = computeQrPollDelayMs(expiresUnix = 1_000, nowUnix = 970, consecutiveErrors = 0, floodWaitSec = 0)
        val err = computeQrPollDelayMs(expiresUnix = 1_000, nowUnix = 970, consecutiveErrors = 3, floodWaitSec = 0)
        assertTrue(ok > 0)
        assertTrue(err >= ok)
        assertTrue(computeQrPollDelayMs(1_000, 970, 0, 20) >= 20_000L)
    }

    // ---- P2-B4 group admin ----
    @Test
    fun publicUsername_rules() {
        assertNull(validatePublicUsername(""))
        assertNull(validatePublicUsername("@good_name"))
        assertTrue(validatePublicUsername("abc") != null)
        assertTrue(validatePublicUsername("1abcde") != null)
        assertTrue(validatePublicUsername("abc__de") != null)
        assertTrue(validatePublicUsername("abcde_") != null)
        assertTrue(validatePublicUsername("名字abcde") != null)
    }

    @Test
    fun pollDraft_validation() {
        assertNull(validatePollDraft(PollDraftInput("Q?", listOf("a", "b", " "))))
        assertTrue(validatePollDraft(PollDraftInput(" ", listOf("a", "b"))) != null)
        assertTrue(validatePollDraft(PollDraftInput("Q", listOf("a"))) != null)
        assertTrue(validatePollDraft(PollDraftInput("Q", listOf("a", "a"))) != null)
        assertTrue(validatePollDraft(PollDraftInput("Q", listOf("a", "b"), quiz = true)) != null)
        assertNull(validatePollDraft(PollDraftInput("Q", listOf("a", "b"), quiz = true, correctIndex = 1)))
        assertTrue(validatePollDraft(PollDraftInput("Q", listOf("a", "b"), quiz = true, multipleChoice = true, correctIndex = 0)) != null)
    }

    @Test
    fun memberPages_mergeWithoutDuplicates() {
        val a = ManagedMember(1, "A"); val b = ManagedMember(2, "B"); val c = ManagedMember(3, "C")
        assertEquals(listOf(a, b), mergeMemberPage(listOf(c), listOf(a, b), 0))
        assertEquals(listOf(a, b, c), mergeMemberPage(listOf(a, b), listOf(b, c), 2))
        assertEquals("关闭", formatSlowmodeChoice(0))
        assertEquals("5分钟", formatSlowmodeChoice(300))
        assertEquals("1 周", formatHistoryTtlChoice(604_800))
    }

    // ---- P2-B5 chat interactions ----
    @Test
    fun cloudCursor_clamps() {
        assertEquals(1, stepCloudCursor(0, 3, older = true))
        assertEquals(2, stepCloudCursor(2, 3, older = true))
        assertEquals(0, stepCloudCursor(0, 3, older = false))
        assertEquals(0, stepCloudCursor(5, 0, older = true))
    }

    @Test
    fun quoteRange_trimsAndClamps() {
        val text = "hello  big world"
        assertEquals(7 until 10, normalizeQuoteRange(text, 6, 10))
        assertEquals(7 until 10, normalizeQuoteRange(text, 10, 6))
        assertNull(normalizeQuoteRange(text, 5, 7))
        assertNull(normalizeQuoteRange(text, 3, 3))
        assertEquals(0 until text.length, normalizeQuoteRange(text, -4, 99))
        val draft = LocalChatDraft(replyId = 9, quoteReplyId = 9, quoteStart = 7, quoteEnd = 10)
        assertEquals("big", draftQuoteText(draft, text))
        assertNull(draftQuoteText(draft.copy(replyId = 8), text))
        assertNull(draftQuoteText(draft.copy(quoteEnd = 99), text))
    }

    @Test
    fun scheduleEpoch_fromLocalPickers() {
        val tz = TimeZone.getTimeZone("UTC")
        assertEquals(1_767_225_600, scheduleEpochFromLocal(2026, Calendar.JANUARY, 1, 0, 0, tz))
        assertEquals(1_767_225_600 + 3600 + 120, scheduleEpochFromLocal(2026, Calendar.JANUARY, 1, 1, 2, tz))
    }

    @Test
    fun reactionSelection_respectsLimitAndRoundTrips() {
        val a = ReactionOption("👍"); val b = ReactionOption("❤️"); val c = ReactionOption(documentId = 42L)
        assertEquals(listOf(a), toggleReactionSelection(emptyList(), a, 1))
        assertEquals(listOf(b), toggleReactionSelection(listOf(a), b, 1))
        assertEquals(listOf(a, b), toggleReactionSelection(listOf(a), b, 3))
        assertEquals(listOf(b), toggleReactionSelection(listOf(a, b), a, 3))
        assertEquals(c, ReactionOption.fromTl(c.toTl()))
        assertEquals(a, ReactionOption.fromTl(a.toTl()))
        assertTrue(c.toTl() is TLRPC.TL_reactionCustomEmoji)
        assertNull(ReactionOption.fromTl(TLRPC.TL_reactionEmpty()))
    }

    @Test
    fun stickerSet_fromMessageAttribute() {
        val set = TLRPC.TL_inputStickerSetShortName().apply { short_name = "pack" }
        val msg = TLRPC.TL_message().apply {
            media = TLRPC.TL_messageMediaDocument().apply {
                document = TLRPC.TL_document().apply { attributes.add(TLRPC.TL_documentAttributeSticker().apply { stickerset = set }) }
            }
        }
        assertEquals(set, stickerSetOfMessage(msg))
        assertNull(stickerSetOfMessage(TLRPC.TL_message()))
    }

    // ---- P2-B6 secret chats ----
    @Test
    fun secretChat_helpers() {
        val enc = DialogObject.makeEncryptedDialogId(7)
        assertTrue(isSecretDialog(enc))
        assertTrue(isSupportedDialogId(enc))
        assertTrue(isSupportedDialogId(5L))
        assertTrue(isSupportedDialogId(-5L))
        assertFalse(isSecretDialog(5L))
        assertEquals(SecretChatState.Ready, secretChatState(TLRPC.TL_encryptedChat()))
        assertEquals(SecretChatState.Discarded, secretChatState(TLRPC.TL_encryptedChatDiscarded()))
        assertEquals(SecretChatState.Waiting, secretChatState(TLRPC.TL_encryptedChatWaiting()))
        assertEquals(SecretChatState.Missing, secretChatState(null))
        assertNull(secretChatRestriction(SecretChatState.Ready))
        assertTrue(secretChatRestriction(SecretChatState.Waiting) != null)
        assertEquals("关闭", formatSecretTtl(0))
        assertEquals("5 秒", formatSecretTtl(5))
        assertEquals("1 小时", formatSecretTtl(3600))
        assertEquals("1 周", formatSecretTtl(604_800))
    }

    @Test
    fun secretFingerprint_groupsHex() {
        assertEquals("", formatSecretKeyFingerprint(null))
        val bytes = ByteArray(20) { it.toByte() }
        val out = formatSecretKeyFingerprint(bytes)
        val lines = out.split("\n")
        assertEquals(2, lines.size)
        assertEquals("00010203 04050607 08090A0B 0C0D0E0F", lines[0])
        assertEquals("10111213", lines[1])
    }

    // ---- P2-B7 contacts / 2FA / storage / appearance / list / call ----
    @Test
    fun contactName_split() {
        assertEquals("A" to "B", splitContactName(" A ", "B"))
        assertEquals("B" to "", splitContactName("", "B"))
        assertNull(splitContactName(" ", ""))
    }

    @Test
    fun passwordRecovery_errors() {
        assertTrue(describePasswordRecoveryError("PASSWORD_RECOVERY_NA").contains("恢复邮箱"))
        assertTrue(describePasswordRecoveryError("CODE_INVALID").contains("验证码"))
        assertTrue(describePasswordRecoveryError("FLOOD_WAIT_30").contains("30"))
    }

    @Test
    fun storageAndAppearance_helpers() {
        assertEquals("不限", formatCacheLimit(Int.MAX_VALUE))
        assertEquals("16 GB", formatCacheLimit(16))
        assertEquals(1.0f, sanitizeFontScale(Float.NaN), 0f)
        assertEquals(1.0f, sanitizeFontScale(3f), 0f)
        assertEquals(1.2f, sanitizeFontScale(1.2f), 0f)
    }

    @Test
    fun dialogSubtitle_priorityAndTicks() {
        val base = DialogRow(1, "n", 0, false, preview = "hi", senderPrefix = "Ann")
        assertEquals(DialogSubtitle("hi", false, "Ann："), buildDialogSubtitle(base))
        assertEquals("草稿：", buildDialogSubtitle(base.copy(draft = "wip")).prefix)
        assertTrue(buildDialogSubtitle(base.copy(draft = "wip", typing = "正在输入…")).highlight)
        assertEquals(DialogOutState.None, resolveDialogOutState(false, 5, 0, 0))
        assertEquals(DialogOutState.Read, resolveDialogOutState(true, 5, 0, 5))
        assertEquals(DialogOutState.Sent, resolveDialogOutState(true, 6, 0, 5))
        assertEquals(DialogOutState.Sending, resolveDialogOutState(true, -3, 1, 5))
        assertEquals(DialogOutState.Failed, resolveDialogOutState(true, -3, 2, 5))
    }

    @Test
    fun callIndicators() {
        assertEquals("▂▄▆·", formatSignalBars(3))
        assertEquals("····", formatSignalBars(-1))
        assertEquals("▂▄▆█", formatSignalBars(9))
        assertTrue(computeCallEmojiKey(null, byteArrayOf(1)).isEmpty())
    }

    // ---- P2-B8 i18n fallbacks ----
    @Test
    fun strings_fallBackToChineseOffline() {
        assertEquals("取消", Ex.cancel)
        assertEquals("消息", HomeTab.Chats.label)
        assertEquals("fallback", exs(0, "fallback"))
    }

    @Test
    fun uatFolderChipSaysTheNumberIsUnreadChats() {
        assertEquals("全部 · 95 未读", folderChipLabel(DialogFolder(0, "全部", 95)))
        assertEquals("归档", folderChipLabel(DialogFolder(ARCHIVE_FOLDER_ID, "归档", 0, isArchive = true)))
        assertEquals("🔒 工作 · 2 未读", folderChipLabel(DialogFolder(7, "工作", 2, locked = true)))
    }

    @Test
    fun uatQrLoginExplainsAHangingConnection() {
        assertTrue(QR_SLOW_CONNECTION_HINT_MS in 10_000L..30_000L)
        assertTrue(QR_SLOW_CONNECTION_HINT.contains("配置代理"))
    }

    @Test
    fun mediaKind_labelsAreUniqueAndRoundTrip() {
        // Labels are persisted (draft JSON, "expressive_media_kind" params): each must map back to one kind.
        assertEquals(MediaKind.entries.size, MediaKind.entries.map { it.label }.toSet().size)
        MediaKind.entries.forEach { assertEquals(it, MediaKind.fromLabel(it.label)) }
        assertEquals("图片", MediaKind.Photo.label)
        assertEquals("[语音]", "[${MediaKind.Voice}]")
        assertNull(MediaKind.fromLabel("未知"))
        assertNull(MediaKind.fromLabel(null))
    }
}
