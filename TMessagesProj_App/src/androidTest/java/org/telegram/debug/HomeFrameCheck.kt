package org.telegram.debug

import android.app.Activity
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import org.telegram.messenger.voip.VoIPGroupNotification
import org.telegram.messenger.voip.VoIPService
import org.telegram.tgnet.TLRPC
import org.telegram.ui.expressive.*
import java.util.Collections

/** What is around the pages: the two panes, what goes on above them, and whose chats they are. Parts of the "fixes" suite. Fixtures only. */

private fun AccessibilityNodeInfo.box() = Rect().also(::getBoundsInScreen)

private val owner = DialogAccount(0, 101, 95)
private val people = listOf("林晓" to 7L, "陈越" to 8L, "研发群" to -9L)
private fun chat(name: String, id: Long) = ChatSelection(owner, id, name, if (id < 0) PeerKind.Group else PeerKind.User)

/** The list leads to one page after the other, and each page can be gone back to as it was left. */
internal fun ReadOnlyDialogsCheck.checkPanes(activity: Activity) {
    val nav = ExpressiveNavState()
    var loaded = 0
    show(activity) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            ExpressiveAdaptiveShell(
                expressiveWindowClass(maxWidth), hasDetail = nav.canPop,
                rail = { ExpressiveNavRail(HomeTab.Chats, {}, tabsEnabled = true) },
                listPane = {
                    Column {
                        people.forEach { (name, id) -> PeerRow(name, id, PeerKind.User, "最近在线", onClick = { nav.openFromList(chat(name, id)) }) }
                    }
                },
                detailPane = {
                    val page = nav.current
                    OpenPage(nav, page) {
                        when (page) {
                            is ExpressiveDestination.Chat -> Text("聊天 ${page.selection.name} ${page.initialAnchorId}")
                            is ExpressiveDestination.AddContact -> {
                                var changed by remember { mutableStateOf(false) }
                                AskBeforeLeaving(changed) { nav.pop() }
                                Button({ changed = true }) { Text(if (changed) "改过了" else "改一下") }
                            }
                            else -> {
                                val rows = rememberInPage("rows") { loaded++; List(80) { "第 ${it + 1} 名" } }
                                LazyColumn(Modifier.fillMaxSize(), rememberLazyListState()) { items(rows) { Text(it, Modifier.padding(16.dp)) } }
                            }
                        }
                    }
                }
            )
        }
    }
    await("the list") { has("研发群") }
    settle()
    val window = activity.window.decorView.width
    val beside = activity.resources.configuration.screenWidthDp >= 840
    fun row() = nodes().first { it.text?.toString() == "林晓" }.andAround().first { it.isClickable }.box()
    check(row().width() > window * 0.7f) { "The list leaves most of the window empty: ${row()} of $window" }
    keepShot("panes-alone")
    for ((name, id) in people) {
        if (!beside) runOnMainSync { nav.resetToHome() } // The list is under the page.
        await("the list again") { has(name) }
        tap(name)
        await("the chat with $name") { has("聊天 $name 0") && onMain { nav.backStack.size == 2 } }
        check(!has("选择一个会话"))
        if (beside) check(row().width() < window / 2) { "No room for the page: ${row()}" }
        check(onMain { (nav.current as ExpressiveDestination.Chat).selection.dialogId } == id)
    }
    keepShot("panes")

    runOnMainSync { nav.push(ExpressiveDestination.ReactionRank(chat("研发群", -9L))) }
    await("a long page") { has("第 1 名") }
    val list = nodes().filter { it.isScrollable }.maxBy { it.box().height() }
    repeat(2) { check(list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)); settle() }
    fun first() = nodes().first { it.isVisibleToUser && it.text?.startsWith("第 ") == true }.let { it.text.toString() to it.box().top }
    var place = first()
    await("it came to rest") { SystemClock.sleep(200); first().let { now -> (now == place).also { place = now } } }
    check(place.first != "第 1 名") { "It does not move" }
    runOnMainSync { nav.openMessage(chat("研发群", -9L), 40) }
    await("the message over it") { has("聊天 研发群 40") }
    runOnMainSync { nav.pop() }
    await("back in the same list") { has(place.first) }
    settle()
    check(first() == place && loaded == 1) { "At ${first()} instead of $place, loaded $loaded times" }
    runOnMainSync { nav.pop() }
    await("and back in the chat") { has("聊天 研发群 0") }
    runOnMainSync { nav.push(ExpressiveDestination.ReactionRank(chat("研发群", -9L))) }
    await("a page that is opened anew begins at its top") { has("第 1 名") && loaded == 2 }
    runOnMainSync { nav.pop() }

    // What was not saved is not lost to a tap on the rail or in the list.
    fun leave() = runOnMainSync { nav.leaving { nav.resetToHome() } }
    fun edit() = runOnMainSync { nav.push(ExpressiveDestination.AddContact(owner)) }
    edit()
    await("a page to write on") { has("改一下") }
    leave()
    await("nothing to ask about") { !has("改一下") }
    edit()
    await("the page once more") { has("改一下") }
    tap("改一下")
    await("written") { has("改过了") }
    leave()
    await("it asks") { has("放弃修改？") }
    tap(Ex.cancel)
    await("all of it is still there") { !has("放弃修改？") && has("改过了") }
    sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    await("the back key asks as well") { has("放弃修改？") }
    tap("放弃")
    await("gone") { !has("放弃修改？") && !has("改过了") && onMain { !nav.canPop } }

    // The system may close the app at any time.
    val state = Bundle()
    val host = activity as ExpressiveActivity
    runOnMainSync {
        host.nav.push(ExpressiveDestination.Chat(chat("研发群", -9L)))
        callActivityOnSaveInstanceState(activity, state)
        // For the activity this is the way out. Its pages would stand still from now on.
        (host.lifecycle as LifecycleRegistry).currentState = Lifecycle.State.RESUMED
        host.nav.resetToHome()
    }
    val way = state.keySet().mapNotNull { state.get(it) as? Bundle }.firstNotNullOfOrNull { restorePendingRoute(it) }
    check(way is ExpressiveIncomingAction.OpenChatById && way.dialogId == -9L && way.accountKey == owner.key) { "The open chat is not kept: $way" }
}

/** A call that was put aside is above the page, never over it, and what can be done in a call can be told apart. */
internal fun ReadOnlyDialogsCheck.checkCallWindow(activity: Activity) {
    val done = Collections.synchronizedList(ArrayList<String>())
    fun call(muted: Boolean = false, camera: Boolean = false) = ExpressiveCallUiState(
        "林晓", 7L, isOutgoing = true, isVideo = camera, phase = ExpressiveCallPhase.Active, statusLabel = "12:34", durationText = "12:34",
        muted = muted, speakerOn = false, localVideoActive = camera
    )
    show(activity) {
        Column {
            CallBar(call(), { done += "open" })
            BarRow({ BarButton(ExpressiveIcons.Back, "返回") { done += "back" } }, { Text("产品协作群") }, { BarButton(ExpressiveIcons.Search, "搜索") {} })
        }
    }
    await("the call and the page") { has("林晓") && has("12:34") && hasDescription("挂断") && has("产品协作群") }
    settle()
    keepShot("call-aside")
    val bar = nodes().first { it.contentDescription?.toString() == "挂断" }.box()
    check(nodes().first { it.contentDescription?.toString() == "返回" }.box().top >= bar.bottom) { "The call is over the bar of the page" }
    tapDescription("返回")
    tap("林晓")
    check(done.toList() == listOf("back", "open")) { "$done" }

    // In use, with all that there can be.
    var muted by mutableStateOf(false)
    show(activity) {
        Box(Modifier.width(280.dp)) { Row { CallControls(call(muted, camera = true), "听筒", loud = false, { muted = !muted }, { done += "sound" }, { done += "camera" }, { done += "turn" }, { done += "end" }) } }
    }
    val words = listOf("静音", "听筒", "摄像头", "翻转镜头", "挂断")
    await("the buttons") { words.all(::has) }
    settle()
    keepShot("call-buttons")
    val places = words.map { word -> nodes().first { it.text?.toString() == word }.andAround().first { it.isClickable }.box() }
    check(places.all { it.width() >= 48 * activity.resources.displayMetrics.density - 1 } && places.zipWithNext().all { (a, b) -> a.right <= b.left }) { "They do not fit: $places" }
    fun mute() = nodes().first { it.text?.toString() == "静音" }.andAround().first { it.isCheckable }.isChecked
    check(!mute())
    tap("静音")
    await("it says that it is on") { mute() }
    done.clear()
    for (word in words.drop(1)) tap(word)
    check(done.toList() == listOf("sound", "camera", "turn", "end")) { "$done" }

    // A video fills the window, and what the system draws over it has to be light. Neither is so for a voice, or a call that was put aside.
    fun put(call: VoIPService?, name: String, value: Any?) = VoIPService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(call, value)
    try {
        for (video in listOf(true, false)) {
            runOnMainSync {
                put(null, "sharedInstance", VoIPService().also { call ->
                    call.videoCall = video
                    put(call, "user", TLRPC.TL_user().apply { id = 7; first_name = "林晓" })
                    put(call, "currentState", VoIPService.STATE_ESTABLISHED)
                    for (sinks in listOf("localSink", "remoteSink")) put(call, sinks, Array(2) { VoIPService.ProxyVideoSink() })
                })
            }
            val window = CallWindow()
            show(activity) { ExpressiveTheme(dark = true, dynamicColor = false) { ExpressiveCallOverlay(window) } }
            await("the call") { hasDescription("收起通话") && has("林晓") }
            await("words that can be read at night, video $video") {
                val shot = screen()
                try {
                    listOf("林晓", "静音").all { word ->
                        val box = nodes().first { it.text?.toString() == word }.box()
                        (box.top until box.bottom).any { y -> (box.left until box.right).any { x -> shot.getPixel(x, y) == ExpressiveDarkColors.onSurface.toArgb() } }
                    }
                } finally { shot.recycle() }
            }
            keepShot("call-${if (video) "video" else "voice"}-dark")
            await("light or not, video $video") { onMain { window.onPicture } == video }
            tapDescription("收起通话")
            await("the page again") { onMain { window.aside != null && !window.onPicture } }
        }
    } finally {
        show(activity) { Text("通话结束") }
        settle()
        runOnMainSync { put(null, "sharedInstance", null) }
    }

    // An invitation needs no account to be shown.
    val before = VoIPGroupNotification.currentState
    VoIPGroupNotification.currentState = VoIPGroupNotification.State(
        1, 9_000_000_001L, 123, 7, 85, 11, true, Long.MAX_VALUE, TLRPC.TL_groupCall().apply { id = 85; conference = true }, arrayListOf()
    )
    try {
        val window = CallWindow()
        show(activity) { ExpressiveCallOverlay(window) }
        await("who calls, and what to do about it") { has("拒接") && has("接听") && has("群组视频通话") }
        check(!hasDescription("收起通话") && onMain { window.aside } == null) { "A call that rings cannot be put aside" }
        settle()
        keepShot("call-incoming")
    } finally {
        VoIPGroupNotification.currentState = before
        show(activity) { Text("通话结束") }
    }
}

/** The other account is behind the picture of this one. Who has only one sees nothing of it. */
internal fun ReadOnlyDialogsCheck.checkAccountButton(activity: Activity) {
    var active by mutableStateOf(0)
    var both by mutableStateOf(true)
    fun accounts() = listOf(SettingsAccountInfo(0, 101, "小王", active = active == 0), SettingsAccountInfo(2, 303, "工作号", active = active == 2)).take(if (both) 2 else 1)
    val phone = activity.resources.configuration.screenWidthDp < 600
    show(activity) {
        val button: @Composable () -> Unit = { AccountButton(accounts()) { active = it } }
        if (phone) PageBar(ListBarSlot(), { HomeTitle("消息", null, null) }, button) {}
        else ExpressiveNavRail(HomeTab.Chats, {}, tabsEnabled = true, onSearch = {}, onOpenSavedMessages = {}, header = button)
    }
    await("the account of now") { hasDescription("切换账号，现在是「小王」") }
    keepShot("account")
    tapDescription("切换账号，现在是「小王」")
    await("both of them") { has("工作号") && has("小王") && hasDescription("现在的账号") }
    keepShot("accounts")
    tap("工作号")
    await("the other one") { !has("工作号") && hasDescription("切换账号，现在是「工作号」") && active == 2 }
    runOnMainSync { both = false; active = 0 }
    await("only one") { nodes().none { it.contentDescription?.startsWith("切换账号") == true } }
}

/** An invitation says what it leads to. Whatever it is doing, it can be closed. */
internal fun ReadOnlyDialogsCheck.checkInvitation(activity: Activity) {
    val invite = ExpressiveInvitePreview("x", "周末徒步小分队", "每周六早上出发，新人先看置顶。", 128, isChannel = false, isBroadcast = false, requestNeeded = true)
    var open by mutableStateOf(true)
    show(activity) { if (open) InviteDialog(DialogAccount(0, 5, 5), invite, { error("Joined without an account") }) { open = false } }
    await("what it is") { has("周末徒步小分队") && has("群组 · 128 位成员") && has("管理员同意后才能加入。") && has("申请加入") }
    keepShot("invite")
    tap("申请加入")
    await("it says why it did not work") { nodes().any { it.text?.contains("请重试") == true } && has("申请加入") }
    tap(Ex.cancel)
    await("closed") { !open && !has("周末徒步小分队") }
}
