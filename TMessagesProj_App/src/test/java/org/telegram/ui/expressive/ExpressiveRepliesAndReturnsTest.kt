package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC
import java.io.File

/** Everyday defects of replies, of coming back to a chat, of shared places and contacts, and of files that are gone again. */
class ExpressiveRepliesAndReturnsTest {
    // ---- Replies ----
    private fun header(build: TLRPC.TL_messageReplyHeader.() -> Unit = {}) = TLRPC.TL_messageReplyHeader().apply { reply_to_msg_id = 5; build() }

    @Test
    fun aReplySaysWhatIsKnownOfWhatItAnswers() {
        assertEquals("晚上见", formatSpecialReplyPreview(header(), 5, "晚上见"))
        assertEquals("a number would not help", "原消息未加载", formatSpecialReplyPreview(header(), 5, null))
        assertEquals("the reply itself tells the kind", "图片", formatSpecialReplyPreview(header { reply_media = TLRPC.TL_messageMediaPhoto() }, 5, null))
        assertEquals("限时消息 #5", formatSpecialReplyPreview(header { reply_to_ephemeral = true }, 5, null))
        assertEquals("定时消息 #5", formatSpecialReplyPreview(header { reply_to_scheduled = true }, 5, null))
    }

    @Test
    fun aReplyLeadsToTheChatOfItsOriginal() {
        fun reply(build: TLRPC.TL_messageReplyHeader.() -> Unit = {}) =
            cachedMessage(TLRPC.TL_message().apply { id = 9; message = "好的"; reply_to = header(build) }, 9, 1, false, 0)
        assertEquals(PeerLink(-7, 5), reply().replied(-7))
        assertEquals(PeerLink(-8, 5), reply { reply_to_peer_id = TLRPC.TL_peerChannel().apply { channel_id = 8 } }.replied(-7))
        assertNull("only a quote is known", reply { reply_to_msg_id = 0 }.replied(-7))
        assertNull("no reply", cachedMessage(TLRPC.TL_message().apply { id = 9 }, 9, 1, false, 0).replied(-7))
    }

    @Test
    fun theChatHearsThatOriginalsCameIn() {
        fun event(vararg args: Any?) = classifyChatEvent(NotificationCenter.replyMessagesDidLoad, args, -7)
        assertEquals(ChatEventKind.Reload, event(-7L, ArrayList<Any>(), null))
        assertEquals(ChatEventKind.Ignore, event(-8L, ArrayList<Any>(), null))
        assertTrue(NotificationCenter.replyMessagesDidLoad in CHAT_OBSERVED_EVENTS)
    }

    // ---- Coming back to a chat ----
    private val club = ChatSelection(DialogAccount(0, 701, 42), -2001, "读书会", PeerKind.Group)
    private val ExpressiveNavState.chat get() = current as ExpressiveDestination.Chat

    @Test
    fun theMessageThatAChatWasOpenedForIsForTheArrivalOnly() {
        val nav = ExpressiveNavState()
        nav.openChat(club, initialAnchorId = 40)
        val arrival = nav.chat
        assertEquals(40, arrival.initialAnchorId)
        assertFalse(arrival.visit.arrived)
        arrival.visit.arrived = true

        nav.push(ExpressiveDestination.Profile(club))
        nav.pop()
        assertSame(arrival, nav.current)
        nav.openChat(club)
        assertSame("a tap on the chat that is open", arrival, nav.current)
        nav.push(ExpressiveDestination.Profile(club))
        nav.popToChatOrOpen(club)
        assertSame("back to it from its profile", arrival, nav.current)
        assertTrue(nav.chat.visit.arrived)
    }

    @Test
    fun whatLeadsToAMessageDoesSoEveryTime() {
        val nav = ExpressiveNavState()
        nav.openChat(club, initialAnchorId = 40)
        nav.chat.visit.arrived = true
        nav.openChat(club, initialAnchorId = 40)
        assertEquals(40, nav.chat.initialAnchorId)
        assertFalse("the same link once more", nav.chat.visit.arrived)
        nav.chat.visit.arrived = true

        nav.push(ExpressiveDestination.Profile(club))
        nav.popToChatOrOpen(club, autoOpenSearch = true)
        assertTrue(nav.chat.autoOpenSearch)
        assertFalse("a search from the profile", nav.chat.visit.arrived)
        nav.chat.visit.arrived = true

        nav.openChat(club.copy(initialTopicId = 3))
        assertEquals(3L, nav.chat.selection.initialTopicId)
        assertFalse("another topic", nav.chat.visit.arrived)
        assertEquals("they all stand in one place", 2, nav.backStack.size)
    }

    @Test
    fun theRailLeadsToTheSearchAndToThePlainListFromEveryPage() {
        val list = DialogListView()
        val nav = ExpressiveNavState().also { it.openChat(club) }
        nav.searchChats(list, beside = false)
        assertSame("a chat that covers the list makes way", ExpressiveDestination.Home, nav.current)
        assertTrue(list.searching)
        list.query = "读书"
        nav.openChat(club)
        nav.searchChats(list, beside = false)
        assertEquals("back to what was found", "读书", list.query)
        nav.openChat(club)
        nav.selectTab(HomeTab.Chats, list, beside = false)
        assertTrue(nav.current == ExpressiveDestination.Home && !list.searching && list.query.isEmpty())

        nav.openChat(club)
        nav.homeTab = HomeTab.Settings
        nav.searchChats(list, beside = true)
        assertEquals(HomeTab.Chats, nav.homeTab)
        assertEquals("beside the list the chat stays", club, nav.chat.selection)
        nav.selectTab(HomeTab.Contacts, list, beside = true)
        assertTrue("another page does not end a search", list.searching && nav.homeTab == HomeTab.Contacts)
        list.selectedIds = setOf(1L)
        nav.selectTab(HomeTab.Chats, list, beside = true)
        assertTrue(!list.searching && list.selectedIds.isEmpty() && nav.homeTab == HomeTab.Chats)
        list.selectedIds = setOf(1L)
        nav.searchChats(list, beside = true)
        assertTrue("nothing stays chosen behind a search", list.selectedIds.isEmpty())
    }

    // ---- Places and contacts ----
    @Test
    fun aSharedContactCanBeCalled() {
        fun contact(number: String, user: Long) = TLRPC.TL_messageMediaContact().apply { first_name = "李雷"; last_name = " "; phone_number = number; user_id = user }
        sharedContact(contact("12025550123", user = 7))!!.run {
            assertEquals("李雷", name)
            assertEquals("the number of an account comes without its plus", "+12025550123", phone)
            assertEquals(7L, userId)
        }
        assertEquals("+12025550123", sharedContact(contact("+12025550123", user = 7))!!.phone)
        assertEquals("from an address book, as it is there", "02025550123", sharedContact(contact(" 02025550123 ", user = 0))!!.phone)
        assertEquals("202-555-0123", sharedContact(contact("202-555-0123", user = 0))!!.phone)
        assertEquals("", sharedContact(contact("", user = 7))!!.phone)
        assertNull(sharedContact(TLRPC.TL_messageMediaPhoto()))
    }

    @Test
    fun aSharedPlaceIsOnAMap() {
        fun place(point: TLRPC.GeoPoint?) = sharedPlace(TLRPC.TL_messageMediaGeo().apply { geo = point })
        val place = place(TLRPC.TL_geoPoint().apply { lat = -33.8568; _long = 151.2153 })
        assertNotNull(place)
        assertEquals("geo:-33.856800,151.215300?q=-33.856800,151.215300", place!!.mapUri)
        assertEquals("https://www.openstreetmap.org/?mlat=-33.856800&mlon=151.215300#map=16/-33.856800/151.215300", place.webUri)
        assertNull(place(TLRPC.TL_geoPointEmpty()))
        assertNull(place(null))
    }

    // ---- Files that are gone again ----
    @Test
    fun aFileIsLoadedAgainOnceTheCacheWasCleared() {
        val requests = AutoDownloadRequests()
        val file = File.createTempFile("expressive", ".jpg")
        try {
            assertTrue(requests.add("0:a.jpg"))
            assertFalse("on its way", requests.add("0:a.jpg"))
            requests.loaded("0:a.jpg", file)
            assertFalse("here", requests.add("0:a.jpg"))
            assertTrue("of another account", requests.add("1:a.jpg"))
        } finally { file.delete() }
        assertTrue("gone", requests.add("0:a.jpg"))
        assertFalse("on its way again", requests.add("0:a.jpg"))
    }

    @Test
    fun aFileThatDoesNotComeIsGivenUp() {
        val requests = AutoDownloadRequests()
        repeat(AUTO_DOWNLOAD_MAX_RETRIES) { requests.add("a"); requests.failed("a", canceled = false) }
        assertTrue("the last try", requests.add("a"))
        requests.loaded("a", File("no such file")) // It was told to be here, and is not.
        assertFalse(requests.add("a"))
        requests.clear()
        assertTrue("a new beginning", requests.add("a"))
        requests.failed("a", canceled = true)
        assertFalse("somebody stopped it", requests.add("a"))
        requests.failed("b", canceled = false)
        assertTrue("nobody asked for it yet", requests.add("b"))
    }
}
