package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.tgnet.TLRPC

class ExpressiveDialogModelsTest {

    private fun reason(platform: String, reason: String, text: String): TLRPC.TL_reastrictionReason =
        TLRPC.TL_reastrictionReason().apply {
            this.platform = platform
            this.reason = reason
            this.text = text
        }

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

    @Test
    fun platformSpecificAndSensitiveRestrictionsDoNotMaskStandaloneMessages() {
        for (platform in listOf("ios", "ios-all", "appstore", "android")) {
            val msg = TLRPC.TL_message().apply {
                id = 100
                date = 1700000100
                message = "真实内容 $platform"
                restriction_reason.add(reason(platform, "porn", "Restricted on $platform"))
            }
            val cached = cachedMessage(msg, msg.id, msg.date, msg.out, msg.ttl_period)
            assertEquals("真实内容 $platform", cached.text)
            assertSame(msg, cached.source)
            assertTrue(cached.replyable)
            assertEquals("真实内容 $platform", formatDialogPreview(msg))
        }

        val sensitiveAll = TLRPC.TL_message().apply {
            id = 101
            date = 1700000101
            message = "敏感标记正文"
            restriction_reason.add(reason("all", "sensitive", "Sensitive content"))
            restriction_reason.add(reason("android-all", "SENSITIVE", "Sensitive android-all"))
        }
        val cachedSensitive = cachedMessage(sensitiveAll, sensitiveAll.id, sensitiveAll.date, false, 0)
        assertEquals("敏感标记正文", cachedSensitive.text)
        assertSame(sensitiveAll, cachedSensitive.source)
        assertTrue(cachedSensitive.replyable)
        assertEquals("敏感标记正文", formatDialogPreview(sensitiveAll))
        assertTrue(ignoredRestrictionReasonsForAccount(-1).isEmpty())
    }

    @Test
    fun playStoreAndroidFlagIgnoredReasonsAndApplicableBlocksBehaveAsExpected() {
        val playAndroidReasons = listOf(reason("android", "porn", "Google Play blocked"))
        assertNull(resolveEffectiveRestrictionReason(playAndroidReasons, enforcePlayStoreAndroid = false))
        assertEquals(
            "Google Play blocked",
            resolveEffectiveRestrictionReason(playAndroidReasons, enforcePlayStoreAndroid = true)
        )

        val ignoredMsg = TLRPC.TL_message().apply {
            id = 102
            date = 1700000102
            message = "被忽略原因后的可见内容"
            restriction_reason.add(reason("all", "PORN", "Ignored when server config allows"))
        }
        val unmasked = cachedMessage(ignoredMsg, ignoredMsg.id, ignoredMsg.date, false, 0, ignoredRestrictionReasons = setOf("porn"))
        assertEquals("被忽略原因后的可见内容", unmasked.text)
        assertSame(ignoredMsg, unmasked.source)
        assertEquals("被忽略原因后的可见内容", formatDialogPreview(ignoredMsg, setOf("porn")))

        val copyrightMsg = TLRPC.TL_message().apply {
            id = 103
            date = 1700000103
            message = "隐藏正文"
            restriction_reason.add(reason("all", "copyright", "因版权受限"))
        }
        val maskedAll = cachedMessage(copyrightMsg, copyrightMsg.id, copyrightMsg.date, false, 0)
        assertEquals("因版权受限", maskedAll.text)
        assertNull(maskedAll.source)
        assertFalse(maskedAll.replyable)
        assertEquals("因版权受限", formatDialogPreview(copyrightMsg))

        val blankReasonMsg = TLRPC.TL_message().apply {
            id = 104
            date = 1700000104
            message = "应使用默认受限文案"
            restriction_reason.add(reason("android-all", "legal", "   "))
        }
        val maskedBlank = cachedMessage(blankReasonMsg, blankReasonMsg.id, blankReasonMsg.date, false, 0)
        assertEquals("此消息受限", maskedBlank.text)
        assertFalse(maskedBlank.text.contains("原会话"))

        val mixedMsg = TLRPC.TL_message().apply {
            id = 105
            date = 1700000105
            message = "混合规则"
            restriction_reason.add(reason("ios", "porn", "iOS only"))
            restriction_reason.add(reason("all", "copyright", "全平台版权限制"))
        }
        val maskedMixed = cachedMessage(mixedMsg, mixedMsg.id, mixedMsg.date, false, 0)
        assertEquals("全平台版权限制", maskedMixed.text)
        assertNull(maskedMixed.source)
    }
}
