package org.telegram.ui.expressive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileAndGroupTest {

    @Test
    fun onlyKindsOfWhichThereIsSomethingAreOffered() {
        assertEquals(listOf(SharedMediaTab.Media), sharedTabs(null))
        assertEquals(SharedMediaTab.entries.toList(), sharedTabs(emptyMap()))
        val counts = mapOf(SharedMediaTab.Music to 1, SharedMediaTab.Media to 0, SharedMediaTab.Files to 3)
        assertEquals(listOf(SharedMediaTab.Files, SharedMediaTab.Music), sharedTabs(counts))
        assertEquals(emptyList<SharedMediaTab>(), sharedTabs(mapOf(SharedMediaTab.Media to 0)))
    }

    private fun page(vararg ids: Int, end: Boolean = false) =
        SharedMediaPage(ids.map { SharedMediaItem(it, SharedMediaTab.Media, "图片 $it") }, if (end) 0 else ids.last(), end)

    @Test
    fun olderMediaFollowWithoutRepeats() {
        val all = page(9, 8, 7).withOlder(page(7, 6, 5)).withOlder(page(4, end = true))
        assertEquals(listOf(9, 8, 7, 6, 5, 4), all.items.map { it.messageId })
        assertTrue(all.reachedEnd)
    }

    @Test
    fun theSameMediaAgainAreTheEnd() {
        val all = page(9, 8, 7).withOlder(page(9, 8, 7))
        assertEquals(3, all.items.size)
        assertTrue(all.reachedEnd)
    }

    @Test
    fun linksSayWhereTheyLead() {
        assertEquals("example.com", linkHost("www.example.com/a/b?c=d"))
        assertEquals("t.me", linkHost("t.me?start=1"))
    }

    @Test
    fun rowsGoOnUntilNothingNewComes() = runBlocking<Unit> {
        val list = RowList<Int> { it }
        val asked = ArrayList<Int>()
        suspend fun load() = list.load("all") { known -> asked += known.size; listOf(1, 2, 3, 4, 5).drop(known.size).take(2) }
        load()
        assertEquals(listOf(1, 2), list.rows)
        assertTrue(list.more)
        repeat(3) { load() }
        assertEquals(listOf(1, 2, 3, 4, 5), list.rows)
        assertFalse(list.more)
        assertEquals(listOf(0, 2, 4, 5), asked)
    }

    @Test
    fun aFailureKeepsTheRowsButNotThoseOfAnotherSearch() = runBlocking<Unit> {
        val list = RowList<Int> { it }
        list.load("a") { listOf(1) }
        list.load("a") { error("没有网络") }
        assertEquals(listOf(1), list.rows)
        assertEquals("没有网络", list.error)
        list.load("b") { error("没有网络") }
        assertNull(list.rows)
    }

    @Test
    fun aRowThatIsTakenAwayWhileOthersLoadStaysAway() = runBlocking<Unit> {
        val list = RowList<Int> { it }
        list.load("a") { listOf(1, 2, 3) }
        val page = CompletableDeferred<List<Int>>()
        val loading = launch { list.load("a") { page.await() } }
        yield()
        list.rows = list.rows.orEmpty() - 2
        page.complete(listOf(4))
        loading.join()
        assertEquals(listOf(1, 3, 4), list.rows)
    }

    @Test
    fun whoeverDoesNotManageAGroupOnlySeesWhoIsThere() {
        assertEquals(listOf(ManageSection.Members), manageSections(ManagePermissions(canAddUsers = true, isForum = true)))
        assertEquals(listOf(ManageSection.Members, ManageSection.Topics), manageSections(ManagePermissions(isForum = true, canCreateTopic = true)))
        assertEquals(listOf(ManageSection.Members, ManageSection.Settings), manageSections(ManagePermissions(ManageRole.Admin)))
        assertEquals(
            listOf(ManageSection.Members, ManageSection.Requests, ManageSection.Topics, ManageSection.Settings, ManageSection.Invites),
            manageSections(ManagePermissions(ManageRole.Owner, canAddUsers = true, isForum = true))
        )
    }

    @Test
    fun whatCanBeDoneWithAMemberFollowsFromTheRights() {
        val member = ManagedMember(1, "林晓")
        val admin = member.copy(role = ManageRole.Admin)
        val owner = member.copy(role = ManageRole.Owner)
        val guard = ManagePermissions(ManageRole.Admin, canBlockUsers = true)
        val chief = guard.copy(canAddAdmins = true)
        for (someone in listOf(member, admin, owner)) assertTrue(memberActions(ManagePermissions(), someone).isEmpty())
        assertEquals(setOf(MemberAction.Mute, MemberAction.Remove), memberActions(guard, member))
        assertEquals(setOf(MemberAction.Release, MemberAction.Mute, MemberAction.Remove), memberActions(guard, member.copy(restricted = true)))
        assertEquals(setOf(MemberAction.Release), memberActions(chief, member.copy(restricted = true, kicked = true)))
        assertTrue(memberActions(guard, admin).isEmpty())
        assertEquals(setOf(MemberAction.Promote, MemberAction.Demote), memberActions(chief, admin))
        assertEquals(setOf(MemberAction.Promote, MemberAction.Mute, MemberAction.Remove), memberActions(chief, member))
        assertTrue(memberActions(chief, owner).isEmpty())
    }

    @Test
    fun aMemberIsInTheListsWhereTheyBelong() {
        val muted = ManagedMember(1, "林晓", restricted = true)
        assertTrue(MemberFilter.All.fits(muted) && MemberFilter.Restricted.fits(muted) && !MemberFilter.Kicked.fits(muted) && !MemberFilter.Admins.fits(muted))
        val removed = muted.copy(kicked = true)
        assertEquals(listOf(MemberFilter.Kicked), MemberFilter.entries.filter { it.fits(removed) })
    }
}
