package org.telegram.ui.expressive

import org.junit.Assert.*
import org.junit.Test
import org.telegram.messenger.AdFilterMatcher.*
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_keyboard

class AdFilterMatcherTest {
    private fun message(text: String, mid: Int = 11): TLRPC.Message = TLRPC.TL_message().apply {
        message = text
        id = mid
        dialog_id = -10L
    }

    private fun TLRPC.Message.entity(token: String, entity: TLRPC.MessageEntity) {
        entity.offset = message.indexOf(token)
        entity.length = token.length
        entities.add(entity)
    }

    @Test fun extractsEntitiesByUtf16OffsetAndPrioritizesAdTags() {
        val row = message("🚀 #普通 #推广 #AD @Sponsor https://www.shop.example/deal 点此")
        for (tag in listOf("#普通", "#推广", "#AD")) row.entity(tag, TLRPC.TL_messageEntityHashtag())
        row.entity("@Sponsor", TLRPC.TL_messageEntityMention())
        row.entity("https://www.shop.example/deal", TLRPC.TL_messageEntityUrl())
        row.entity("点此", TLRPC.TL_messageEntityTextUrl().apply { url = "https://t.me/Promo_Bot?start=42" })
        val candidates = extractCandidates(-10L, listOf(row))
        assertEquals(listOf("推广", "ad", "普通"), candidates.take(3).map { it.pattern })
        assertEquals(listOf("shop.example", "t.me/promo_bot"), candidates.filter { it.kind == KIND_LINK_TARGET }.map { it.pattern })
        assertEquals("sponsor", candidates.single { it.kind == KIND_MENTION }.pattern)
    }

    @Test fun extractsWebPageAndBothInlineUrlButtonTypes() {
        val row = message("")
        row.media = TLRPC.TL_messageMediaWebPage().apply { webpage = TLRPC.TL_webPage().apply { url = "https://web.example/a" } }
        val buttons = TL_keyboard.TL_keyboardInlineButtonRow()
        buttons.buttons.add(TL_keyboard.TL_keyboardInlineButton().apply {
            type = TL_keyboard.TL_inlineButtonTypeUrl().apply { url = "https://github.com/Org/Repo" }
        })
        buttons.buttons.add(TL_keyboard.TL_keyboardInlineButton().apply {
            type = TL_keyboard.TL_inlineButtonTypeUrlAuth().apply { url = "https://auth.example/redirect" }
        })
        row.reply_markup = TLRPC.TL_replyInlineMarkup().apply { rows.add(buttons) }
        assertEquals(listOf("web.example", "github.com/org", "auth.example"), extractFeatures(-10, listOf(row)).linkTargets)
    }

    @Test fun publicHostsRequirePathAndDoNotCrossAccounts() {
        for (host in listOf("t.me", "telegram.me", "telegram.dog", "github.com", "youtube.com", "youtu.be", "x.com", "twitter.com",
            "b23.tv", "bilibili.com", "mp.weixin.qq.com", "weibo.com", "reddit.com", "instagram.com", "facebook.com", "tiktok.com", "bit.ly", "tinyurl.com", "goo.gl")) {
            assertEquals(host, "", normalizeLinkTarget("https://www.$host/"))
            assertEquals("$host/promo", normalizeLinkTarget("https://$host/promo/123"))
        }
        assertEquals("t.me/s/promo", normalizeLinkTarget("t.me/s/Promo/123"))
        assertEquals("t.me/joinchat/abc", normalizeLinkTarget("t.me/joinchat/ABC"))
        assertEquals("t.me/+abc", normalizeLinkTarget("t.me/+ABC"))
        assertEquals("", normalizeLinkTarget("t.me/s"))
        assertEquals("t.me/c/123456", normalizeLinkTarget("https://t.me/c/123456/789"))
        assertEquals("", normalizeLinkTarget("t.me/c"))
        assertEquals("t.me/addlist/abc", normalizeLinkTarget("t.me/addlist/ABC"))
        assertEquals("t.me/boost/mychan", normalizeLinkTarget("t.me/boost/MyChan"))
        val github = Rule(0, KIND_LINK_TARGET, "github.com/org/repo", "repo")
        assertTrue(match(-10, listOf(message("https://github.com/Org/other")), listOf(github)).matched)
        assertFalse(match(-10, listOf(message("https://github.com/other/repo")), listOf(github)).matched)
    }

    @Test fun excludesChannelSignatureAndActiveAliasesEvenForRawPreviews() {
        val channel = TLRPC.TL_channel().apply {
            username = "MyNews"
            usernames.add(TLRPC.TL_username().apply { username = "second"; active = true })
            usernames.add(TLRPC.TL_username().apply { username = "inactive"; active = false })
        }
        val row = message("@MYNEWS @Second @inactive @promo")
        assertEquals(listOf("inactive", "promo"), extractFeatures(-10, listOf(row), channel).mentions)
        row.entity("@MYNEWS", TLRPC.TL_messageEntityMention())
        assertTrue(extractFeatures(-10, listOf(row), channel).mentions.isEmpty())
    }

    @Test fun senderIsOnlyOfferedForIncomingGroupPosts() {
        val row = message("").apply {
            from_id = TLRPC.TL_peerUser().apply { user_id = 42 }
            fwd_from = TLRPC.TL_messageFwdHeader().apply { from_id = TLRPC.TL_peerChannel().apply { channel_id = 20 } }
            via_bot_id = 99
        }
        val channel = TLRPC.TL_channel().apply { broadcast = true }
        val group = TLRPC.TL_channel().apply { megagroup = true }
        val candidates = extractCandidates(-10, listOf(row), group).associate { it.kind to it.pattern }
        assertEquals("42", candidates[KIND_SENDER])
        assertEquals("-20", candidates[KIND_FORWARD_FROM])
        assertEquals("99", candidates[KIND_VIA_BOT])
        assertTrue(extractFeatures(-10, listOf(row), channel).senders.isEmpty())
        assertTrue(extractFeatures(42, listOf(row)).senders.isEmpty())
        row.out = true
        assertTrue(extractFeatures(-10, listOf(row), group).senders.isEmpty())
        row.out = false
        row.from_id = TLRPC.TL_peerChat().apply { chat_id = 10 }
        assertTrue(extractFeatures(-10, listOf(row), group).senders.isEmpty())
    }

    @Test fun scopedAndDisabledRulesRespectDialogAndCaptionCoversEntireAlbum() {
        val rows = listOf(message("#广告 限时返利", 1), message("", 2), message("", 3)).onEach { it.grouped_id = 123L }
        val rule = Rule(77L, -10L, KIND_HASHTAG, "广告", "#广告", 0, true, 0, 0)
        assertEquals(77L, match(-10, rows.reversed(), listOf(rule)).ruleId)
        assertFalse(match(-11, rows, listOf(rule)).matched)
        assertTrue(match(-11, rows, listOf(rule.withScope(0))).matched)
        assertFalse(match(-10, rows, listOf(rule.withEnabled(false))).matched)
        assertFalse(match(-10, rows.drop(1), listOf(rule)).matched)
    }

    @Test fun fcmTextWithoutEntitiesHandlesHashtagsMentionsLinksAndKeywords() {
        val rows = listOf(message("#Ads @PromoX t.me/promo_bot https://www.DEAL.example/p/7 HOT offer"))
        val features = extractFeatures(-10, rows)
        assertEquals(listOf("ads"), features.hashtags)
        assertEquals(listOf("promox"), features.mentions)
        assertEquals(listOf("t.me/promo_bot", "deal.example"), features.linkTargets)
        for ((kind, pattern) in listOf(KIND_HASHTAG to "#Ads", KIND_MENTION to "@promox", KIND_LINK_TARGET to "t.me/promo_bot", KIND_KEYWORD to " HOT OFFER ")) {
            assertTrue(pattern, match(-10, rows, listOf(Rule(0, kind, pattern, pattern))).matched)
        }
        assertFalse(match(-10, rows, listOf(Rule(0, KIND_KEYWORD, " a ", "a"))).matched)
        assertFalse(match(-10, rows, listOf(Rule(0, KIND_LINK_TARGET, "t.me", "t.me"))).matched)
    }

    @Test fun normalizesChangingDatesPricesLinksAndZeroWidthText() {
        val a = message("ＳＡＬＥ\u200b  今日特惠 快来领取折扣券 2026-02-15 10:30 200 https://a.example/")
        val b = message("sale 今日特惠\n快来领取折扣券 2026/03/01 14:25 300 t.me/promo")
        val features = extractFeatures(-10, listOf(a))
        assertEquals("sale 今日特惠 快来领取折扣券", features.normalizedText)
        val candidate = extractCandidates(-10, listOf(a)).single { it.kind == KIND_TEXT_SIMILAR }
        assertEquals(64, candidate.pattern.length)
        assertNotEquals(0L, candidate.simhash)
        assertEquals(features.normalizedHash, extractFeatures(-10, listOf(b)).normalizedHash)
        assertTrue(match(-10, listOf(b), listOf(Rule(0, KIND_TEXT_SIMILAR, candidate.pattern, "文案"))).matched)
        assertTrue(extractCandidates(-10, listOf(message("短文"))).none { it.kind == KIND_TEXT_SIMILAR })
    }

    @Test fun similarCopySurvivesASmallEditAndAlbumOrderDoesNotChangeItsFingerprint() {
        val repeated = "每周三下午有优惠活动，领取优惠券后到店里兑换指定商品，数量有限，先到先得。".repeat(6)
        val original = listOf(message(repeated, 1), message("请出示本消息", 2))
        val first = extractFeatures(-10, original)
        val changed = listOf(message(repeated + "！", 1), message("请出示本消息", 2))
        val second = extractFeatures(-10, changed)
        assertEquals(first.normalizedHash, extractFeatures(-10, original.reversed()).normalizedHash)
        assertNotEquals(first.normalizedHash, second.normalizedHash)
        val rule = Rule(0, KIND_TEXT_SIMILAR, first.normalizedHash, "文案", first.simhash)
        assertTrue(match(-10, changed, listOf(rule)).matched)
    }

    @Test fun nearDuplicateThresholdAcceptsFourBitsButNotFive() {
        val rows = listOf(message("Join our limited promotion and pick up your special discount today"))
        val features = extractFeatures(-10, rows)
        fun matches(bits: Long) = match(-10, rows, listOf(Rule(0, KIND_TEXT_SIMILAR, "different hash", "文案", features.simhash xor bits))).matched
        assertTrue(matches(15))
        assertFalse(matches(31))
        val rule = Rule(0, KIND_TEXT_SIMILAR, features.normalizedHash, "文案", features.simhash)
        assertFalse(match(-10, listOf(message("今天上午十点半开会，记得把工作文档带来。")), listOf(rule)).matched)
        assertFalse(match(-10, listOf(message("Join")), listOf(rule)).matched)
    }
}
