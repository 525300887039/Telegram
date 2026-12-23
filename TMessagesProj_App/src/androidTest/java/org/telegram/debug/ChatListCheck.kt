package org.telegram.debug

import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ExpressiveHostBridge
import org.telegram.ui.expressive.*

import android.app.Activity
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.Collections

/** The page with the chats: on a phone one bar and under it nothing but chats, beside a rail the chats alone. Fixtures only. */

private fun chats(): List<DialogRow> = listOf(
    DialogRow(-1, "产品协作群", 12, false, "评审纪要已经发到群文件里了，大家抽空看一下", "10:42", pinned = true, kind = PeerKind.Group, senderPrefix = "陈越", mentions = 1),
    DialogRow(2, "收藏消息", 0, false, "安装包下载地址", "昨天", pinned = true, kind = PeerKind.Self),
    DialogRow(3, "林晓", 2, false, "晚上聊一下新界面？", "10:15", online = true),
    DialogRow(-4, "设计周刊", 38, false, "新的一期来了：为什么越来越多的应用把操作放进菜单里？", "09:58", kind = PeerKind.Channel, muted = true),
    DialogRow(5, "王明", 0, false, "好的，周四下午见", "09:31", outState = DialogOutState.Read),
    DialogRow(-6, "Android 开发交流", 1204, false, "有人试过新的下拉刷新吗", "09:12", kind = PeerKind.Group, muted = true, senderPrefix = "李雷"),
    DialogRow(7, "陈越", 0, false, "", "08:47", draft = "我看了一下，首页的"),
    DialogRow(8, "妈妈", 0, true, "记得吃早饭", "08:20"),
    DialogRow(-9, "摄影爱好者", 3, false, "", "昨天", kind = PeerKind.Group, typing = "韩梅梅正在输入…", unreadReactions = 1),
    DialogRow(-10, "周末徒步小分队", 0, false, "集合地点改到东门", "昨天", kind = PeerKind.Group, senderPrefix = "你", outState = DialogOutState.Sent),
    DialogRow(-11, "话题讨论区", 1, false, "新话题：发布流程", "昨天", kind = PeerKind.Group, badgeUnit = DialogBadgeUnit.UnknownTopics),
    DialogRow(-12, "官方通知", 0, false, "你的登录验证码已过期", "周六", kind = PeerKind.Channel),
    DialogRow(13, "韩梅梅", 0, false, "图片", "周六", outState = DialogOutState.Failed),
    DialogRow(14, "快递小哥", 0, false, "放门口了", "周五", muted = true),
    DialogRow(-15, "一个名字特别长的讨论组，长到一行写不下，后面的时间和未读数还要对齐", 7, false, "收到", "周五", kind = PeerKind.Group, senderPrefix = "王明"),
    DialogRow(16, "李雷", 0, false, "语音通话 3 分钟", "周四"),
    DialogRow(17, "房东", 0, false, "水电费已经收到", "周三", outState = DialogOutState.None),
    DialogRow(-18, "读书会", 0, false, "下周读第三章", "12月8日", kind = PeerKind.Group, senderPrefix = "林晓"),
    DialogRow(-19, "技术周报", 5, false, "第 128 期", "12月6日", kind = PeerKind.Channel),
    DialogRow(20, "健身教练", 0, false, "明天老时间", "12月2日"),
)
private val everything = listOf(DialogFolder(0, "全部", 9), DialogFolder(ARCHIVE_FOLDER_ID, "归档", 1, isArchive = true))
private val sorted = listOf(DialogFolder(0, "全部", 9), DialogFolder(3, "工作", 3), DialogFolder(4, "家人", 1), DialogFolder(5, "频道"), DialogFolder(ARCHIVE_FOLDER_ID, "归档", 1, isArchive = true))

/** The home screen as the app puts it together. An account is all that is missing. */
@Composable
private fun Home(dark: Boolean, view: DialogListView, note: String?, list: @Composable () -> Unit) = ExpressiveTheme(dark = dark, dynamicColor = false) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val size = expressiveWindowClass(maxWidth)
        val phone = size == ExpressiveWindowClass.Compact
        val beside = size == ExpressiveWindowClass.Expanded
        val nav = remember { ExpressiveNavState() }
        val bar = remember { ListBarSlot() }
        val newChat: @Composable () -> Unit = {
            if (bar.taken == null) FloatingActionButton(onClick = {}, shape = RoundedCornerShape(18.dp), containerColor = MaterialTheme.colorScheme.primaryContainer) {
                Icon(ExpressiveIcons.EditSquare, "新建聊天", Modifier.size(22.dp))
            }
        }
        CompositionLocalProvider(LocalExpressiveWindowClass provides size, LocalListBar provides bar) {
            Scaffold(
                topBar = {
                    if (phone) PageBar(bar, { HomeTitle(HomeTab.Chats.label, note, bar.tabs) }, {}) { BarButton(ExpressiveIcons.Bookmark, "收藏消息") {} }
                },
                bottomBar = {
                    if (phone) NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                        listOf(HomeTab.Chats to ExpressiveIcons.Chat, HomeTab.Contacts to ExpressiveIcons.Contacts, HomeTab.Settings to ExpressiveIcons.Settings).forEach { (tab, icon) ->
                            NavigationBarItem(tab == HomeTab.Chats, {}, { Icon(icon, null, Modifier.size(22.dp)) }, label = { Text(tab.label) })
                        }
                    }
                },
                floatingActionButton = { if (phone) newChat() },
                containerColor = MaterialTheme.colorScheme.background
            ) { padding ->
                val top = if (phone) 0.dp else padding.calculateTopPadding()
                val sides = LocalLayoutDirection.current
                val around = PaddingValues(padding.calculateStartPadding(sides), padding.calculateTopPadding() - top, padding.calculateEndPadding(sides), padding.calculateBottomPadding())
                Box(Modifier.fillMaxSize().padding(around).consumeWindowInsets(padding).imePadding()) {
                    ExpressiveAdaptiveShell(size, hasDetail = false, top = top, rail = {
                        ExpressiveNavRail(
                            nav.homeTab.takeIf { !view.searching }, { nav.selectTab(it, view, beside) }, tabsEnabled = true,
                            onSearch = { nav.searchChats(view, beside) }, searching = view.searching && nav.homeTab == HomeTab.Chats, onOpenSavedMessages = {}, note = note, top = top
                        )
                    }, listPane = {
                        Box(Modifier.fillMaxSize()) {
                            Column(Modifier.fillMaxSize()) {
                                if (!phone) PaneBar(bar)
                                if (nav.homeTab == HomeTab.Chats) list() else Text("另一页")
                            }
                            if (!phone) {
                                Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) { newChat() }
                                ChosenBar(bar, Modifier.align(Alignment.BottomCenter))
                            }
                        }
                    }, detailPane = {})
                }
            }
        }
    }
}

/** A finger that comes down at [from], goes to [to] and rests there before it leaves, so that nothing is thrown. */
internal fun ReadOnlyDialogsCheck.drag(x: Float, from: Float, to: Float, atEnd: () -> Unit = {}) {
    val finger = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
    val down = SystemClock.uptimeMillis()
    fun send(action: Int, y: Float) {
        val at = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 1, finger, at, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        try { sendPointerSync(event) } finally { event.recycle() }
    }
    send(MotionEvent.ACTION_DOWN, from)
    for (step in 1..16) {
        send(MotionEvent.ACTION_MOVE, from + (to - from) * step / 16)
        SystemClock.sleep(16)
    }
    SystemClock.sleep(250)
    atEnd()
    send(MotionEvent.ACTION_UP, to)
    settle()
}

/** Pulls the chat list down at its top by [distance] dp. */
internal fun ReadOnlyDialogsCheck.pullList(distance: Int, atEnd: () -> Unit = {}) {
    val density = targetContext.resources.displayMetrics.density
    // The button stands at the end of the bar above the list, or at the top of the rail before it.
    val button = Rect().also { (nodes().lastOrNull { it.contentDescription?.toString() in setOf("搜索", "清除搜索") } ?: searchInRail()).getBoundsInScreen(it) }
    val from = button.bottom + 24 * density
    val x = if (button.left < 100 * density) button.right + 160 * density else button.left - 80 * density
    // The first of it only tells a pull from a tap.
    val slop = android.view.ViewConfiguration.get(targetContext).scaledTouchSlop
    drag(x, from, from + slop + distance * density, atEnd)
}

/** A rail has words under its icons, and nothing but the words is read out. */
private fun ReadOnlyDialogsCheck.searchInRail() = nodes().first { it.text?.toString() == "搜索" }

/** Opens the search of the chat list, from the bar above it or from the rail. */
internal fun ReadOnlyDialogsCheck.openListSearch() = if (hasDescription("搜索")) tapDescription("搜索") else tap("搜索")

/** The filters of the chat list are out of sight until the list is pulled down. */
internal fun ReadOnlyDialogsCheck.pullFilters() {
    if (has("仅未读")) return
    pullList(60)
    await("the filters of the list") { has("仅未读") }
}

/** Opens the search of the chat list if it is closed, and puts the keyboard away, which takes half of the list. */
internal fun ReadOnlyDialogsCheck.searchList(text: String) {
    if (nodes().none { it.className == "android.widget.EditText" }) {
        openListSearch()
        await("the search of the list") { nodes().any { it.className == "android.widget.EditText" } }
    }
    search(text)
    hideKeyboard()
}

private fun ReadOnlyDialogsCheck.hideKeyboard() {
    runOnMainSync { ExpressiveHostBridge.getCurrentActivity()?.let { AndroidUtilities.hideKeyboard(it.window.decorView) } }
    settle()
}

internal fun ReadOnlyDialogsCheck.checkChatListPage(activity: Activity) {
    val density = activity.resources.displayMetrics.density
    fun box(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)
    fun text(text: String) = box(nodes().first { it.text?.toString() == text })
    fun described(label: String) = box(nodes().first { it.contentDescription?.toString() == label })
    fun field() = nodes().firstOrNull { it.className == "android.widget.EditText" }
    val done = Collections.synchronizedList(ArrayList<String>())
    val opened = Collections.synchronizedList(ArrayList<Long>())
    val actions = DialogListActions(
        pin = { id, on -> done += "pin $id $on" }, mute = { id, on -> done += "mute $id $on" },
        archive = { ids, on -> done += "archive $ids $on" }, markRead = { ids, read -> done += "read $ids $read" }
    )
    val server = GlobalSearchProvider(isOnline = { true },
        searchPeers = { listOf(GlobalSearchPeer(3, "林晓", "@linxiao", PeerKind.User), GlobalSearchPeer(-77, "林间小路", "@forestpath", PeerKind.Channel)) },
        searchMessages = { _, _, _ -> GlobalMessagesPage(listOf(GlobalSearchMessage(-1, "产品协作群", PeerKind.Group, messageId = 5, snippet = "林晓：我把新的首页发到群里了，大家先看看，有问题直接回复这条消息，下午三点之前改完", time = "昨天")), reachedEnd = true) }
    )
    var refreshed = 0
    var view = DialogListView()
    var dark by mutableStateOf(false)
    var folders by mutableStateOf(everything)
    var open by mutableStateOf<Long?>(null)
    var note by mutableStateOf<String?>(null)
    val railed = activity.resources.configuration.screenWidthDp >= 600
    /** Whether the rail shows this as the place where one is. */
    fun here(name: String) = nodes().first { it.text?.toString() == name }.andAround().any { it.isSelected }
    fun page(name: String, fresh: DialogListView = DialogListView()) {
        view = fresh
        runOnMainSync {
            checkNotNull(composeView(activity.window.decorView)).setContent {
                // Nothing is left of the page before.
                key(fresh) { Home(dark, fresh, note) {
                    ReadOnlyDialogRows(
                        chats(), view = fresh, folders = folders, selectedFolderId = fresh.folderId, onSelectFolder = { fresh.folderId = it }, actions = actions,
                        activeDialogId = open, onOpen = { opened += it.id }, globalSearch = server, onPullRefresh = { refreshed++ }
                    )
                } }
            }
        }
        await("the page: $name") { has("林晓") }
        SystemClock.sleep(300)
        settle()
        keepShot("list-$name")
    }

    page("plain")
    val first = text("产品协作群")
    // The hole of a camera can be higher than the bar around it.
    val above = if (railed) checkNotNull(ViewCompat.getRootWindowInsets(activity.window.decorView)).getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()).top else described("搜索").bottom
    check(first.top - above < 36 * density) { "There is room above the first chat: it begins at ${first.top}, what is above it ends at $above" }
    if (railed) check(text("搜索").let { it.right < first.left && it.top > above } && here("消息") && !here("搜索")) { "The search is not in the rail: ${text("搜索")}" }
    check(field() == null && !has("仅未读") && !has("归档 · 1 未读")) { "The search or the filters are there without being asked for" }
    val times = chats().map { it.time }.toSet()
    val ends = nodes().filter { it.isVisibleToUser && it.text?.toString() in times }.map { box(it).right }.toSet()
    check(ends.max() - ends.min() <= 1) { "The times end at $ends" }

    // A short pull brings the filters, and the list takes them away again. A long one asks for news as well.
    pullList(14)
    await("not pulled far enough") { !has("仅未读") }
    pullList(60) { keepShot("list-pulled") }
    await("the filters") { has("仅未读") && has("归档 · 1 未读") }
    check(refreshed == 0) { "A short pull asks for news" }
    val under = text("产品协作群")
    check(under.top > first.top) { "The filters cover the first chat" }
    drag(under.exactCenterX(), under.top + 200 * density, under.top + 100 * density)
    await("gone with the list") { !has("仅未读") }
    page("again")
    pullList(330) { keepShot("list-refreshing") }
    await("news were asked for") { refreshed == 1 }

    // A filter that is on stays in sight, and the back key turns it off.
    page("filters")
    pullFilters()
    tap("仅未读")
    await("unread chats only") { has("林晓") && has("妈妈") && !has("王明") }
    keepShot("list-unread")
    val start = text("林晓")
    drag(start.exactCenterX(), start.top + 160 * density, start.top.toFloat())
    await("still there") { has("仅未读") }
    val moved = !has("林晓") || text("林晓") != start // A tall window has room for all of them.
    check(onMain { view.stepBack() }) { "Nothing to go back from" }
    await("every chat again, and the filters at their top only") { listOf("王明", "陈越", "周末徒步小分队").any(::has) && has("仅未读") != moved }

    // With the filters on, a low window above a keyboard has less room than they take.
    runOnMainSync {
        checkNotNull(composeView(activity.window.decorView)).setContent {
            ExpressiveTheme(dark = false, dynamicColor = false) {
                Column(Modifier.fillMaxSize()) {
                    Column(Modifier.height(80.dp)) { ReadOnlyDialogRows(chats(), view = remember { DialogListView().apply { unread = true } }, folders = everything) }
                    Text("下面是键盘")
                }
            }
        }
    }
    await("no room for the list") { has("下面是键盘") && !has("林晓") }

    // What there is to say about the connection moves nothing.
    note = "等待网络…"
    page("offline")
    check(has("等待网络…") && text("产品协作群").top == first.top) { "The list makes room for a note" }
    if (railed) check(text("等待网络…").right < first.left && text("等待网络…").top > text("收藏").bottom) { "The note is at ${text("等待网络…")}" }
    note = null

    // The search takes the bar, and gives it back. In a rail it stays where it is.
    page("search")
    openListSearch()
    await("the field, ready to type in") { field()?.isFocused == true && (railed || !hasDescription("搜索")) && hasDescription("关闭搜索") && !has("仅未读") }
    if (railed) check(here("搜索") && !here("消息")) { "The rail does not say that this is the search" }
    keepShot("list-search-empty")
    searchList("林")
    await("only the match") { has("林晓") && !has("王明") }
    searchList("林晓")
    await("what the server knows") { has("林间小路") && has("产品协作群") }
    check(nodes().count { it.text?.toString() == "林晓" && it.className != "android.widget.EditText" } == 1) { "A chat of the list is found twice" }
    keepShot("list-search")
    tapDescription("清除搜索")
    await("ready for something else") { field()?.isFocused == true && listQuery().isEmpty() && has("王明") }
    tapDescription("关闭搜索")
    await("the bar as it was") { field() == null && (hasDescription("搜索") || here("消息")) }
    openListSearch()
    await("the field again") { field()?.isFocused == true }
    hideKeyboard()
    await("the chats without the keyboard") { has("林晓") }
    tap("林晓")
    await("opened, and there is nothing to come back to") { opened.toList() == listOf(3L) && field() == null }
    if (railed) {
        await("the rail says so") { here("消息") }
        searchList("林")
        await("only the match again") { has("林晓") && !has("王明") }
        // It is where one is already, so that a screen reader has nothing to press. A finger has.
        text("搜索").let { drag(it.exactCenterX(), it.exactCenterY(), it.exactCenterY()) }
        await("typing goes on where it was") { field()?.isFocused == true && listQuery() == "林" }
        tap("消息")
        await("the plain list") { field() == null && has("王明") && here("消息") }
        tap("联系人")
        await("another page") { has("另一页") && here("联系人") }
        tap("搜索")
        // On a phone that lies on its side, the keyboard leaves room for the field alone.
        await("the search from there") { field()?.isFocused == true && here("搜索") }
        tapDescription("关闭搜索")
        await("the list without it") { field() == null && has("林晓") }
    }

    // Chats are chosen without moving any.
    page("choosing")
    val before = text("王明")
    fun hold(name: String) {
        check(nodes().first { it.text?.toString() == name }.andAround().first { it.isLongClickable }.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) { "Cannot hold $name" }
        settle()
    }
    hold("林晓")
    tap("王明")
    await("two of them") { has("已选 2 个") && (railed || !hasDescription("搜索")) && !hasDescription("新建聊天") }
    check(text("王明") == before) { "The list moved from $before to ${text("王明")}" }
    check(described("取消选择").let { if (railed) it.top > before.bottom else it.bottom < first.top }) { "What can be done is at ${described("取消选择")}" }
    keepShot("list-selecting")
    tapDescription("标为已读")
    await("both are read") { done.toList() == listOf("read [3, 5] true") && hasDescription("新建聊天") }
    hold("收藏消息"); tapDescription("更多操作")
    await("no archive for the own notes") { has("清空记录") && !has("归档") }
    keepShot("list-selecting-menu")
    sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
    await("the menu is closed") { !has("清空记录") && has("林晓") }
    tap("林晓"); tapDescription("更多操作"); tap("归档")
    await("only the other one goes there") { done.last() == "archive [3] true" }

    // Folders stand where the name of the page is, the archive with the filters. Beside a rail they are what there is a bar for.
    folders = sorted
    open = 5
    page("folders")
    check(has("工作") && !has("归档 · 1 未读") && text("产品协作群").top - first.top < if (railed) 60 * density else 1f) { "Folders take more than their line" }
    if (railed) {
        val there = text("工作")
        hold("林晓")
        await("one chosen") { has("已选 1 个") }
        check(text("工作") == there) { "The folders make way for what is over the list" }
        keepShot("list-folders-selecting")
        tapDescription("取消选择")
        await("none chosen") { !has("已选 1 个") }
    }
    tap("工作")
    await("the folder") { view.folderId == 3 }
    pullFilters()
    tap("归档 · 1 未读")
    await("the archive") { view.folderId == ARCHIVE_FOLDER_ID }
    settle()
    keepShot("list-archive")
    check(onMain { view.stepBack() } && view.folderId == 0)
    dark = true
    page("dark")
    dark = false
    open = null
    folders = everything
}
