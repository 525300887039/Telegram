package org.telegram.ui.expressive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.DialogObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC

class OfflineDialogSearchTest {
    @Test
    fun oneHanCharacterStaysLocalAndWildcardsAreLiteral() {
        assertEquals("%猫%", likePattern(" 猫 "))
        assertEquals("%a\\_b\\%\\\\%", likePattern("@A_B%\\"))
        assertEquals("%%", likePattern(" @ "))
        assertFalse(cloudDialogQueryAllowed(" 猫 "))
        assertFalse(cloudDialogQueryAllowed("𠮷"))
        assertTrue(cloudDialogQueryAllowed("猫咪"))
    }

    @Test
    fun accountLoginQueryFolderAndUnreadArePartOfTheRequest() {
        val account = DialogAccount(0, 123, 4)
        val request = OfflineDialogQuery(account, "猫", 7, true)
        assertTrue(request.matches(account, " 猫 ", 7, true))
        assertFalse(request.matches(account.copy(slot = 1), "猫", 7, true))
        assertFalse(request.matches(account.copy(userId = 222), "猫", 7, true))
        assertFalse(request.matches(account.copy(loginTime = 5), "猫", 7, true))
        assertFalse(request.matches(account, "", 7, true))
        assertFalse(request.matches(account, "猫咪", 7, true))
        assertFalse(request.matches(account, "猫", 0, true))
        assertFalse(request.matches(account, "猫", 7, false))
    }

    @Test
    fun onlyTheNativeCustomFolderPredicateCanIncludeAnArchivedChatOutsideArchive() {
        assertTrue(offlineDialogInFolder(0, 0) { false })
        assertFalse(offlineDialogInFolder(0, 1) { true })
        assertTrue(offlineDialogInFolder(ARCHIVE_FOLDER_ID, 1) { false })
        assertFalse(offlineDialogInFolder(ARCHIVE_FOLDER_ID, 0) { true })
        assertFalse(offlineDialogInFolder(8, 1) { false })
        assertTrue(offlineDialogInFolder(8, 1) { true })
    }

    @Test
    fun formerMembersAndReadBansAreExcludedButReadOnlyMembershipIsEnough() {
        val readOnly = TLRPC.TL_channel().apply {
            banned_rights = TLRPC.TL_chatBannedRights().apply { send_messages = true }
        }
        assertTrue(offlineChatReadable(readOnly))
        readOnly.banned_rights.view_messages = true
        assertFalse(offlineChatReadable(readOnly))
        assertTrue(offlineChatReadable(TLRPC.TL_chat()))
        listOf(null, TLRPC.TL_chatEmpty(), TLRPC.TL_chatForbidden(), TLRPC.TL_channelForbidden(),
            TLRPC.TL_channel().apply { left = true }, TLRPC.TL_chat().apply { kicked = true },
            TLRPC.TL_chat().apply { deactivated = true },
            TLRPC.TL_chat().apply { migrated_to = TLRPC.TL_inputChannel() },
            TLRPC.TL_channel().apply { broadcast = true; in_news = true }
        ).forEach { assertFalse(offlineChatReadable(it)) }
    }

    @Test
    fun onlyThePrimaryAndActiveChannelUsernamesCanMatch() {
        val channel = TLRPC.TL_channel().apply {
            username = "First_Name"
            usernames.add(TLRPC.TL_username().apply { username = "also_here"; active = true })
            usernames.add(TLRPC.TL_username().apply { username = "reserved"; editable = true })
            usernames.add(TLRPC.TL_username().apply { username = "another"; active = true })
        }
        assertEquals(listOf("First_Name", "also_here", "another"), offlineChatUsernames(channel))
    }

    @Test
    fun doNotFollowAReassignedOrMissingSecretPartner() {
        assertEquals(42L, offlineSecretUserId(42, 42, loaded = false))
        assertEquals(42L, offlineSecretUserId(42, null, loaded = true))
        assertEquals(null, offlineSecretUserId(42, null, loaded = false))
        assertEquals(null, offlineSecretUserId(42, 43, loaded = true))
        assertEquals(null, offlineSecretUserId(null, 42, loaded = false))
        assertEquals(null, offlineSecretUserId(0, 0, loaded = true))
    }

    @Test
    fun aStoredIdDoesNotProveThatAUserOrSecretPartnerStillMatches() {
        val user = TLRPC.TL_user().apply {
            first_name = "小"
            last_name = "猫"
            username = "Owner"
            usernames.add(TLRPC.TL_username().apply { username = "Cat_Home"; active = true })
            usernames.add(TLRPC.TL_username().apply { username = "Dormant"; editable = true })
        }
        fun matches(query: String, title: String = "🔒 猫 小", preview: String? = null) =
            offlinePeerMatches(query, title, offlineUsernames(user), user, preview)
        assertTrue(matches("猫"))
        assertTrue(matches("小 猫"))
        assertTrue(matches("@owner"))
        assertTrue(matches("@cat_h"))
        assertFalse(matches("@dormant"))
        assertFalse(matches("@"))
        user.usernames.first().active = false
        user.last_name = "王"
        assertFalse(matches("@cat_h", "小王"))
        assertFalse(matches("猫", "🔒 小王"))
        assertTrue(matches("猫", "小王", "新的猫图"))
        assertFalse(matches("猫", "小王", "已撤回"))
        assertTrue(matches("𠮷", "𠮷野"))
        assertFalse(matches("%", "小王"))
    }

    @Test
    fun revisionTracksMembershipAndUnreadChangesButIgnoresTypingAvatarsAndOtherSlots() {
        fun invalidates(id: Int, mask: Int = 0, slot: Int = 1) = invalidatesOfflineDialogs(id, slot, 1, arrayOf(mask))
        for (id in listOf(NotificationCenter.dialogsNeedReload, NotificationCenter.dialogDeleted,
            NotificationCenter.folderBecomeEmpty, NotificationCenter.topicsDidLoaded, NotificationCenter.channelRightsUpdated,
            NotificationCenter.chatInfoDidLoad, NotificationCenter.dialogFiltersUnreadOnlyChanged,
            NotificationCenter.dialogsUnreadReactionsCounterChanged, NotificationCenter.encryptedChatUpdated)) {
            assertTrue(invalidates(id))
            assertFalse(invalidates(id, slot = 0))
        }
        assertTrue(invalidates(NotificationCenter.activeAccountChanged, slot = -1))
        val cosmetic = MessagesController.UPDATE_MASK_USER_PRINT or MessagesController.UPDATE_MASK_STATUS or
            MessagesController.UPDATE_MASK_AVATAR or MessagesController.UPDATE_MASK_CHAT_AVATAR
        assertFalse(invalidates(NotificationCenter.fileLoaded))
        assertFalse(invalidates(NotificationCenter.updateInterfaces, cosmetic))
        assertTrue(invalidates(NotificationCenter.updateInterfaces, cosmetic or MessagesController.UPDATE_MASK_CHAT))
        assertTrue(invalidates(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE))
    }

    @Test
    fun aLateRecheckCannotOpenAfterInvalidationOrChangingFolder() = runBlocking {
        val owner = DialogAccount(0, 123, 4)
        val view = DialogListView(query = "猫")
        val row = DialogRow(-123, "猫群", 0, false)
        val results = OfflineDialogResults(OfflineDialogQuery(owner, "猫", 0, false)).apply { rows = listOf(row) }
        val opened = mutableListOf<DialogRow>()
        val errors = mutableListOf<String>()
        var valid = true
        suspend fun attempt(reply: DialogRow?, change: () -> Unit) = withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val search = OfflineDialogSearch(owner, { valid }, recheck = { _, _ ->
                started.complete(Unit)
                release.await()
                reply
            }) { _, _ -> error("A click should check one dialog") }
            results.open(this, search, view, row, { errors.add(it) }, { opened.add(it) })
            started.await()
            change()
            release.complete(Unit)
        }
        attempt(row) { valid = false }
        valid = true
        attempt(row) { view.folderId = ARCHIVE_FOLDER_ID }
        view.folderId = 0
        assertTrue(opened.isEmpty() && errors.isEmpty())
        val fresh = row.copy(count = 3)
        attempt(fresh) {}
        assertEquals(listOf(fresh), opened)
        attempt(null) {}
        assertTrue(results.rows.isEmpty() && errors.size == 1)
        assertEquals(listOf(fresh), opened)
    }

    @Test
    fun aLiveHitNeedsNoStoredRowButMustPassTheCurrentRecheckAndWinTheClick() = runBlocking {
        val account = DialogAccount(1, 123, 4)
        val view = DialogListView(query = "猫")
        val live = DialogRow(DialogObject.makeEncryptedDialogId(9), "🔒 小王", 0, false, preview = "猫")
        val stored = DialogRow(7, "小猫", 0, false)
        val results = OfflineDialogResults(OfflineDialogQuery(account, "猫", 0, false), setOf(live.id)).apply {
            rows = listOf(stored)
        }
        val opened = mutableListOf<DialogRow>()
        val errors = mutableListOf<String>()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val search = OfflineDialogSearch(account, { true }, recheck = { _, row ->
            started.complete(Unit)
            release.await()
            row
        }, recheckLoaded = { request, row ->
            assertEquals("猫", request.text)
            assertEquals(live.id, row.id)
            when (++calls) {
                1 -> row.copy(count = 2)
                2 -> null
                else -> { view.query = "狗"; row }
            }
        }) { _, _ -> error("A click should only check its own dialog") }
        suspend fun click(row: DialogRow) = withTimeout(5_000) {
            results.open(this, search, view, row, { errors.add(it) }, { opened.add(it) })
        }
        withTimeout(5_000) {
            results.open(this, search, view, stored, { errors.add(it) }, { opened.add(it) })
            started.await()
            click(live)
            release.complete(Unit)
        }
        click(live)
        click(live)
        assertEquals(3, calls)
        assertEquals(listOf(live.copy(count = 2)), opened)
        assertEquals(1, errors.size)
        assertEquals(listOf(stored), results.rows)
    }

    @Test
    fun liveRowsWinWithoutLosingUsernameHitsBadgesOrSecretDialogIds() {
        val preview = DialogRow(1, "朋友", 0, true, preview = "有猫")
        val live = DialogRow(2, "小王", 0, false)
        val old = DialogRow(-3, "猫群", 0, false, kind = PeerKind.Group, mentions = 1)
        val secret = DialogRow(DialogObject.makeEncryptedDialogId(7), "🔒 小王", 0, false, unreadReactions = 1)
        val matches = listOf(live.copy(name = "旧名", count = 1), old, old, secret)
        fun shown(q: String, unread: Boolean = false, selecting: Boolean = false) =
            matchingDialogRows(listOf(preview, live), matches, q, unread, selecting)
        assertEquals(listOf(preview, live, old, secret), shown("猫"))
        assertEquals(listOf(preview, old, secret), shown("猫", unread = true))
        assertEquals(listOf(preview, live), shown("猫", selecting = true))
        assertEquals(listOf(preview, live), shown(""))
    }
}
