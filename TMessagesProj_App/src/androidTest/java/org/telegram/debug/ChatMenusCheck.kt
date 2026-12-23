package org.telegram.debug

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import org.telegram.tgnet.TLRPC
import org.telegram.ui.expressive.*
import java.io.File
import java.util.Collections

/** What can be done with a message, the way back from what it quotes, and where it can go, as parts of the "fixes" suite. Fixtures only. */

private fun said(id: Int, text: String, mine: Boolean = false) = CachedMessage(
    id, text, 1_700_000_000 + id * 60, mine, true, source = TLRPC.TL_message().apply { this.id = id; message = text }
)

private fun AccessibilityNodeInfo.box() = Rect().also(::getBoundsInScreen)

/** Everything that the menu of a message can say or once said. */
private val MENU_WORDS = setOf(
    "查看回应的人", "回复", "复制", "转发", "编辑", "保存", "保存 3 项", "用其他应用打开", "选择文字", "置顶", "取消置顶", "删除", "取消", "多选消息", "消息操作"
)

internal fun ReadOnlyDialogsCheck.checkMessageMenu(activity: Activity, folder: File, store: ChatDraftStore) {
    val key = ChatKey(DialogAccount(0, 101, 88), -9250)
    val did = Collections.synchronizedList(ArrayList<String>())
    val image = picture(File(folder, "menu.png"), 64, 48)
    val file = File(folder, "说明.pdf").apply { writeText("pdf") }
    fun photo(id: Int, text: String = "") = said(id, text).let { row ->
        row.copy(source = row.source!!.apply { grouped_id = 5 }, media = CachedMedia(MediaKind.Photo, "图 $id", file = image, image = image, width = 64, height = 48))
    }
    val own = "自己发的一段话，可以编辑"
    val rows = listOf(
        said(9, own, mine = true), photo(5), photo(4), photo(3, "三张照片"), said(2, "").copy(media = CachedMedia(MediaKind.Document, "说明.pdf", "3 B", file = file))
    )
    val actions = ChatMessageActions(
        canEdit = { it.mine }, canDelete = { true }, canDeleteForAll = { true }, canForward = { true }, canPin = { true }, canReact = { true }, setReactions = { _, _ -> },
        copyText = { did += "copy ${it.id}" }, editMessage = { message, text -> did += "edit ${message.id} $text" },
        canExportMedia = { true }, openExternal = { did += "open ${it.id}" }, saveMedia = { did += "save ${it.id}"; Result.success("已保存到相册") }
    )
    show(activity) { CachedChatBody(key, Result.success(rows), store, messageActions = actions, onRefresh = {}) }
    await("the chat") { has(own) && has("三张照片") && has("说明.pdf") }
    settle()
    fun menu(of: String, vararg words: String) {
        actOn(of, "打开消息操作")
        await("the menu of $of") { hasPane("消息操作") }
        val shown = nodes().mapNotNull { it.text?.toString() }.filter { it in MENU_WORDS }
        check(shown == words.toList()) { "The menu of $of: $shown" }
    }
    fun closed(what: String) = await(what) { !hasPane("消息操作") && has(own) }

    menu(own, "回复", "复制", "转发", "编辑", "选择文字", "置顶", "删除")
    keepShot("message-menu")
    val last = nodes().first { it.text?.toString() == "删除" }.box()
    check(last.height() > 0 && last.bottom <= activity.resources.displayMetrics.heightPixels) { "The last line is out of sight: $last" }
    tap("复制")
    closed("copied")
    check(did.toList() == listOf("copy 9")) { "$did" }

    // A part of it: a finger that rests on a word chooses that, and nothing is chosen before.
    fun button(label: String) = allNodes().first { it.text?.toString() == label }.andAround().first { it.isClickable || !it.isEnabled }
    fun chosen() = allNodes().none { it.text?.toString() == "长按文字开始选择" }
    fun press(label: String) { check(button(label).performAction(AccessibilityNodeInfo.ACTION_CLICK)); settle() }
    fun choose(from: Int, to: Int) {
        menu(own, "回复", "复制", "转发", "编辑", "选择文字", "置顶", "删除")
        tap("选择文字")
        await("the text to choose from") { has("长按文字开始选择") && has(own) }
        check(!button("复制").isEnabled && !button("引用").isEnabled) { "Nothing is chosen yet" }
        val text = nodes().first { it.text?.toString() == own } // Any text says that it can do this, but only this one does.
        check(text.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, from)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, to)
        })) { "Cannot choose a part" }
        await("a part is chosen") { chosen() && button("复制").isEnabled && button("引用").isEnabled }
    }
    choose(4, 7)
    press("复制")
    closed("a part is copied")
    val clipboard = targetContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    onMain { clipboard.primaryClip?.getItemAt(0)?.text?.toString() }.let { check(it == own.substring(4, 7)) { "Copied: $it" } }
    choose(0, 4)
    press("引用")
    closed("a part is answered")
    store.read(key).let { check(it.replyId == 9 && it.quoteReplyId == 9 && it.quoteStart == 0 && it.quoteEnd == 4) { "$it" } }
    tapDescription("取消回复")
    menu(own, "回复", "复制", "转发", "编辑", "选择文字", "置顶", "删除")
    tap("选择文字")
    await("the text again") { has("长按文字开始选择") }
    settle()
    val words = nodes().first { it.text?.toString() == own }.box()
    val line = minOf(words.height().toFloat(), 24 * activity.resources.displayMetrics.density)
    // On a device on its side the system says that a window is up to half a line higher than where it can be seen.
    for (half in 1..2) if (!chosen()) hold(words.left + words.width() * 0.1f, words.top + line / 2 * half)
    await("a finger that rests on a word chooses it") { chosen() && button("复制").isEnabled }
    keepShot("choose-text")
    press("取消")
    closed("nothing is copied")

    // What was typed is not thrown away by a finger beside the window.
    did.clear()
    fun type() {
        menu(own, "回复", "复制", "转发", "编辑", "选择文字", "置顶", "删除")
        tap("编辑")
        await("ready to type") { has("编辑消息") && nodes().any { it.className == "android.widget.EditText" && it.isFocused } }
        search("改过的话")
        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK) // The keyboard may take the first one.
        SystemClock.sleep(300)
        if (!has("放弃修改？")) sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("a question first") { has("放弃修改？") }
    }
    type()
    tap("取消")
    await("still there") { has("编辑消息") && !has("放弃修改？") && searchText() == "改过的话" }
    tap("保存")
    closed("saved")
    check(did.toList() == listOf("edit 9 改过的话")) { "$did" }
    type()
    tap("放弃")
    closed("given up")
    check(did.size == 1) { "$did" }

    // An album is one message.
    did.clear()
    check(nodes().first { it.contentDescription?.toString() == "图 4" }.andAround().first { it.isLongClickable }.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) { "A picture of an album cannot be held down" }
    await("held down, the album is chosen") { has("已选 3 条消息") && !hasDescription(CLOSE_VIEWER) }
    tapDescription("退出多选")
    await("the page") { !has("已选 3 条消息") }
    menu("三张照片", "回复", "复制", "转发", "保存 3 项", "选择文字", "置顶", "删除")
    tap("保存 3 项")
    closed("saved as a whole")
    await("and it says so once") { has("已保存 3 项到相册") }
    check(did.toList() == listOf("save 3", "save 4", "save 5")) { "$did" }

    // Nothing here can show a file, so there is no page that says so.
    did.clear()
    tap("说明.pdf")
    await("the file is handed over") { did.toList() == listOf("open 2") }
    check(!hasDescription(CLOSE_VIEWER)) { "A page without anything on it" }
    menu("说明.pdf", "回复", "转发", "保存", "置顶", "删除")
    sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    closed("the end")
}

private fun ReadOnlyDialogsCheck.hold(x: Float, y: Float) {
    val down = SystemClock.uptimeMillis()
    for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
        if (action == MotionEvent.ACTION_UP) SystemClock.sleep(900)
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        try { sendPointerSync(event) } finally { event.recycle() }
    }
    settle()
}

/** A quote leads to a message in the middle of the page, and from there back to where the reader was. */
internal fun ReadOnlyDialogsCheck.checkWayBack(activity: Activity, store: ChatDraftStore) {
    val early = "很早的话"
    val long = List(120) { "第 ${it + 1} 行" }.joinToString("\n")
    fun rows(ids: IntRange) = ids.reversed().map { id ->
        when (id) {
            20 -> said(id, early)
            30 -> said(id, long)
            90 -> said(id, "引用了它").copy(replyPreview = early, replyToMsgId = 20)
            else -> said(id, "消息 $id")
        }
    }
    var loaded by mutableStateOf(rows(61..100))
    var newer by mutableStateOf(false)
    val position = LazyListState()
    var back: (() -> Boolean)? = null
    var gate = CompletableDeferred<Unit>()
    fun open(old: Boolean) { loaded = rows(if (old) 1..40 else 61..100); newer = old }
    show(activity) {
        CachedChatBody(
            ChatKey(DialogAccount(0, 101, 89), -9251), Result.success(loaded), store, position = position, hasNewer = newer, pinnedMessageId = 30, pinnedText = "很长的一条",
            onJumpToMessage = { id -> gate.await(); open(id <= 40) }, onLatest = { open(false) }, onRegisterBackHandler = { back = it }, onRefresh = {}
        )
    }
    fun goBack() = onMain { checkNotNull(back)() }
    fun list() = nodes().first { it.isScrollable }.box()
    await("the end of the chat") { has("消息 100") }
    settle()
    check(!goBack()) { "There is nowhere to go back to" }
    runOnMainSync { position.requestScrollToItem(8, 11) }
    await("a message with a quote") { has(early) }
    settle()
    val place = onMain { position.readingPlace() }
    tap(early)
    await("it says that something is on its way") { nodes().any { it.className == "android.widget.ProgressBar" } }
    gate.complete(Unit)
    fun inTheMiddle() {
        await("what was quoted") { has(early) && !has("引用了它") && onMain { !position.isScrollInProgress } && nodes().none { it.className == "android.widget.ProgressBar" } }
        settle()
        val page = list()
        val row = nodes().first { it.text?.toString() == early }.box()
        check(kotlin.math.abs(row.centerY() - page.centerY()) < page.height() / 6) { "Not in the middle: $row of $page" }
    }
    inTheMiddle()
    keepShot("jump")
    check(goBack()) { "The back key leaves the chat" }
    await("back at the same place") { onMain { position.readingPlace() == place && !position.isScrollInProgress } && has("引用了它") }
    check(!goBack()) { "Only once" }

    tap(early)
    inTheMiddle()
    tapDescription("滚动到底部")
    await("the arrow leads back as well") { onMain { position.readingPlace() == place } && has("引用了它") }
    tapDescription("滚动到底部")
    await("and then to the end") { has("消息 100") && onMain { !position.canScrollBackward } }

    // Whoever read on from there wants to leave with the back key.
    runOnMainSync { position.requestScrollToItem(8, 11) }
    await("the quote again") { has(early) && has("引用了它") }
    tap(early)
    inTheMiddle()
    runOnMainSync { position.requestScrollToItem(0) }
    await("read on") { !has(early) }
    check(!goBack()) { "The back key leads somewhere else" }

    // From the end of the chat to a message that is longer than the page.
    tapDescription("滚动到底部")
    await("the end again") { has("消息 100") && onMain { !position.canScrollBackward } }
    tapDescription("置顶消息")
    await("the pinned message") { has(long) && onMain { !position.isScrollInProgress } }
    settle()
    val page = list()
    val row = nodes().first { it.text?.toString() == long }.box()
    check(row.top >= page.top && row.top - page.top < page.height() / 4) { "It does not begin at the top: $row of $page" }
    check(goBack()) { "No way back to the end" }
    await("back at the end") { has("消息 100") && onMain { !position.canScrollBackward } }
}

/** The chats to forward to have most of the window. What was chosen, and the button, stay below them. */
internal fun ReadOnlyDialogsCheck.checkForwardWindow(activity: Activity) {
    val sent = Collections.synchronizedList(ArrayList<String>())
    val targets = List(30) { ForwardTarget(1000L + it, "会话 ${it + 1}", PeerKind.User) } + ForwardTarget(2000L, "旧项目群", PeerKind.Group, about = "已归档")
    val actions = ChatMessageActions(forwardTargets = { targets }, forwardWithOptions = { list, target, options -> sent += "${list.map { it.id }} ${target.dialogId} ${options.silent} ${options.hideSender} ${options.comment}" })
    var open by mutableStateOf(true)
    show(activity) { if (open) AdvancedForwardDialog(listOf(said(1, "转发我"), said(2, "还有我")), actions, {}, { open = false }, { open = false }) }
    await("the window") { has("转发 2 条消息") && has("会话 1") }
    settle()
    val list = nodes().first { it.isScrollable }.box()
    check(list.height() > activity.resources.displayMetrics.heightPixels * 0.45f) { "The chats have only $list" }
    fun ready() = nodes().first { it.text?.toString()?.let { text -> text == "转发" || text.startsWith("转发（") } == true }.andAround().first { it.isClickable || !it.isEnabled }.isEnabled
    check(!ready()) { "Nobody is chosen yet" }
    tap("会话 2")
    tap("会话 1")
    await("both stand below") { hasDescription("移除 会话 2") && hasDescription("移除 会话 1") && has("转发（2）") && ready() }
    check(nodes().first { it.isScrollable }.box().top == list.top) { "The list jumped" }
    tapDescription("转发选项")
    await("how they arrive") { has("不显示发送人") && has("不带说明文字") && has("静音发送") }
    tap("不显示发送人")
    tap("静音发送")
    keepShot("forward-options")
    sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    await("it says what is not as usual") { has("不显示发送人 · 静音发送") }
    keepShot("forward")
    tapDescription("移除 会话 1")
    await("one is left") { !hasDescription("移除 会话 1") && hasDescription("移除 会话 2") && has("转发") }
    val comment = nodes().last { it.className == "android.widget.EditText" }
    check(comment.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "看看这个") }))
    settle()
    // A search narrows the list down. What was chosen stays.
    search("旧项目")
    await("an archived one says so") { has("旧项目群") && has("已归档") && !has("会话 3") && hasDescription("移除 会话 2") }
    tapDescription("清除搜索")
    await("all of them") { has("会话 3") }
    tap("转发")
    await("sent, and closed") { !open && sent.toList() == listOf("[1, 2] 1001 true true 看看这个") }
}

/** Below an upright picture there is room for what it says. */
internal fun ReadOnlyDialogsCheck.checkUprightPicture(activity: Activity, folder: File, store: ChatDraftStore) {
    val image = picture(File(folder, "upright.png"), 90, 200)
    fun row(id: Int, text: String) = said(id, text).copy(media = CachedMedia(MediaKind.Photo, "竖图 $id", file = image, image = image, width = 900, height = 2000))
    val window = expressiveWindowClass(activity.resources.configuration.screenWidthDp.dp)
    show(activity) {
        CompositionLocalProvider(LocalExpressiveWindowClass provides window) {
            CachedChatBody(ChatKey(DialogAccount(0, 101, 90), -9252), Result.success(listOf(row(1, "一段很长的说明文字。".repeat(12)))), store, messageActions = ChatMessageActions(), onRefresh = {})
        }
    }
    await("the picture") { hasDescription("竖图 1") }
    settle()
    val screen = activity.resources
    val width = nodes().first { it.contentDescription?.toString() == "竖图 1" }.box().width() / screen.displayMetrics.density
    check(width >= if (screen.configuration.screenWidthDp >= 600) 355f else 200f) { "The words have only $width dp" }
    keepShot("upright")
}
