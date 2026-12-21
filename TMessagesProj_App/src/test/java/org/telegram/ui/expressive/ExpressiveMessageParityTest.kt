package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.FileLoader
import org.telegram.messenger.MessageObject
import org.telegram.tgnet.TLRPC

class ExpressiveMessageParityTest {
    @Test
    fun draftSyncOnlyReplacesUnchangedCloudContentAfterAnEdit() {
        var native = NativeDraft("A", token = "one")
        val written = mutableListOf<String>()
        val business = ChatBusiness({ native }, { null }, { _, _, _ -> error("unexpected send") }, {},
            syncNativeDraft = { text, _ -> written.add(text) })
        val a = LocalChatDraft("A")
        val b = a.copy(text = "B")
        business.syncEditedDraft(LocalChatDraft())
        business.draftChanged(LocalChatDraft(), b)
        business.syncEditedDraft(b)
        business.draftChanged(a, b)
        native = native.copy(token = "two")
        business.syncEditedDraft(b)
        business.draftChanged(a, a.copy(anchor = 88))
        business.syncEditedDraft(b)
        assertTrue(written.isEmpty())
        business.draftChanged(a, b)
        business.draftChanged(b, b.copy(text = "BC"))
        business.syncEditedDraft(b.copy(text = "BC"))
        business.syncEditedDraft(b.copy(text = "BC"))
        assertEquals(listOf("BC"), written)
        native = native.copy(simple = false)
        business.draftChanged(a, b)
        business.syncEditedDraft(b)
        assertEquals(1, written.size)
    }

    @Test
    fun outgoingStatusRequiresARecognizedStateAndTheRightIdSpace() {
        fun status(state: Int, id: Int, unread: Boolean = false, secret: Boolean = false) =
            CachedMessage(id, "", 1, true, true, sendState = state, unread = unread).outgoingStatus(secret)
        assertEquals(OutgoingStatus.Read, status(0, 1))
        assertEquals(OutgoingStatus.Sent, status(0, 1, unread = true))
        assertEquals(OutgoingStatus.Read, status(0, -1, secret = true))
        assertEquals(OutgoingStatus.Sent, status(0, -1, unread = true, secret = true))
        assertEquals(OutgoingStatus.Pending, status(0, -1))
        assertEquals(OutgoingStatus.Pending, status(0, 1, secret = true))
        assertEquals(OutgoingStatus.Pending, status(0, 0))
        assertEquals(OutgoingStatus.Pending, status(99, 9))
        assertEquals(OutgoingStatus.Editing, status(3, 9))
        assertEquals(OutgoingStatus.Sending, status(1, -1))
        assertEquals(OutgoingStatus.Failed, status(2, -1))
    }

    @Test
    fun albumStatusIncludesFailuresAndUnresolvedMembersRegardlessOfCaption() {
        val lead = CachedMessage(12, "caption", 1, true, true)
        val failed = lead.copy(id = -22, sendState = 2)
        val sending = lead.copy(id = -23, sendState = 1)
        val pending = lead.copy(id = -24, sendState = 99)
        fun label(vararg rows: CachedMessage) = outgoingLabel(rows.toList(), false, false)
        assertEquals("2 项失败", label(lead, failed, failed.copy(id = -25)))
        assertEquals("1 项失败 · 1 项待核对 · 1 项发送中", label(sending, pending, lead, failed))
        assertEquals("已发送 ✓", label(lead, lead.copy(id = 13, unread = true)))
        assertEquals("已读 ✓✓", label(lead, lead.copy(id = 13)))
        assertEquals("等待网络", outgoingLabel(listOf(sending), false, true))
        assertEquals("1 项等待网络", outgoingLabel(listOf(lead, sending), false, true))
        assertEquals("等待上传进度", transferLabel(true, null))
        assertEquals("上传中 60%", transferLabel(true, .6f))
        assertEquals("等待上传进度", transferLabel(true, 0f))
        assertEquals("等待上传确认", transferLabel(true, 1f))
    }

    @Test
    fun cachedAlbumRequiresDistinctSuccessfulRowsFromThisSubmission() {
        val photo = DraftAttachment("a", "a.jpg", "image/jpeg", MediaKind.Photo, 1)
        val pending = LocalChatDraft(submission = "batch", attachments = listOf(photo, photo.copy(path = "b")))
        fun item(id: Int, token: String = "batch") = CachedMessage(id, "", 1, true, true, sendState = 1,
            source = TLRPC.TL_message().apply { params = hashMapOf("expressive_submission" to token) })
        val first = item(-10)
        val other = item(-11)
        assertFalse(pending.hasCachedHandoff(listOf(first, first, item(0), item(-12, "other"),
            other.copy(sendState = 2), other.copy(mine = false))))
        assertTrue(pending.hasCachedHandoff(listOf(first, other)))
        assertFalse(pending.copy(submission = "").hasCachedHandoff(listOf(item(-1, ""), item(-2, ""))))
    }

    @Test
    fun albumDoesNotCountIdRemappingOrInvalidPositionsAsNewItems() {
        val image = DraftAttachment("first", "1.jpg", "image/jpeg", MediaKind.Photo, 1)
        val draft = LocalChatDraft(submission = "batch", attachments = listOf(image, image.copy(path = "second")))
        fun item(id: Int, index: String?, random: Long) = CachedMessage(id, "", 1, true, true, sendState = 1,
            source = TLRPC.TL_message().apply {
                random_id = random
                params = hashMapOf("expressive_submission" to "batch")
                if (index != null) params["expressive_album_index"] = index
            })
        val first = item(-51, "0", 701)
        val second = item(-52, "1", 702)
        assertFalse(draft.hasCachedHandoff(listOf(first, item(61, "0", 0))))
        assertFalse(draft.hasCachedHandoff(listOf(first, item(-52, "0", 703), item(-53, "9", 704), item(-54, "bad", 705))))
        assertFalse(draft.hasCachedHandoff(listOf(first, second.copy(id = -51))))
        assertFalse(draft.hasCachedHandoff(listOf(first, second.copy(sendState = 3))))
        assertFalse(draft.hasCachedHandoff(listOf(item(-51, null, 701), item(61, null, 701))))
        assertTrue(draft.hasCachedHandoff(listOf(first, second)))
    }

    @Test
    fun mediaHandoffConsumesOnlyItsOriginalSimpleCaption() {
        var native = NativeDraft("caption", token = "first")
        var clears = 0
        val business = ChatBusiness({ native }, { null }, { _, _, _ -> }, {}, clearNativeDraft = { clears++ })
        val image = DraftAttachment("a", "a.jpg", "image/jpeg", MediaKind.Photo, 1)
        val pending = LocalChatDraft(native.text, submission = "album", attachment = image)
        business.expectHandoff(pending, native)
        business.consumeCaption("other")
        native = native.copy(token = "edited")
        business.consumeCaption("album")
        business.expectHandoff(pending, native.copy(simple = false))
        business.consumeCaption("album")
        assertEquals(0, clears)
        business.expectHandoff(pending, native)
        business.consumeCaption("album")
        business.consumeCaption("album")
        assertEquals(1, clears)
    }

    private fun sameFailedSubmission(original: CachedMessage, fresh: CachedMessage) =
        sameOutgoingSubmission(original, fresh, MessageObject.MESSAGE_SEND_STATE_SEND_ERROR)

    @Test
    fun retryRequiresTheSameFailedOutgoingSubmissionAndRandomId() {
        fun row(random: Long, token: String) = CachedMessage(-7, "same", 12, true, true, sendState = 2,
            source = TLRPC.TL_message().apply {
                id = -7; dialog_id = -77; message = "same"; random_id = random; params = hashMapOf("expressive_submission" to token)
            })
        val original = row(9, "a")
        assertTrue(sameFailedSubmission(original, row(9, "a")))
        assertFalse(sameFailedSubmission(original, row(10, "a")))
        assertFalse(sameFailedSubmission(original, row(9, "b")))
        assertFalse(sameFailedSubmission(original, original.copy(sendState = 1)))
        assertFalse(sameFailedSubmission(original, original.copy(mine = false)))
        assertFalse(sameFailedSubmission(row(0, "a"), row(0, "a")))
    }
    @Test
    fun cancellingAnUploadRequiresTheOriginalInFlightItem() {
        fun item(random: Long) = CachedMessage(-31, "", 1, true, true, sendState = 1,
            source = TLRPC.TL_message().apply {
                id = -31; dialog_id = -77; random_id = random; params = hashMapOf("expressive_submission" to "album")
            })
        val original = item(11)
        assertTrue(sameOutgoingSubmission(original, item(11), MessageObject.MESSAGE_SEND_STATE_SENDING))
        assertFalse(sameOutgoingSubmission(original, item(12), MessageObject.MESSAGE_SEND_STATE_SENDING))
        assertFalse(sameOutgoingSubmission(original, item(11).copy(sendState = 2), MessageObject.MESSAGE_SEND_STATE_SENDING))
        assertFalse(sameOutgoingSubmission(original, item(11).apply { source!!.params.clear() }, MessageObject.MESSAGE_SEND_STATE_SENDING))
    }

    @Test
    fun retryRejectsAChangedAlbumMemberEvenWhenCaptionAndRandomIdMatch() {
        fun item() = CachedMessage(-7, "caption", 12, true, true, sendState = 2,
            source = TLRPC.TL_message().apply {
                id = -7; dialog_id = -77; grouped_id = 45; random_id = 9; message = "caption"; attachPath = "a.jpg"
                params = hashMapOf("expressive_submission" to "batch", "expressive_album_index" to "0")
            })
        val original = item()
        assertTrue(sameFailedSubmission(original, item()))
        for (change in listOf<TLRPC.Message.() -> Unit>(
            { id = -8 }, { dialog_id = -88 }, { grouped_id = 46 }, { attachPath = "b.jpg" },
            { params["expressive_album_index"] = "1" }, { message = "changed" }
        )) assertFalse(sameFailedSubmission(original, item().also { it.source!!.change() }))
    }

    @Test
    fun item1_distinguishesAutoDeleteFromSecretMediaAndExpiry() {
        assertEquals("45秒", formatTtlDuration(45))
        assertEquals("5分钟", formatTtlDuration(300))
        assertEquals("1小时", formatTtlDuration(3600))
        assertEquals("7天", formatTtlDuration(7 * 86400))

        val autoDeleteMsg = TLRPC.TL_message().apply {
            id = 1
            date = 1700000000
            ttl_period = 86400
            message = "群组自动删除正常文本"
        }
        val row = cachedMessage(autoDeleteMsg, 1, 1700000000, false, 86400)
        assertEquals("群组自动删除正常文本", row.text)
        assertSame(autoDeleteMsg, row.source)
        assertTrue(row.replyable)
        assertEquals(86400, row.autoDeleteSeconds)
        assertEquals(0, row.secretMediaTtlSeconds)

        val viewOncePhoto = TLRPC.TL_message().apply {
            id = 2
            media = TLRPC.TL_messageMediaPhoto().apply {
                ttl_seconds = Int.MAX_VALUE
                photo = TLRPC.TL_photo().apply { id = 99L }
            }
        }
        val voRow = cachedMessage(viewOncePhoto, 2, 1700000001, false, 0)
        assertSame(viewOncePhoto, voRow.source)
        assertEquals(Int.MAX_VALUE, voRow.secretMediaTtlSeconds)
        assertEquals("阅后即焚图片", voRow.text)
        assertFalse(isExpiredSecretMedia(viewOncePhoto.media))

        val expiredPhoto = TLRPC.TL_messageMediaPhoto().apply {
            ttl_seconds = 10
            photo = TLRPC.TL_photoEmpty()
        }
        assertTrue(isExpiredSecretMedia(expiredPhoto))
        assertEquals("限时图片已过期", describeMediaFallback(expiredPhoto))
    }

    @Test
    fun item2_preservesSpoilerMessagesAndMasksPreviewsSafely() {
        val spoilerMsg = TLRPC.TL_message().apply {
            id = 10
            message = "剧透剧透正常内容"
            entities.add(TLRPC.TL_messageEntitySpoiler().apply { offset = 0; length = 4 })
        }
        val row = cachedMessage(spoilerMsg, 10, 1700000010, false, 0)
        assertSame(spoilerMsg, row.source)
        assertTrue(row.hasTextSpoiler)
        assertTrue(row.replyable)
        assertEquals("剧透剧透正常内容", row.text)
        assertEquals("•••正常内容", formatDialogPreview(spoilerMsg))

        // Out-of-bounds or mid-surrogate offsets must never throw
        val emojiText = "😀隐藏内容"
        val badEntities = listOf(
            TLRPC.TL_messageEntitySpoiler().apply { offset = 1; length = 1 }, // mid-surrogate
            TLRPC.TL_messageEntitySpoiler().apply { offset = 100; length = 5 }, // out-of-bounds
            TLRPC.TL_messageEntitySpoiler().apply { offset = 2; length = 4 } // valid
        )
        assertEquals("😀•••", maskSpoilerText(emojiText, badEntities))

        val spoilerPhoto = TLRPC.TL_message().apply {
            id = 11
            media = TLRPC.TL_messageMediaPhoto().apply {
                spoiler = true
                photo = TLRPC.TL_photo().apply { id = 1L }
            }
        }
        val photoRow = cachedMessage(spoilerPhoto, 11, 1700000011, false, 0)
        assertSame(spoilerPhoto, photoRow.source)
        assertTrue(photoRow.hasMediaSpoiler)
    }

    @Test
    fun item3_describesAllExtendedMediaTypesWithoutLegacyText() {
        val pollMedia = TLRPC.TL_messageMediaPoll().apply {
            poll = TLRPC.TL_poll().apply {
                quiz = true
                question = TLRPC.TL_textWithEntities().apply { text = "今天星期几？" }
            }
        }
        val diceMedia = TLRPC.TL_messageMediaDice().apply { emoticon = "🎲"; value = 6 }
        val storyMedia = TLRPC.TL_messageMediaStory().apply { id = 42 }
        val giveawayMedia = TLRPC.TL_messageMediaGiveaway().apply { quantity = 5 }
        val resultsMedia = TLRPC.TL_messageMediaGiveawayResults().apply { winners_count = 3 }
        val paidMedia = TLRPC.TL_messageMediaPaidMedia().apply { stars_amount = 250 }
        val gameMedia = TLRPC.TL_messageMediaGame().apply { game = TLRPC.TL_game().apply { title = "贪吃蛇" } }
        val invoiceMedia = TLRPC.TL_messageMediaInvoice().apply { title = "会员订阅" }
        val todoMedia = TLRPC.TL_messageMediaToDo().apply {
            todo = TLRPC.TodoList().apply { title = TLRPC.TL_textWithEntities().apply { text = "发布清单" } }
        }
        val webpageMedia = TLRPC.TL_messageMediaWebPage().apply {
            webpage = TLRPC.TL_webPage().apply { site_name = "GitHub" }
        }

        val results = listOf(
            describeMediaFallback(pollMedia) to "测验：今天星期几？",
            describeMediaFallback(diceMedia) to "🎲 掷出 6",
            describeMediaFallback(storyMedia) to "动态故事 #42",
            describeMediaFallback(giveawayMedia) to "抽奖赠品（5 份）",
            describeMediaFallback(resultsMedia) to "抽奖结果（3 位中奖）",
            describeMediaFallback(paidMedia) to "付费内容（250 Stars）",
            describeMediaFallback(gameMedia) to "小游戏：贪吃蛇",
            describeMediaFallback(invoiceMedia) to "账单：会员订阅",
            describeMediaFallback(todoMedia) to "待办清单：发布清单",
            describeMediaFallback(webpageMedia) to "GitHub"
        )
        results.forEach { (actual, expected) ->
            assertEquals(expected, actual)
            assertFalse(actual.contains("原会话"))
        }
        assertEquals("媒体消息", describeMediaFallback(object : TLRPC.MessageMedia() {}))
    }

    @Test
    fun item4_formatsAllServiceActionsWithoutLegacyText() {
        val actions = listOf(
            TLRPC.TL_messageActionBoostApply().apply { boosts = 2 } to "为群组助力了 2 次",
            TLRPC.TL_messageActionGiveawayLaunch() to "发起了抽奖活动",
            TLRPC.TL_messageActionGiveawayResults().apply { winners_count = 10 } to "公布了抽奖结果（10 位中奖）",
            TLRPC.TL_messageActionGiftPremium().apply { months = 3 } to "赠送了 3 个月 Telegram Premium",
            TLRPC.TL_messageActionGiftStars().apply { stars = 100 } to "赠送了 100 Stars",
            TLRPC.TL_messageActionPrizeStars().apply { stars = 50 } to "获得 50 Stars 奖励",
            TLRPC.TL_messageActionStarGift() to "赠送了星币礼物",
            TLRPC.TL_messageActionGiftTon() to "赠送了 TON 礼物",
            TLRPC.TL_messageActionSetChatWallPaper() to "更改了聊天背景",
            TLRPC.TL_messageActionSetChatTheme() to "更改了聊天主题",
            TLRPC.TL_messageActionTTLChange().apply { ttl = 3600 } to "已开启消息自动删除（1小时）",
            TLRPC.TL_messageActionSetMessagesTTL().apply { period = 0 } to "已关闭消息自动删除",
            TLRPC.TL_messageActionGeoProximityReached().apply { distance = 150 } to "附近位置提醒（150 米内）",
            TLRPC.TL_messageActionGameScore().apply { score = 99 } to "小游戏得分：99",
            TLRPC.TL_messageActionPaymentSent().apply { currency = "USD" } to "已完成支付（USD）",
            TLRPC.TL_messageActionLoginUnknownLocation() to "新设备登录提醒",
            object : TLRPC.MessageAction() {} to "系统通知"
        )
        actions.forEach { (action, expected) ->
            val actual = formatServiceActionFallback(action)
            assertEquals(expected, actual)
            assertFalse(actual.contains("原会话"))
        }
    }

    @Test
    fun item5_formatsSpecialReplyHeadersWithoutLegacyText() {
        val scheduledWithQuote = TLRPC.TL_messageReplyHeader().apply {
            reply_to_scheduled = true
            quote_text = "定时引用剧透"
            quote_entities.add(TLRPC.TL_messageEntitySpoiler().apply { offset = 4; length = 2 })
        }
        assertEquals("定时消息：定时引用•••", formatSpecialReplyPreview(scheduledWithQuote, 7, null))

        val scheduledNoQuote = TLRPC.TL_messageReplyHeader().apply { reply_to_scheduled = true }
        assertEquals("定时消息 #8", formatSpecialReplyPreview(scheduledNoQuote, 8, null))

        val ephemeralCached = TLRPC.TL_messageReplyHeader().apply { reply_to_ephemeral = true }
        assertEquals("限时消息：限时原内容", formatSpecialReplyPreview(ephemeralCached, 9, "限时原内容"))
        assertEquals("限时消息 #9", formatSpecialReplyPreview(ephemeralCached, 9, null))
    }

    @Test
    fun item7_slowmodeCooldownRespectsAdminDisabledAndExpiry() {
        assertEquals(0, slowmodeRemainingSeconds(slowmodeEnabled = false, isAdmin = false, nextSendDate = 200, currentTimeSeconds = 100))
        assertEquals(0, slowmodeRemainingSeconds(slowmodeEnabled = true, isAdmin = true, nextSendDate = 200, currentTimeSeconds = 100))
        assertEquals(0, slowmodeRemainingSeconds(slowmodeEnabled = true, isAdmin = false, nextSendDate = 100, currentTimeSeconds = 100))
        assertEquals(0, slowmodeRemainingSeconds(slowmodeEnabled = true, isAdmin = false, nextSendDate = 90, currentTimeSeconds = 100))
        assertNull(formatSlowmodeNotice(0))

        val left = slowmodeRemainingSeconds(slowmodeEnabled = true, isAdmin = false, nextSendDate = 145, currentTimeSeconds = 100)
        assertEquals(45, left)
        assertEquals("慢速模式冷却中，请 45秒 后再发送。", formatSlowmodeNotice(left, "发送"))
        assertEquals("慢速模式冷却中，请 45秒 后再转发。", formatSlowmodeNotice(left, "转发"))
    }

    @Test
    fun item8_draftMergeSupportsStrictAndPlainTextFallback() {
        val richNative = NativeDraft(text = "加粗草稿", replyId = 55, token = "tok", simple = false)
        var threw = false
        try {
            mergeNativeDraft(LocalChatDraft(), richNative)
        } catch (e: IllegalStateException) {
            threw = true
            assertFalse(e.message.orEmpty().contains("原会话"))
        }
        assertTrue(threw)

        val imported = mergeNativeDraft(LocalChatDraft("本地前半段"), richNative, allowPlainTextFallback = true)
        assertEquals("本地前半段\n\n加粗草稿", imported.text)
        assertEquals(55, imported.replyId)
    }

    @Test
    fun item9_10_11_forwardTopicRestrictionStringsAndDynamicAttachmentLimits() {
        val target = ForwardTarget(dialogId = -100123L, name = "技术群 · 问答", kind = PeerKind.Group, topicId = 42L, topicTitle = "问答")
        assertEquals(42L, target.topicId)
        assertEquals("问答", target.topicTitle)

        val blockedNotice = userFullRestriction(TLRPC.TL_userFull().apply { blocked = true }, null, false)
        assertFalse(blockedNotice.orEmpty().contains("原会话"))
        val premiumNotice = userFullRestriction(TLRPC.TL_userFull().apply { contact_require_premium = true }, null, false)
        assertFalse(premiumNotice.orEmpty().contains("原会话"))
        val paidNotice = userFullRestriction(TLRPC.TL_userFull().apply { send_paid_messages_stars = 25 }, null, true)
        assertTrue(paidNotice.orEmpty().contains("25 Stars"))
        assertFalse(paidNotice.orEmpty().contains("原会话"))

        assertEquals(FileLoader.DEFAULT_MAX_FILE_SIZE, maxAttachmentBytes(isPremium = false))
        assertEquals(FileLoader.DEFAULT_MAX_FILE_SIZE_PREMIUM, maxAttachmentBytes(isPremium = true))
    }
}

private fun LocalChatDraft.hasCachedHandoff(messages: List<CachedMessage>) = cachedHandoff(messages).complete
