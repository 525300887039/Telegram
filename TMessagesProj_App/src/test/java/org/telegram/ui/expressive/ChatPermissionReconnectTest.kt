package org.telegram.ui.expressive

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC

class ChatPermissionReconnectTest {
    @Test fun aClosedScreenCannotMissADisconnectWhileTheAlbumIsBeingEncoded() {
        var generation = 41L
        val state = ChatPermissions({ true }, initialReady = true, disconnectGeneration = { generation }) {}
        state.close()
        assertTrue(state.readyForSubmission)
        generation++ // The transport is already connected again and the old observer is gone.
        assertFalse(state.readyForSubmission)
        assertFalse(state.ready)
    }

    @Test fun onlyConnectedTransportsCanCheckPermissions() {
        assertTrue(permissionConnectionReady(ConnectionsManager.ConnectionStateConnected))
        assertTrue(permissionConnectionReady(ConnectionsManager.ConnectionStateUpdating))
        assertFalse(permissionConnectionReady(ConnectionsManager.ConnectionStateWaitingForNetwork))
        assertFalse(permissionConnectionReady(ConnectionsManager.ConnectionStateConnecting))
        assertFalse(permissionConnectionReady(ConnectionsManager.ConnectionStateConnectingToProxy))
        assertFalse(permissionConnectionReady(-1))
    }

    @Test fun offlineColdOpenKeepsCachedAndMissingDataOutOfTheSendPath() = runBlocking {
        for (cached in listOf(false, true)) {
            val checks = mutableListOf<Boolean>()
            val state = ChatPermissions({ true }, initialReady = cached, initiallyConnected = false) { checks += it }
            assertFalse(state.onConnection(active = true, connected = false))
            state.load(1)
            assertFalse(state.ready || state.loading)
            assertNull(state.error)
            assertEquals(CHAT_PERMISSION_WAITING, state.sendRestriction())
            assertTrue(checks.isEmpty())
            assertTrue(state.onConnection(active = true, connected = true))
            assertEquals(CHAT_PERMISSION_CHECKING, state.sendRestriction())
            state.load()
            assertEquals(listOf(true), checks)
            assertTrue(state.ready)
            assertNull(state.sendRestriction())
            assertFalse(state.onConnection(active = true, connected = true))
        }
    }

    @Test fun aBackgroundReconnectWaitsForReturnAndCannotFallBackToStaleCacheOnError() = runBlocking {
        val checks = mutableListOf<Boolean>()
        val state = ChatPermissions({ true }, initialReady = true) { refresh ->
            checks += refresh
            if (checks.size == 1) error("核对失败")
        }
        assertFalse(state.onConnection(active = true, connected = true))
        assertNull(state.sendRestriction())
        state.pause()
        assertFalse(state.onConnection(active = false, connected = false))
        assertFalse(state.onConnection(active = false, connected = true))
        state.load()
        assertTrue(checks.isEmpty())
        assertTrue(state.onConnection(active = true, connected = true))
        state.load()
        assertEquals("核对失败", state.sendRestriction())
        assertFalse(state.ready)
        assertFalse(state.onConnection(active = true, connected = true))
        state.load()
        assertEquals(listOf(true, true), checks)
        assertNull(state.error)
        assertNull(state.sendRestriction())
    }

    @Test fun lateFailureCannotEndTheNewCheckOrOverwriteItsResult() = runBlocking {
        val old = CompletableDeferred<Unit>()
        val fresh = CompletableDeferred<Unit>()
        val checks = mutableListOf<Boolean>()
        val state = ChatPermissions({ true }) { refresh ->
            checks += refresh
            if (refresh) fresh.await() else withContext(NonCancellable) {
                old.await()
                error("过期的错误")
            }
        }
        assertTrue(state.onConnection(active = true, connected = true))
        val first = launch(start = CoroutineStart.UNDISPATCHED) { state.load() }
        assertFalse(state.onConnection(active = true, connected = false))
        assertEquals(CHAT_PERMISSION_WAITING, state.sendRestriction())
        assertTrue(state.onConnection(active = true, connected = true))
        val second = launch(start = CoroutineStart.UNDISPATCHED) { state.load() }
        old.complete(Unit)
        first.join()
        assertTrue(state.loading)
        assertNull(state.error)
        assertEquals(CHAT_PERMISSION_CHECKING, state.sendRestriction())
        fresh.complete(Unit)
        second.join()
        assertEquals(listOf(false, true), checks)
        assertNull(state.sendRestriction())
        assertFalse(state.loading)
    }

    @Test fun offlineEmojiInsertionIsLocalAndPanelSendsNeedAFreshTap() = runBlocking {
        val state = ChatPermissions({ true }, initialReady = true, initiallyConnected = false) {}
        val picked = mutableListOf<String>()
        val sent = mutableListOf<Pair<MediaKind, Int>>()
        val provider = StickerPanelProvider(
            emojiPicked = { picked += it },
            sendSticker = { _, reply -> sent += MediaKind.Sticker to reply },
            sendGif = { _, reply -> sent += MediaKind.Gif to reply }
        ).withSendPermission { state.sendRestriction() }
        val sticker = StickerChoice(1, "笑", "笑脸")
        val gif = GifChoice(2, "动图")
        provider.emojiPicked("笑")
        assertEquals(listOf("笑"), picked)
        assertEquals(CHAT_PERMISSION_WAITING, runCatching { provider.sendSticker(sticker, 7) }.exceptionOrNull()?.message)
        assertEquals(CHAT_PERMISSION_WAITING, runCatching { provider.sendGif(gif, 8) }.exceptionOrNull()?.message)
        assertTrue(state.onConnection(active = true, connected = true))
        state.load()
        assertTrue(sent.isEmpty())
        provider.sendSticker(sticker, 7)
        provider.sendGif(gif, 8)
        assertEquals(listOf(MediaKind.Sticker to 7, MediaKind.Gif to 8), sent)
    }

    @Test fun aLateSuccessCannotReviveTheCacheAfterTheNewCheckFailed() = runBlocking {
        val old = CompletableDeferred<Unit>()
        val state = ChatPermissions({ true }) { refresh ->
            if (refresh) error("话题已删除或不可访问。")
            withContext(NonCancellable) { old.await() }
        }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { state.load() }
        assertFalse(state.onConnection(active = true, connected = false))
        assertTrue(state.onConnection(active = true, connected = true))
        state.load()
        old.complete(Unit)
        first.join()
        assertFalse(state.ready || state.loading)
        assertEquals("话题已删除或不可访问。", state.sendRestriction())
    }

    @Test fun retryIsCancelledOnDisconnectAndAClosedOrReplacedChatCannotUnlock() = runBlocking {
        var current = true
        val cancelled = CompletableDeferred<Unit>()
        var calls = 0
        val state = ChatPermissions({ current }) {
            when (++calls) {
                1 -> error("稍后重试")
                2 -> try { awaitCancellation() } finally { cancelled.complete(Unit) }
                else -> current = false
            }
        }
        state.load()
        assertEquals("稍后重试", state.error)
        val retry = launch(start = CoroutineStart.UNDISPATCHED) { state.load() }
        assertFalse(state.onConnection(active = true, connected = false))
        retry.join()
        assertTrue(cancelled.isCompleted)
        assertFalse(state.loading || state.ready)
        assertNull(state.error)
        assertTrue(state.onConnection(active = true, connected = true))
        state.load()
        assertFalse(state.ready)
        assertNotNull(state.sendRestriction())
        state.close()
        current = true
        assertFalse(state.onConnection(active = true, connected = true))
        state.reload()
        assertNotNull(state.sendRestriction())
        assertEquals(3, calls)
    }

    private val key = ChatKey(DialogAccount(1, 101L, 17), -202L, 31L)
    private val target = PermissionTarget(key, 4L)

    @Test fun reconnectFailureTimeoutOrDisposalRequiresSuccessEvenAfterRecreation() = runBlocking {
        for (end in listOf("failure", "timeout", "paused", "closed")) {
            val checks = PendingPermissionChecks()
            val old = ChatPermissions({ true }, true, false, target, checks) { force ->
                check(force)
                if (end == "failure") error("权限读取失败")
                awaitCancellation()
            }
            assertTrue(old.onConnection(true, true))
            when (end) {
                "failure" -> { old.load(); assertEquals("权限读取失败", old.error) }
                "timeout" -> { old.load(0); assertTrue(old.error.orEmpty().contains("超时")) }
                else -> {
                    val request = launch(start = CoroutineStart.UNDISPATCHED) { old.load() }
                    assertTrue(old.loading)
                    if (end == "paused") old.pause() else old.close()
                    request.join()
                }
            }
            old.close()
            val attempts = mutableListOf<Boolean>()
            val reopened = ChatPermissions({ true }, true, true, target, checks) { force ->
                attempts += force
                if (attempts.size == 1) error("仍未核对")
            }
            assertFalse(reopened.ready)
            assertEquals(CHAT_PERMISSION_CHECKING, reopened.sendRestriction())
            assertTrue(reopened.onConnection(true, true))
            reopened.load()
            assertEquals("仍未核对", reopened.sendRestriction())
            assertNotNull(checks[target])
            reopened.load()
            assertEquals(listOf(true, true), attempts)
            assertEquals(1, reopened.revision)
            assertNull(reopened.sendRestriction())
            assertNull(checks[target])
            reopened.close()
            val verified = ChatPermissions({ true }, true, true, target, checks) { error("多余的请求") }
            assertFalse(verified.onConnection(true, true))
            assertNull(verified.sendRestriction())
        }
    }

    @Test fun anOlderInstanceCannotClearANewerFailedCheck() = runBlocking {
        val checks = PendingPermissionChecks()
        val gate = CompletableDeferred<Unit>()
        val first = ChatPermissions({ true }, false, true, target, checks) { gate.await() }
        val request = launch(start = CoroutineStart.UNDISPATCHED) { first.load() }
        var retry = false
        val next = ChatPermissions({ true }, true, true, target, checks) {
            if (!retry) error("新请求失败")
        }
        next.load()
        gate.complete(Unit)
        request.join()
        assertFalse(first.ready || next.ready)
        assertEquals("新请求失败", next.sendRestriction())
        assertNotNull(checks[target])
        retry = true
        next.load()
        assertNull(next.sendRestriction())
        assertNotNull(first.sendRestriction())
    }

    @Test fun checkOwnershipIncludesLoginSlotDialogTopicAndCommentThread() = runBlocking {
        val checks = PendingPermissionChecks()
        var current = true
        val old = ChatPermissions({ current }, true, false, target, checks) { current = false }
        assertTrue(old.onConnection(true, true))
        old.load()
        assertFalse(old.ready)
        assertNotNull(checks[target])
        val signedBackIn = target.copy(loginGeneration = target.loginGeneration + 1)
        val otherSlot = target.copy(key = key.copy(account = key.account.copy(slot = 2)))
        for (other in listOf(
            signedBackIn, otherSlot, target.copy(key = key.copy(dialogId = -303L)),
            target.copy(key = key.copy(topicId = 32L)), target.copy(key = key.copy(isCommentThread = true)),
            target.copy(key = key.copy(account = key.account.copy(userId = 102L))),
            target.copy(key = key.copy(account = key.account.copy(loginTime = 18)))
        )) {
            val fresh = ChatPermissions({ true }, true, true, other, checks) { error("串用其他会话的重试") }
            assertNull(fresh.sendRestriction())
        }
        checks.invalidate(otherSlot)
        checks.invalidate(signedBackIn)
        checks.forgetPreviousLogin(signedBackIn)
        assertNull(checks[target])
        assertNotNull(checks[otherSlot])
        assertNotNull(checks[signedBackIn])
        assertNotNull(old.sendRestriction())
    }

    @Test fun missingDataAndOfflineTapsNeverBecomeDeferredSends() = runBlocking {
        val checks = PendingPermissionChecks()
        var connected = true
        var available = false
        val state = ChatPermissions({ true }, true, true, target, checks,
            connectedNow = { connected }, metadataAvailable = { available }) { force -> check(force) }
        val sent = mutableListOf<String>()
        val business = ChatBusiness({ NativeDraft() }, state::sendRestriction,
            { draft, _, _ -> sent += draft.text }, {}, permissionState = state)
        val draft = LocalChatDraft(text = "断网时输入的文字")
        suspend fun tap() = runCatching { submitReplyKeyboardText(business, draft.text, 0) }
        assertTrue(tap().exceptionOrNull() is NotSubmitted)
        state.load()
        assertFalse(state.ready)
        assertNotNull(state.error)
        assertTrue(tap().isFailure)
        available = true
        state.load()
        assertTrue(state.ready)
        assertTrue(sent.isEmpty())
        connected = false // the observer has not received the disconnect yet
        assertEquals(CHAT_PERMISSION_WAITING, tap().exceptionOrNull()?.message)
        connected = true
        assertTrue(state.onConnection(true, true))
        state.load()
        assertTrue(sent.isEmpty())
        assertEquals(2, state.revision)
        assertTrue(tap().isSuccess)
        assertEquals(listOf(draft.text), sent)
    }

    @Test fun aConfirmedSubmissionSurvivesDisposalButCannotUseStaleAuthority() {
        val checks = PendingPermissionChecks()
        var current = true
        var connected = true
        var metadata = true
        val state = ChatPermissions({ current }, true, true, target, checks,
            connectedNow = { connected }, metadataAvailable = { metadata }) { error("不得自动核对或发送") }
        state.onConnection(true, true)
        assertTrue(state.ready && state.readyForSubmission)
        state.pause()
        assertFalse(state.ready)
        assertNotNull(state.sendRestriction())
        assertTrue(state.readyForSubmission)
        state.close()
        assertFalse(state.ready)
        assertNotNull(state.sendRestriction())
        assertTrue(state.readyForSubmission)
        current = false
        assertFalse(state.readyForSubmission)
        current = true
        metadata = false
        assertFalse(state.readyForSubmission)
        metadata = true
        connected = false
        assertFalse(state.readyForSubmission)
        connected = true
        checks.invalidate(target.copy(key = key.copy(topicId = 32)))
        assertTrue(state.readyForSubmission)
        checks.invalidate(target)
        assertFalse(state.readyForSubmission)
    }

    @Test fun aShareAfterOfflineDisposalOwnsItsCheckAndOnlyItsLatestResultCanFinish() = runBlocking {
        val checks = PendingPermissionChecks()
        ChatPermissions({ true }, true, false, target, checks) { error("断网不应加载") }.close()
        val offline = checkNotNull(checks[target])
        val delayed = CompletableDeferred<Unit>()
        val old = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                verifyIndependentPermissions(target, { true }, checks) { force, ticket ->
                    assertTrue(force)
                    assertNotSame(offline, ticket)
                    assertSame(ticket, checks[target])
                    delayed.await()
                }
            }
        }
        val first = checkNotNull(checks[target])
        val failure = runCatching {
            verifyIndependentPermissions(target, { true }, checks) { force, ticket ->
                assertTrue(force)
                assertNotSame(first, ticket)
                error("网络中断")
            }
        }
        assertEquals("网络中断", failure.exceptionOrNull()?.message)
        val failed = checkNotNull(checks[target])
        assertFalse(checks.complete(target, failed))
        delayed.complete(Unit)
        assertTrue(old.await().isFailure)
        assertSame(failed, checks[target])
        verifyIndependentPermissions(target, { true }, checks) { force, ticket ->
            assertTrue(force)
            assertNotSame(failed, ticket)
            assertFalse(checks.complete(target, first))
        }
        assertNull(checks[target])
        assertFalse(checks.complete(target, offline))
    }

    @Test fun aCancelledOrReplacedShareLeavesAVisibleChatAbleToRetry() = runBlocking {
        val checks = PendingPermissionChecks()
        val visible = ChatPermissions({ true }, true, true, target, checks) { force -> assertTrue(force) }
        visible.onConnection(true, true)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            verifyIndependentPermissions(target, { true }, checks) { _, _ -> awaitCancellation() }
        }
        assertFalse(visible.readyForSubmission)
        job.cancelAndJoin()
        assertNotNull(visible.error)
        visible.load()
        assertNull(visible.sendRestriction())
        var current = true
        assertTrue(runCatching {
            verifyIndependentPermissions(target, { current }, checks) { _, _ -> current = false }
        }.isFailure)
        assertFalse(visible.ready)
        assertNotNull(visible.error)
        visible.load()
        assertTrue(visible.ready)
    }

    @Test fun anUnblockCallbackCannotAuthorizeABotOrClearANewerCheck() = runBlocking {
        val bot = PermissionTarget(ChatKey(key.account, 303L), target.loginGeneration)
        val checks = PendingPermissionChecks()
        val cached = TLRPC.TL_userFull().apply { id = 303L; blocked = true }
        val chat = ChatPermissions({ true }, true, true, bot, checks) {}
        var called = false
        val failure = runCatching {
            verifyIndependentPermissions(bot, { true }, checks, unblock = {
                assertFalse(chat.readyForSubmission)
                called = true
            }) { force, ticket ->
                assertTrue(called && force)
                assertSame(ticket, checks[bot])
                assertFalse(chat.readyForSubmission)
                error("无法确认")
            }
        }
        assertEquals("无法确认", failure.exceptionOrNull()?.message)
        assertFalse(chat.readyForSubmission)
        assertNotNull(userFullRestriction(cached, cached, false))
        var newer: Any? = null
        var published = false
        assertTrue(runCatching {
            verifyIndependentPermissions(bot, { true }, checks, unblock = { newer = checks.invalidate(bot) }) { _, _ ->
                published = true
            }
        }.isFailure)
        assertFalse(published)
        assertSame(newer, checks[bot])
        val metadata = PermissionMetadata().apply { userFull = cached; bind(bot) }
        val fresh = TLRPC.TL_userFull().apply { id = 303L }
        verifyIndependentPermissions(bot, { true }, checks) { force, _ -> assertTrue(force) }
        assertNull(userFullRestriction(metadata.fullFor(303L, fresh), fresh, false))
        fresh.blocked = true
        assertNotNull(userFullRestriction(metadata.fullFor(303L, fresh), fresh, false))
    }

    @Test fun aLateGroupReplyPreservesANewerMuteAndClosedTopicUntilRetry() = runBlocking {
        val chat = TLRPC.TL_channel().apply { id = 202L; forum = true; banned_rights = TLRPC.TL_chatBannedRights() }
        val topic = TLRPC.TL_forumTopic().apply { id = 31 }
        val reply = CompletableDeferred<Unit>()
        val checks = PendingPermissionChecks()
        var calls = 0
        val state = ChatPermissions({ true }, true, false, target, checks) { force ->
            assertTrue(force)
            val before = GroupPermissionSnapshot(chat, null, topic, false)
            if (++calls == 1) {
                reply.await()
                check(before.matches(chat, null, topic, false)) { "权限已变化" }
                chat.banned_rights.send_plain = false
                topic.closed = false
            }
        }
        state.onConnection(true, true)
        val request = launch(start = CoroutineStart.UNDISPATCHED) { state.load() }
        chat.banned_rights.send_plain = true
        topic.closed = true
        reply.complete(Unit)
        request.join()
        assertEquals("权限已变化", state.error)
        assertFalse(state.readyForSubmission)
        assertTrue(chat.banned_rights.send_plain && topic.closed)
        state.load()
        assertEquals(2, calls)
        assertNull(checks[target])
        assertNull(state.error)
        assertTrue(chat.banned_rights.send_plain && topic.closed)
    }

    @Test fun groupAndTopicChecksDetectReplacementAndInPlaceRevocationButIgnoreReadCounters() {
        val chat = TLRPC.TL_channel().apply {
            id = 202L; forum = true
            banned_rights = TLRPC.TL_chatBannedRights()
            default_banned_rights = TLRPC.TL_chatBannedRights()
            admin_rights = TLRPC.TL_chatAdminRights()
        }
        val full = TLRPC.TL_channelFull().apply {
            id = 202L; default_send_as = TLRPC.TL_peerChannel().apply { channel_id = 202L }
        }
        val topic = TLRPC.TL_forumTopic().apply { id = 31 }
        fun snapshot() = GroupPermissionSnapshot(chat, full, topic, false)
        fun changed(mutate: () -> Unit) {
            val before = snapshot()
            mutate()
            assertFalse(before.matches(chat, full, topic, false))
        }
        val before = snapshot()
        topic.read_inbox_max_id++
        full.unread_count++
        assertTrue(before.matches(chat, full, topic, false))
        assertFalse(before.matches(TLRPC.TL_channel().apply { id = 202L }, full, topic, false))
        assertFalse(before.matches(chat, TLRPC.TL_channelFull().apply { id = 202L }, topic, false))
        assertFalse(before.matches(chat, full, TLRPC.TL_forumTopic().apply { id = 31 }, false))
        assertFalse(before.matches(chat, full, null, false))
        assertFalse(before.matches(chat, full, topic, true))
        assertFalse(GroupPermissionSnapshot(chat, null, null, false).matches(chat, full, topic, false))
        changed { chat.banned_rights = TLRPC.TL_chatBannedRights() }
        changed { chat.banned_rights.send_messages = true }
        changed { chat.default_banned_rights.send_plain = true }
        changed { chat.admin_rights.post_messages = true }
        changed { chat.left = true }
        changed { full.default_send_as.channel_id++ }
        changed { full.slowmode_next_send_date++ }
        changed { full.blocked = true }
        changed { full.send_paid_messages_stars++ }
        changed { topic.closed = true }
        changed { topic.hidden = true }
    }

    @Test fun controllerReplacementsSupersedeTheOldDecisionButLaterRestrictionsStillApply() {
        val user = TLRPC.TL_user().apply { id = 303L }
        val chat = PermissionTarget(ChatKey(key.account, user.id), target.loginGeneration)
        fun full() = TLRPC.TL_userFull().apply { id = user.id }
        val allowed = full()
        for (denied in listOf(full().apply { blocked = true }, full().apply { contact_require_premium = true },
            full().apply { send_paid_messages_stars = 5L })) {
            val metadata = PermissionMetadata().apply { userFull = denied; bind(chat) }
            assertNull(userFullRestriction(metadata.fullFor(user.id, allowed), allowed, false))
            assertNotNull(userFullRestriction(metadata.fullFor(user.id, denied), denied, false))
            assertNull(metadata.fullFor(user.id, null))
            assertNull(metadata.fullFor(404L, allowed))
            assertTrue(runCatching { metadata.bind(chat.copy(loginGeneration = 5L)) }.isFailure)
        }
        val before = UserPermissionSnapshot(user, allowed, false)
        assertTrue(before.matches(user, allowed, false))
        assertFalse(before.matches(user, full(), false))
        assertFalse(before.matches(user, allowed, true))
        allowed.blocked = true
        assertFalse(before.matches(user, allowed, false))
        allowed.blocked = false
        allowed.send_paid_messages_stars = 3L
        assertFalse(before.matches(user, allowed, false))
        allowed.send_paid_messages_stars = 0L
        user.contact_require_premium = true
        assertFalse(before.matches(user, allowed, false))
    }
}
