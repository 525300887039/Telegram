package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.SharedConfig
import org.telegram.tgnet.TLRPC
import java.io.File

/** The pages of a group and of a channel: they are for the messages, not for the room and the words around them. Fixtures only. */

private const val GROUP = -9301L
private const val CHANNEL = -9302L
private const val START = 1_700_000_000

private class Speaker(val id: Long, val name: String)
private val LIN = Speaker(9311, "林晓")
private val CHEN = Speaker(9312, "陈越")
private val WANG = Speaker(9313, "王明")
private val PAPER = Speaker(CHANNEL, "设计周刊")

private fun said(id: Int, by: Speaker?, text: String, minute: Int = id * 7): CachedMessage = CachedMessage(
    id, text, START + minute * 60, mine = by == null, replyable = true, senderId = by?.id ?: 1L, sender = by?.name ?: "我",
    source = TLRPC.TL_message().apply { this.id = id; message = text }
)
private fun notice(id: Int, text: String, action: TLRPC.MessageAction) = said(id, LIN, text)
    .copy(replyable = false, service = true, source = TLRPC.TL_messageService().apply { this.id = id; this.action = action })
private fun CachedMessage.with(media: CachedMedia, group: Long = 0L) = copy(media = media, source = TLRPC.TL_message().apply { id = this@with.id; message = this@with.text; grouped_id = group; post = this@with.source!!.post })
private fun CachedMessage.answering(id: Int, by: String, preview: String) = copy(replyToMsgId = id, replySender = by, replyPreview = preview)
/** A post of the channel itself. */
private fun posted(id: Int, text: String) = said(id, PAPER, text).also { it.source!!.post = true }

private const val QUESTION = "下周的发布时间定了吗？我这边需要提前两天准备安装包和说明，最好今天能确认下来，不然周末要加班。"

/** Newest first, as the cache gives them. */
private fun groupRows(folder: File): List<CachedMessage> {
    fun photo(name: String, width: Int, height: Int, color: Int) =
        CachedMedia(MediaKind.Photo, "图片", file = picture(File(folder, "$name.png"), width, height, color), image = File(folder, "$name.png"), width = width, height = height)
    fun poll() = CachedPoll("周五聚餐去哪儿？", isQuiz = false, closed = false, multipleChoice = false, revotingDisabled = false, totalVoters = 5,
        options = listOf(CachedPollOption("火锅", byteArrayOf(1), 3, chosen = true, correct = false), CachedPollOption("烧烤", byteArrayOf(2), 2, chosen = false, correct = false)))
    return listOf(
        notice(1, "林晓 邀请了 陈越", TLRPC.TL_messageActionChatAddUser()),
        notice(2, "Alice 加入了群组", TLRPC.TL_messageActionChatJoinedByLink()),
        notice(3, "王明 加入了群组", TLRPC.TL_messageActionChatJoinedByLink()),
        said(4, LIN, "大家好"),
        said(5, CHEN, QUESTION),
        said(6, null, "周四下午").answering(5, CHEN.name, QUESTION),
        said(7, WANG, "好").answering(6, "我", "周四下午"),
        said(8, WANG, "那我先把说明写了，写完发到群里大家一起看", minute = 50),
        said(9, LIN, "").with(photo("wide", 1280, 720, Color.rgb(120, 160, 210))),
        said(10, LIN, "新的首页，左边是改之前的").with(photo("page", 900, 1200, Color.rgb(210, 170, 120)))
            .copy(reactions = listOf(MessageReactionChip("👍", 3, chosen = true), MessageReactionChip("🔥", 1))),
        said(11, CHEN, "").with(CachedMedia(MediaKind.Document, "发布说明.pdf", "1.2 MB · application/pdf", file = picture(File(folder, "paper.bin"), 8, 8))),
        said(12, CHEN, "").with(CachedMedia(MediaKind.Document, "安装包.zip", "86.4 MB · application/zip")),
        said(13, WANG, "现场照片", minute = 95).with(photo("a", 800, 800, Color.rgb(150, 190, 150)), 7L),
        said(14, WANG, "", minute = 95).with(photo("b", 800, 800, Color.rgb(190, 150, 170)), 7L),
        said(15, WANG, "", minute = 95).with(photo("c", 800, 800, Color.rgb(150, 160, 200)), 7L),
        said(16, null, "收到"),
        said(17, LIN, "").with(CachedMedia(MediaKind.Poll, "周五聚餐去哪儿？", "投票 · 5 票", poll = poll())),
        said(18, null, "都行").answering(17, LIN.name, "投票：周五聚餐去哪儿？"),
    ).sortedByDescending { it.id }
}

private fun channelRows(folder: File): List<CachedMessage> = listOf(
    posted(1, "本周的更新比较少，主要是修复了几处小问题。").copy(views = 12_400, hasComments = true, commentsCount = 18),
    posted(2, "新的一期来了：为什么越来越多的应用把操作放进菜单里？").with(
        CachedMedia(MediaKind.Photo, "图片", file = picture(File(folder, "cover.png"), 1280, 640, Color.rgb(110, 140, 190)), image = File(folder, "cover.png"), width = 1280, height = 640)
    ).copy(views = 9_870, hasComments = true, commentsCount = 42),
    posted(3, "明天停更一天。").copy(views = 8_100, hasComments = true),
    notice(4, "频道头像已更新", TLRPC.TL_messageActionChatEditPhoto()),
    posted(5, "读者来信：上一期提到的配色工具在哪里下载？\n链接在第一条评论里。").copy(views = 5_030, hasComments = true, commentsCount = 3),
).sortedByDescending { it.id }

/** One of everything else that a message can be. */
private fun otherRows(folder: File, sound: File): List<CachedMessage> {
    fun film(name: String, width: Int, height: Int) = CachedMedia(MediaKind.Video, "$name.mp4", "0:42 · 3.1 MB", file = sound,
        image = picture(File(folder, "$name.png"), width, height, Color.rgb(90, 110, 130)), width = width, height = height, durationSeconds = 42)
    val page = CachedMedia(MediaKind.WebPage, "网页标题", "网页的说明，一般有一两行那么长，再长就不全部显示了。", image = picture(File(folder, "site.png"), 640, 320, Color.rgb(160, 140, 200)),
        width = 640, height = 320, site = "Example", link = LinkPicture(small = true, video = false))
    return listOf(
        said(1, LIN, "转发的内容会说明是从哪里来的").copy(forwarded = "设计周刊"),
        said(2, LIN, "录了一段，声音有点小").with(film("lying", 1280, 720)),
        said(3, CHEN, "").with(film("upright", 720, 1280)),
        said(4, CHEN, "").with(CachedMedia(MediaKind.Voice, "语音", "0:06", file = sound, durationSeconds = 6)),
        said(5, null, "").with(CachedMedia(MediaKind.Audio, "一首歌.m4a", "0:06 · 40 KB", file = sound, durationSeconds = 6)),
        said(6, WANG, "").with(CachedMedia(MediaKind.Voice, "语音", "0:12", durationSeconds = 12)),
        said(7, WANG, "").with(CachedMedia(MediaKind.Location, "人民公园", "南京西路 231 号")),
        said(8, WANG, "").with(CachedMedia(MediaKind.Contact, "李雷", "+86 138 0013 8000")),
        said(9, LIN, "看看这个 https://example.com/page").with(page),
        said(10, LIN, "").with(CachedMedia(MediaKind.Photo, "图片", spoiler = true, width = 800, height = 600)),
        said(11, null, "改过的消息，后面跟着时间").copy(edited = true),
        said(12, CHEN, "这条被撤回了").copy(antiDeleted = true),
        said(13, null, "这条没有发出去").copy(id = -13, sendState = MessageObject.MESSAGE_SEND_STATE_SEND_ERROR),
        said(14, WANG, "请选择").copy(inlineKeyboard = listOf(listOf(InlineKeyboardButtonItem("同意", InlineButtonAction.CopyText("1")), InlineKeyboardButtonItem("拒绝", InlineButtonAction.CopyText("2")))))
    ).sortedByDescending { it.date }
}

/** The pages around the chats: what they are for begins at once, and no line is spent on what the page says already. */
internal fun ReadOnlyDialogsCheck.checkLeanPages(activity: Activity) {
    fun dp(size: Int) = (size * activity.resources.displayMetrics.density).toInt()
    fun box(text: String) = Rect().also { nodes().first { node -> node.text?.toString() == text }.getBoundsInScreen(it) }
    fun page(name: String, shows: String, content: @Composable () -> Unit) {
        show(activity) { content() }
        await("the page: $name") { has(shows) }
        SystemClock.sleep(300)
        settle()
        keepShot("lean-$name")
    }

    val chats = listOf(
        DialogRow(1, "林晓", 2, false, "晚上聊一下新界面", "10:15"), DialogRow(2, "产品协作群", 0, false, "评审纪要已发", "昨天", kind = PeerKind.Group),
        DialogRow(3, "没有消息的频道", 0, false, kind = PeerKind.Channel)
    )
    page("chats", "林晓") { ReadOnlyDialogRows(chats, folders = listOf(DialogFolder(0, "全部", 2), DialogFolder(3, "工作", 1))) }
    check(!has("仅未读") && has("工作")) { "The filter is there without being asked for" }
    check(box("产品协作群").top - box("林晓").top <= dp(70)) { "Chats are ${box("产品协作群").top - box("林晓").top} px apart" }
    check(!has("点击查看消息") && !has("频道") && nodes().none { it.text?.startsWith("会话 · ") == true }) { "Words without a meaning in the list" }
    page("contacts", "林晓") {
        ExpressiveContactsBody(listOf(ContactRow(101L, "林晓", "linxiao", "", "在线", lastSeen = 100), ContactRow(102L, "陈越", "chenyue", "", "2 小时前上线", lastSeen = 50)))
    }
    check(ContactSort.entries.none { has(it.label) } && nodes().none { it.className == "android.widget.EditText" || it.text?.startsWith("新建") == true }) { "More than the contacts is there without being asked for" }
    check(box("陈越").top - box("林晓").top <= dp(66)) { "Contacts are ${box("陈越").top - box("林晓").top} px apart" }

    val account = DialogAccount(0, 101, 85)
    val group = ChatSelection(account, GROUP - 200, "研发协作群", PeerKind.Group)
    val facts = ProfileSnapshot(group, statusText = "128 位成员", about = "设计与工程讨论", inviteLink = "https://t.me/+sample", canManageGroup = true, linkedChatId = CHANNEL, linkedChatTitle = PAPER.name)
    page("profile", "研发协作群") { ExpressiveProfileScreen(facts, ProfileActions(), SharedMediaRepository()) }
    check(has("群管理") && has("关联频道") && has(SharedMediaTab.Media.label)) { "The first screen does not reach what was shared" }
    tapDescription("更多操作")
    await("what is done only once") { has("退出群组") }
    page("bare-profile", "林晓") { ExpressiveProfileScreen(ProfileSnapshot(ChatSelection(account, LIN.id, LIN.name, PeerKind.User)), ProfileActions(), SharedMediaRepository()) }
    check(!has("用户名") && !has("手机号") && nodes().none { it.text?.contains("暂无") == true }) { "It says what it does not know" }

    val controller = MessagesController.getInstance(0)
    runOnMainSync { controller.putChat(TLRPC.TL_channel().apply { id = -group.dialogId; title = group.name; megagroup = true; creator = true }, true) }
    page("group-settings", "慢速模式") { GroupSettingsPanel(group, rememberPageTask(), onDeleted = {}) }
    check(!hasDescription("保存名称") && !hasDescription("保存简介")) { "There is a button to save what did not change" }
    search("新名字")
    await("a changed name can be saved") { hasDescription("保存名称") && !hasDescription("保存简介") }
    fun folder(id: Int, title: String, about: Int) = MessagesController.DialogFilter().apply { this.id = id; name = title; order = id; flags = about; alwaysShow.add(5L) }
    val folders = listOf(folder(71, "工作", MessagesController.DIALOG_FILTER_FLAG_GROUPS), folder(72, "家人", MessagesController.DIALOG_FILTER_FLAG_CONTACTS))
    // It was tried just now, so the page does not try it again.
    val proxy = newProxyInfo("127.0.0.1", 9, "", "", "").apply { availableCheckTime = SystemClock.elapsedRealtime() }
    try {
        runOnMainSync { controller.dialogFilters.addAll(folders); SharedConfig.loadProxyList(); SharedConfig.proxyList.add(proxy) }
        page("folders", "工作") { ExpressiveFoldersSettingsScreen(0) }
        check(box("家人").top - box("工作").top <= dp(72) && hasDescription("上移") && hasDescription("下移")) { "A folder takes several lines" }
        page("proxies", "127.0.0.1:9") { ExpressiveProxySettingsScreen(0) }
    } finally { runOnMainSync { controller.dialogFilters.removeAll(folders.toSet()); SharedConfig.proxyList.remove(proxy) } }
    page("notifications", "消息通知") { ExpressiveNotificationsSettingsScreen(0) }
    page("privacy", "应用密码锁") { ExpressivePrivacySettingsScreen(0) {} }
    page("storage", "缓存") { ExpressiveDataStorageScreen(0, onOpenProxy = {}) }
    page("sessions", "扫码登录电脑版或网页版") { ExpressiveSessionsSettingsScreen(0) }
    fun liked(id: Int, text: String, by: Int) = posted(id, text).also {
        with(it.source!!) {
            date = (System.currentTimeMillis() / 1000).toInt() - 3_600 * id; views = 900 * id; dialog_id = CHANNEL; peer_id = TLRPC.TL_peerChannel().apply { channel_id = -CHANNEL }
            reactions = TLRPC.TL_messageReactions().apply {
                results.add(TLRPC.TL_reactionCount().apply { reaction = TLRPC.TL_reactionEmoji().apply { emoticon = "👍" }; count = by })
            }
        }
    }
    page("rank", "新的一期来了") {
        ExpressiveReactionRankScreen(ChatSelection(account, CHANNEL, PAPER.name, PeerKind.Channel), listOf(liked(3, "明天停更一天。", 4), liked(2, "新的一期来了", 31), liked(1, "", 12)), {})
    }
    check(box("明天停更一天。").top > box("新的一期来了").top && has("图片、视频或文件") && has("已统计 3 条消息")) { "The ranking does not show what it counted" }
}

/** What is on the pages of chats, how close together, and what a tap or a swipe does there. */
internal fun ReadOnlyDialogsCheck.checkChatPages(activity: Activity, folder: File, sound: File, store: ChatDraftStore) {
    val window = when (activity.resources.configuration.screenWidthDp) { in 0..599 -> ExpressiveWindowClass.Compact; in 600..839 -> ExpressiveWindowClass.Medium; else -> ExpressiveWindowClass.Expanded }
    fun dp(size: Int) = (size * activity.resources.displayMetrics.density).toInt()
    fun box(node: AccessibilityNodeInfo) = Rect().also { node.getBoundsInScreen(it) }
    fun words(text: String) = nodes().filter { it.text?.toString() == text }.map(::box)
    fun bubble(text: String) = box(generateSequence(nodes().first { it.text?.toString() == text }) { it.parent }.first { it.isLongClickable })
    fun page(name: String, dialogId: Long, rows: List<CachedMessage>, atEnd: () -> Unit = {}, atStart: (ChatKey) -> Unit = {}) {
        val list = LazyListState()
        val bar = ChatBarSlot()
        val key = ChatKey(DialogAccount(0, 101, 84), dialogId)
        show(activity) {
            CompositionLocalProvider(LocalExpressiveWindowClass provides window, LocalChatBar provides bar) {
                Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("会话", Modifier.weight(1f))
                    bar.tools?.invoke()
                }
                CachedChatBody(key, Result.success(rows), store, position = list, business = ChatBusiness({ NativeDraft() }, { null }, { _, _, _ -> }, {}),
                    messageActions = ChatMessageActions(), onOpenComments = { }, onOpenPeer = { _, _ -> }, onOpenUrl = null, onRefresh = {})
            }
        }
        fun look(place: String, check: () -> Unit): Int {
            SystemClock.sleep(1_000) // The pictures.
            settle()
            keepShot("$name-$place")
            for (word in listOf("操作", "回复", "搜索", "最新消息", "图片", "本机文件", "打开本机媒体", "媒体消息")) check(!has(word)) { "$name, $place: $word is on the page" }
            check()
            return onMain { list.layoutInfo.visibleItemsInfo.size }
        }
        await("the newest message") { has(rows.first().text) }
        check(box(nodes().first { it.contentDescription?.toString() == "搜索" }).centerY() < words("会话").single().bottom + dp(12)) { "The tools are not beside the name" }
        val newest = look("end", atEnd)
        runOnMainSync { list.requestScrollToItem(rows.size) }
        val oldest = look("start") { atStart(key) }
        sendStatus(0, Bundle().apply { putString("stream", "Pages: $name $newest rows at the end, $oldest rows at the start\n") })
    }

    val rows = groupRows(folder)
    fun time(text: String) = formatMessageTime(rows.first { it.text == text }.date)
    page("group", GROUP, rows, atEnd = {
        val got = words("收到").single()
        check(bubble("收到").width() < dp(150)) { "Two characters fill ${bubble("收到").width()} px" }
        check(words(time("收到")).any { it.centerY() in got.top..got.bottom && it.left >= got.right }) { "The time is not beside the last words" }
        val quote = words("投票：周五聚餐去哪儿？").minBy { it.height() }
        check(quote.height() < dp(24) && words("都行").single().top - quote.bottom < dp(12)) { "The quote takes more than its line: $quote, ${words("都行")}" }
    }, atStart = { key ->
        check(words(QUESTION).minOf { it.height() } < dp(24)) { "A long quote takes several lines: ${words(QUESTION)}" }
        // Beside a small bubble there is nothing to see, but it is the line of that message.
        val y = bubble("大家好").exactCenterY()
        val right = activity.resources.displayMetrics.widthPixels - dp(40)
        val down = SystemClock.uptimeMillis()
        for (step in 0..11) {
            val action = when (step) { 0 -> MotionEvent.ACTION_DOWN; 11 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, right - dp(112) * minOf(step, 10) / 10f, y, 0)
            try { sendPointerSync(event) } finally { event.recycle() }
            SystemClock.sleep(16)
        }
        await("a swipe beside the bubble answers it") { hasDescription("取消回复") && store.read(key).replyId == 4 }
        tapDescription("取消回复")
        await("no answer") { !hasDescription("取消回复") && store.read(key).replyId == 0 }
        tap("大家好")
        await("a tap opens the menu") { hasPane("消息操作") && has("回复") }
        tap("回复")
        await("the answer") { !hasPane("消息操作") && hasDescription("取消回复") && store.read(key).replyId == 4 }
        tapDescription("取消回复")
        tap("王明 加入了群组 · 另有 2 条")
        await("who came, at a tap") { has("林晓 邀请了 陈越\nAlice 加入了群组\n王明 加入了群组") }
        tap("林晓 邀请了 陈越\nAlice 加入了群组\n王明 加入了群组")
        await("and back") { has("王明 加入了群组 · 另有 2 条") }
    })
    page("others", GROUP - 100, otherRows(folder, sound))
    // Between two people it is clear who writes.
    page("two", LIN.id, listOf(said(3, LIN, "好的，晚上见"), said(2, null, "七点？"), said(1, LIN, "今天还来吗")), atEnd = { check(!has(LIN.name)) { "The name is over every message" } })
    runOnMainSync { MessagesController.getInstance(0).putChat(TLRPC.TL_channel().apply { id = -CHANNEL; title = PAPER.name; broadcast = true }, true) }
    page("channel", CHANNEL, channelRows(folder), atEnd = {
        check(!has(PAPER.name)) { "Every post has the name of the channel" }
        check(nodes().none { it.className == "android.widget.EditText" } && nodes().none { it.text?.contains("只读频道") == true }) { "There is a place for a composer" }
    })
}

/** Much in a message can be tapped. Its words are the message itself, however close to them a name, a link or a button stands. */
internal fun ReadOnlyDialogsCheck.checkTapsOnWords(activity: Activity, store: ChatDraftStore) {
    val led = java.util.Collections.synchronizedList(ArrayList<String>())
    val wrong = ArrayList<String>()
    val actions = ChatMessageActions(canReact = { true }, setReactions = { _, _ -> led += "a reaction" }, votePoll = { _, _ -> led += "a vote" })
    fun dp(size: Int) = size * activity.resources.displayMetrics.density
    fun box(shows: (String) -> Boolean) = Rect().also { place -> nodes().first { node -> node.text?.toString()?.let(shows) == true }.getBoundsInScreen(place) }
    fun box(text: String) = box { it == text }
    fun chat(dialogId: Long, rows: List<CachedMessage>, shows: String, mode: ChatBottomBarMode = ChatBottomBarMode.Normal) {
        show(activity) {
            CachedChatBody(ChatKey(DialogAccount(0, 101, 86), dialogId), Result.success(rows), store, business = ChatBusiness({ NativeDraft() }, { null }, { _, _, _ -> }, {}),
                messageActions = actions, bottomBarMode = mode, onOpenUrl = { led += it }, onOpenPeer = { id, _ -> led += "$id" }, onOpenComments = { led += "comments" }, onRefresh = {})
        }
        await("the chat with $shows") { has(shows) }
        settle()
    }
    // Only a finger gets more room than what it is meant for, so it has to say that it is one.
    val finger = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
    fun outcome() = if (hasPane("消息操作")) "the menu" else if (has("已选 1 条消息")) "the selection" else led.firstOrNull()
    fun touch(x: Float, y: Float, hold: Boolean = false) {
        val down = SystemClock.uptimeMillis()
        val at = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            if (action == MotionEvent.ACTION_UP) SystemClock.sleep(if (hold) 900 else 60)
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 1, finger, at, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { sendPointerSync(event) } finally { event.recycle() }
        }
    }
    /** What a finger does that comes down there. */
    fun expect(result: String, place: String, x: Float, y: Float, hold: Boolean = false) {
        led.clear()
        touch(x, y, hold)
        val until = SystemClock.uptimeMillis() + 2_000
        while (outcome() == null && SystemClock.uptimeMillis() < until) SystemClock.sleep(50)
        val got = outcome()
        if (got != result) wrong += "$place gives $got, not $result"
        if (got == "the menu") sendKeyDownUpSync(KeyEvent.KEYCODE_BACK) else if (got == "the selection") tapDescription("退出多选")
        await("the page after $place") { !hasPane("消息操作") && !has("已选 1 条消息") }
        settle()
    }

    val links = "两个小链接在下一行\n1 和 2"
    fun link(at: Int) = TLRPC.TL_messageEntityTextUrl().apply { offset = at; length = 1; url = "https://example.com/" + links[at] }
    chat(GROUP - 300, listOf(
        said(4, WANG, "按钮上面的最后一行").copy(reactions = listOf(MessageReactionChip("👍", 3)), hasComments = true, commentsCount = 3),
        said(3, CHEN, "引用下面的第一行").answering(1, "原作者", "原来的话"),
        said(2, CHEN, links).also { it.source!!.entities.addAll(listOf(link(10), link(14))) },
        said(1, LIN, "名字下面的第一行")
    ), shows = "名字下面的第一行")
    keepShot("taps")
    val name = box(LIN.name)
    val first = box("名字下面的第一行")
    expect("9311", "the name", name.exactCenterX(), name.exactCenterY())
    expect("the menu", "the line below the name", first.left + dp(8), first.top + dp(8))
    val linked = box(links)
    val line = linked.height() / 2f
    expect("https://example.com/1", "the link", linked.left + dp(4), linked.top + line * 1.5f)
    expect("the menu", "the line above the link", linked.left + dp(4), linked.top + line * 0.7f)
    expect("the selection", "the link held down", linked.left + dp(4), linked.top + line * 1.5f, hold = true)
    val answer = box("引用下面的第一行")
    expect("the menu", "the line below the quote", answer.left + dp(8), answer.top + dp(8))
    val last = box("按钮上面的最后一行")
    val comments = box("3 条评论")
    val reaction = box { "👍" in it }
    expect("comments", "the button", comments.exactCenterX(), comments.exactCenterY())
    expect("the menu", "the line above the button", comments.exactCenterX(), last.bottom - dp(6))
    expect("the menu", "the line above the reaction", reaction.exactCenterX(), last.bottom - dp(6))
    expect("the selection", "the button held down", comments.exactCenterX(), comments.exactCenterY(), hold = true)
    expect("the selection", "the reaction held down", reaction.exactCenterX(), reaction.exactCenterY(), hold = true)
    // While messages are chosen, a tap on what is in them chooses as well.
    led.clear()
    touch(first.left + dp(8), first.exactCenterY(), hold = true)
    await("the first one chosen") { has("已选 1 条消息") }
    settle()
    box(links).let { touch(it.left + dp(4), it.top + it.height() * 0.75f) }
    await("the one with the links chosen") { has("已选 2 条消息") }
    box("3 条评论").let { touch(it.exactCenterX(), it.exactCenterY()) }
    await("the one with the button chosen") { has("已选 3 条消息") }
    if (led.isNotEmpty()) wrong += "choosing messages leads to $led"
    tapDescription("退出多选")
    await("the page after choosing") { !has("已选 3 条消息") }
    box { "👍" in it }.let { expect("a reaction", "the reaction", it.exactCenterX(), it.exactCenterY()) }

    val poll = CachedPoll("周五聚餐去哪儿？", isQuiz = false, closed = false, multipleChoice = false, revotingDisabled = false, totalVoters = 5,
        options = listOf(CachedPollOption("火锅", byteArrayOf(1), 3, chosen = true, correct = false), CachedPollOption("烧烤", byteArrayOf(2), 2, chosen = false, correct = false)))
    chat(GROUP - 301, listOf(said(1, LIN, "").with(CachedMedia(MediaKind.Poll, "周五聚餐去哪儿？", "投票 · 5 票", poll = poll))), shows = "撤回投票")
    val back = box("撤回投票")
    expect("the menu", "the option above taking the vote back", back.exactCenterX(), box("烧烤").bottom + dp(4))
    expect("the selection", "taking the vote back, held down,", back.exactCenterX(), back.exactCenterY(), hold = true)
    expect("a vote", "taking the vote back", back.exactCenterX(), back.exactCenterY())

    // Where one cannot write, there is no answer to begin.
    runOnMainSync { MessagesController.getInstance(0).putChat(TLRPC.TL_channel().apply { id = -CHANNEL; title = PAPER.name; broadcast = true }, true) }
    for (mode in listOf(ChatBottomBarMode.Normal, ChatBottomBarMode.JoinChannel)) {
        chat(CHANNEL, listOf(posted(1, "明天停更一天。")), shows = "明天停更一天。", mode)
        tap("明天停更一天。")
        await("the menu of a post") { hasPane("消息操作") && has("复制") }
        if (has("回复")) wrong += "$mode: the menu has an answer"
        tap("选择文字")
        await("a part of it can be copied") { has("长按文字开始选择") && has("复制") }
        if (has("引用")) wrong += "$mode: a part of it can be answered"
        tap("取消")
        await("the page again") { !has("长按文字开始选择") }
        actOn("明天停更一天。", "选中消息")
        await("the selection of a post") { has("已选 1 条消息") }
        if (hasDescription("回复")) wrong += "$mode: the selection can be answered"
        tapDescription("退出多选")
    }
    check(wrong.isEmpty()) { wrong.joinToString("; ") }
}
