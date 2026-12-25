package org.telegram.debug

import android.app.Activity
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.collection.LongSparseArray
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.*
import org.telegram.messenger.support.LongSparseIntArray
import org.telegram.tgnet.TLRPC
import org.telegram.ui.expressive.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What goes on in a chat and around it while ads are hidden there, as parts of the "ad-filter" suite. Fixtures only. */

private fun post(dialog: Long, id: Int, text: String, group: Long = 0L, writer: Long = 0L): TLRPC.TL_message = TLRPC.TL_message().apply {
    this.id = id
    dialog_id = dialog
    date = 1_700_000_000 + if (id > 0) id * 60 else 900_000 - id
    grouped_id = group
    message = text
    out = writer != 0L
    flags = flags or 256
    peer_id = TLRPC.TL_peerChannel().apply { channel_id = -dialog }
    from_id = TLRPC.TL_peerUser().apply { user_id = if (out) writer else 7L }
}

private fun row(dialog: Long, id: Int, text: String, writer: Long = 0L, state: Int = 0): CachedMessage {
    val source = post(dialog, id, text, writer = writer).also { it.send_state = state }
    return CachedMessage(id, text, source.date, source.out, true, senderId = if (source.out) writer else 7L, sender = if (source.out) "我" else "林晓", source = source, sendState = state)
}

/** A chat with the messages 1 to [total], as storage would hand them over. */
private fun chatOf(total: Int, make: (Int) -> CachedMessage): suspend (CacheQuery) -> List<CachedMessage> = { query ->
    val anchor = query.anchorId.takeIf { it in 1..total }
    val before = anchor ?: query.before?.id
    val inclusive = query.inclusive || anchor != null
    val rows = (1..total).filter { id ->
        (before == null || id < before || inclusive && id == before) &&
            query.after.let { it == null || id > it.id || inclusive && id == it.id } && query.newerThan.let { it == null || id > it }
    }.map(make)
    (if (query.ascending) rows else rows.reversed()).take(query.limit ?: rows.size)
}

/** An empty filter that hides what has one of the [words] in it. */
private fun filterOf(slot: Int, vararg words: String): LocalAdFilter {
    LocalAdFilter.getInstance(slot).clearAll()
    return LocalAdFilter.getInstance(slot).also { filter -> words.forEach { filter.addManualRule(0L, AdFilterMatcher.KIND_KEYWORD, it, it) } }
}

private fun drainLog() {
    SystemClock.sleep(300)
    val done = CountDownLatch(1)
    check(Utilities.globalQueue.postRunnable { done.countDown() } && done.await(20, TimeUnit.SECONDS)) { "globalQueue did not drain" }
}

private fun onStorage(slot: Int, work: SQLiteDatabase.() -> Unit) {
    val storage = MessagesStorage.getInstance(slot)
    var result = Result.success(Unit)
    val done = CountDownLatch(1)
    check(storage.storageQueue.postRunnable { result = runCatching { storage.database.work() }; done.countDown() })
    check(done.await(20, TimeUnit.SECONDS)) { "storage did not answer" }
    result.getOrThrow()
}

private fun withStored(slot: Int, dialog: Long, rows: List<TLRPC.Message>, work: () -> Unit) {
    fun clean() = onStorage(slot) { executeFast("DELETE FROM messages_v2 WHERE uid = $dialog").stepThis().dispose() }
    clean()
    try {
        onStorage(slot) { rows.forEach { put(dialog, it) } }
        work()
    } finally { clean() }
}

internal fun ReadOnlyDialogsCheck.checkAdFilterChats(activity: Activity, account: DialogAccount, store: ChatDraftStore) {
    checkOwnMessagesStay(activity, account, store)
    checkReadBehindAds(activity, account, store)
    checkPagesOfAds(activity, account, store)
    checkJumpToAd(activity, account, store)
    checkRecords(account.slot)
    checkListPreview(account)
    checkUnreadCount(account.slot)
    checkPushWithoutText(account.slot)
    checkDialogKeyboard(activity, account, store)
}

private fun ReadOnlyDialogsCheck.checkOwnMessagesStay(activity: Activity, account: DialogAccount, store: ChatDraftStore) {
    val dialog = -95811L
    val me = account.userId
    val filter = filterOf(account.slot, "优惠")
    val rows = listOf(row(dialog, -8, "优惠没发出去", me, 2), row(dialog, -7, "再问一次优惠", me, 1), row(dialog, 4, "请问还有优惠吗", me),
        row(dialog, 3, "限时优惠快来"), row(dialog, 1, "正常讨论"))
    show(activity) { CachedChatBody(ChatKey(account, dialog), Result.success(rows), store, messageActions = ChatMessageActions(), onRefresh = {}) }
    await("the ad of somebody else is hidden") { has("正常讨论") && !has("限时优惠快来") }
    check(rows.take(3).all { has(it.text) }) { "A rule hides messages of one's own" }
    check(!filter.shouldHide(me, post(me, 9, "收藏的优惠信息"))) { "A rule hides a saved message" }
}

/** The newest message is marked as an ad while it is in view. What comes behind it has to be read all the same. */
private fun ReadOnlyDialogsCheck.checkReadBehindAds(activity: Activity, account: DialogAccount, store: ChatDraftStore) {
    val dialog = -95812L
    val filter = filterOf(account.slot)
    var rows by mutableStateOf(listOf(row(dialog, 4, "#推广 第一条"), row(dialog, 3, "消息三"), row(dialog, 2, "消息二")))
    var unread by mutableIntStateOf(0)
    var readUpTo by mutableIntStateOf(4)
    show(activity) {
        CachedChatBody(ChatKey(account, dialog), Result.success(rows), store, unreadCount = unread, readUpTo = readUpTo, autoMarkReadEnabled = true,
            onAutoMarkAsRead = { message, latest -> readUpTo = message.id; if (latest) unread = 0 }, messageActions = ChatMessageActions(), onRefresh = {})
    }
    await("the newest message is in view") { has("#推广 第一条") }
    SystemClock.sleep(1_500)
    filter.markAsAd(dialog, "频道", false, listOf(rows.first().source!!), listOf(AdFilterMatcher.RuleDraft(dialog, AdFilterMatcher.KIND_HASHTAG, "推广", "#推广")))
    await("the marked message is hidden") { !has("#推广 第一条") && has("消息三") }
    runOnMainSync { rows = listOf(row(dialog, 5, "#推广 第二条")) + rows; unread = 1 }
    await("the next ad is read as well") { onMain { unread } == 0 && onMain { readUpTo } == 5 }
    check(!has("#推广 第二条"))
}

/** The messages that a rule hides are paged over at once, but not without end. A finger goes on from there. */
private fun ReadOnlyDialogsCheck.checkPagesOfAds(activity: Activity, account: DialogAccount, store: ChatDraftStore) {
    filterOf(account.slot, "推广")
    for (visible in listOf(10, 0)) {
        val dialog = -95813L - visible
        val total = 1_300
        val history = CachedHistory(chatOf(total) { id -> row(dialog, id, if (id in 11..total - visible) "推广 $id" else "消息 $id") })
        val position = LazyListState()
        show(activity) {
            val scope = rememberCoroutineScope()
            LaunchedEffect(history) { history.open() }
            CachedChatBody(ChatKey(account, dialog), if (history.initialized) Result.success(history.messages) else null, store, loading = history.loading,
                hasOlder = history.hasOlder, hasNewer = history.hasNewer, onOlder = { scope.launch { history.older() } }, onNewer = { scope.launch { history.newer() } },
                position = position, messageActions = ChatMessageActions(), onRefresh = {})
        }
        val began = SystemClock.uptimeMillis()
        fun loaded() = onMain { history.messages.size }
        await("pages of ads are left behind") { loaded() >= 1_000 }
        check(SystemClock.uptimeMillis() - began < 6_000) { "Every page of ads waits: ${SystemClock.uptimeMillis() - began} ms" }
        SystemClock.sleep(1_000)
        check(loaded() < total) { "Goes through the whole chat without being asked" }
        val list = Rect().also { bounds -> runOnMainSync { activity.window.decorView.getGlobalVisibleRect(bounds) } }
        val start = SystemClock.uptimeMillis()
        for (step in 0..10) {
            val action = when (step) { 0 -> MotionEvent.ACTION_DOWN; 10 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
            MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, list.exactCenterX(), list.top + list.height() * (.35f + step * .03f), 0)
                .also { sendPointerSync(it); it.recycle() }
            SystemClock.sleep(25)
        }
        await("a finger goes on to the messages behind them") { loaded() == total }
        runOnMainSync { position.requestScrollToItem((position.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)) }
        await("which are shown") { has("消息 1") }
    }
}

/** A quote leads to a message that is hidden: the list stays where it is, and a tap brings the message back. */
private fun ReadOnlyDialogsCheck.checkJumpToAd(activity: Activity, account: DialogAccount, store: ChatDraftStore) {
    val dialog = -95814L
    val filter = filterOf(account.slot, "推广")
    withStored(account.slot, dialog, listOf(post(dialog, 60, "推广 很早"))) {
        val history = CachedHistory(chatOf(400) { id ->
            if (id == 400) row(dialog, id, "引用了它").copy(replyPreview = "推广 很早", replyToMsgId = 60) else row(dialog, id, if (id == 60) "推广 很早" else "消息 $id")
        })
        show(activity) {
            val scope = rememberCoroutineScope()
            LaunchedEffect(Unit) { history.open() }
            CachedChatBody(ChatKey(account, dialog), if (history.initialized) Result.success(history.messages) else null, store, loading = history.loading,
                hasOlder = history.hasOlder, hasNewer = history.hasNewer, onOlder = { scope.launch { history.older() } }, onNewer = { scope.launch { history.newer() } },
                onEnsureJumpTarget = { true }, onJumpToMessage = { history.openForJump(it) }, messageActions = ChatMessageActions(), onRefresh = {})
        }
        await("the quote") { has("引用了它") && has("消息 399") }
        tap("推广 很早")
        await("says that the message is hidden") { has("这条消息已作为广告隐藏") }
        SystemClock.sleep(1_000); settle()
        check(has("引用了它") && has("消息 399")) { "The list went away to a hidden message" }
        tap("显示")
        await("shows the message where it is") { !has("引用了它") && has("推广 很早") && has("消息 59") }
        check(!filter.shouldHide(dialog, post(dialog, 60, "推广 很早")))
        check(filter.shouldHide(dialog, post(dialog, 61, "推广 别的"))) { "The rule is gone" }
    }
}

/** What the settings list. The chat of the part before is still open, so this one has words of its own. */
private fun checkRecords(slot: Int) {
    val dialog = -95815L
    val album = filterOf(slot, "代购")
    val pictures = (1..10).map { post(dialog, it, if (it == 3) "代购 十张图" else "", group = 700L) }
    check(album.shouldHide(dialog, pictures))
    drainLog()
    check(album.allRules.single().hitCount == 1) { "An album counts ${album.allRules.single().hitCount} times" }
    check(album.blockedLogs.single().preview == "代购 十张图") { "Listed: ${album.blockedLogs.map { it.mid to it.preview }}" }
    album.setRuleEnabled(album.allRules.single().id, false)
    check(album.blockedLogs.isEmpty()) { "What a rule had hidden is listed after the rule was turned off" }
    album.setRuleEnabled(album.allRules.single().id, true)
    album.allowBlockedMessage(dialog, album.blockedLogs.single().mid, 700L)
    check(!album.shouldHide(dialog, pictures) && album.blockedLogs.isEmpty()) { "A part of the album stays hidden" }

    val many = filterOf(slot, "代购")
    for (id in 1..LocalAdFilter.LOG_LIMIT + 10) many.shouldHide(dialog, post(dialog, id, "代购 $id"))
    drainLog(); drainLog()
    check(many.isLogFull && many.blockedLogs.size == LocalAdFilter.LOG_LIMIT && many.blockedLogs.none { it.mid == 1 })
    val before = many.revision
    repeat(3) { many.shouldHide(dialog, post(dialog, 1, "代购 1")); drainLog() }
    check(many.revision == before) { "An entry in the log looks like a change of the rules" }
    many.clearAllHiddenAndLogs()
    check((1..LocalAdFilter.LOG_LIMIT + 10).none { many.shouldHide(dialog, post(dialog, it, "代购 $it")) }) { "What is no longer listed stays hidden" }
    check(many.shouldHide(dialog, post(dialog, 9_000, "代购 以后的"))) { "The rule is gone" }
}

/** The chat list goes on showing the last message that is not an ad, also while it looks for one. */
private fun ReadOnlyDialogsCheck.checkListPreview(account: DialogAccount) {
    val dialog = -95816L
    val ad = post(dialog, 5, "推广 最新")
    withStored(account.slot, dialog, listOf(post(dialog, 3, "最后一条正常消息"), post(dialog, 4, "推广 较早"), ad)) {
        val filter = filterOf(account.slot, "推广")
        fun look(top: TLRPC.Message) = onMain { DialogPreviewFallbackStore.lookup(account, dialog, listOf(MessageObject(account.slot, top, false, false)), emptySet())?.text }
        fun watch(): Set<String?> {
            val seen = linkedSetOf<String?>()
            val until = SystemClock.uptimeMillis() + 800
            while (SystemClock.uptimeMillis() < until) { seen += look(ad); SystemClock.sleep(4) }
            return seen
        }
        runOnMainSync { DialogPreviewFallbackStore.clear() }
        check(watch().toList() == listOf("", "最后一条正常消息")) { "Nothing is known yet: ${watch()}" }
        runOnMainSync { DialogPreviewFallbackStore.clear() }
        check(look(post(dialog, 3, "最后一条正常消息")) == null)
        check(watch() == setOf<String?>("最后一条正常消息")) { "An ad came: ${watch()}" }
        filter.shouldHide(-95817L, post(-95817L, 77, "推广 别的频道")); drainLog()
        check(watch() == setOf<String?>("最后一条正常消息")) { "An ad came somewhere else: ${watch()}" }
        filter.addManualRule(dialog, AdFilterMatcher.KIND_KEYWORD, "正常", "正常")
        check(watch().last() == AdPreview().text) { "There are nothing but ads: ${watch()}" }
    }
}

/** Hidden ads count as unread, whether the app has been running or was started just now. */
private fun ReadOnlyDialogsCheck.checkUnreadCount(slot: Int) {
    val dialog = -95818L
    val controller = MessagesController.getInstance(slot)
    runOnMainSync { controller.putChat(TLRPC.TL_channel().apply { id = -dialog; title = "测试群"; megagroup = true; photo = TLRPC.TL_chatPhotoEmpty() }, false) }
    filterOf(slot, "推广")
    val renderer = object : NotificationsController(slot) {
        override fun showOrUpdateNotification(notifyAboutLast: Boolean) = Unit
        override fun isGlobalNotificationsEnabled(type: Int) = true
        init { showBadgeNumber = false }
    }
    val queue = NotificationsController::class.java.getDeclaredField("notificationsQueue").apply { isAccessible = true }.get(renderer) as DispatchQueue2
    fun drain() { val done = CountDownLatch(1); check(queue.postRunnable { done.countDown() } && done.await(10, TimeUnit.SECONDS)) }
    val ad = post(dialog, 31, "推广 新广告")
    val received = CountDownLatch(1)
    renderer.processNewMessages(arrayListOf(MessageObject(slot, ad, false, false)), true, false, received)
    check(received.await(10, TimeUnit.SECONDS)); drain()
    renderer.processDialogsUpdateRead(LongSparseIntArray().apply { put(dialog, 1) }); drain()
    val running = renderer.totalUnreadCount
    renderer.processLoadedUnreadMessages(LongSparseArray<Int>().apply { put(dialog, 1) }, arrayListOf(ad), ArrayList(), ArrayList(), ArrayList(), ArrayList(), ArrayList())
    drain()
    check(running == 1 && renderer.totalUnreadCount == 1) { "The count is $running, and ${renderer.totalUnreadCount} after a start" }
    check(renderer.pushMessagesSnapshot.none { it.dialogId == dialog }) { "The ad is announced" }
}

/** Without its text, a push has words about the message instead, with the name of the chat in them. */
private fun checkPushWithoutText(slot: Int) {
    val dialog = -95819L
    val filter = filterOf(slot, "推广")
    val said = "张三 在群组 推广交流群 中发来一条消息"
    fun push(textless: Boolean) = MessageObject(slot, post(dialog, 41, said), said, "推广交流群", null, false, false, true, false).apply { localNoText = textless }
    check(filter.shouldBlockNotification(push(false)))
    check(!filter.shouldBlockNotification(push(true))) { "The name of the chat is taken for the message" }
    filter.addManualRule(dialog, AdFilterMatcher.KIND_SENDER, "7", "张三")
    check(filter.shouldBlockNotification(push(true))) { "The sender is known all the same" }
}

/** All of a dialog has to stay above the keyboard, with the buttons that it ends in. */
private fun ReadOnlyDialogsCheck.checkDialogKeyboard(activity: Activity, account: DialogAccount, store: ChatDraftStore) {
    uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply {
        flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
    }
    fun keyboard() = uiAutomation.windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.let { window -> Rect().also(window::getBoundsInScreen) }
    fun checkAbove(button: String) {
        check(nodes().first { it.className == "android.widget.EditText" }.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        if (skipImeForEmulator) return
        await("keyboard for $button") { keyboard() != null }
        // The text of the button, the button around it, and the edge of the dialog below.
        val below = (32 * activity.resources.displayMetrics.density).toInt()
        await("the dialog with $button above the keyboard") {
            val place = nodes().firstOrNull { it.text?.toString() == button && it.isVisibleToUser }?.let { node -> Rect().also(node::getBoundsInScreen) }
            val top = keyboard()?.top
            place != null && top != null && !place.isEmpty && place.bottom + below <= top
        }
        check(nodes().any { it.isFocused && it.isVisibleToUser && it.className == "android.widget.EditText" }) { "The field is out of view" }
        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("keyboard hidden") { keyboard() == null }
    }
    val dialog = -95820L
    val filter = filterOf(account.slot)
    val controller = MessagesController.getInstance(account.slot)
    val listed = TLRPC.TL_dialog().apply { id = dialog }
    runOnMainSync {
        controller.putChat(TLRPC.TL_channel().apply { id = -dialog; title = "测试群甲"; megagroup = true; photo = TLRPC.TL_chatPhotoEmpty() }, false)
        controller.allDialogs.add(listed)
    }
    try {
        val words = "#推广 #抽奖 新人专享福利，点击 https://promo.example/deal 或者 https://t.me/promo_bot 领取，数量有限先到先得"
        show(activity) { CachedChatBody(ChatKey(account, dialog), Result.success(listOf(row(dialog, 2, words), row(dialog, 1, "最早"))), store, messageActions = ChatMessageActions(), onRefresh = {}) }
        await("a chat with an ad") { has("最早") }
        tap(words)
        await("its menu") { has("标记为广告") }
        tap("标记为广告")
        await("the question") { has("标记为广告并隐藏") }
        check(listOf("#推广", "promo.example", "t.me/promo_bot", "发送人 林晓", "相似文案 #推广 #抽奖 新人专享福利，点…").all(::has)) { "Offered: ${nodes().mapNotNull { it.text }}" }
        tap("#推广")
        await("where the rule holds") { has("仅本会话") }
        checkAbove("隐藏")
        tap("取消")

        show(activity) { ExpressiveAdFilterSettingsScreen(account.slot) }
        await("no rules") { has("规则 (0)") }
        tap("添加规则")
        await("a new rule") { has("保存") }
        checkAbove("保存")
        search("特价")
        tap("指定会话")
        await("the chats") { has("生效范围") && has("测试群甲") }
        tap("测试群甲")
        await("back at the rule") { !has("生效范围") && has("测试群甲") }
        tap("保存")
        await("the rule") { has("关键词 · 特价") && has("测试群甲 · 已拦截 0 次") }
        check(filter.allRules.single().scopeDialogId == dialog)
        tap("更改范围")
        await("the chats again") { has("生效范围") }
        tap("所有会话")
        await("a tap changes the rule") { filter.allRules.single().scopeDialogId == 0L && has("所有会话 · 已拦截 0 次") }
    } finally { runOnMainSync { controller.allDialogs.remove(listed) } }
}
