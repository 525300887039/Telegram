package org.telegram.ui.expressive

import org.junit.Assert.*
import org.junit.Test
import org.telegram.messenger.AdFilterMatcher.*
import org.telegram.messenger.DialogObject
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

    @Test fun aSiteThatManyShareNeedsAPageOfSomebody() {
        val pages = mapOf(
            "https://www.youtube.com/watch?v=AbC123&t=5" to "youtube.com/watch?v=abc123",
            "https://m.youtube.com/watch?app=desktop&v=AbC123" to "youtube.com/watch?v=abc123",
            "https://www.youtube.com/playlist?list=PL12" to "youtube.com/playlist?list=pl12",
            "https://www.youtube.com/shorts/AbC123?feature=share" to "youtube.com/shorts/abc123",
            "https://www.youtube.com/channel/UC12/videos" to "youtube.com/channel/uc12",
            "https://youtube.com/@SomeShop/videos" to "youtube.com/@someshop",
            "https://www.bilibili.com/video/BV1xx411c7mD?p=2" to "bilibili.com/video/bv1xx411c7md",
            "https://space.bilibili.com/12345/dynamic" to "space.bilibili.com/12345",
            "https://mp.weixin.qq.com/s/AbC-1_2" to "mp.weixin.qq.com/s/abc-1_2",
            "https://mp.weixin.qq.com/s?__biz=MzA3==&mid=22&idx=1" to "mp.weixin.qq.com/s?__biz=mza3==",
            "https://m.weibo.cn/u/12345" to "weibo.cn/u/12345",
            "https://www.zhihu.com/question/123/answer/456" to "zhihu.com/question/123",
            "https://www.reddit.com/r/Deals/comments/abc/title/" to "reddit.com/r/deals",
            "https://www.instagram.com/p/AbC123/" to "instagram.com/p/abc123",
            "https://www.instagram.com/reel/AbC123/?igsh=x" to "instagram.com/reel/abc123",
            "https://x.com/SomeShop/status/123" to "x.com/someshop",
            "https://x.com/i/web/status/123" to "x.com/i/web/status/123",
            "https://www.facebook.com/profile.php?id=123" to "facebook.com/profile.php?id=123",
            "https://www.facebook.com/groups/123/posts/456" to "facebook.com/groups/123",
            "https://docs.google.com/forms/d/e/1FAIpQ/viewform" to "docs.google.com/forms/d/e/1faipq",
            "https://play.google.com/store/apps/details?id=com.example.app&hl=zh" to "play.google.com/store/apps/details?id=com.example.app",
            "https://apps.apple.com/cn/app/id123" to "apps.apple.com/cn/app/id123",
            "https://pan.baidu.com/share/init?surl=AbC&pwd=1234" to "pan.baidu.com/share/init?surl=abc",
            "https://github.com/orgs/SomeShop/repositories" to "github.com/orgs/someshop",
            "https://github.com/topic/repo" to "github.com/topic", // A name there, a word elsewhere.
            "https://SomeShop.t.me/12" to "t.me/someshop",
            "https://t.me/proxy?server=1.2.3.4&port=443" to "t.me/proxy?server=1.2.3.4",
            "https://user@www.shop.example:8443/a?b#c" to "shop.example",
            "https://m.shop.example/watch" to "m.shop.example",
            "https://bad_host.example/a|b" to "bad_host.example"
        )
        for ((link, target) in pages) {
            assertEquals(link, target, normalizeLinkTarget(link))
            assertEquals("read again from the rule", target, normalizeLinkTarget(target))
        }
        for (link in listOf("https://www.youtube.com/watch", "https://www.youtube.com/feed/", "https://www.reddit.com/r/", "https://mp.weixin.qq.com/s?mid=22",
            "https://x.com/i/web/status", "https://play.google.com/store/apps", "https://t.me/proxy", "ftp://files.example/a", "tg://resolve?domain=promo", "example", "")) {
            assertEquals(link, "", normalizeLinkTarget(link))
        }
        val video = Rule(0, KIND_LINK_TARGET, "youtube.com/watch?v=ad1", "视频")
        assertTrue(match(-10, listOf(message("https://www.youtube.com/watch?v=Ad1&t=9")), listOf(video)).matched)
        assertFalse(match(-10, listOf(message("https://www.youtube.com/watch?v=other")), listOf(video)).matched)
        assertEquals("a part of another site", emptyList<String>(), extractFeatures(-10, listOf(message("about.me/x not.t.me/x"))).linkTargets)
    }

    @Test fun linksToTheChatItselfAreNeitherOfferedNorMatched() {
        val channel = TLRPC.TL_channel().apply {
            id = 1234
            username = "MyNews"
            usernames.add(TLRPC.TL_username().apply { username = "second"; active = true })
        }
        val row = message("t.me/MyNews t.me/s/second/7 https://mynews.t.me t.me/boost/MyNews https://t.me/c/1234/5 t.me/promo_bot")
        assertEquals(listOf("t.me/promo_bot"), extractCandidates(-1234, listOf(row), channel, emptyList()).filter { it.kind == KIND_LINK_TARGET }.map { it.pattern })
        val rule = Rule(0, KIND_LINK_TARGET, "t.me/mynews", "频道")
        assertFalse(match(-1234, listOf(row), listOf(rule), channel).matched)
        assertTrue("an ad for it somewhere else", match(-10, listOf(row), listOf(rule)).matched)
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
        val candidates = extractCandidates(-10, listOf(row), group, emptyList()).associate { it.kind to it.pattern }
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
        val rule = Rule(77L, -10L, KIND_HASHTAG, "广告", "#广告", true, 0, 0)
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

    private val ads = mapOf(
        "🔥限时特惠🔥 电报会员低价代充，三个月仅需88元，支持支付宝微信，秒到账，全程售后保障，需要的老板私信 @vipcharge001 ，先到先得！" to listOf(
            "🎉限时特惠🎉 电报会员低价代充，六个月仅需168元，支持支付宝微信，秒到账，全程售后保障，需要的老板私信 @tgvip_888 ，先到先得！",
            "🔥限时特惠🔥 电报会员低价代充，三个月仅需88元，支持支付宝微信，秒到账，需要的老板私信 @vipcharge001 ，先到先得！",
            "🔥国庆特惠🔥 电报会员低价代充，三个月仅需88元，支持支付宝微信USDT，秒到账，全程售后保障，需要的朋友私信 @vipcharge001 ，先到先得！",
            "🔥限时特惠🔥 电报会员低价代充，三个月仅需88元，支持支付宝微信，秒到账，全程售后保障，需要的老板私信 @vipcharge001 ，先到先得！老客户续费再减十元，欢迎介绍朋友。"
        ),
        "新用户注册就送88元彩金，首存100送100，每日返水最高1.2%，提款三分钟到账，亚洲最大线上娱乐平台，信誉保证，官网 https://bet.example/r/123 客服 @betkefu" to listOf(
            "新用户注册就送58元彩金，首存200送200，每日返水最高1.5%，提款五分钟到账，亚洲最大线上娱乐平台，信誉保证，官网 https://bet2.example/r/9 客服 @betkefu2",
            "新会员注册就送88元彩金，首存100送100，天天返水最高1.2%，提款秒到账，亚洲最大线上娱乐平台，信誉有保证，官网 https://bet.example/r/123 客服 @betkefu"
        ),
        "Cloud VPS sale: 2 vCPU, 4 GB RAM, 80 GB NVMe from $4.99 per month. Free snapshots, DDoS protection and 24/7 support. Use code SAVE20 at checkout. https://vps.example/deal" to listOf(
            "Black Friday Cloud VPS sale: 4 vCPU, 8 GB RAM, 160 GB NVMe from $9.99 per month. Free snapshots, DDoS protection and 24/7 support. Use code SAVE30 at checkout. https://vps.example/deal2",
            "Cloud VPS sale: 2 vCPU, 4 GB RAM, 80 GB NVMe from $4.99 per month. Free backups, DDoS protection and friendly support. Use code SAVE20 at checkout. https://vps.example/deal"
        )
    )
    private val posts = listOf(
        "苹果发布新一代芯片，性能提升百分之二十，续航更长，预计下月上市。",
        "今日凌晨地震，震源深度十公里，目前没有人员伤亡报告。",
        "壁纸分享 第12期",
        "壁纸分享 第13期 海边日落",
        "早安，今天也要加油",
        "央行宣布下调存款准备金率零点五个百分点，释放长期资金约一万亿元，市场普遍认为将利好股市和楼市。",
        "Google 发布 Gemini 新版本，开放给所有用户使用，支持更长上下文。",
        "周末看什么：三部口碑不错的新剧，悬疑、喜剧、科幻各一部。"
    )

    private fun similarTo(text: String, chat: List<String> = emptyList(), dialog: Long = -10L): Rule? =
        extractCandidates(dialog, listOf(message(text)), null, chat.map { textRuns(it) }).singleOrNull { it.kind == KIND_TEXT_SIMILAR }?.let { Rule(0, it.kind, it.pattern, "文案") }

    private fun Rule.matches(text: String) = match(-10, listOf(message(text)), listOf(this)).matched

    @Test fun numbersLinksNamesSignsAndSpacesDoNotMakeAnotherText() {
        val runs = textRuns("ＳＡＬＥ\u200b  今日特惠 快来领取折扣券 2026-02-15 10:30 200 https://a.example/")
        assertEquals(13, runs.size) // Of fifteen letters.
        assertArrayEquals(runs, textRuns("sale 今日特惠\n快来领取折扣券！！🔥 2026/03/01 14:25 300 t.me/promo @someone"))
        assertEquals(0, textRuns("42 🔥 https://a.example/ @someone").size)
    }

    @Test fun aRewordedAdIsStillTheSameAd() {
        for ((ad, copies) in ads) {
            val rule = similarTo(ad, posts)!!
            for (copy in copies + ad) assertTrue(copy, rule.matches(copy))
            for (other in posts + (ads - ad).keys) assertFalse(other, rule.matches(other))
            assertFalse("a long article around it", rule.matches(ad + (posts + (ads - ad).keys).joinToString("")))
        }
        // Of a short text a part is not enough.
        val short = similarTo("低价代充电报会员，三个月起，秒到账")!!
        assertTrue(short.matches("🔥低价代充电报会员 三个月起 秒到账！"))
        assertFalse(short.matches("有人知道哪里低价代充电报会员吗"))
    }

    @Test fun theSignatureOfAChannelIsNotAboutTheAd() {
        for (signature in listOf(
            "\n\n📢 频道：@dailynews\n💬 讨论：@dailychat\n📮 投稿：@dailybot",
            "\n\n订阅频道获取更多资讯 @dailynews\n加入群聊一起讨论 @dailychat\n投稿爆料商务合作请联系 @dailybot",
            "\n\n免责声明：本频道内容均来自网络，仅供学习交流，版权归原作者所有，如有侵权请联系管理员删除。订阅频道获取更多资讯 @dailynews 加入群聊一起讨论 @dailychat 投稿爆料商务合作请联系 @dailybot"
        )) {
            val chat = posts.map { it + signature }
            assertNull("nothing but the signature", similarTo("早" + signature, chat))
            for ((ad, copies) in ads) {
                // The channel posted it before.
                val rule = similarTo(ad + signature, chat + (copies.last() + signature))!!
                for (copy in copies + ad) {
                    assertTrue(copy, rule.matches(copy + signature))
                    assertTrue(copy, rule.matches(copy))
                }
                for (other in chat) assertFalse(other, rule.matches(other))
            }
        }
    }

    @Test fun aRuleAboutASimilarTextKeepsNothingToRead() {
        val article = ads.keys.joinToString("") + posts.joinToString("")
        val pattern = similarTo(article)!!.pattern
        assertTrue(pattern, pattern.matches(Regex("[0-9]+( -?[0-9a-z]+){128}")))
        assertTrue(Rule(0, KIND_TEXT_SIMILAR, pattern, "文案").matches(article))
        assertNull("too short", similarTo("壁纸分享 第12期"))
        assertNull("destroys itself", similarTo(article, dialog = DialogObject.makeEncryptedDialogId(42)))
        // Rules of the first version had the hash of the whole text.
        assertFalse(Rule(0, KIND_TEXT_SIMILAR, "0123456789abcdef".repeat(4), "文案").matches(article))
        val album = listOf(message(ads.keys.first(), 1), message(posts.first(), 2))
        assertEquals(extractCandidates(-10, album).last().pattern, extractCandidates(-10, album.reversed()).last().pattern)
    }
}
