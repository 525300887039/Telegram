package org.telegram.debug

import org.telegram.ui.expressive.*

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import org.telegram.messenger.ExpressiveHostBridge
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.ConnectionsManager
import kotlinx.coroutines.*
import org.telegram.tgnet.TLRPC

/** Signed-out only; no requests or shared controller mutations. Exercises production state and restriction rules. */
internal fun ReadOnlyDialogsCheck.checkChatPermissions() {
    runBlocking {
        withContext(Dispatchers.Main) {
            var current = true
            var calls = 0
            var fail = true
            val state = ChatPermissions({ current }) { calls++; if (fail) error("没有取得权限。") }
            state.load()
            check(!state.ready && !state.loading && state.error == "没有取得权限。")
            fail = false; state.load()
            check(state.ready && state.error == null && calls == 2)
            val waiting = CompletableDeferred<Unit>()
            val stale = ChatPermissions({ current }) { waiting.await() }
            val job = launch { stale.load() }
            yield(); current = false; waiting.complete(Unit); job.join()
            check(!stale.ready && stale.error == null)
            current = true
            val closed = ChatPermissions({ current }) { delay(20) }
            val closedJob = launch { closed.load() }; yield(); closed.close(); closedJob.join()
            check(!closed.ready); closed.load(); check(!closed.ready)
            val timeout = ChatPermissions({ true }) { delay(1000) }
            timeout.load(5); check(!timeout.ready && timeout.error?.contains("超时") == true)
            val pending = ChatPermissions({ true }) { delay(1000) }
            val cancelled = launch { pending.load() }; yield(); cancelled.cancelAndJoin()
            check(!pending.ready && !pending.loading && pending.error == null)
            val key = ChatKey(DialogAccount(0, 101, 97), -98760, 41)
            val target = PermissionTarget(key, 2L)
            val checks = PendingPermissionChecks()
            val confirmed = ChatPermissions({ current }, true, true, target, checks) {}
            confirmed.close()
            check(!confirmed.ready && confirmed.readyForSubmission && confirmed.sendRestriction() != null)
            checks.invalidate(target)
            check(!confirmed.readyForSubmission)
            verifyIndependentPermissions(target, { current }, checks) { force, ticket ->
                check(force && checks[target] === ticket && !confirmed.readyForSubmission)
            }
            check(!confirmed.ready && confirmed.readyForSubmission)
            current = false
            check(!confirmed.readyForSubmission)
            current = true
            val topic = TLRPC.TL_forumTopic().apply { id = 41 }
            val chat = TLRPC.TL_channel().apply { id = 98760L; forum = true }
            val before = GroupPermissionSnapshot(chat, null, topic, false)
            topic.closed = true
            check(!before.matches(chat, null, topic, false))
            var parallelCalls = 0
            val once = ChatPermissions({ true }) { parallelCalls++; delay(20) }
            val first = launch { once.load() }; yield(); once.load(); first.join(); check(parallelCalls == 1)
            fun full() = TLRPC.TL_userFull()
            val allowed = full()
            check(userFullRestriction(allowed, allowed, false) == null)
            check(userFullRestriction(full().apply { blocked = true }, allowed, false) != null)
            check(userFullRestriction(allowed, full().apply { blocked = true }, false) != null)
            check(userFullRestriction(full().apply { send_paid_messages_stars = 1 }, allowed, true) != null)
            check(userFullRestriction(allowed, full().apply { send_paid_messages_stars = 1 }, true) != null)
            check(userFullRestriction(full().apply { contact_require_premium = true }, allowed, false) != null)
            check(userFullRestriction(full().apply { contact_require_premium = true }, allowed, true) == null)
        }
    }
    runBlocking(Dispatchers.Main) {
        val center = NotificationCenter(0)
        val before = TLRPC.TL_message().apply { id = 5; message = "甲" }
        val edited = TLRPC.TL_message().apply { id = 5; message = "乙" }
        var changed = false
        val business = ChatBusiness({ NativeDraft() }, { null }, { _, _, _ -> error("Unexpected send") }, {})
        val outcome = sendScheduledNow(mapScheduledTlMessages(listOf(before)), business, {
            watchScheduledChanges(center, -8654L, { changed = true }) {
                center.postNotificationName(NotificationCenter.didReceiveNewMessages, -8654L, listOf(before), false)
                center.postNotificationName(NotificationCenter.didReceiveNewMessages, -8655L, listOf(edited), true)
                check(!changed)
                center.postNotificationName(NotificationCenter.didReceiveNewMessages, -8654L, listOf(edited), true)
                listOf(before) // Stale response, before the storage notification.
            }
        }, { !changed }) { error("Sent changed scheduled content") }
        check(changed && outcome == ScheduledSendResult.Changed)
        changed = false
        center.postNotificationName(NotificationCenter.scheduledMessagesUpdated, -8654L, 1, true)
        check(!changed) // observer removed
    }
    checkPermissionComposer()
    sendStatus(0, Bundle().apply { putString("stream", "Permissions: PASS offline typing/reconnect/manual send only, success/error/retry/timeout/cancellation/stale identity/disposal/deduplication and conflicting full-user restrictions. No requests or sends.\n") })
}

private fun ReadOnlyDialogsCheck.checkPermissionComposer() {
    val activity = checkNotNull(ExpressiveHostBridge.getCurrentActivity())
    val prefs = targetContext.getSharedPreferences("permission-composer-fixture", 0)
    prefs.edit().clear().commit()
    val store = ChatDraftStore(prefs)
    val key = ChatKey(DialogAccount(0, 101, 97), -98760, 41, isCommentThread = true)
    val events = NotificationCenter(key.account.slot)
    var connection = ConnectionsManager.ConnectionStateWaitingForNetwork
    val gate = CompletableDeferred<Unit>()
    val denied = mutableStateOf(true)
    var checks = 0
    var sends = 0
    val permissions = ChatPermissions({ true }, initialReady = true, initiallyConnected = false) { refresh ->
        check(refresh)
        checks++
        gate.await()
    }
    val business = ChatBusiness(
        { NativeDraft() }, { permissions.sendRestriction() ?: if (denied.value) "当前没有发送文字的权限。" else null },
        { _, _, _ -> sends++ }, {}, permissionState = permissions
    )
    fun enabledSend() = nodes().any { it.contentDescription?.toString() == "发送" && it.isEnabled }
    try {
        show(activity) {
            ChatPermissionEffect(key, permissions, true, events) { connection }
            PermissionStatus(permissions)
            CachedChatBody(key, Result.success(listOf(CachedMessage(42, "评论", 1_700_000_000, false, true))), store,
                business = business, messageActions = ChatMessageActions(), onRefresh = {})
        }
        await("offline composer") { nodes().any { it.className == "android.widget.EditText" && it.isEnabled } }
        search("断网写的评论")
        // The title already says that there is no network.
        check(!has(CHAT_PERMISSION_WAITING) && !has("重试加载权限"))
        tapDescription("发送")
        await("says that nothing went out") { has(NOT_SENT_OFFLINE) }
        check(onMain { sends == 0 && store.read(key).let { it.text == "断网写的评论" && it.submission.isEmpty() } } && searchText() == "断网写的评论")
        runOnMainSync {
            connection = ConnectionsManager.ConnectionStateConnected
            repeat(2) { events.postNotificationName(NotificationCenter.didUpdateConnectionState) }
        }
        await("checking permission") { has(CHAT_PERMISSION_CHECKING) }
        // Neither now nor once the answer is here: see the number of messages at the end.
        check(nodes().first { it.contentDescription?.toString() == "发送" }.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        // The progress indicator animates continuously. Wait for the edit itself instead of waiting for idle.
        val field = nodes().first { it.className == "android.widget.EditText" }
        check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "断网写的评论，再加一句")
        }))
        await("edit during check") { searchText() == "断网写的评论，再加一句" }
        gate.complete(Unit)
        await("verified restriction") { has("当前没有发送文字的权限。") && !enabledSend() }
        runOnMainSync { denied.value = false }
        await("manual send available") { enabledSend() && searchText() == "断网写的评论，再加一句" }
        runOnMainSync {
            check(checks == 1 && sends == 0)
            check(store.read(key).let { it.text == "断网写的评论，再加一句" && it.submission.isEmpty() })
        }
    } finally {
        show(activity) { Text("权限检查结束") }
        await("composer disposed") { has("权限检查结束") }
        runOnMainSync { permissions.close() }
        prefs.edit().clear().commit()
    }
}
