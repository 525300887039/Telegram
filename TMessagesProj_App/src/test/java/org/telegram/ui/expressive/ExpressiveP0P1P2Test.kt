package org.telegram.ui.expressive

import android.app.ApplicationExitInfo
import android.content.SharedPreferences
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.tgnet.TLRPC
import java.io.File

class ExpressiveP0P1P2Test {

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
    fun shouldLoadMoreDialogs_handlesBoundariesAndStates() {
        assertFalse(shouldLoadMoreDialogs(0, 0, isLoading = false, endReached = false))
        assertFalse(shouldLoadMoreDialogs(100, -1, isLoading = false, endReached = false))
        assertFalse(shouldLoadMoreDialogs(100, 95, isLoading = true, endReached = false))
        assertFalse(shouldLoadMoreDialogs(100, 95, isLoading = false, endReached = true))
        assertFalse(shouldLoadMoreDialogs(100, 50, isLoading = false, endReached = false, threshold = 12))
        assertFalse(shouldLoadMoreDialogs(100, 86, isLoading = false, endReached = false, threshold = 12))
        assertTrue(shouldLoadMoreDialogs(100, 87, isLoading = false, endReached = false, threshold = 12))
        assertTrue(shouldLoadMoreDialogs(100, 99, isLoading = false, endReached = false, threshold = 12))
        assertTrue(shouldLoadMoreDialogs(5, 0, isLoading = false, endReached = false, threshold = 12))
    }

    @Test
    fun validateTelegramUsername_acceptsEmptyOrValidAndRejectsInvalid() {
        assertNull(validateTelegramUsername(""))
        assertNull(validateTelegramUsername("   "))
        assertNull(validateTelegramUsername("@alice_123"))
        assertNull(validateTelegramUsername("Alice_01"))

        assertNotNull(validateTelegramUsername("ab"))
        assertNotNull(validateTelegramUsername("1abcde"))
        assertNotNull(validateTelegramUsername("user-name"))
        assertNotNull(validateTelegramUsername("a".repeat(33)))
    }

    @Test
    fun twoStepPasswordValidation_andSaltedKdfPreservesBaseAndAppendsSalt() {
        assertNotNull(validateTwoStepPasswordInput("", "", ""))
        assertNotNull(validateTwoStepPasswordInput("secret1", "secret2", "hint"))
        assertNotNull(validateTwoStepPasswordInput("secret1", "secret1", " secret1 "))
        assertNull(validateTwoStepPasswordInput("secret1", "secret1", "favorite color"))

        val base = TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow().apply {
            salt1 = byteArrayOf(1, 2, 3, 4)
            salt2 = byteArrayOf(9, 8)
            g = 3
            p = byteArrayOf(11, 13)
        }
        val extra = ByteArray(32) { (it + 10).toByte() }
        val derived = buildSaltedKdfAlgo(base, extra)
        assertEquals(4, base.salt1.size)
        assertEquals(36, derived.salt1.size)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4) + extra, derived.salt1)
        assertArrayEquals(base.salt2, derived.salt2)
        assertArrayEquals(base.p, derived.p)
        assertEquals(3, derived.g)
    }

    @Test
    fun waveformBase64_roundTripsAllByteSizes() {
        assertEquals("", encodeWaveformBase64(byteArrayOf()))
        assertNull(decodeWaveformBase64(""))
        for (len in listOf(1, 2, 3, 7, 32, 63)) {
            val raw = ByteArray(len) { ((it * 37 + 11) and 0xFF).toByte() }
            val encoded = encodeWaveformBase64(raw)
            val decoded = decodeWaveformBase64(encoded)
            assertNotNull(decoded)
            assertArrayEquals(raw, decoded)
        }
        val a1 = DraftAttachment("/tmp/a.ogg", "v.ogg", "audio/ogg", MediaKind.Voice, 120, byteArrayOf(1, 2, 3))
        val a2 = DraftAttachment("/tmp/a.ogg", "v.ogg", "audio/ogg", MediaKind.Voice, 120, byteArrayOf(1, 2, 3))
        assertEquals(a1, a2)
        assertEquals(a1.hashCode(), a2.hashCode())
    }

    @Test
    fun parseExpressiveAction_neverAnswersAnUnboundCall() {
        val viewVoip = parseExpressiveAction("voip") as? ExpressiveIncomingAction.VoipCall
        assertNotNull(viewVoip)
        assertEquals(0L, viewVoip!!.callId)
        assertNull(parseExpressiveAction("voip_answer"))

        assertTrue(parseExpressiveAction("new_dialog") is ExpressiveIncomingAction.OpenContacts)
        assertNull(parseExpressiveAction("unknown_action"))
        assertNull(parseExpressiveAction(null))
    }

    @Test
    fun mapVoipCallState_tracksVideoStreamsAndCamera() {
        val state = mapVoipCallState(
            callState = 3,
            isOutgoing = true,
            isVideo = true,
            peerName = "Alice",
            peerId = 55L,
            muted = false,
            speakerOn = true,
            durationMs = 15_000L,
            localVideoActive = true,
            remoteVideoActive = true,
            isFrontCamera = false
        )
        assertTrue(state.isVideo)
        assertTrue(state.localVideoActive)
        assertTrue(state.remoteVideoActive)
        assertFalse(state.isFrontCamera)
    }

    @Test
    fun parseInputAssistTrigger_recognizesMentionsCommandsAndInlineBots() {
        val cmd = parseInputAssistTrigger("/hel", 4) as? InputAssistTrigger.BotCommand
        assertNotNull(cmd)
        assertEquals("hel", cmd!!.query)
        assertEquals(0, cmd.replaceStart)
        assertEquals(4, cmd.replaceEnd)

        val inline = parseInputAssistTrigger("@gif cute cat", 13) as? InputAssistTrigger.InlineBot
        assertNotNull(inline)
        assertEquals("gif", inline!!.botUsername)
        assertEquals("cute cat", inline.query)

        val mentionStart = parseInputAssistTrigger("@ali", 4) as? InputAssistTrigger.Mention
        assertNotNull(mentionStart)
        assertEquals("ali", mentionStart!!.query)
        assertEquals(0, mentionStart.replaceStart)
        assertEquals(4, mentionStart.replaceEnd)

        val mentionMid = parseInputAssistTrigger("hello @bo world", 9) as? InputAssistTrigger.Mention
        assertNotNull(mentionMid)
        assertEquals("bo", mentionMid!!.query)
        assertEquals(6, mentionMid.replaceStart)
        assertEquals(9, mentionMid.replaceEnd)

        assertNull(parseInputAssistTrigger("hello world", 5))
        assertNull(parseInputAssistTrigger("email@domain.com", 16))
        assertNull(parseInputAssistTrigger("@gif cat\nnext", 13))
    }

    @Test
    fun entitySpanAdjustAndTlBuild_preservesOffsetsWithEmojiAndAllStyles() {
        val initial = "Hi 🎉 world" // 'Hi ' (3) + '🎉' (2 UTF-16 chars) + ' world' (6) = 11 chars, 'world' at [6..11)
        var spans = toggleEntitySpan(emptyList(), 6, 11, ComposerFormatStyle.Bold)
        assertEquals(1, spans.size)
        assertEquals(6, spans[0].start)
        assertEquals(11, spans[0].end)

        // Toggle same span off
        assertTrue(toggleEntitySpan(spans, 6, 11, ComposerFormatStyle.Bold).isEmpty())

        // Insert text before formatted span
        val edited = "Hey, Hi 🎉 world"
        spans = adjustEntitySpansForTextEdit(initial, edited, spans)
        assertEquals(1, spans.size)
        assertEquals(11, spans[0].start)
        assertEquals(16, spans[0].end)

        // Insert before formatted word: bold stays only on "world"
        val expandedText = "Hey, Hi 🎉 my world"
        spans = adjustEntitySpansForTextEdit(edited, expandedText, spans)
        assertEquals(14, spans[0].start)
        assertEquals(19, spans[0].end)

        // Insert strictly inside formatted word: span expands to cover insertion
        val insideText = "Hey, Hi 🎉 my woXrld"
        spans = adjustEntitySpansForTextEdit(expandedText, insideText, spans)
        assertEquals(14, spans[0].start)
        assertEquals(20, spans[0].end)

        // Build all TL entity types
        val allSpans = listOf(
            ComposerEntitySpan(0, 2, ComposerFormatStyle.Bold),
            ComposerEntitySpan(2, 4, ComposerFormatStyle.Italic),
            ComposerEntitySpan(0, 2, ComposerFormatStyle.Underline),
            ComposerEntitySpan(0, 2, ComposerFormatStyle.Strike),
            ComposerEntitySpan(4, 6, ComposerFormatStyle.Code),
            ComposerEntitySpan(4, 6, ComposerFormatStyle.Spoiler),
            ComposerEntitySpan(0, 6, ComposerFormatStyle.Quote),
            ComposerEntitySpan(0, 3, ComposerFormatStyle.Link, url = "https://t.me"),
            ComposerEntitySpan(1, 5, ComposerFormatStyle.MentionName, userId = 999L)
        )
        val entities = buildTlMessageEntities("abcdef", allSpans)
        assertEquals(9, entities.size)
        assertTrue(entities[0] is TLRPC.TL_messageEntityBold)
        assertTrue(entities[1] is TLRPC.TL_messageEntityItalic)
        assertTrue(entities[2] is TLRPC.TL_messageEntityUnderline)
        assertTrue(entities[3] is TLRPC.TL_messageEntityStrike)
        assertTrue(entities[4] is TLRPC.TL_messageEntityCode)
        assertTrue(entities[5] is TLRPC.TL_messageEntitySpoiler)
        assertTrue(entities[6] is TLRPC.TL_messageEntityBlockquote)
        val linkEnt = entities[7] as TLRPC.TL_messageEntityTextUrl
        assertEquals("https://t.me", linkEnt.url)
        val mentionEnt = entities[8] as TLRPC.TL_messageEntityMentionName
        assertEquals(999L, mentionEnt.user_id)
    }

    @Test
    fun qrLoginUrlAndFolderHelpers_produceValidOutputs() {
        val url = encodeQrLoginUrl(byteArrayOf(0x01, 0x02, 0xFB.toByte(), 0xFF.toByte()))
        assertTrue(url.startsWith("tg://login?token="))
        val encodedToken = url.removePrefix("tg://login?token=")
        assertFalse(encodedToken.contains('='))
        assertFalse(encodedToken.contains('+'))
        assertFalse(encodedToken.contains('/'))
        assertEquals("tg://login?token=AQL7_w", url)

        assertEquals(2, allocateNextDialogFilterId(emptyList()))
        assertEquals(4, allocateNextDialogFilterId(listOf(0, 2, 3, 5)))
        assertNotNull(validateDialogFolderTitle("   "))
        assertNotNull(validateDialogFolderTitle("1234567890123"))
        assertNull(validateDialogFolderTitle("重要工作群"))
    }

    @Test
    fun expressivePreferences_syncsReactiveStateAndSharedPrefs() {
        resetExpressivePreferencesStoreForTest()
        val prefs = InMemorySharedPreferences()
        writeExpressiveConfirmBeforeSend(prefs, true)
        writeExpressiveAutoDownload(prefs, false)
        writeExpressiveAutoMarkRead(prefs, false)
        val snap = currentExpressivePreferencesSnapshot()
        assertTrue(snap.confirmBeforeSend)
        assertFalse(snap.autoDownloadMedia)
        assertFalse(snap.autoMarkRead)

        prefs.edit().putBoolean(EXPRESSIVE_PREF_CONFIRM_BEFORE_SEND, false).apply()
        syncExpressivePreferencesFrom(prefs)
        assertFalse(currentExpressivePreferencesSnapshot().confirmBeforeSend)
    }

    @Test
    fun crashGuard_countsCrashesButNotLaunchesThatWereCutShort() {
        var now = 1_000_000L
        var lastCrash = 0L
        var resets = 0
        val guard = ExpressiveCrashGuard(
            InMemorySharedPreferences(),
            nowMillis = { now },
            crashedSince = { since -> lastCrash >= since },
            onTripCircuitBreaker = { resets++ }
        )
        fun launch(): Boolean { now += 10_000; return guard.beginLaunch() }
        fun crash() { lastCrash = now + 1_000 }

        // Swiped away or force-stopped within seconds, over and over.
        repeat(5) { assertTrue(launch()) }
        assertEquals(0, guard.crashCount())

        // A launch that lasts starts the count again.
        crash()
        assertTrue(launch())
        assertEquals(1, guard.crashCount())
        guard.markHealthy()
        assertTrue(launch())
        assertEquals(0, guard.crashCount())

        crash()
        assertTrue(launch())
        assertEquals(0, resets)
        crash()
        assertFalse(launch())
        assertEquals(1, resets)
        assertEquals(0, guard.crashCount())
    }

    @Test
    fun crashGuard_tellsCrashesFromOtherExits() {
        assertTrue(isCrashExit(ApplicationExitInfo.REASON_CRASH))
        assertTrue(isCrashExit(ApplicationExitInfo.REASON_CRASH_NATIVE))
        assertTrue(isCrashExit(ApplicationExitInfo.REASON_ANR))
        assertFalse(isCrashExit(ApplicationExitInfo.REASON_USER_REQUESTED))
        assertFalse(isCrashExit(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertFalse(isCrashExit(ApplicationExitInfo.REASON_OTHER))
    }

    @Test
    fun filterGifsAndMapScheduledMessages_behaveCorrectly() {
        val gifs = listOf(
            GifChoice(1L, "Funny Cat"),
            GifChoice(2L, "Happy Dog")
        )
        assertEquals(2, filterLocalGifs(gifs, "").size)
        assertEquals(listOf(gifs[0]), filterLocalGifs(gifs, "cat"))

        val m1 = TLRPC.TL_message().apply { id = 10; date = 200; message = "Second" }
        val m2 = TLRPC.TL_message().apply { id = 11; date = 100; message = ""; media = TLRPC.TL_messageMediaPhoto() }
        val mapped = mapScheduledTlMessages(listOf(m1, m2))
        assertEquals(2, mapped.size)
        assertEquals(11, mapped[0].id)
        assertEquals("[图片]", mapped[0].preview)
        assertEquals("图片", mapped[0].mediaKind)
        assertEquals(10, mapped[1].id)
        assertEquals("Second", mapped[1].preview)
    }

    @Test
    fun expressiveSourceFiles_containZeroLegacyUiFallbackStrings() {
        val dir = listOf(
            File("TMessagesProj_App/src/main/java/org/telegram/ui/expressive"),
            File("src/main/java/org/telegram/ui/expressive")
        ).firstOrNull { it.isDirectory }
        assertNotNull("Expressive source dir should exist", dir)
        val offenders = mutableListOf<String>()
        dir!!.listFiles { f -> f.extension == "kt" }?.forEach { file ->
            val content = file.readText()
            if (content.contains("原版") || content.contains("原会话")) {
                offenders.add(file.name)
            }
        }
        assertTrue("Found legacy strings in: $offenders", offenders.isEmpty())
    }
}
