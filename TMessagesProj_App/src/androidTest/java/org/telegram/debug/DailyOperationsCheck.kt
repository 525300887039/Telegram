package org.telegram.debug

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.telegram.ui.expressive.*
import org.telegram.messenger.MessageObject
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC

/** Simulate a response that still arrives after its screen or query has been cancelled. */
private class DelayedOperation {
    val started = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val returned = CompletableDeferred<Unit>()

    suspend fun pause() {
        started.complete(Unit)
        withContext(NonCancellable) { release.await() }
        returned.complete(Unit)
    }
}

/** The signed-out host uses a separate draft store, a local composer and an in-memory search index. */
internal fun ReadOnlyDialogsCheck.checkDailyOperations(activity: Activity) {
    val store = ChatDraftStore(targetContext.getSharedPreferences("expressive-operations-check", Context.MODE_PRIVATE))
    val chat = ChatKey(DialogAccount(0, 101, 91), -9521, 12)
    val other = chat.copy(topicId = 13)
    val original = LocalChatDraft("原稿未完", entitySpans = listOf(ComposerEntitySpan(0, 2, ComposerFormatStyle.Bold)))
    val otherDraft = LocalChatDraft("另一话题")
    store.write(chat, original)
    store.write(other, otherDraft)
    val message = CachedMessage(7, "气泡", 1_700_000_000, false, true)
    val rows = Result.success(listOf(message))
    val linkedRows = Result.success(listOf(message.copy(replyToMsgId = 33, replyToDialogId = -9555, replyPreview = "另一会话")))
    var pendingLink: Pair<Long, Int>? = null
    var automaticReturns = 0
    val events = NotificationCenter(chat.account.slot)
    val sender = ChatBusiness({ NativeDraft() }, { null }, { _, _, _ -> error("Unexpected send") }, {}, notifications = events)
    val matches = List(51) { CloudSearchHit(500 - it * 2, message.date - it, "猫${it + 1}") }
    val pins = List(101) { CloudSearchHit(2000 - it * 3, message.date - it, "置顶${it + 1}") }
    val delayed = listOf("旧", "迟", "题", "选", "链", "帖").associateWith { DelayedOperation() }
    val opening = DelayedOperation()
    val requests = mutableListOf<ChatSearchRequest>()
    val jumps = mutableListOf<Int>()
    val loader: ChatSearchLoader = { request ->
        requests.add(request)
        delayed[request.query]?.pause()
        val hits = when {
            request.pinnedOnly -> pins
            request.query == "猫" -> matches
            request.query == "慢" -> listOf(CloudSearchHit(901, message.date, "定位中"))
            else -> listOf(CloudSearchHit(902, message.date, "过期结果"))
        }
        val page = hits.dropWhile { request.offsetId > 0 && it.id >= request.offsetId }.take(request.limit)
        ChatSearchPage(page, total = hits.size)
    }
    var target by mutableStateOf(chat)
    show(activity) {
        CompositionLocalProvider(LocalChatSearchLoader provides loader, LocalLayoutDirection provides LayoutDirection.Ltr) {
            key(target) {
                CachedChatBody(target, linkedRows, store, messageActions = ChatMessageActions(),
                    commentPost = if (target == chat) CommentPost(-9566, 22, "原帖内容") else null,
                    business = sender, hasNewer = true, onLatest = { automaticReturns++ }, originPending = { pendingLink != null },
                    onCancelPendingOrigin = { pendingLink = null }, onOpenPeer = { did, id -> pendingLink = did to id },
                    pinnedMessageId = if (target == other) message.id else 0,
                    onLoadCloudLatest = {}, onRefresh = {}, onJumpToMessage = { id ->
                        if (id == 901) {
                            opening.pause()
                            currentCoroutineContext().ensureActive()
                        }
                        jumps.add(id)
                    })
            }
        }
    }
    fun expectJumps(vararg ids: Int) {
        val actual = onMain { jumps.toList() }
        check(actual == ids.toList()) { "期望跳转 ${ids.toList()}，实际为 $actual" }
    }
    fun cloud(query: String) {
        if (!hasDescription("关闭搜索")) tapDescription("搜索")
        await("会话搜索框") { hasDescription("关闭搜索") }
        search(query)
        runOnMainSync {
            val keyboard = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            keyboard.hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
        }
        await("单字云端搜索 $query") { has("云端搜索") }
        tap("云端搜索")
        delayed[query]?.let { gate -> await("等待查询 $query") { gate.started.isCompleted } }
    }
    fun deliver(gate: DelayedOperation) {
        gate.release.complete(Unit)
        await("迟到结果已返回") { gate.returned.isCompleted }
        settle()
    }
    try {
        await("精简会话栏") { hasDescription("搜索") && hasDescription("更多会话操作") }
        check(!has("重新加载"))
        tapDescription("更多会话操作")
        await("重新加载位于更多菜单") { has("重新加载") }
        tap("重新加载")
        cloud("旧")
        cloud("猫")
        deliver(delayed.getValue("旧"))
        expectJumps(matches.first().id)
        await("保留新词的首批结果") { nodes().any { it.text?.startsWith("云端 1 / 50") == true } }
        // At 200% font scale the last button can be outside the horizontal viewport.
        if (!has("加载更多")) {
            val older = nodes().first { it.text?.toString() == "上一条" }
            val strip = generateSequence(older) { it.parent }.first { it.isScrollable }
            check(strip.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
            settle()
        }
        tap("加载更多")
        await("定位第 51 条") { nodes().any { it.text?.startsWith("云端 51 / 51") == true } }
        expectJumps(matches.first().id, matches.last().id)
        check(onMain { requests.filter { it.query == "猫" }.map { it.offsetId to it.limit } } ==
            listOf(0 to 50, matches[49].id to 50))

        cloud("迟")
        tapDescription("关闭搜索")
        deliver(delayed.getValue("迟"))
        check(hasDescription("搜索") && !hasDescription("关闭搜索"))
        expectJumps(matches.first().id, matches.last().id)
        cloud("慢")
        await("定位正在等待历史数据") { opening.started.isCompleted }
        search("新")
        deliver(opening)
        expectJumps(matches.first().id, matches.last().id)
        cloud("链")
        await("跨会话引用") { has("另一会话") }
        tap("另一会话")
        await("正在解析新的原文") { onMain { pendingLink == (-9555L to 33) } }
        deliver(delayed.getValue("链"))
        check(onMain { pendingLink == (-9555L to 33) }) { "旧搜索取消了新链接" }
        expectJumps(matches.first().id, matches.last().id)
        cloud("帖")
        tap("频道原帖")
        await("频道原帖请求已登记") { onMain { pendingLink == (-9566L to 22) } }
        runOnMainSync {
            val sent = TLRPC.TL_message().apply {
                id = -7; dialog_id = chat.dialogId; out = true; send_state = MessageObject.MESSAGE_SEND_STATE_SENDING
                peer_id = TLRPC.TL_peerChannel().apply { channel_id = -chat.dialogId }
            }
            events.postNotificationName(NotificationCenter.didReceiveNewMessages, chat.dialogId,
                arrayListOf(MessageObject(chat.account.slot, sent, false, false)), false, 0)
        }
        deliver(delayed.getValue("帖"))
        check(onMain { automaticReturns == 0 }) { "较早的发送回执取消了原帖跳转" }
        check(onMain { pendingLink == (-9566L to 22) }) { "旧搜索覆盖了顶部原帖" }
        expectJumps(matches.first().id, matches.last().id)
        cloud("选")
        val bubble = generateSequence(nodes().first { it.text?.toString() == "另一会话" }) { it.parent }
            .first { it.isLongClickable }
        check(bubble.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
        await("搜索期间长按选择") { has("已选 1 条消息") }
        deliver(delayed.getValue("选"))
        check(has("已选 1 条消息") && !hasDescription("关闭搜索"))
        expectJumps(matches.first().id, matches.last().id)
        tapDescription("退出多选")
        cloud("题")
        runOnMainSync { target = other }
        await("切换话题退出搜索") { has("全部") && hasDescription("搜索") && !hasDescription("关闭搜索") }
        deliver(delayed.getValue("题"))
        expectJumps(matches.first().id, matches.last().id)

        tap("全部")
        await("首批 100 条置顶") { has("全部置顶消息 · 100") && has("加载更多") }
        tap("加载更多")
        await("已合并两页置顶") { has("全部置顶消息 · 101") }
        if (!has(pins.last().preview)) {
            settle()
            if (!has(pins.last().preview)) nodes().lastOrNull { it.isScrollable }
                ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        }
        await("第 101 条置顶可选") { has(pins.last().preview) }
        check(onMain { requests.all { it.key == if (it.pinnedOnly) other else chat } &&
            requests.filter { it.pinnedOnly }.map { it.offsetId to it.limit } == listOf(0 to 100, pins[99].id to 100) })
        expectJumps(matches.first().id, matches.last().id)
        tap(pins.last().preview)
        await("选中置顶后回到会话") { hasDescription("搜索") && !has("全部置顶消息 · 101") }
        expectJumps(matches.first().id, matches.last().id, pins.last().id)
        check(store.read(chat).sameContent(original) && store.read(other).sameContent(otherDraft))
    } finally {
        (delayed.values + opening).forEach { it.release.complete(Unit) }
    }

    for (direction in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
        val position = LazyListState()
        show(activity) {
            CompositionLocalProvider(LocalLayoutDirection provides direction, LocalChatSearchLoader provides loader) {
                key(direction) {
                    CachedChatBody(chat, rows, store, position = position, messageActions = ChatMessageActions(), onRefresh = {})
                }
            }
        }
        await("还原输入框 $direction") { hasDescription("搜索") && !has("全部") && has(original.text) }
        settle()
        fun gesture(dp: Int, cancel: Boolean = false) {
            val density = activity.resources.displayMetrics.density
            if (!has(message.text)) {
                // The footer can push the text above a short, reverse-layout viewport.
                runBlocking { withContext(Dispatchers.Main) { position.scrollToItem(0, (52 * density).toInt()) } }
                settle()
            }
            val label = nodes().first { it.text?.toString() == message.text }
            val bubble = generateSequence(label) { it.parent }.first { it.isLongClickable }
            val bounds = Rect().also { bubble.getBoundsInScreen(it) }
            val y = Rect().also { label.getBoundsInScreen(it) }.exactCenterY()
            val dx = dp * density
            val start = bounds.exactCenterX() - dx / 2
            val down = SystemClock.uptimeMillis()
            fun send(action: Int, x: Float) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                try { sendPointerSync(event) } finally { event.recycle() }
            }
            send(MotionEvent.ACTION_DOWN, start)
            try {
                if (dp == 0) SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 150L)
                else for (step in 1..10) {
                    SystemClock.sleep(16)
                    send(MotionEvent.ACTION_MOVE, start + dx * step / 10)
                }
                check(store.read(chat).sameContent(original)) { "松手前已修改草稿 $direction" }
            } finally {
                send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, start + dx)
            }
            settle()
        }
        val distance = if (direction == LayoutDirection.Ltr) -112 else 112
        gesture(-distance)
        check(store.read(chat).sameContent(original) && !hasDescription("取消回复")) { "反向滑动误回复 $direction" }
        gesture(distance, cancel = true)
        check(store.read(chat).sameContent(original) && !hasDescription("取消回复")) { "取消手势后误回复 $direction" }
        gesture(0)
        await("长按选择 $direction") { has("已选 1 条消息") }
        gesture(distance)
        check(store.read(chat).sameContent(original)) { "多选期间草稿被修改 $direction" }
        await("横滑不能取消多选 $direction") { has("已选 1 条消息") }
        tapDescription("退出多选")
        gesture(distance)
        await("松手回复并保留原稿 $direction") { hasDescription("取消回复") && store.read(chat).sameContent(original.copy(replyId = message.id)) }
        tapDescription("取消回复")
        await("取消回复仍有原稿 $direction") { !hasDescription("取消回复") && has(original.text) && store.read(chat).sameContent(original) }
    }
    check(store.read(other).sameContent(otherDraft))
}
