package org.telegram.ui.expressive

import androidx.collection.LongSparseArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.AccountInstance
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.ContactsController
import org.telegram.messenger.DialogObject
import org.telegram.messenger.MediaDataController
import org.telegram.messenger.MessagesController
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import kotlin.system.measureNanoTime

class DialogFilterSortPerformanceTest {

    private class CountingMediaDataController(account: AccountInstance) : MediaDataController(account) {
        var getDraftCalls: Int = 0

        fun putTestDraft(dialogId: Long, date: Int) {
            var threads = drafts.get(dialogId)
            if (threads == null) {
                threads = LongSparseArray()
                drafts.put(dialogId, threads)
            }
            threads.put(0L, TLRPC.TL_draftMessage().apply {
                this.date = date
                this.message = "draft-$dialogId"
            })
        }

        fun removeTestDraft(dialogId: Long) {
            drafts.remove(dialogId)
        }

        override fun getDraft(dialogId: Long, threadId: Long): TLRPC.DraftMessage? {
            getDraftCalls++
            return super.getDraft(dialogId, threadId)
        }
    }

    private class TestContactsController(account: AccountInstance) : ContactsController(account) {
        private val contactIds = HashSet<Long>()
        fun addContact(userId: Long) {
            contactIds.add(userId)
        }
        override fun isContact(userId: Long): Boolean = contactIds.contains(userId)
    }

    private class TestMessagesController(account: AccountInstance) : MessagesController(account) {
        private val mutedDialogs = HashSet<Long>()
        private val testUsers = HashMap<Long, TLRPC.User>()
        private val testChats = HashMap<Long, TLRPC.Chat>()
        private val testEncryptedChats = HashMap<Int, TLRPC.EncryptedChat>()

        fun addTestUser(user: TLRPC.User) {
            testUsers[user.id] = user
        }

        fun addTestChat(chat: TLRPC.Chat) {
            testChats[chat.id] = chat
        }

        fun addTestEncryptedChat(chat: TLRPC.EncryptedChat) {
            testEncryptedChats[chat.id] = chat
        }

        override fun getUser(id: Long?): TLRPC.User? = if (id == null) null else testUsers[id]
        override fun getChat(id: Long?): TLRPC.Chat? = if (id == null) null else testChats[id]
        override fun getEncryptedChat(id: Int?): TLRPC.EncryptedChat? = if (id == null) null else testEncryptedChats[id]

        fun setMuted(dialogId: Long, muted: Boolean) {
            if (muted) mutedDialogs.add(dialogId) else mutedDialogs.remove(dialogId)
        }

        override fun isDialogMuted(dialogId: Long, topicId: Long): Boolean = mutedDialogs.contains(dialogId)
        override fun isNewsOnlyDialog(dialogId: Long): Boolean = false
        override fun isDialogUnreadForList(dialog: TLRPC.Dialog?): Boolean {
            if (dialog == null) return false
            return dialog.unread_count > 0 || dialog.unread_mark || dialog.unread_mentions_count > 0
        }
    }

    private class TestAccount(slot: Int = 0) : AccountInstance(slot) {
        init {
            if (ApplicationLoader.applicationLoaderInstance == null) {
                ApplicationLoader.applicationLoaderInstance = ApplicationLoader()
            }
            ApplicationLoader.mainInterfacePaused = false
        }
        val testMessagesController = TestMessagesController(this)
        val testMediaDataController = CountingMediaDataController(this)
        val testContactsController = TestContactsController(this)
        val testUserConfig = UserConfig(slot).apply {
            clientUserId = 999_999L
        }

        override fun getMessagesController(): MessagesController = testMessagesController
        override fun getMediaDataController(): MediaDataController = testMediaDataController
        override fun getContactsController(): ContactsController = testContactsController
        override fun getUserConfig(): UserConfig = testUserConfig
    }

    private class ForbidContainsArrayList(initial: Collection<Long> = emptyList()) : ArrayList<Long>(initial) {
        override fun contains(element: Long): Boolean {
            throw AssertionError("ArrayList.contains must not be called on DialogFilter lists")
        }
    }

    private fun makeUserDialog(mc: TestMessagesController, userId: Long, date: Int, contact: Boolean = true): TLRPC.TL_dialog {
        mc.addTestUser(TLRPC.TL_user().apply {
            id = userId
            username = ""
            this.contact = contact
        })
        return TLRPC.TL_dialog().apply {
            id = userId
            last_message_date = date
            unread_count = 1
        }.also {
            mc.dialogs_dict.put(userId, it)
        }
    }

    @Test
    fun includesDialogAndAlwaysShowNeverCallArrayListContainsAndSyncOnDirectMutations() {
        val account = TestAccount()
        val mc = account.testMessagesController
        val d1 = makeUserDialog(mc, 101L, 1000, contact = false)
        val d2 = makeUserDialog(mc, 102L, 1001, contact = true)
        val d3 = makeUserDialog(mc, 103L, 1002, contact = false)

        val filter = MessagesController.DialogFilter().apply {
            id = 2
            flags = MessagesController.DIALOG_FILTER_FLAG_CONTACTS
        }

        // Default TrackedLongArrayList: direct .add, .remove, .set, .clear, .addAll
        assertFalse(filter.includesDialog(account, d1.id, d1))
        assertTrue(filter.includesDialog(account, d2.id, d2))

        filter.alwaysShow.add(d1.id)
        assertTrue(filter.includesDialog(account, d1.id, d1))
        assertTrue(filter.alwaysShow(account.currentAccount, d1))

        filter.neverShow.add(d2.id)
        assertFalse(filter.includesDialog(account, d2.id, d2))

        // Direct .set() on TrackedLongArrayList
        filter.alwaysShow[0] = d3.id
        assertFalse(filter.includesDialog(account, d1.id, d1))
        assertTrue(filter.includesDialog(account, d3.id, d3))

        // Direct .remove() and .clear()
        filter.neverShow.clear()
        assertTrue(filter.includesDialog(account, d2.id, d2))
        filter.alwaysShow.remove(d3.id)
        assertFalse(filter.includesDialog(account, d3.id, d3))

        // Reassign with ForbidContainsArrayList: contains() must NEVER be called
        val forbidAlways = ForbidContainsArrayList(listOf(d1.id))
        val forbidNever = ForbidContainsArrayList(listOf(d2.id))
        filter.alwaysShow = forbidAlways
        filter.neverShow = forbidNever

        assertTrue(filter.includesDialog(account, d1.id, d1))
        assertTrue(filter.alwaysShow(account.currentAccount, d1))
        assertFalse(filter.includesDialog(account, d2.id, d2))
        assertFalse(filter.includesDialog(account, d3.id, d3))

        // Subsequent direct .add() and .clear() on reassigned external list
        forbidAlways.add(d3.id)
        assertTrue(filter.includesDialog(account, d3.id, d3))
        assertTrue(filter.alwaysShow(account.currentAccount, d3))

        forbidNever.clear()
        assertTrue(filter.includesDialog(account, d2.id, d2))

        forbidAlways.clear()
        assertFalse(filter.includesDialog(account, d1.id, d1))
        assertFalse(filter.alwaysShow(account.currentAccount, d1))

        // MessagesStorage helpers: setAlwaysShow / addAlwaysShow / setNeverShow / addNeverShow
        filter.setAlwaysShow(ArrayList(listOf(d1.id)))
        filter.addAlwaysShow(d3.id)
        filter.setNeverShow(ArrayList(listOf(d2.id)))
        assertTrue(filter.includesDialog(account, d1.id, d1))
        assertTrue(filter.includesDialog(account, d3.id, d3))
        assertFalse(filter.includesDialog(account, d2.id, d2))
    }

    @Test
    fun sortDialogsAndUpdateFilterDialogsCallGetDraftAtMostOncePerDialogAndClearCache() {
        val account = TestAccount()
        val mc = account.testMessagesController
        val media = account.testMediaDataController

        val folderRow = TLRPC.TL_dialogFolder().apply { id = DialogObject.makeFolderDialogId(1) }
        mc.allDialogs.add(folderRow)

        val dialogCount = 120
        for (i in 1..dialogCount) {
            val d = makeUserDialog(mc, i.toLong(), 10_000 + ((i * 53) % 500), contact = true)
            if (i % 4 == 0) {
                media.putTestDraft(d.id, d.last_message_date + 1000)
            }
            mc.allDialogs.add(d)
        }

        val f1 = MessagesController.DialogFilter().apply {
            id = 2
            flags = MessagesController.DIALOG_FILTER_FLAG_CONTACTS
        }
        val f2 = MessagesController.DialogFilter().apply {
            id = 3
            flags = 0
            for (i in 1..40) addAlwaysShow(i.toLong())
        }
        mc.selectedDialogFilter[0] = f1
        mc.selectedDialogFilter[1] = f2

        // 1. sortDialogs: getDraft runs at most once per non-folder dialog
        media.getDraftCalls = 0
        mc.sortDialogs(null)
        assertTrue(
            "Expected getDraft calls <= $dialogCount, got ${media.getDraftCalls}",
            media.getDraftCalls <= dialogCount
        )

        // 2. updateFilterDialogs: does NOT mutate allDialogs order and calls getDraft <= filter.dialogs.size
        mc.allDialogs.reverse()
        val snapshotBefore = mc.allDialogs.map { it.id }
        media.getDraftCalls = 0
        mc.updateFilterDialogs(f2)
        val snapshotAfter = mc.allDialogs.map { it.id }
        assertEquals("updateFilterDialogs must not mutate or re-sort allDialogs", snapshotBefore, snapshotAfter)
        assertEquals(40, f2.dialogs.size)
        assertTrue(
            "Expected getDraft calls <= ${f2.dialogs.size}, got ${media.getDraftCalls}",
            media.getDraftCalls <= f2.dialogs.size
        )

        // 3. No stale draft timestamps leak after sort completes:
        // Update draft on dialog 1 to be newest, then verify sortDialogsList reflects it immediately.
        media.putTestDraft(1L, 999_999)
        val subset = ArrayList<TLRPC.Dialog>(listOf(mc.dialogs_dict.get(2L)!!, mc.dialogs_dict.get(1L)!!))
        media.getDraftCalls = 0
        mc.sortDialogsList(subset)
        assertEquals(1L, subset[0].id)
        assertEquals(2L, subset[1].id)
        assertTrue(media.getDraftCalls <= 2)

        // Remove draft on dialog 1 and verify comparator fallback outside sortDialogs reflects removal
        media.removeTestDraft(1L)
        val comparatorField = MessagesController::class.java.getDeclaredField("dialogComparator")
        comparatorField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val comparator = comparatorField.get(mc) as Comparator<TLRPC.Dialog>
        val d1 = mc.dialogs_dict.get(1L)!!
        val d2 = mc.dialogs_dict.get(2L)!!
        d1.last_message_date = 100
        d2.last_message_date = 200
        assertTrue("Comparator fallback should pick up draft removal", comparator.compare(d1, d2) > 0)
    }

    @Test
    fun orderingMatchesReferenceOracleAcrossPinnedDraftsArchivedEncryptedAndCommunity() {
        val account = TestAccount()
        val mc = account.testMessagesController
        val media = account.testMediaDataController

        // 1. Archive folder row (TL_dialogFolder)
        val folderRow = TLRPC.TL_dialogFolder().apply { id = DialogObject.makeFolderDialogId(1) }

        // 2. Globally pinned users
        val pinnedHigh = makeUserDialog(mc, 1L, 100).apply { pinned = true; pinnedNum = 20 }
        val pinnedLow = makeUserDialog(mc, 2L, 500).apply { pinned = true; pinnedNum = 10 }

        // 3. Regular users with drafts (newer and older than last_message_date) and ties
        val userWithNewDraft = makeUserDialog(mc, 3L, 200)
        media.putTestDraft(3L, 900)
        val userWithOldDraft = makeUserDialog(mc, 4L, 600)
        media.putTestDraft(4L, 150)
        val userTieA = makeUserDialog(mc, 5L, 400)
        val userTieB = makeUserDialog(mc, 6L, 400)

        // 4. Archived dialog
        val archivedUser = makeUserDialog(mc, 7L, 800).apply { folder_id = 1 }

        // 5. Encrypted dialog whose partner user is in alwaysShow
        val secretPartnerId = 8L
        mc.addTestUser(TLRPC.TL_user().apply { id = secretPartnerId; username = ""; contact = false })
        mc.addTestEncryptedChat(TLRPC.TL_encryptedChat().apply { id = 77; user_id = secretPartnerId })
        val encryptedDialog = TLRPC.TL_dialog().apply {
            id = DialogObject.makeEncryptedDialogId(77L)
            last_message_date = 700
            unread_count = 1
        }
        mc.dialogs_dict.put(encryptedDialog.id, encryptedDialog)

        // 6. Broadcast channel (cannot forward without admin+canPost) vs group (can forward)
        val channelId = 500L
        mc.addTestChat(TLRPC.TL_channel().apply {
            id = channelId
            username = ""
            broadcast = true
            megagroup = false
        })
        val channelDialog = TLRPC.TL_dialog().apply {
            id = -channelId
            flags = 1
            peer = TLRPC.TL_peerChannel().apply { channel_id = channelId }
            last_message_date = 750
            unread_count = 1
        }
        mc.dialogs_dict.put(channelDialog.id, channelDialog)

        // 7. Collapsed and uncollapsed community rows
        val collapsedCommunityId = 600L
        mc.addTestChat(TLRPC.TL_community().apply {
            id = collapsedCommunityId
            username = ""
            collapsed_in_dialogs = true
        })
        val collapsedCommunityDialog = TLRPC.TL_dialogCommunity().apply {
            community_id = collapsedCommunityId
            id = -collapsedCommunityId
            last_message_date = 650
            unread_count = 1
        }
        mc.dialogs_dict.put(collapsedCommunityDialog.id, collapsedCommunityDialog)

        val expandedCommunityId = 601L
        mc.addTestChat(TLRPC.TL_community().apply {
            id = expandedCommunityId
            username = ""
            collapsed_in_dialogs = false
        })
        val expandedCommunityDialog = TLRPC.TL_dialogCommunity().apply {
            community_id = expandedCommunityId
            id = -expandedCommunityId
            last_message_date = 950
            unread_count = 1
        }
        mc.dialogs_dict.put(expandedCommunityDialog.id, expandedCommunityDialog)

        val initialDialogs = listOf(
            userTieA,
            archivedUser,
            channelDialog,
            pinnedLow,
            encryptedDialog,
            userWithOldDraft,
            folderRow,
            collapsedCommunityDialog,
            userWithNewDraft,
            pinnedHigh,
            expandedCommunityDialog,
            userTieB
        )
        mc.allDialogs.addAll(initialDialogs)

        val filter0 = MessagesController.DialogFilter().apply {
            id = 2
            flags = MessagesController.DIALOG_FILTER_FLAG_ALL_CHATS or MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED
            addAlwaysShow(secretPartnerId)
            pinnedDialogs.put(userWithOldDraft.id, 1)
            pinnedDialogs.put(pinnedLow.id, 0)
        }
        val filter1 = MessagesController.DialogFilter().apply {
            id = 3
            flags = MessagesController.DIALOG_FILTER_FLAG_CONTACTS
            addNeverShow(userTieB.id)
            addAlwaysShow(archivedUser.id)
        }
        mc.selectedDialogFilter[0] = filter0
        mc.selectedDialogFilter[1] = filter1

        // Reference oracle (exact original semantics)
        fun effectiveDate(d: TLRPC.Dialog): Long =
            DialogObject.getLastMessageOrDraftDate(d, media.getDraft(d.id, 0))

        val oracleAllComparator = Comparator<TLRPC.Dialog> { a, b ->
            when {
                a is TLRPC.TL_dialogFolder && b !is TLRPC.TL_dialogFolder -> -1
                a !is TLRPC.TL_dialogFolder && b is TLRPC.TL_dialogFolder -> 1
                !a.pinned && b.pinned -> 1
                a.pinned && !b.pinned -> -1
                a.pinned -> when {
                    a.pinnedNum < b.pinnedNum -> 1
                    a.pinnedNum > b.pinnedNum -> -1
                    else -> 0
                }
                else -> {
                    val d1 = effectiveDate(a)
                    val d2 = effectiveDate(b)
                    when {
                        d1 < d2 -> 1
                        d1 > d2 -> -1
                        else -> 0
                    }
                }
            }
        }

        fun oracleFilter(input: List<TLRPC.Dialog>, f: MessagesController.DialogFilter): Pair<List<Long>, List<Long>> {
            val comp = Comparator<TLRPC.Dialog> { a, b ->
                val p1 = f.pinnedDialogs.get(a.id, Int.MIN_VALUE)
                val p2 = f.pinnedDialogs.get(b.id, Int.MIN_VALUE)
                when {
                    a is TLRPC.TL_dialogFolder && b !is TLRPC.TL_dialogFolder -> -1
                    a !is TLRPC.TL_dialogFolder && b is TLRPC.TL_dialogFolder -> 1
                    p1 == Int.MIN_VALUE && p2 != Int.MIN_VALUE -> 1
                    p1 != Int.MIN_VALUE && p2 == Int.MIN_VALUE -> -1
                    p1 != Int.MIN_VALUE -> when {
                        p1 > p2 -> 1
                        p1 < p2 -> -1
                        else -> 0
                    }
                    else -> {
                        val d1 = effectiveDate(a)
                        val d2 = effectiveDate(b)
                        when {
                            d1 < d2 -> 1
                            d1 > d2 -> -1
                            else -> 0
                        }
                    }
                }
            }
            val sorted = input.sortedWith(comp)
            val matched = ArrayList<TLRPC.Dialog>()
            val forward = ArrayList<TLRPC.Dialog>()
            for (d in sorted) {
                val isCommunity = d is TLRPC.TL_dialogCommunity
                if (d is TLRPC.TL_dialog || isCommunity) {
                    var did = d.id
                    if (isCommunity) {
                        val comm = mc.getChat(-did)
                        if (comm != null && !comm.collapsed_in_dialogs) continue
                    }
                    if (DialogObject.isEncryptedDialog(did)) {
                        val ec = mc.getEncryptedChat(DialogObject.getEncryptedChatId(did))
                        if (ec != null) did = ec.user_id
                    }
                    if (f.includesDialog(account, did, d)) {
                        matched.add(d)
                        if (mc.canAddToForward(d)) forward.add(d)
                    }
                }
            }
            return matched.map { it.id } to forward.map { it.id }
        }

        // checkCollapsedDialogsInCommunity removes uncollapsed TL_dialogCommunity from allDialogs
        val expectedPostCommunity = initialDialogs.filter { it !== expandedCommunityDialog }
        val expectedAllIds = expectedPostCommunity.sortedWith(oracleAllComparator).map { it.id }
        val (expectedF0Dialogs, expectedF0Forward) = oracleFilter(expectedPostCommunity, filter0)
        val (expectedF1Dialogs, expectedF1Forward) = oracleFilter(expectedPostCommunity, filter1)

        mc.sortDialogs(null)

        assertEquals(expectedAllIds, mc.allDialogs.map { it.id })
        assertEquals(expectedF0Dialogs, filter0.dialogs.map { it.id })
        assertEquals(expectedF0Forward, filter0.dialogsForward.map { it.id })
        assertEquals(expectedF1Dialogs, filter1.dialogs.map { it.id })
        assertEquals(expectedF1Forward, filter1.dialogsForward.map { it.id })

        // Verify broadcast channel was included in filter0.dialogs but excluded from filter0.dialogsForward
        assertTrue(filter0.dialogs.any { it.id == channelDialog.id })
        assertFalse(filter0.dialogsForward.any { it.id == channelDialog.id })
        // Verify encrypted dialog matched via secretPartnerId
        assertTrue(filter0.dialogs.any { it.id == encryptedDialog.id })
        assertTrue(filter0.dialogsForward.any { it.id == encryptedDialog.id })
        // Verify archived dialog excluded from filter0 (EXCLUDE_ARCHIVED) but included in filter1 (alwaysShow)
        assertFalse(filter0.dialogs.any { it.id == archivedUser.id })
        assertTrue(filter1.dialogs.any { it.id == archivedUser.id })

        // Also verify updateFilterDialogs produces identical order without mutating allDialogs
        val extraFilter = MessagesController.DialogFilter().apply {
            id = 4
            flags = MessagesController.DIALOG_FILTER_FLAG_ALL_CHATS or MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED
            addAlwaysShow(secretPartnerId)
            pinnedDialogs.put(userWithOldDraft.id, 1)
            pinnedDialogs.put(pinnedLow.id, 0)
        }
        val allBeforeUpdate = mc.allDialogs.map { it.id }
        mc.updateFilterDialogs(extraFilter)
        assertEquals(allBeforeUpdate, mc.allDialogs.map { it.id })
        assertEquals(expectedF0Dialogs, extraFilter.dialogs.map { it.id })
        assertEquals(expectedF0Forward, extraFilter.dialogsForward.map { it.id })
    }

    private fun buildSyntheticDataset(
        dialogCount: Int = 1_000,
        folderCount: Int = 20,
        peersPerFolder: Int = 200
    ): Triple<TestAccount, List<TLRPC.Dialog>, List<MessagesController.DialogFilter>> {
        val account = TestAccount()
        val mc = account.testMessagesController
        val media = account.testMediaDataController
        val dialogs = ArrayList<TLRPC.Dialog>(dialogCount)

        for (i in 1..dialogCount) {
            val isUser = i % 2 == 0
            val dialogId = if (isUser) i.toLong() else -i.toLong()
            val d = TLRPC.TL_dialog().apply {
                id = dialogId
                last_message_date = 1_700_000_000 + ((i * 7919) % 100_000)
                unread_count = if (i % 3 != 0) (i % 5) + 1 else 0
                pinned = i <= 10
                pinnedNum = if (i <= 10) 100 - i else 0
                folder_id = if (i % 17 == 0) 1 else 0
            }
            if (isUser) {
                val u = TLRPC.TL_user().apply {
                    id = dialogId
                    username = ""
                    contact = i % 4 == 0
                    bot = i % 10 == 0
                }
                mc.addTestUser(u)
            } else {
                val c = TLRPC.TL_chat().apply {
                    id = -dialogId
                    title = "Group $i"
                    username = ""
                }
                mc.addTestChat(c)
            }
            if (i % 5 == 0) {
                media.putTestDraft(dialogId, d.last_message_date + 500)
            }
            mc.dialogs_dict.put(dialogId, d)
            mc.allDialogs.add(d)
            dialogs.add(d)
        }

        val filters = ArrayList<MessagesController.DialogFilter>(folderCount)
        for (f in 0 until folderCount) {
            val filter = MessagesController.DialogFilter().apply {
                id = f + 2
                name = "Folder $f"
                flags = MessagesController.DIALOG_FILTER_FLAG_CONTACTS or
                    MessagesController.DIALOG_FILTER_FLAG_GROUPS or
                    MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED
            }
            val start = (f * 37) % dialogCount
            for (p in 0 until peersPerFolder) {
                val idx = (start + p) % dialogCount
                val did = dialogs[idx].id
                if (p < peersPerFolder / 2) {
                    filter.addAlwaysShow(did)
                } else {
                    filter.addNeverShow(did)
                }
                if (p < 5) {
                    filter.pinnedDialogs.put(did, p)
                }
            }
            filters.add(filter)
        }

        mc.selectedDialogFilter[0] = filters[0]
        mc.selectedDialogFilter[1] = filters[1]
        return Triple(account, dialogs, filters)
    }

    @Test
    fun benchmarkBadgeCountingAndSortDialogs() {
        val (account, dialogs, filters) = buildSyntheticDataset(
            dialogCount = 1_000,
            folderCount = 20,
            peersPerFolder = 200
        )
        val mc = account.testMessagesController
        val badges = DialogListBadges(account)

        // Warmup
        repeat(20) {
            for (filter in filters) {
                badges.count(dialogs, filter)
            }
            mc.sortDialogs(null)
        }

        // Benchmark DialogListBadges.count across 20 folders x 1,000 dialogs (10 pulses)
        var totalUnread = 0
        val badgeNanos = measureNanoTime {
            repeat(10) {
                for (filter in filters) {
                    totalUnread += badges.count(dialogs, filter)
                }
            }
        }

        // Benchmark sortDialogs (20 calls) with draft lookup count tracking
        account.testMediaDataController.getDraftCalls = 0
        val sortNanos = measureNanoTime {
            repeat(20) {
                mc.allDialogs.reverse()
                mc.sortDialogs(null)
            }
        }
        val draftCallsPerSort = account.testMediaDataController.getDraftCalls / 20

        println(
            "BENCHMARK DialogListBadges.count (10 pulses x 20 folders x 1000 dialogs): " +
                String.format("%.2f ms (%.3f ms/pulse), totalUnread=%d", badgeNanos / 1e6, badgeNanos / 1e7, totalUnread)
        )
        println(
            "BENCHMARK sortDialogs (20 calls x 1000 dialogs, 2 active filters): " +
                String.format("%.2f ms (%.3f ms/call), getDraftCalls/sort=%d", sortNanos / 1e6, sortNanos / 2e7, draftCallsPerSort)
        )

        assertTrue(totalUnread > 0)
        assertEquals(1_000, mc.allDialogs.size)
        assertFalse(filters[0].dialogs.isEmpty())
        assertTrue("Expected <= 1000 getDraft calls per sortDialogs, got $draftCallsPerSort", draftCallsPerSort <= 1_000)
    }
}
