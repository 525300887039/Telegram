package org.telegram.messenger

import org.junit.Assert.*
import org.junit.Test
import org.telegram.tgnet.SerializedData
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account
import org.telegram.tgnet.tl.TL_feed
import org.telegram.tgnet.tl.TL_update

class Layer237Test {
    private fun TLObject.wire(): ByteArray {
        val out = SerializedData()
        return try {
            serializeToStream(out)
            out.toByteArray()
        } finally {
            out.cleanup()
        }
    }

    private fun <T> parse(bytes: ByteArray, block: (SerializedData) -> T): T {
        val input = SerializedData(bytes)
        return try {
            block(input).also { assertEquals("unread bytes", 0, input.remaining()) }
        } finally {
            input.cleanup()
        }
    }

    private fun settings() = TL_feed.FeedSettings().apply {
        exclude_archive = true
        open_added = true
        filter_ids = arrayListOf(3, -7)
        for_you_translate_to_lang = "en"
        for_you_do_not_translate_langs = arrayListOf("ja", "ru")
    }

    private fun position(date: Int, id: Int) = TL_feed.FeedPosition().apply {
        this.date = date
        peer = TLRPC.TL_peerUser().apply { user_id = 42L }
        this.id = id
    }

    @Test
    fun layer237AndScheme237ConstructorIdsMatch() {
        assertEquals(237, TLRPC.LAYER)
        assertEquals(0xad01d61d.toInt(), TLRPC.TL_authorization.constructor)
        assertEquals(0x4bff8ea0, TL_account.authorizations.constructor)
        assertEquals(0xe320c158.toInt(), TL_account.getAuthorizations.constructor)
        assertEquals(0x5059dc73, TL_feed.FeedPosition.constructor)
        assertEquals(0x13e71cbc, TL_feed.FeedSourcesSettings.constructor)
        assertEquals(0x721251fe, TL_feed.FeedSettings.constructor)
        assertEquals(0xc7a196e2.toInt(), TL_feed.TL_feedMessagesNotModified.constructor)
        assertEquals(0xb5704d14.toInt(), TL_feed.TL_feedMessages.constructor)
        assertEquals(0xbea16ebd.toInt(), TL_feed.ForYouFeed.constructor)
        assertEquals(0x9be28f71.toInt(), TL_feed.TL_feed_getFeed.constructor)
        assertEquals(0x33b8e5eb, TL_feed.TL_feed_getForYou.constructor)
        assertEquals(0xc840bdc7.toInt(), TL_feed.TL_feed_getSettings.constructor)
        assertEquals(0xfc22dbd8.toInt(), TL_feed.TL_feed_setSelectedTab.constructor)
        assertEquals(0xde270467.toInt(), TL_feed.TL_feed_setForYouSettings.constructor)
        assertEquals(0x0ea80490, TL_account.simBindState.constructor)
        assertEquals(0x7a0a14f5, TL_account.simBindChallenge.constructor)
        assertEquals(0xc5adbac5.toInt(), TL_account.updateSimBindState.constructor)
        assertEquals(0xb61725ae.toInt(), TL_update.TL_updateForYouSettings.constructor)
        assertEquals(0x4e8a6aad, TL_account.getSimBindState.constructor)
    }

    @Test
    fun feedSettingsAndSourcesSettingsFlagsSerializeAndDeserialize() {
        val bytes = settings().wire()
        parse(bytes) { s ->
            assertEquals(0x721251fe, s.readInt32(true))
            assertEquals(0x0f, s.readInt32(true))
            assertEquals(0x1cb5c415, s.readInt32(true))
            assertEquals(2, s.readInt32(true))
            assertEquals(3, s.readInt32(true))
            assertEquals(-7, s.readInt32(true))
            assertEquals("en", s.readString(true))
            assertEquals(0x1cb5c415, s.readInt32(true))
            assertEquals(2, s.readInt32(true))
            assertEquals("ja", s.readString(true))
            assertEquals("ru", s.readString(true))
        }

        val full = parse(bytes) { s ->
            TL_feed.TL_feed_getSettings().deserializeResponse(s, s.readInt32(true), true) as TL_feed.FeedSettings
        }
        assertEquals(0x0f, full.flags)
        assertTrue(full.exclude_archive && full.open_added)
        assertEquals(listOf(3, -7), full.filter_ids)
        assertEquals("en", full.for_you_translate_to_lang)
        assertEquals(listOf("ja", "ru"), full.for_you_do_not_translate_langs)

        val empty = parse(TL_feed.FeedSettings().wire()) { s ->
            TL_feed.TL_feed_getSettings().deserializeResponse(s, s.readInt32(true), true) as TL_feed.FeedSettings
        }
        assertEquals(0, empty.flags)
        assertFalse(empty.exclude_archive || empty.open_added)
        assertTrue(empty.filter_ids.isEmpty())
        assertNull(empty.for_you_translate_to_lang)
        assertNull(empty.for_you_do_not_translate_langs)

        // FeedSourcesSettings: null filter_ids keeps saved sources (flag.1 off); empty list means all channels (flag.1 on).
        val keepSources = parse(TL_feed.FeedSourcesSettings().wire()) { s ->
            TL_feed.FeedSourcesSettings.TLdeserialize(s, s.readInt32(true), true)
        }
        assertEquals(0, keepSources.flags)
        assertFalse(keepSources.exclude_archive)
        assertNull(keepSources.filter_ids)

        val allChannels = parse(TL_feed.FeedSourcesSettings().apply { filter_ids = arrayListOf() }.wire()) { s ->
            TL_feed.FeedSourcesSettings.TLdeserialize(s, s.readInt32(true), true)
        }
        assertEquals(0x02, allChannels.flags)
        assertNotNull(allChannels.filter_ids)
        assertTrue(allChannels.filter_ids.isEmpty())

        val sources = TL_feed.FeedSourcesSettings().apply { filter_ids = arrayListOf(12, -4) }
        parse(sources.wire()) { s ->
            assertEquals(0x13e71cbc, s.readInt32(true))
            assertEquals(0x02, s.readInt32(true))
            assertEquals(0x1cb5c415, s.readInt32(true))
            assertEquals(2, s.readInt32(true))
            assertEquals(12, s.readInt32(true))
            assertEquals(-4, s.readInt32(true))
        }
        val decodedSources = parse(sources.wire()) { s ->
            TL_feed.FeedSourcesSettings.TLdeserialize(s, s.readInt32(true), true)
        }
        assertFalse(decodedSources.exclude_archive)
        assertEquals(listOf(12, -4), decodedSources.filter_ids)
    }

    @Test
    fun feedSettingRequestsAndGetFeedFlagsMatchWireLayout() {
        val setForYou = TL_feed.TL_feed_setForYouSettings().apply {
            do_not_translate_langs = arrayListOf()
        }
        parse(setForYou.wire()) { s ->
            assertEquals(0xde270467.toInt(), s.readInt32(true))
            assertEquals(0x02, s.readInt32(true)) // empty list sent to clear; null translate_to_lang keeps flag.0 off
            assertEquals(0x1cb5c415, s.readInt32(true))
            assertEquals(0, s.readInt32(true))
        }

        val setTab = TL_feed.TL_feed_setSelectedTab().apply { open_added = true }
        assertEquals(8, setTab.wire().size)
        parse(setTab.wire()) { s ->
            assertEquals(TL_feed.TL_feed_setSelectedTab.constructor, s.readInt32(true))
            assertEquals(0x997275b5.toInt(), s.readInt32(true))
        }

        val sources = TL_feed.FeedSourcesSettings().apply { exclude_archive = true }
        val getFeed = TL_feed.TL_feed_getFeed().apply {
            offset_to_max_read = true
            filter_id = 7
            settings = sources
            limit = 25
            hash = 99L
        }
        parse(getFeed.wire()) { s ->
            assertEquals(0x9be28f71.toInt(), s.readInt32(true))
            assertEquals(0x18, s.readInt32(true)) // flag.3 offset_to_max_read + flag.4 settings
            assertEquals(7, s.readInt32(true))
            assertEquals(0x13e71cbc, s.readInt32(true))
            assertEquals(0x01, s.readInt32(true))
            assertEquals(0, s.readInt32(true)) // add_offset (flag.0 offset_position unset)
            assertEquals(25, s.readInt32(true))
            assertEquals(99L, s.readInt64(true))
        }
    }

    @Test
    fun feedMessagesAndForYouResponsesDeserializeThroughRequests() {
        val page = TL_feed.TL_feedMessages().apply {
            settings = settings()
            max_position = position(1700000100, 50)
            read_max_position = position(1700000000, 10)
            messages = arrayListOf<TLRPC.Message>(TLRPC.TL_messageEmpty().apply { id = 50 })
        }
        val decoded = parse(page.wire()) { s ->
            TL_feed.TL_feed_getFeed().deserializeResponse(s, s.readInt32(true), true) as TL_feed.TL_feedMessages
        }
        assertEquals(0x05, decoded.flags)
        assertNull(decoded.min_position)
        assertEquals(50, decoded.max_position.id)
        assertEquals(42L, (decoded.read_max_position.peer as TLRPC.TL_peerUser).user_id)
        assertEquals(10, decoded.read_max_position.id)
        assertEquals(50, decoded.messages.single().id)
        assertEquals("en", decoded.settings.for_you_translate_to_lang)

        val notModified = TL_feed.TL_feedMessagesNotModified().apply { settings = settings() }
        val decodedNotModified = parse(notModified.wire()) { s ->
            TL_feed.FeedMessages.TLdeserialize(s, s.readInt32(true), true) as TL_feed.TL_feedMessagesNotModified
        }
        assertEquals(listOf("ja", "ru"), decodedNotModified.settings.for_you_do_not_translate_langs)

        val forYou = TL_feed.ForYouFeed().apply {
            flags = 1 // ForYouFeed serializes flags verbatim; flag.0 controls recommendation_id
            items = arrayListOf<TL_feed.FeedItem>(
                TL_feed.TL_feedItemInterestCategories(),
                TL_feed.TL_feedItemMessage().apply { message = TLRPC.TL_messageEmpty().apply { id = 77 } }
            )
            recommendation_id = 987654321L
        }
        val decodedForYou = parse(forYou.wire()) { s ->
            TL_feed.TL_feed_getForYou().deserializeResponse(s, s.readInt32(true), true) as TL_feed.ForYouFeed
        }
        assertEquals(1, decodedForYou.flags)
        assertEquals(987654321L, decodedForYou.recommendation_id)
        assertEquals(2, decodedForYou.items.size)
        assertTrue(decodedForYou.items[0] is TL_feed.TL_feedItemInterestCategories)
        assertEquals(77, (decodedForYou.items[1] as TL_feed.TL_feedItemMessage).message.id)
    }

    @Test
    fun newLayer237UpdatesDispatchThroughUpdateAndUpdatesFactories() {
        val simState = TL_account.simBindState().apply {
            // simBindState.serializeToStream only derives flags 0,1,2,4,5 from booleans; bit 3 must be preset.
            flags = TLObject.FLAG_3
            bound = true
            primary = true
            required = true
            restricted = true
            until_date = 1700001234
        }
        parse(simState.wire()) { s ->
            assertEquals(0x0ea80490, s.readInt32(true))
            assertEquals(0x3b, s.readInt32(true)) // flags 0,1,3,4,5; until_date follows flags directly
            assertEquals(1700001234, s.readInt32(true))
        }

        val simUpdate = TL_account.updateSimBindState().apply { state = simState }
        val forYouUpdate = TL_update.TL_updateForYouSettings().apply { settings = settings() }
        assertTrue(TLRPC.Update.fromConstructor(TL_account.updateSimBindState.constructor) is TL_account.updateSimBindState)
        assertTrue(TLRPC.Update.fromConstructor(TL_update.TL_updateForYouSettings.constructor) is TL_update.TL_updateForYouSettings)

        val container = TLRPC.TL_updates().apply {
            updates = arrayListOf<TLRPC.Update>(simUpdate, forYouUpdate)
            date = 1700001235
            seq = 9
        }
        for (decoded in listOf(
            parse(container.wire()) { s -> TLRPC.Updates.TLdeserialize(s, s.readInt32(true), true) },
            parse(container.wire()) { s -> TL_account.getSimBindState().deserializeResponse(s, s.readInt32(true), true) }
        )) {
            assertTrue(decoded is TLRPC.TL_updates)
            decoded as TLRPC.TL_updates
            assertEquals(1700001235, decoded.date)
            assertEquals(9, decoded.seq)
            assertEquals(2, decoded.updates.size)
            val first = decoded.updates[0] as TL_account.updateSimBindState
            assertTrue(first.state.bound && first.state.primary && first.state.required && first.state.restricted)
            assertFalse(first.state.weak)
            assertEquals(1700001234, first.state.until_date)
            assertEquals("en", (decoded.updates[1] as TL_update.TL_updateForYouSettings).settings.for_you_translate_to_lang)
        }

        val challenge = TL_account.simBindChallenge().apply {
            token = "challenge-token"
            expires = 1700001300
            numbers = arrayListOf("+10000000000")
        }
        val decodedChallenge = parse(challenge.wire()) { s ->
            TL_account.requestSimBindOutbound().deserializeResponse(s, s.readInt32(true), true) as TL_account.simBindChallenge
        }
        assertEquals("challenge-token", decodedChallenge.token)
        assertEquals(1700001300, decodedChallenge.expires)
        assertEquals(listOf("+10000000000"), decodedChallenge.numbers)
    }

    @Test
    fun authorizationSimBindPrimaryFlagAndLegacyFlagsStayAligned() {
        // Build raw bytes with explicit flags so legacy layer-236 frames can also be tested.
        fun rawAuth(flags: Int): ByteArray = SerializedData().let { out ->
            try {
                out.writeInt32(TLRPC.TL_authorization.constructor)
                out.writeInt32(flags)
                out.writeInt64(555L)
                out.writeString("Model")
                out.writeString("Platform")
                out.writeString("1.0")
                out.writeInt32(12345)
                out.writeString("App")
                out.writeString("2.0")
                out.writeInt32(1700000000)
                out.writeInt32(1700000500)
                out.writeString("192.0.2.1")
                out.writeString("Country")
                out.writeString("Region")
                out.toByteArray()
            } finally {
                out.cleanup()
            }
        }

        val legacyBytes = rawAuth(0x21)
        val legacy = parse(legacyBytes) { s -> TLRPC.TL_authorization.TLdeserialize(s, s.readInt32(true), true) }
        assertTrue(legacy.current && legacy.unconfirmed)
        assertFalse(legacy.sim_bind_primary)
        assertEquals("Region", legacy.region)
        assertArrayEquals(legacyBytes, legacy.wire())

        val boundBytes = rawAuth(0x41)
        val bound = parse(boundBytes) { s -> TLRPC.TL_authorization.TLdeserialize(s, s.readInt32(true), true) }
        assertTrue(bound.current && bound.sim_bind_primary)
        assertFalse(bound.unconfirmed)
        assertEquals(555L, bound.hash)
        assertEquals("Region", bound.region)
        assertArrayEquals(boundBytes, bound.wire())

        val list = TL_account.authorizations().apply {
            authorization_ttl_days = 90
            authorizations = arrayListOf(bound, legacy)
        }
        val decoded = parse(list.wire()) { s ->
            TL_account.getAuthorizations().deserializeResponse(s, s.readInt32(true), true) as TL_account.authorizations
        }
        assertEquals(90, decoded.authorization_ttl_days)
        assertEquals(listOf(true, false), decoded.authorizations.map { it.sim_bind_primary })
        assertEquals("Region", decoded.authorizations[1].region)
    }
}
