package org.telegram.ui.expressive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.DialogObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC

class OfflineDialogSearchTest {
    @Test
    fun cjkSingleCharacterQueriesAllowedAndWildcardsAreLiteral() {
        assertEquals("%猫%", likePattern(" 猫 "))
        assertEquals("%a\\_b\\%\\\\%", likePattern("@A_B%\\"))
        assertEquals("%%", likePattern(" @ "))
        assertTrue(cloudDialogQueryAllowed(" 猫 "))
        assertTrue(cloudDialogQueryAllowed("𠮷"))
        assertTrue(cloudDialogQueryAllowed("あ"))
        assertTrue(cloudDialogQueryAllowed("ア"))
        assertTrue(cloudDialogQueryAllowed("한"))
        assertTrue(cloudDialogQueryAllowed("猫咪"))
        assertTrue(cloudDialogQueryAllowed("ab"))
        assertFalse(cloudDialogQueryAllowed(""))
        assertFalse(cloudDialogQueryAllowed("   "))
        assertFalse(cloudDialogQueryAllowed("a"))
        assertFalse(cloudDialogQueryAllowed("1"))
        assertFalse(cloudDialogQueryAllowed("@"))
        assertFalse(cloudDialogQueryAllowed("😀"))

        val view = DialogListView()
        val provider = GlobalSearchProvider()
        assertTrue(CloudSearch(view, provider, "猫").offered)
        assertTrue(CloudSearch(view, provider, "𠮷").offered)
        assertFalse(CloudSearch(view, provider, "a").offered)

        val hint = dialogSearchEmptyMessage(
            trimmedQuery = "a",
            cloudSearchAvailable = true,
            cloudOffered = false,
            unread = false,
            hasRows = true,
            selectedFolderId = 0
        )
        assertTrue(hint.contains("没有匹配会话") && hint.contains("两个字符"))
        assertEquals(
            "没有匹配会话",
            dialogSearchEmptyMessage("a", cloudSearchAvailable = false, cloudOffered = false, unread = false, hasRows = true, selectedFolderId = 0)
        )
    }

    @Test
    fun accountLoginQueryAndUnreadArePartOfTheRequest() {
        val account = DialogAccount(0, 123, 4)
        val request = OfflineDialogQuery(account, "猫", true)
        assertTrue(request.matches(account, " 猫 ", true))
        assertFalse(request.matches(account.copy(slot = 1), "猫", true))
        assertFalse(request.matches(account.copy(userId = 222), "猫", true))
        assertFalse(request.matches(account.copy(loginTime = 5), "猫", true))
        assertFalse(request.matches(account, "", true))
        assertFalse(request.matches(account, "猫咪", true))
        assertFalse(request.matches(account, "猫", false))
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
    fun aLateRecheckCannotOpenAfterInvalidationOrChangingTheFilter() = runBlocking {
        val owner = DialogAccount(0, 123, 4)
        val view = DialogListView(query = "猫")
        val row = DialogRow(-123, "猫群", 0, false)
        val results = OfflineDialogResults(OfflineDialogQuery(owner, "猫", false)).apply { rows = listOf(row) }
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
        attempt(row) { view.unread = true }
        view.unread = false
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
        val results = OfflineDialogResults(OfflineDialogQuery(account, "猫", false), setOf(live.id)).apply {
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
        assertEquals(listOf(live, old, secret, preview), shown("猫"))
        assertEquals(listOf(old, secret, preview), shown("猫", unread = true))
        assertEquals(listOf(live, preview), shown("猫", selecting = true))
        assertEquals(listOf(preview, live), shown(""))
    }

    @Test
    fun whoIsCalledSoComesBeforeWhoOnlySaidSo() {
        val said = DialogRow(1, "更新通知", 0, false, preview = "Telegram 4.4 已发布")
        val news = DialogRow(-2, "Telegram News", 3, false, kind = PeerKind.Channel)
        val alsoSaid = DialogRow(3, "王明", 0, false, preview = "telegram 上说")
        val exact = DialogRow(777000, "Telegram", 0, false, preview = "New login")
        val alias = DialogRow(-5, "官方频道", 0, false, preview = "明天见", kind = PeerKind.Channel)
        val rows = listOf(said, news, alsoSaid, exact, alias, DialogRow(6, "林晓", 0, false, preview = "晚上见"))
        // What only has another name that matches is known to the storage alone, and it may answer later.
        assertEquals(listOf(exact, news, said, alsoSaid), matchingDialogRows(rows, emptyList(), "telegram", unread = false, selecting = false))
        val stored = listOf(alias.copy(preview = "@telegram"), DialogRow(-7, "旧的 Telegram 群", 0, false, kind = PeerKind.Group))
        assertEquals(listOf(exact, news, alias, stored[1], said, alsoSaid), matchingDialogRows(rows, stored, "telegram", unread = false, selecting = false))
        assertEquals(rows, matchingDialogRows(rows, stored, "", unread = false, selecting = false))
    }

    @Test
    fun cloudSearchRunsPeersAndMessagesInParallelAndIsolatesPeerFailure() = runBlocking {
        val view = DialogListView(query = "猫")
        val peersStarted = CompletableDeferred<Unit>()
        val releasePeers = CompletableDeferred<Unit>()
        val messagesDone = CompletableDeferred<Unit>()
        var peerCalls = 0
        var messageCalls = 0
        var failPeers = true
        val provider = GlobalSearchProvider(
            searchPeers = { q ->
                peerCalls++
                if (peerCalls == 1) {
                    peersStarted.complete(Unit)
                    releasePeers.await()
                }
                check(!failPeers) { "联系人搜索超时" }
                listOf(GlobalSearchPeer(-10, "猫频道 $q"))
            },
            searchMessages = { q, _, _ ->
                messageCalls++
                GlobalMessagesPage(
                    items = listOf(GlobalSearchMessage(-1, "群", messageId = 42, snippet = q)),
                    reachedEnd = true
                ).also { messagesDone.complete(Unit) }
            }
        )
        val search = CloudSearch(view, provider, "猫")
        assertTrue(search.offered)
        val job = launch { search.look(GlobalSearchTab.Messages) }
        withTimeout(5_000) {
            peersStarted.await()
            messagesDone.await()
        }
        // Messages must already be populated while peers is still blocked.
        assertEquals(1, search.messages(GlobalSearchTab.Messages)?.items?.size)
        assertTrue(search.peersLoading)
        assertFalse(search.peersLoaded)

        releasePeers.complete(Unit)
        job.join()

        assertFalse(search.peersLoading)
        assertFalse(search.peersLoaded)
        assertEquals("联系人搜索超时", search.peerError)
        assertNull(search.messageError(GlobalSearchTab.Messages))
        assertEquals(1, search.messages(GlobalSearchTab.Messages)?.items?.size)

        failPeers = false
        search.retryPeers()
        search.look(GlobalSearchTab.Messages)
        assertNull(search.peerError)
        assertTrue(search.peersLoaded)
        assertEquals(listOf(-10L), search.found?.peers?.map { it.dialogId })
        assertEquals(2, peerCalls)
        assertEquals("retrying peers must not re-fetch messages", 1, messageCalls)
    }

    @Test
    fun cloudSearchIsolatesMessageFailureAndRetriesTabOnly() = runBlocking {
        val view = DialogListView(query = "𠮷")
        var peerCalls = 0
        var messageCalls = 0
        var failMessages = true
        val provider = GlobalSearchProvider(
            searchPeers = { q ->
                peerCalls++
                listOf(GlobalSearchPeer(-20, "频道 $q"))
            },
            searchMessages = { q, _, _ ->
                messageCalls++
                check(!failMessages) { "消息搜索失败" }
                GlobalMessagesPage(listOf(GlobalSearchMessage(-2, "群", messageId = 7, snippet = q)), reachedEnd = true)
            }
        )
        val search = CloudSearch(view, provider, "𠮷")
        assertTrue(search.offered)
        search.look(GlobalSearchTab.Messages)

        assertTrue(search.peersLoaded)
        assertNull(search.peerError)
        assertEquals(listOf(-20L), search.found?.peers?.map { it.dialogId })
        assertEquals("消息搜索失败", search.messageError(GlobalSearchTab.Messages))
        assertNull(search.messages(GlobalSearchTab.Messages))

        failMessages = false
        search.retryMessages(GlobalSearchTab.Messages)
        search.look(GlobalSearchTab.Messages)

        assertNull(search.messageError(GlobalSearchTab.Messages))
        assertEquals(1, search.messages(GlobalSearchTab.Messages)?.items?.size)
        assertEquals("retrying messages must not re-fetch peers", 1, peerCalls)
        assertEquals(2, messageCalls)
    }

    @Test
    fun offlineOpenTracksOpeningDialogIdHandlesSwitchCancelAndRetryOnFailure() = runBlocking {
        val account = DialogAccount(0, 123, 4)
        val view = DialogListView(query = "猫")
        val rowA = DialogRow(-101, "猫群 A", 0, false)
        val rowB = DialogRow(-102, "猫群 B", 0, false)
        val results = OfflineDialogResults(OfflineDialogQuery(account, "猫", false)).apply {
            rows = listOf(rowA, rowB)
        }
        val opened = mutableListOf<DialogRow>()
        val errors = mutableListOf<String>()

        val startedA = CompletableDeferred<Unit>()
        val releaseA = CompletableDeferred<Unit>()
        val startedB = CompletableDeferred<Unit>()
        val releaseB = CompletableDeferred<Unit>()
        var failA = false

        val search = OfflineDialogSearch(account, { true }, recheck = { _, row ->
            when (row.id) {
                rowA.id -> {
                    if (failA) error("sqlite busy")
                    startedA.complete(Unit)
                    releaseA.await()
                    row
                }
                rowB.id -> {
                    startedB.complete(Unit)
                    releaseB.await()
                    row
                }
                else -> row
            }
        }) { _, _ -> error("not used") }

        val openScope = CoroutineScope(coroutineContext + Job())
        try {
            // 1. Tap rowA: openingDialogId moves to rowA.id.
            results.open(openScope, search, view, rowA, { errors.add(it) }, { opened.add(it) })
            withTimeout(5_000) { startedA.await() }
            assertEquals(rowA.id, results.openingDialogId)

            // 2. Tap rowB before rowA finishes: cancels rowA and moves indicator to rowB immediately.
            results.open(openScope, search, view, rowB, { errors.add(it) }, { opened.add(it) })
            assertEquals(rowB.id, results.openingDialogId)
            releaseA.complete(Unit)
            withTimeout(5_000) { startedB.await() }
            assertEquals(rowB.id, results.openingDialogId)

            // 3. Complete rowB: indicator clears and rowB opens.
            releaseB.complete(Unit)
            withTimeout(5_000) {
                while (results.openingDialogId != null) kotlinx.coroutines.delay(5)
            }
            assertEquals(listOf(rowB), opened)
            assertNull(results.failedOpenRow)

            // 4. Recheck throws exception: failedOpenRow is recorded and openingDialogId clears.
            failA = true
            results.open(openScope, search, view, rowA, { errors.add(it) }, { opened.add(it) })
            withTimeout(5_000) {
                while (results.openingDialogId != null) kotlinx.coroutines.delay(5)
            }
            assertEquals(rowA, results.failedOpenRow)
            assertEquals(1, errors.size)

            // 5. Clear failed open (Close button) clears failedOpenRow.
            results.clearFailedOpen()
            assertNull(results.failedOpenRow)

            // 6. Fail again then retry succeeds and clears failedOpenRow.
            results.open(openScope, search, view, rowA, { errors.add(it) }, { opened.add(it) })
            withTimeout(5_000) {
                while (results.openingDialogId != null) kotlinx.coroutines.delay(5)
            }
            assertEquals(rowA, results.failedOpenRow)

            failA = false
            val retryRow = checkNotNull(results.failedOpenRow)
            val immediateSearch = OfflineDialogSearch(account, { true }, recheck = { _, r -> r }) { _, _ -> error("not used") }
            results.open(openScope, immediateSearch, view, retryRow, { errors.add(it) }, { opened.add(it) })
            withTimeout(5_000) {
                while (results.openingDialogId != null) kotlinx.coroutines.delay(5)
            }
            assertNull(results.failedOpenRow)
            assertEquals(listOf(rowB, rowA), opened)
        } finally {
            openScope.cancel()
        }

        // 7. Cancelling the scope clears openingDialogId without setting failedOpenRow.
        val cancelScope = CoroutineScope(Dispatchers.Default + Job())
        val cancelStarted = CompletableDeferred<Unit>()
        val blockingSearch = OfflineDialogSearch(account, { true }, recheck = { _, r ->
            cancelStarted.complete(Unit)
            CompletableDeferred<DialogRow>().await()
            r
        }) { _, _ -> error("not used") }
        results.open(cancelScope, blockingSearch, view, rowA, { errors.add(it) }, { opened.add(it) })
        withTimeout(5_000) { cancelStarted.await() }
        assertEquals(rowA.id, results.openingDialogId)
        cancelScope.cancel()
        withTimeout(5_000) {
            while (results.openingDialogId != null) kotlinx.coroutines.delay(5)
        }
        assertNull(results.openingDialogId)
        assertNull(results.failedOpenRow)
    }
}
