package org.telegram.ui.expressive

import android.content.SharedPreferences
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_keyboard
import java.util.Calendar
import java.util.TimeZone

class ExpressivePhase8And9Test {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = this }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v === this) data.remove(k) else data[k] = v }
                return true
            }
            override fun apply() { commit() }
        }
    }

    @Test
    fun expressivePreferences_defaultsAndRoundTrip() {
        val prefs = InMemorySharedPreferences()
        assertFalse(readExpressiveConfirmBeforeSend(prefs))
        assertTrue(readExpressiveAutoDownload(prefs))
        assertTrue(readExpressiveAutoMarkRead(prefs))

        writeExpressiveConfirmBeforeSend(prefs, true)
        writeExpressiveAutoDownload(prefs, false)
        writeExpressiveAutoMarkRead(prefs, false)

        assertTrue(readExpressiveConfirmBeforeSend(prefs))
        assertFalse(readExpressiveAutoDownload(prefs))
        assertFalse(readExpressiveAutoMarkRead(prefs))
    }

    @Test
    fun extractInlineKeyboard_mapsAllSupportedAndUnsupportedButtonTypes() {
        val markup = TLRPC.TL_replyInlineMarkup().apply {
            rows.add(TL_keyboard.TL_keyboardInlineButtonRow().apply {
                buttons.add(TL_keyboard.TL_keyboardInlineButton().apply {
                    text = "回调按钮"
                    type = TL_keyboard.TL_inlineButtonTypeCallback().apply {
                        data = "cb_1".toByteArray()
                        requires_password = false
                    }
                })
                buttons.add(TL_keyboard.TL_keyboardInlineButton().apply {
                    text = "链接"
                    type = TL_keyboard.TL_inlineButtonTypeUrl().apply { url = "https://example.com" }
                })
                buttons.add(TL_keyboard.TL_keyboardInlineButton().apply {
                    text = "授权链接"
                    type = TL_keyboard.TL_inlineButtonTypeUrlAuth().apply { url = "https://auth.example.com" }
                })
            })
            rows.add(TL_keyboard.TL_keyboardInlineButtonRow().apply {
                buttons.add(TL_keyboard.TL_keyboardInlineButton().apply {
                    text = "小程序"
                    type = TL_keyboard.TL_inlineButtonTypeWebView().apply { url = "https://app.example.com" }
                })
                buttons.add(TL_keyboard.TL_keyboardInlineButton().apply {
                    text = "切换搜索"
                    type = TL_keyboard.TL_inlineButtonTypeSwitchInline().apply {
                        query = "hello"
                        same_peer = true
                    }
                })
                buttons.add(TL_keyboard.TL_keyboardInlineButton().apply {
                    text = "复制验证码"
                    type = TL_keyboard.TL_inlineButtonTypeCopy().apply { copy_text = "998877" }
                })
            })
            rows.add(TL_keyboard.TL_keyboardInlineButtonRow().apply {
                buttons.add(TL_keyboard.TL_keyboardInlineButton().apply {
                    text = "查看用户"
                    type = TL_keyboard.TL_inlineButtonTypeUserProfile().apply { user_id = 42L }
                })
                buttons.add(TL_keyboard.TL_keyboardInlineButton().apply {
                    text = "开始游戏"
                    type = TL_keyboard.TL_inlineButtonTypeGame()
                })
                buttons.add(TL_keyboard.TL_keyboardInlineButton().apply {
                    text = "购买"
                    type = TL_keyboard.TL_inlineButtonTypeBuy()
                })
                buttons.add(TL_keyboard.TL_keyboardInlineButton().apply {
                    text = "禁用项"
                    type = TL_keyboard.TL_inlineButtonTypeDisabled()
                })
            })
        }

        val grid = extractInlineKeyboard(markup)
        assertEquals(3, grid.size)
        val cb = grid[0][0].action as InlineButtonAction.Callback
        assertArrayEquals("cb_1".toByteArray(), cb.data)
        assertEquals("https://example.com", (grid[0][1].action as InlineButtonAction.Url).url)
        // P1-6: login-URL buttons go through messages.requestUrlAuth instead of opening the raw URL.
        assertEquals("https://auth.example.com", (grid[0][2].action as InlineButtonAction.UrlAuth).url)
        assertEquals("https://app.example.com", (grid[1][0].action as InlineButtonAction.Url).url)
        val sw = grid[1][1].action as InlineButtonAction.SwitchInline
        assertEquals("hello", sw.query)
        assertTrue(sw.samePeer)
        assertEquals("998877", (grid[1][2].action as InlineButtonAction.CopyText).copyText)
        assertEquals(42L, (grid[2][0].action as InlineButtonAction.UserProfile).userId)
        assertTrue(grid[2][1].action is InlineButtonAction.Unsupported)
        assertTrue(grid[2][2].action is InlineButtonAction.Unsupported)
        assertTrue(grid[2][3].action is InlineButtonAction.Unsupported)
    }

    @Test
    fun resolveActiveReplyKeyboard_tracksHideForceReplyAndFlags() {
        val kbMsg = TLRPC.TL_message().apply {
            id = 10
            reply_markup = TLRPC.TL_replyKeyboardMarkup().apply {
                resize = true
                single_use = true
                is_persistent = false
                placeholder = "请选择操作"
                rows.add(TL_keyboard.KeyboardButtonRow().apply {
                    buttons.add(TL_keyboard.TL_keyboardButton().apply {
                        text = "帮助"
                        type = TL_keyboard.TL_buttonTypeDefault()
                    })
                    buttons.add(TL_keyboard.TL_keyboardButton().apply {
                        text = "发送定位"
                        type = TL_keyboard.TL_buttonTypeRequestGeoLocation()
                    })
                })
            }
        }
        val active = resolveActiveReplyKeyboard(
            listOf(
                CachedMessage(11, "outgoing", 200, mine = true, replyable = true, source = TLRPC.TL_message().apply { id = 11 }),
                CachedMessage(10, "menu", 100, mine = false, replyable = true, source = kbMsg)
            )
        )
        assertNotNull(active)
        assertEquals(10, active!!.messageId)
        assertTrue(active.resize)
        assertTrue(active.singleUse)
        assertFalse(active.persistent)
        assertEquals("请选择操作", active.placeholder)
        assertTrue(active.rows[0][0].isSupported)
        assertFalse(active.rows[0][1].isSupported)

        val hideMsg = TLRPC.TL_message().apply {
            id = 12
            reply_markup = TLRPC.TL_replyKeyboardHide()
        }
        assertNull(
            resolveActiveReplyKeyboard(
                listOf(
                    CachedMessage(12, "done", 300, mine = false, replyable = true, source = hideMsg),
                    CachedMessage(10, "menu", 100, mine = false, replyable = true, source = kbMsg)
                )
            )
        )

        val forceReplyMsg = TLRPC.TL_message().apply {
            id = 13
            reply_markup = TLRPC.TL_replyKeyboardForceReply()
        }
        assertNull(
            resolveActiveReplyKeyboard(
                listOf(
                    CachedMessage(13, "reply", 400, mine = false, replyable = true, source = forceReplyMsg),
                    CachedMessage(10, "menu", 100, mine = false, replyable = true, source = kbMsg)
                )
            )
        )
    }

    @Test
    fun inspectDocumentMedia_classifiesStickersAndGifs() {
        val staticSticker = TLRPC.TL_document().apply {
            mime_type = "image/webp"
            attributes.add(TLRPC.TL_documentAttributeSticker().apply { alt = "😀" })
            attributes.add(TLRPC.TL_documentAttributeImageSize().apply { w = 512; h = 512 })
        }
        val staticMeta = inspectDocumentMedia(staticSticker)
        assertEquals(MediaKind.Sticker, staticMeta.kind)
        assertTrue(staticMeta.isSticker)
        assertFalse(staticMeta.isAnimatedSticker)
        assertFalse(staticMeta.isVideoSticker)
        assertEquals("😀", staticMeta.stickerEmoji)
        assertEquals("贴纸 😀", describeMediaFallback(TLRPC.TL_messageMediaDocument().apply { document = staticSticker }))

        val lottieSticker = TLRPC.TL_document().apply {
            mime_type = "application/x-tgsticker"
            attributes.add(TLRPC.TL_documentAttributeSticker().apply { alt = "🎉" })
        }
        val lottieMeta = inspectDocumentMedia(lottieSticker)
        assertTrue(lottieMeta.isSticker && lottieMeta.isAnimatedSticker && !lottieMeta.isVideoSticker)

        val webmSticker = TLRPC.TL_document().apply {
            mime_type = "video/webm"
            attributes.add(TLRPC.TL_documentAttributeSticker().apply { alt = "🐱" })
            attributes.add(TLRPC.TL_documentAttributeVideo().apply { w = 512; h = 512; duration = 2.0 })
        }
        val webmMeta = inspectDocumentMedia(webmSticker)
        assertTrue(webmMeta.isSticker && webmMeta.isVideoSticker && !webmMeta.isAnimatedSticker)
        assertEquals(512, webmMeta.width)

        val gifDoc = TLRPC.TL_document().apply {
            mime_type = "video/mp4"
            attributes.add(TLRPC.TL_documentAttributeAnimated())
            attributes.add(TLRPC.TL_documentAttributeVideo().apply { w = 480; h = 320; duration = 3.0 })
        }
        val gifMeta = inspectDocumentMedia(gifDoc)
        assertEquals(MediaKind.Gif, gifMeta.kind)
        assertTrue(gifMeta.isGif && !gifMeta.isSticker && !gifMeta.isVideo)
        assertEquals("GIF 动图", describeMediaFallback(TLRPC.TL_messageMediaDocument().apply { document = gifDoc }))
    }

    @Test
    fun autoDownloadPolicy_respectsToggleTtlLimitsAndDocumentTypes() {
        val wifi = AutoDownloadPolicy(enabled = true, onWifi = true)
        val mobile = AutoDownloadPolicy(enabled = true, onWifi = false)
        val disabled = AutoDownloadPolicy(enabled = false, onWifi = true)

        assertTrue(shouldAutoDownloadPhoto(2_000_000L, isTtlSecret = false, policy = wifi))
        assertFalse(shouldAutoDownloadPhoto(2_000_000L, isTtlSecret = true, policy = wifi))
        assertFalse(shouldAutoDownloadPhoto(2_000_000L, isTtlSecret = false, policy = disabled))
        assertFalse(shouldAutoDownloadPhoto(10_000_000L, isTtlSecret = false, policy = wifi))

        assertTrue(shouldAutoDownloadDocument(MediaKind.Sticker, 500_000L, isTtlSecret = false, policy = mobile))
        assertTrue(shouldAutoDownloadDocument(MediaKind.Gif, 4_000_000L, isTtlSecret = false, policy = wifi))
        assertFalse(shouldAutoDownloadDocument(MediaKind.Gif, 4_000_000L, isTtlSecret = false, policy = mobile))
        assertFalse(shouldAutoDownloadDocument(MediaKind.Gif, 500_000L, isTtlSecret = true, policy = wifi))
        assertFalse(shouldAutoDownloadDocument(MediaKind.Video, 100_000L, isTtlSecret = false, policy = wifi))
        assertFalse(shouldAutoDownloadDocument(MediaKind.Document, 100_000L, isTtlSecret = false, policy = wifi))

        assertTrue(shouldAutoDownloadThumb(128_000L, isTtlSecret = false, policy = mobile))
        assertFalse(shouldAutoDownloadThumb(128_000L, isTtlSecret = true, policy = wifi))
    }

    @Test
    fun scaledDimensionsAndExportPolicy_honorConstraints() {
        assertEquals(512 to 512, computeScaledFrameDimensions(512, 512, preserveNativeSize = true, maxSidePx = 256))
        val scaled = computeScaledFrameDimensions(1280, 720, preserveNativeSize = false, maxSidePx = 360)
        assertNotNull(scaled)
        assertTrue(scaled!!.first <= 360 && scaled.second <= 360)
        assertEquals(0, scaled.first % 2)
        assertEquals(0, scaled.second % 2)

        assertTrue(canExportOrSaveMedia(messageProtected = false, chatNoForwards = false, bypassEnabled = false))
        assertFalse(canExportOrSaveMedia(messageProtected = true, chatNoForwards = false, bypassEnabled = false))
        assertFalse(canExportOrSaveMedia(messageProtected = false, chatNoForwards = true, bypassEnabled = false))
        assertTrue(canExportOrSaveMedia(messageProtected = true, chatNoForwards = true, bypassEnabled = true))

        assertEquals("hello_world.pdf", sanitizeExportFileName("../hello/world.pdf", "fallback.bin"))
        assertEquals("fallback.bin", sanitizeExportFileName("..", "fallback.bin"))
        assertEquals("video/mp4", resolveExportMime("clip.mp4", "", MediaKind.Gif))
        assertEquals("application/pdf", resolveExportMime("doc.pdf", "application/pdf", MediaKind.Document))
    }

    @Test
    fun channelJoinBotStartAndDeepLinkStartParam() {
        assertEquals(
            ChatBottomBarMode.JoinChannel,
            determineChatBottomBarMode(true, false, isBot = false, hasMessages = true, hasBotStartParam = false)
        )
        assertEquals(
            ChatBottomBarMode.JoinGroup,
            determineChatBottomBarMode(false, true, isBot = false, hasMessages = true, hasBotStartParam = false)
        )
        assertEquals(
            ChatBottomBarMode.BotStart,
            determineChatBottomBarMode(false, false, isBot = true, hasMessages = false, hasBotStartParam = false)
        )
        assertEquals(
            ChatBottomBarMode.BotStart,
            determineChatBottomBarMode(false, false, isBot = true, hasMessages = true, hasBotStartParam = true)
        )
        assertEquals(
            ChatBottomBarMode.Normal,
            determineChatBottomBarMode(false, false, isBot = true, hasMessages = true, hasBotStartParam = false)
        )

        val tme = parseExpressiveTelegramUrl("https://t.me/TestSampleBot?start=ref_8899") as? ExpressiveIncomingAction.OpenUsername
        assertNotNull(tme)
        assertEquals("TestSampleBot", tme!!.username)
        assertEquals("ref_8899", tme.botStartParam)

        val tg = parseExpressiveTelegramUrl("tg://resolve?domain=AnotherBot&start=token_abc") as? ExpressiveIncomingAction.OpenUsername
        assertNotNull(tg)
        assertEquals("AnotherBot", tg!!.username)
        assertEquals("token_abc", tg.botStartParam)
    }

    @Test
    fun autoMarkReadAndScheduleOptions_validateAllEdgeCases() {
        assertTrue(shouldAutoMarkDialogRead(true, true, false, 0, 5, false, 100, ""))
        assertFalse(shouldAutoMarkDialogRead(true, true, false, 0, 5, false, 0, ""))
        assertTrue(shouldAutoMarkDialogRead(true, true, false, 0, 5, false, -21, ""))
        val pending = CachedMessage(-30, "pending", 123, true, true, sendState = 1)
        val delivered = pending.copy(id = -29, sendState = 0)
        assertEquals(delivered, listOf(pending, delivered).newestReadable(secret = true))
        assertFalse(shouldAutoMarkDialogRead(false, true, false, 0, 5, false, 100, ""))
        assertFalse(shouldAutoMarkDialogRead(true, false, false, 0, 5, false, 100, ""))
        assertFalse(shouldAutoMarkDialogRead(true, true, true, 0, 5, false, 100, ""))
        assertFalse(shouldAutoMarkDialogRead(true, true, false, 2, 5, false, 100, ""))
        assertFalse(shouldAutoMarkDialogRead(true, true, false, 0, 0, false, 100, ""))
        assertTrue(shouldAutoMarkDialogRead(true, true, false, 0, 0, true, 100, ""))
        assertFalse(shouldAutoMarkDialogRead(true, true, false, 0, 5, false, 100, "100:5:false"))

        val utc = TimeZone.getTimeZone("UTC")
        val cal = Calendar.getInstance(utc).apply {
            set(2026, Calendar.MAY, 10, 20, 58, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val nowMs = cal.timeInMillis
        val nowSec = (nowMs / 1000L).toInt()
        assertEquals(nowSec + 600, computeScheduleEpochSeconds(SchedulePreset.In10Min, nowMs, utc))
        assertEquals(nowSec + 3600, computeScheduleEpochSeconds(SchedulePreset.In1Hour, nowMs, utc))

        // At 20:58, Tonight 21:00 is < 5 minutes away so it advances to the next day 21:00
        val tonight = computeScheduleEpochSeconds(SchedulePreset.Tonight21, nowMs, utc)
        assertTrue(tonight > nowSec + 20 * 3600)

        val tomorrow9 = computeScheduleEpochSeconds(SchedulePreset.Tomorrow9, nowMs, utc)
        assertTrue(tomorrow9 in (nowSec + 11 * 3600)..(nowSec + 13 * 3600))

        assertNull(validateScheduleDate(0, nowSec))
        assertNull(validateScheduleDate(nowSec + 600, nowSec))
        assertNotNull(validateScheduleDate(nowSec + 30, nowSec))
        assertNotNull(validateScheduleDate(nowSec + 400 * 86400, nowSec))
    }
}
