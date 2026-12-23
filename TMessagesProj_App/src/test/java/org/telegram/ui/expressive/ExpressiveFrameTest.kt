package org.telegram.ui.expressive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is around the pages: which of them stand on each other, what the search finds, and links. */
class ExpressiveFrameTest {
    private val account = DialogAccount(0, 101, 7)
    private fun chat(id: Long, topic: Long = 0L) = ChatSelection(account, id, "会话 $id", PeerKind.Group, initialTopicId = topic)
    private val ExpressiveNavState.open: List<Any> get() = backStack.drop(1).map { (it as? ExpressiveDestination.Chat)?.selection?.dialogId ?: it }

    @Test
    fun whatIsChosenInTheListTakesThePlaceOfWhatIsOpen() {
        val nav = ExpressiveNavState()
        nav.openFromList(chat(-1))
        nav.push(ExpressiveDestination.Profile(chat(-1)))
        nav.openFromList(chat(-2))
        assertEquals("one back leads out of it", listOf<Any>(-2L), nav.open)

        val open = nav.current
        nav.push(ExpressiveDestination.Profile(chat(-2)))
        nav.openFromList(chat(-2))
        assertSame("the chat that is open there is only uncovered", open, nav.current)
        nav.openFromList(chat(-2), initialAnchorId = 40)
        assertEquals("a message that was found in it", 40, (nav.current as ExpressiveDestination.Chat).initialAnchorId)

        nav.openFromList(ExpressiveDestination.SettingsSub(SettingsSubSection.Proxy))
        nav.openFromList(ExpressiveDestination.SettingsSub(SettingsSubSection.Folders))
        assertEquals(listOf<Any>(ExpressiveDestination.SettingsSub(SettingsSubSection.Folders)), nav.open)

        nav.homeTab = HomeTab.Settings
        nav.selectTab(HomeTab.Chats, null, beside = true)
        assertEquals("a page of settings belongs to the settings", emptyList<Any>(), nav.open)
        nav.openFromList(chat(-1))
        nav.selectTab(HomeTab.Contacts, null, beside = true)
        assertEquals("a chat stays beside any list", listOf<Any>(-1L), nav.open)
    }

    @Test
    fun aMessageOutOfAPageIsShownOverIt() {
        val nav = ExpressiveNavState()
        nav.openChat(chat(-1))
        val rank = ExpressiveDestination.ReactionRank(chat(-1))
        nav.push(rank)
        val kept = nav.memoryOf(rank)
        kept.keep("list") { "loaded" }
        nav.openMessage(chat(-1), 40)
        assertEquals(40, (nav.current as ExpressiveDestination.Chat).initialAnchorId)
        nav.memoryOf(nav.current)
        nav.pop()
        assertSame("back to the page, not past it", rank, nav.current)
        assertEquals("with what it had loaded", "loaded", nav.memoryOf(rank).keep("list") { "again" })
        nav.pop()
        nav.memoryOf(nav.current)
        assertFalse("a closed page keeps nothing", nav.remembers(kept))
        nav.push(rank)
        assertNotSame(kept, nav.memoryOf(rank))
    }

    @Test
    fun theOpenChatIsFoundAgainAfterTheSystemClosedTheApp() {
        val nav = ExpressiveNavState()
        assertNull(nav.wayToOpenChat())
        nav.push(ExpressiveDestination.SettingsSub(SettingsSubSection.Proxy))
        assertNull("only a chat is worth it", nav.wayToOpenChat())
        nav.openFromList(chat(-5, topic = 12))
        nav.push(ExpressiveDestination.Profile(chat(-5)))
        val way = checkNotNull(nav.wayToOpenChat())
        assertEquals(listOf<Any?>(0, -5L, 12L, account.key), listOf(way.accountSlot, way.dialogId, way.topicId, way.accountKey))
        assertTrue(way.matches(account))
        assertFalse("not in another account", way.matches(account.copy(userId = 5)))
    }

    @Test
    fun aSnippetBeginsWhereTheWordsAre() {
        fun marked(text: String, query: String) = snippetOf(text, query).let { snippet -> snippet.text to snippet.marks.map { snippet.text.substring(it) } }
        assertEquals("明天见" to listOf("明天"), marked("明天见", "明天"))
        val long = "这是一段很长的开头，后面才说到正事。" + "周末去爬山，记得带水。"
        val (text, marks) = marked(long, "爬山")
        assertTrue(text, text.startsWith("…") && text.indexOf("爬山") in 1..13 && text.endsWith("记得带水。"))
        assertEquals(listOf("爬山"), marks)
        assertEquals("whatever its case, and every time", listOf("Kotlin", "kotlin"), marked("Kotlin 和 kotlin", "KOTLIN").second)
        assertEquals("the words of it, if not all of it", listOf("水", "爬山"), marked("带水，去爬山", "爬山 水").second)
        assertEquals("the server found it by something else", long to emptyList<String>(), marked(long, "文件名"))
        val faces = "😀".repeat(20) + "找到"
        assertTrue("no half of a character", marked(faces, "找到").first.drop(1).let { it.isNotEmpty() && !it[0].isLowSurrogate() })
    }

    @Test
    fun aLongListOnlyBeginsAboveTheMessages() {
        assertEquals(listOf(1, 2, 3, 4), (1..12).toList().firstOnes(4, all = false))
        assertEquals("one more needs no button", 5, (1..5).toList().firstOnes(4, all = false).size)
        assertEquals(12, (1..12).toList().firstOnes(4, all = true).size)
    }

    private class Server {
        val asked = ArrayList<String>()
        var failing = false
        val provider = GlobalSearchProvider(
            searchPeers = { asked += "peers $it"; listOf(GlobalSearchPeer(-5, it)) },
            searchMessages = { query, tab, cursor ->
                asked += "$tab ${cursor?.offsetId ?: 0}"
                check(!failing) { "没有网络" }
                val id = (cursor?.offsetId ?: 100) - 1
                GlobalMessagesPage(listOf(GlobalSearchMessage(-1, "群", messageId = id, snippet = query)), GlobalMessageCursor(offsetId = id).takeIf { id > 98 }, id <= 98)
            }
        )
    }

    @Test
    fun whatTheServerFoundBelongsToOneSearchAndStaysForIt() = runBlocking {
        val view = DialogListView(query = "小猫")
        val server = Server()
        val search = CloudSearch(view, server.provider, "小猫")
        search.look(GlobalSearchTab.Messages)
        assertEquals(listOf("peers 小猫", "Messages 0"), server.asked)
        search.more(GlobalSearchTab.Messages)
        assertEquals("further ones follow", listOf(99, 98), search.messages(GlobalSearchTab.Messages)?.items?.map { it.messageId })
        search.more(GlobalSearchTab.Messages)
        assertEquals("that was all", 3, server.asked.size)

        search.look(GlobalSearchTab.Media)
        assertEquals("another kind asks for that only", listOf("Media 0"), server.asked.drop(3))
        assertEquals("who was found stays", listOf(-5L), search.found?.peers?.map { it.dialogId })
        search.look(GlobalSearchTab.Messages)
        CloudSearch(view, server.provider, "小猫").look(GlobalSearchTab.Media)
        assertEquals("nothing is asked twice", 4, server.asked.size)

        view.query = "小狗"
        assertFalse(search.isCurrent())
        val next = CloudSearch(view, server.provider, "小狗")
        assertNull("results of another search", next.found)
        server.failing = true
        next.look(GlobalSearchTab.Links)
        assertEquals("没有网络", next.error)
        assertEquals("the chats are there all the same", 1, next.found?.peers?.size)
        server.failing = false
        next.retry()
        next.look(GlobalSearchTab.Links)
        assertTrue(next.error == null && next.messages(GlobalSearchTab.Links)?.items?.size == 1)
        assertEquals("who was found is not asked for again", 1, server.asked.count { it == "peers 小狗" })
    }

    @Test
    fun onlyTheLastLinkOpens() = runBlocking {
        val said = ArrayList<String>()
        val links = LinkLookup(kotlinx.coroutines.CoroutineScope(coroutineContext + Dispatchers.Unconfined)) { said += it }
        val slow = CompletableDeferred<String>()
        val opened = ArrayList<String>()
        links.start("没有打开", { slow.await() }) { opened += it }
        assertTrue(links.busy)
        links.start("没有打开", { "second" }) { opened += it }
        slow.complete("first")
        assertEquals(listOf("second"), opened)
        assertFalse("done at once", links.busy)
        links.start("没有打开", { error("你还没有加入") }) { opened += "wrong" }
        assertEquals(listOf("你还没有加入"), said)
        assertFalse(links.busy)
        val another = CompletableDeferred<String>()
        links.start("没有打开", { another.await() }) { opened += it }
        links.cancel()
        another.complete("late")
        assertTrue(!links.busy && opened == listOf("second") && said.size == 1)
    }
}
