package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.telegram.messenger.MessageObject
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC
import java.util.Collections

/** The composer while messages go out and drafts change elsewhere, as parts of the "fixes" suite. Fixtures only. */

private class Submitted(val draft: LocalChatDraft, val token: String, val expected: NativeDraft, val options: SendOptions)

/** A chat whose messages reach "Telegram" when the test lets them, and whose cloud draft other devices can change. */
private class FixtureComposer(id: Int, val store: ChatDraftStore) {
    val key = ChatKey(DialogAccount(0, 101, 91), -9240L - id)
    val events = NotificationCenter(key.account.slot)
    var cloud = NativeDraft()
    val uploads: MutableList<String> = Collections.synchronizedList(ArrayList())
    val typing: MutableList<Boolean> = Collections.synchronizedList(ArrayList())
    val sent: MutableList<Submitted> = Collections.synchronizedList(ArrayList())
    var gate = CompletableDeferred(Unit)
    var refusal: String? = null
    var checkpointBeforeRefusal = false
    val business = ChatBusiness(
        { cloud }, { null }, { _, _, _ -> error("expected the variant with options") }, {},
        syncNativeDraft = { text, replyId -> uploads.add(text); cloud = NativeDraft(text, replyId, "upload ${uploads.size}") },
        sendWithOptions = { draft, token, expected, options ->
            gate.await()
            if (checkpointBeforeRefusal) {
                val row = TLRPC.TL_message().apply {
                    this.id = -55; random_id = 55L; out = true; dialog_id = key.dialogId
                    params = hashMapOf("expressive_submission" to token)
                }
                check(options.beforeEnqueue?.invoke(listOf(row)) == true)
            }
            refusal?.let { throw NotSubmitted(it) }
            sent.add(Submitted(draft, token, expected, options))
        },
        notifications = events, verifyHandoff = { _, proof -> proof.complete && sent.any { it.token == proof.token } }
    )
    private val rows = listOf(CachedMessage(1, "消息 1", 1_700_000_000, false, true))

    val draft: LocalChatDraft get() = store.read(key)
    /** Main thread, as everything below. Telegram lists the message, so it has taken it over. */
    fun accept() {
        val token = sent.last().token
        val message = TLRPC.TL_message().apply {
            id = -5; dialog_id = key.dialogId; out = true; send_state = MessageObject.MESSAGE_SEND_STATE_SENDING; message = sent.last().draft.text
            peer_id = TLRPC.TL_peerChannel().apply { channel_id = -key.dialogId }
            params = hashMapOf("expressive_submission" to token)
        }
        events.postNotificationName(NotificationCenter.didReceiveNewMessages, key.dialogId, arrayListOf(MessageObject(key.account.slot, message, false, false)), false, 0)
    }
    fun writeElsewhere(text: String) {
        cloud = if (text.isEmpty()) NativeDraft() else NativeDraft(text, 0, "phone: $text")
        events.postNotificationName(NotificationCenter.newDraftReceived, key.dialogId)
    }
    @Composable fun ColumnScope.Screen() = key(this@FixtureComposer) {
        CachedChatBody(key, Result.success(rows), store, business = business, messageActions = ChatMessageActions(), onTypingActivity = { typing.add(it) }, onRefresh = {})
    }
}

private fun ReadOnlyDialogsCheck.leave(activity: Activity) {
    show(activity) { Text("别的会话") }
    await("chat left") { has("别的会话") && nodes().none { it.className == "android.widget.EditText" } }
}
private fun ReadOnlyDialogsCheck.open(activity: Activity, chat: FixtureComposer) {
    leave(activity)
    show(activity) { with(chat) { Screen() } }
    await("composer") { nodes().any { it.className == "android.widget.EditText" } }
}
private fun ReadOnlyDialogsCheck.send() {
    await("ready to send") { nodes().any { it.contentDescription?.toString() == "发送" && it.isEnabled } }
    tapDescription("发送")
}
private fun ReadOnlyDialogsCheck.field() = nodes().first { it.className == "android.widget.EditText" }
/** Ready for the next message, with the keyboard still there. */
private fun ReadOnlyDialogsCheck.typingInto(text: String) = field().let { it.isFocused && it.isEnabled } && searchText() == text

internal fun ReadOnlyDialogsCheck.checkComposerWhileSending(activity: Activity, store: ChatDraftStore) {
    val chat = FixtureComposer(1, store)
    open(activity, chat)
    search("第一条")
    check(field().performAction(AccessibilityNodeInfo.ACTION_CLICK))
    await("focus") { typingInto("第一条") }
    chat.gate = CompletableDeferred()
    send()
    await("empty and still focused") { typingInto("") }
    search("第二条")
    check(typingInto("第二条")) { "The composer lost its focus" }
    check(chat.sent.isEmpty() && chat.draft.let { it.text == "第一条" && it.nextText == "第二条" && it.submission.isNotEmpty() }) { "${chat.draft}" }
    runOnMainSync { chat.gate.complete(Unit) }
    await("first message sent") { chat.sent.size == 1 }
    check(chat.sent[0].draft.text == "第一条")
    runOnMainSync { chat.accept() }
    await("the next message is the draft") { chat.draft == LocalChatDraft("第二条", anchor = chat.draft.anchor, offset = chat.draft.offset) }
    settle()
    check(typingInto("第二条")) { "Taking the message over disturbed the next one" }

    chat.gate = CompletableDeferred()
    chat.refusal = "慢速模式冷却中"
    send()
    await("free again") { typingInto("") }
    search("第三条")
    runOnMainSync { chat.gate.complete(Unit) }
    await("a refused message comes back") { has("慢速模式冷却中") && typingInto("第二条\n第三条") }
    check(chat.sent.size == 1 && chat.draft.submission.isEmpty())

    chat.refusal = null
    send()
    await("second message sent") { chat.sent.size == 2 }
    check(!has("放回输入框")) { "Asks at once about a message that has only just been sent" }
    await("asks about a message that does not show up") { has("放回输入框") && has("第二条\n第三条") }
    tap("放回输入框")
    await("back in the composer") { typingInto("第二条\n第三条") && !has("放回输入框") }
    check(chat.sent.size == 2 && chat.draft.submission.isEmpty())

    chat.refusal = "交接结果未知"
    chat.checkpointBeforeRefusal = true
    send()
    await("refused after checkpoint") { has("交接结果未知") && chat.draft.submission.isNotEmpty() }
    search("下一条")
    await("only manual review is offered for an attempted row") { has("先看看会话里有没有这条，避免重复发送。") }
    check(!has("放回输入框") && !has("再发一次") && chat.draft.text == "第二条\n第三条" && chat.draft.nextText == "下一条")
    tap("已经发出")
    await("review keeps the next text without another send") { chat.draft.submission.isEmpty() && searchText() == "下一条" }
    check(chat.sent.size == 2 && store.submittedCopies(chat.key).contains("第二条\n第三条"))
}

internal fun ReadOnlyDialogsCheck.checkSendingAfterLeaving(activity: Activity, store: ChatDraftStore) {
    val chat = FixtureComposer(2, store)
    fun sendAndLeave(text: String) {
        open(activity, chat)
        search(text)
        chat.gate = CompletableDeferred()
        send()
        leave(activity)
        check(chat.draft.let { it.text == text && it.submission.isNotEmpty() }) { "${chat.draft}" }
    }
    sendAndLeave("发完就走")
    open(activity, chat)
    android.os.SystemClock.sleep(3300)
    check(!has("放回输入框") && runCatching { runBlocking { store.restoreUnsubmitted(chat.key, chat.draft.submission) } }.isFailure)
    leave(activity)
    runOnMainSync { chat.gate.complete(Unit) }
    await("the message goes out") { chat.sent.size == 1 }
    open(activity, chat)
    await("review before handoff") { has("放回输入框") }
    runOnMainSync { store.noteHandoff(chat.key, chat.draft.submission) }
    await("late handoff updates the open card") { has("先看看会话里有没有这条，避免重复发送。") && !has("放回输入框") }
    check(chat.draft.submission.isNotEmpty() && chat.sent.size == 1)
    runOnMainSync { chat.accept() }
    await("nothing is left to send") { chat.draft.let { it.submission.isEmpty() && it.text.isEmpty() } && searchText().isEmpty() }

    sendAndLeave("发完就走，被拒绝")
    chat.refusal = "没有权限"
    runOnMainSync { chat.gate.complete(Unit) }
    await("a refused message is kept") { chat.draft.let { it.submission.isEmpty() && it.text == "发完就走，被拒绝" } }
    open(activity, chat)
    await("and shows again") { searchText() == "发完就走，被拒绝" }
    check(chat.sent.size == 1)
}

internal fun ReadOnlyDialogsCheck.checkDraftsElsewhere(activity: Activity, store: ChatDraftStore) {
    val chat = FixtureComposer(3, store)
    chat.cloud = NativeDraft("手机上写了一半", 0, "phone")
    open(activity, chat)
    await("the draft of the phone") { searchText() == "手机上写了一半" }
    SystemClock.sleep(2_000) // An edit would be uploaded by now.
    check(chat.uploads.isEmpty() && chat.typing.isEmpty()) { "Opening the chat uploaded ${chat.uploads} and typed ${chat.typing}" }
    runOnMainSync { chat.writeElsewhere("手机上写完了") }
    await("follows the phone") { searchText() == "手机上写完了" }
    runOnMainSync { chat.writeElsewhere("") }
    await("sent from the phone") { searchText().isEmpty() && chat.draft.text.isEmpty() }
    check(chat.uploads.isEmpty())

    leave(activity)
    store.write(chat.key, LocalChatDraft("这里写的"))
    chat.cloud = NativeDraft("手机上又写", 0, "phone again")
    open(activity, chat)
    runOnMainSync { chat.writeElsewhere("手机上又写了") }
    settle()
    check(searchText() == "这里写的") { "The phone replaced ${searchText()}" }
    send()
    await("the other draft does not hold the message up") { chat.sent.size == 1 }
    check(chat.sent[0].let { it.draft.text == "这里写的" && it.options.leavesDraft(it.expected, it.draft) })
    runOnMainSync { chat.accept() }
    await("sent") { searchText().isEmpty() && chat.draft.submission.isEmpty() }
    check(chat.cloud.text == "手机上又写了" && chat.uploads.isEmpty())
}

internal fun ReadOnlyDialogsCheck.checkCtrlEnter(activity: Activity, store: ChatDraftStore) {
    val chat = FixtureComposer(4, store)
    open(activity, chat)
    search("快捷键")
    check(field().performAction(AccessibilityNodeInfo.ACTION_CLICK))
    await("focus") { typingInto("快捷键") }
    val now = SystemClock.uptimeMillis()
    val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
    for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) sendKeySync(KeyEvent(now, now, action, KeyEvent.KEYCODE_ENTER, 0, ctrl))
    await("sent with Ctrl+Enter") { chat.sent.size == 1 }
    runOnMainSync { chat.accept() }
    await("ready for the next one") { typingInto("") }
    search("还没写完")
    val message = nodes().first { it.text?.toString() == "消息 1" }
    check(generateSequence(message) { it.parent }.first { it.isLongClickable }.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
    await("selecting messages") { has("已选 1 条消息") }
    tapDescription("退出多选")
    await("composer is back") { nodes().any { it.className == "android.widget.EditText" } && searchText() == "还没写完" }
    settle()
    check(chat.sent.size == 1 && chat.draft.let { it.submission.isEmpty() && it.text == "还没写完" }) { "The shortcut was used again: ${chat.draft}" }
}
