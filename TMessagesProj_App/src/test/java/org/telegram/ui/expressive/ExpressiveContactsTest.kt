package org.telegram.ui.expressive

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.saveable.SaverScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The order and the search of the contacts, the number of a new one, and what of the own profile goes to the server. */
class ExpressiveContactsTest {
    // ---- Contacts ----
    private fun contact(id: Long, name: String, expires: Int = 0, online: Boolean = false, username: String = "", phone: String = "") =
        ContactRow(id, name, username, phone, status = "很久以前上线", lastSeen = lastSeenOrder(expires, online), online = online)

    @Test
    fun whoWasHereLast_isFirst() {
        val expected = listOf(
            contact(1, "online", expires = 1_766_500_000, online = true),
            contact(2, "a minute ago", expires = 1_766_400_000),
            contact(3, "last year", expires = 1_735_000_000),
            contact(4, "recently", expires = -100),
            contact(5, "within a week", expires = -101),
            contact(6, "within a month", expires = -102),
            contact(7, "unknown")
        )
        for (order in listOf(expected.reversed(), expected.shuffled(java.util.Random(7)))) {
            assertEquals(expected.map { it.name }, sortContacts(order, ContactSort.LastSeen).map { it.name })
        }
        assertEquals("the same, whoever hides it", listOf(3, 2, 1), listOf(-1000, -1001, -1002).map { lastSeenOrder(it, online = false) })
        assertEquals("online, although the time is hidden", Int.MAX_VALUE, lastSeenOrder(-100, online = true))
    }

    @Test
    fun names_areInOrderWhateverTheirCapitals() {
        val contacts = listOf("carol", "Bob", "alice", "Dave").mapIndexed { index, name -> contact(index + 1L, name) }
        val names = listOf("alice", "Bob", "carol", "Dave")
        assertEquals(names, sortContacts(contacts, ContactSort.Name).map { it.name })
        assertEquals("of the same time, by the name", names, sortContacts(contacts, ContactSort.LastSeen).map { it.name })
        assertEquals("nobody is lost", setOf("林晓", "alice", "陈越"), sortContacts(listOf("林晓", "alice", "陈越").mapIndexed { i, name -> contact(i + 1L, name) }, ContactSort.Name).map { it.name }.toSet())
    }

    @Test
    fun secondLine_saysWhenOrElseWho() {
        assertEquals("很久以前上线", contact(1, "林晓").about)
        assertEquals("@linxiao", contact(1, "林晓", username = "linxiao").about)
        assertEquals("最近上线过", contact(1, "林晓", expires = -100, username = "linxiao").copy(status = "最近上线过").about)
    }

    @Test
    fun contacts_areFoundByNameUsernameAndNumber() {
        val lin = contact(1, "林晓", username = "linxiao", phone = "8613800138000")
        val bob = contact(2, "Bob 3", username = "builder")
        fun found(query: String) = findContacts(listOf(lin, bob), query)
        assertEquals(listOf(lin, bob), found("  "))
        assertEquals(listOf(lin), found("晓"))
        assertEquals(listOf(bob), found("BUILD"))
        assertEquals(listOf(lin), found("@linx"))
        assertEquals("the way it is written down", listOf(lin), found("+86 138-0013"))
        assertEquals("a digit can be in a name as well", listOf(lin, bob), found("3"))
        assertTrue(found("王").isEmpty())
    }

    @Test
    fun contacts_keepTheirOrderAndPlace() {
        val views = hashMapOf("0:101:1" to ContactListView(ContactSort.Name, LazyListState(37, 12)), "1:102:1" to ContactListView())
        val saved = with(contactListViewsSaver) { SaverScope { true }.save(views) }
        val restored = checkNotNull(contactListViewsSaver.restore(checkNotNull(saved)))
        assertEquals(views.keys, restored.keys)
        with(restored.getValue("0:101:1")) {
            assertEquals(ContactSort.Name, sort)
            assertEquals(37 to 12, position.firstVisibleItemIndex to position.firstVisibleItemScrollOffset)
        }
        assertEquals(ContactSort.LastSeen, restored.getValue("1:102:1").sort)
    }

    // ---- A new contact ----
    @Test
    fun number_isCompleteHoweverItWasTyped() {
        assertEquals("8613800138000", fullPhoneNumber("+86 138 0013 8000", "86"))
        assertEquals("pasted behind the code that was there", "8613800138000", fullPhoneNumber("+86 +86 138-0013-8000", "86"))
        assertEquals("another country", "442079460000", fullPhoneNumber("+86 +44 (20) 7946 0000", "86"))
        assertEquals("442079460000", fullPhoneNumber("0044 20 7946 0000", "86"))
        assertEquals("without any code", "8613800138000", fullPhoneNumber("138 0013 8000", "86"))
        assertEquals("nothing typed yet", "86", fullPhoneNumber("+86 ", "86"))
    }

    // ---- The own profile ----
    private val saved = ProfileText("林", "晓", "设计与工程", "linxiao")

    @Test
    fun profile_onlyWhatChangedIsSent() {
        assertFalse(profileChange(saved, saved).any)
        assertFalse("spaces are no change", profileChange(saved, saved.copy(first = " 林 ", about = "设计与工程 ")).any)
        assertEquals(ProfileChange("林小" to "晓", null, null), profileChange(saved, saved.copy(first = "林小")))
        assertEquals(ProfileChange(null, "你好", null), profileChange(saved, saved.copy(about = " 你好")))
        assertEquals("taken away", ProfileChange(null, "", null), profileChange(saved, saved.copy(about = "")))
        assertEquals(ProfileChange(null, null, "LinXiao"), profileChange(saved, saved.copy(username = "LinXiao")))
        assertEquals("taken away", ProfileChange(null, null, ""), profileChange(saved, saved.copy(username = "")))
    }

    @Test
    fun profile_aDescriptionThatDidNotLoadIsNotWiped() {
        val unknown = saved.copy(about = null)
        assertFalse(profileChange(unknown, unknown).any)
        assertNull(profileChange(unknown, unknown.copy(first = "林小")).about)
        assertNull("typed and taken away again", profileChange(unknown, unknown.copy(about = "")).about)
        assertEquals("新的", profileChange(unknown, unknown.copy(about = "新的")).about)
        assertNull("it came in after the page was opened", profileChange(saved, unknown).about)
    }

    @Test
    fun username_isJudgedBeforeItIsSaved() = runBlocking {
        val asked = ArrayList<String>()
        suspend fun judge(name: String, answer: () -> String?) = judgeUsername(name) { asked += it; answer() }
        assertEquals(UsernameVerdict("可以使用", usable = true), judge("lin_xiao") { null })
        assertEquals(UsernameVerdict("已被占用", usable = false), judge("telegram") { "已被占用" })
        assertTrue("a check that fails must not be in the way", judge("lin_xiao2") { throw ExpressiveRpcException(420, "FLOOD_WAIT_30") }.usable)
        assertEquals(listOf("lin_xiao", "telegram", "lin_xiao2"), asked)
        assertFalse(judge("ab") { null }.usable)
        assertFalse(judge("lin-xiao") { null }.usable)
        assertTrue("it can be given up", judge("") { null }.usable)
        assertEquals("nothing to ask the server for", 3, asked.size)
        assertTrue(checkNotNull(validateTelegramUsername("ab")).startsWith("太短"))
        assertTrue(checkNotNull(validateTelegramUsername("1ab")).startsWith("只能用"))
    }

    @Test
    fun usernameErrors_areToldInWords() {
        for (code in listOf("USERNAME_OCCUPIED", "USERNAME_INVALID", "USERNAME_PURCHASE_AVAILABLE", "USERNAME_NOT_OCCUPIED")) {
            val text = formatExpressiveRpcError(ExpressiveRpcException(400, code), "保存失败")
            assertFalse(text, "USERNAME" in text)
        }
        assertEquals("这个用户名已被占用。", formatExpressiveRpcError(ExpressiveRpcException(400, "USERNAME_OCCUPIED"), "保存失败"))
    }
}
