package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC
import java.io.ByteArrayOutputStream
import java.util.Collections

/** The page of a person or a chat with what was shared there, who is in a group, and the ranking of a channel. Fixtures only. */

private val OWNER = DialogAccount(0, 101, 86)
private val LIN = ChatSelection(OWNER, 9601L, "林晓", PeerKind.User)
private val TEAM = ChatSelection(OWNER, -9602L, "研发协作群", PeerKind.Group)
private val WEEKLY = ChatSelection(OWNER, -9603L, "设计周刊", PeerKind.Channel)

/** Under the bar that the app has above a page. */
private fun ReadOnlyDialogsCheck.page(activity: Activity, title: String, content: @Composable ColumnScope.() -> Unit) = show(activity) {
    ExpressiveTheme(dark = false, dynamicColor = false) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            val bar = remember { ChatBarSlot() }
            CompositionLocalProvider(LocalChatBar provides bar) {
                Column {
                    BarRow(
                        { BarButton(ExpressiveIcons.Back, "返回") { bar.back.lastOrNull()?.invoke() } },
                        { bar.title.let { taken -> if (taken != null) taken() else Text(title, style = MaterialTheme.typography.titleLarge) } }
                    ) { bar.shownTools?.invoke() }
                    content()
                }
            }
        }
    }
}

private fun box(node: AccessibilityNodeInfo) = Rect().also { node.getBoundsInScreen(it) }
private fun ReadOnlyDialogsCheck.box(text: String) = box(nodes().first { it.text?.toString() == text })
private fun ReadOnlyDialogsCheck.chosen(chip: String) =
    nodes().first { it.text?.toString() == chip }.andAround().first { it.isCheckable || it.isClickable }.let { it.isChecked || it.isSelected }

/** Ninety pictures and films, which come fifty at a time, two files and a link. */
private class Shared {
    val asked: MutableList<String> = Collections.synchronizedList(ArrayList())
    @Volatile var broken = false
    private val colors = listOf(0xff516383, 0xff606e47, 0xff8a5a44).map { color ->
        val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(color.toInt()) }
        ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun picture(id: Int): SharedMediaItem {
        val film = id % 10 == 0
        val name = if (film) "视频 $id" else "图片 $id"
        val media = CachedMedia(if (film) MediaKind.Video else MediaKind.Photo, name, preview = colors[id % 3], durationSeconds = if (film) 83 else 0)
        return SharedMediaItem(id, SharedMediaTab.Media, name, "昨天", cachedMessage = CachedMessage(id, "", 1_700_000_000 + id * 60, false, true, media = media))
    }

    val repository = SharedMediaRepository(
        loadCounts = { mapOf(SharedMediaTab.Media to 90, SharedMediaTab.Files to 2, SharedMediaTab.Links to 1, SharedMediaTab.Gif to 0) },
        loadPage = { tab, before, limit ->
            asked += "$tab $before"
            if (broken) error("没有网络")
            when (tab) {
                SharedMediaTab.Media -> {
                    val newest = if (before == 0) 90 else before - 1
                    val ids = (newest downTo maxOf(1, newest - limit + 1)).toList()
                    SharedMediaPage(ids.map(::picture), if (ids.last() == 1) 0 else ids.last(), ids.last() == 1)
                }
                SharedMediaTab.Files -> SharedMediaPage(listOf(SharedMediaItem(201, tab, "说明.pdf", "860 KB · 昨天"), SharedMediaItem(202, tab, "路线图.xlsx", "12 KB · 昨天")))
                else -> SharedMediaPage(listOf(SharedMediaItem(301, tab, "Compose 性能指南", "developer.android.com · 昨天", url = "https://developer.android.com/compose")))
            }
        }
    )
}

internal fun ReadOnlyDialogsCheck.checkProfile(activity: Activity) {
    fun dp(size: Int) = (size * activity.resources.displayMetrics.density).toInt()
    val done = Collections.synchronizedList(ArrayList<String>())
    val shared = Shared()
    val visit = ProfileVisit()
    val actions = ProfileActions(
        openThisChat = { done += "chat" }, toggleMute = { done += "mute $it" }, openGroupManagement = { done += "members" },
        jumpToMessage = { done += "show $it" }, openUrl = { done += "open $it" }
    )
    val person = ProfileSnapshot(LIN, statusText = "在线", username = "@linxiao", about = "设计师", canCall = true)
    fun mount() = page(activity, "资料") { ExpressiveProfileScreen(person, actions, shared.repository, visit = visit) }

    mount()
    await("what was shared") { has("图片与视频 · 90") && hasDescription("图片 89，昨天") }
    keepShot("profile-person")
    val buttons = listOf("发消息", "静音", "搜索", "语音通话")
    check(buttons.all(::has) && buttons.map { box(it).left }.zipWithNext().all { (one, next) -> one < next }) { "The first thing to do is not to write to them" }
    check(!has("屏蔽用户") && !has("语音") && nodes().none { it.text?.startsWith("GIF") == true }) { "More than what is needed is there without being asked for" }
    tap("发消息")
    check(done.last() == "chat") { "It did ${done.last()}" }
    tap("静音")
    await("muted") { "mute true" in done && has("取消静音") }

    val cells = nodes().filter { it.isVisibleToUser && it.contentDescription?.endsWith("，昨天") == true }.map(::box)
    val line = cells.filter { it.top == cells.first().top }
    check(line.size >= 3 && line.all { it.width() >= dp(99) && kotlin.math.abs(it.width() - it.height()) <= 2 }) { "The pictures are not squares of a useful size: $line" }
    check(line.last().right - line.first().left >= activity.window.decorView.width * 9 / 10) { "The pictures do not fill the line: $line" }
    check(has("1:23")) { "A film does not say how long it is" }

    tapDescription("图片 89，昨天")
    await("a tap opens it") { hasDescription(CLOSE_VIEWER) }
    keepShot("profile-viewer")
    turnPage(forward = false)
    pressControl(CLOSE_VIEWER)
    await("the profile again") { !hasDescription(CLOSE_VIEWER) && hasDescription("图片 89，昨天") }

    gesture("图片 89，昨天", "更多操作")
    await("what else can be done with it") { has("在聊天中查看") }
    keepShot("profile-picture-menu")
    tap("在聊天中查看")
    await("its place in the chat") { done.last() == "show 89" }

    runOnMainSync { visit.position.requestScrollToItem(visit.position.layoutInfo.totalItemsCount - 1) }
    await("the older ones come by themselves") { onMain { visit.list(SharedMediaTab.Media).page?.reachedEnd == true } }
    runOnMainSync { visit.position.requestScrollToItem(visit.position.layoutInfo.totalItemsCount - 1) }
    await("down to the first one") { hasDescription("图片 1，昨天") }
    check(!has("加载更多") && shared.asked.toList() == listOf("Media 0", "Media 41")) { "Asked for ${shared.asked}" }

    // Somebody looks at a message in the chat, and comes back.
    runOnMainSync { visit.position.requestScrollToItem(36) }
    settle()
    val place = onMain { visit.position.firstVisibleItemIndex }
    show(activity) { Text("聊天") }
    mount()
    await("the same pictures at the same place") { nodes().any { it.contentDescription?.endsWith("，昨天") == true } && onMain { visit.position.firstVisibleItemIndex } == place }
    // How far down that is depends on how many pictures a line has.
    check(place > 2 && shared.asked.size == 2) { "It was at $place, and asked for ${shared.asked}" }

    runOnMainSync { visit.position.requestScrollToItem(0) }
    await("the kinds") { has("文件 · 2") }
    tap("文件 · 2")
    await("the files") { has("说明.pdf") && has("860 KB · 昨天") }
    keepShot("profile-files")
    tap("链接 · 1")
    await("the links") { has("Compose 性能指南") }
    tap("Compose 性能指南")
    check(done.last() == "open https://developer.android.com/compose") { "It did ${done.last()}" }

    val lost = Shared().apply { broken = true }
    val group = ProfileVisit()
    page(activity, "资料") { ExpressiveProfileScreen(ProfileSnapshot(TEAM, statusText = "128 位成员", canSeeMembers = true), actions, lost.repository, visit = group) }
    await("why there is nothing") { has("没有网络") && has("重试") }
    keepShot("profile-group")
    check(has("打开") && has("成员") && !has("群管理") && !has("群组")) { "A member is offered to manage the group, or cannot get into it" }
    lost.broken = false
    tap("重试")
    await("here they are") { hasDescription("图片 89，昨天") && !has("没有网络") }
}

internal fun ReadOnlyDialogsCheck.checkGroupMembers(activity: Activity) {
    fun dp(size: Int) = (size * activity.resources.displayMetrics.density).toInt()
    val done = Collections.synchronizedList(ArrayList<String>())
    val people = listOf(
        ManagedMember(1, "陈越", "在线", ManageRole.Owner, online = true),
        ManagedMember(2, "林晓", "2 小时前上线", ManageRole.Admin, adminRank = "主编"),
        ManagedMember(3, "王明", "昨天上线")
    )
    var perms by mutableStateOf(ManagePermissions())
    val provider = GroupManagementProvider(
        permissions = { perms },
        loadMembers = { filter, query, from -> people.filter { filter.fits(it) && query in it.name }.drop(from) },
        editMemberRestriction = { id, _, remove -> done += if (remove) "remove $id" else "mute $id" },
        contacts = { listOf(ContactRow(11, "韩梅梅", "hanmeimei", "", "最近上线过"), ContactRow(12, "李雷", "", "", "很久以前上线")) },
        addMembers = { ids -> done += "add $ids"; "已添加 ${ids.size} 位成员" }
    )
    val visit = ManageVisit(ManageSection.Members)
    page(activity, "研发协作群") { GroupManagementScreen(TEAM, provider, onOpenMember = { done += "open $it" }, visit = visit) }

    await("who is there") { people.all { has(it.name) } }
    keepShot("members")
    check(has("群主") && has("主编") && has("2 小时前上线")) { "It does not say who runs the group, or when they were here" }
    check(!hasDescription("管理") && !hasDescription("添加成员") && ManageSection.entries.none { has(it.label) }) { "Somebody without rights is offered more than the list" }
    search("王")
    await("only who was searched for") { has("王明") && !has("陈越") }
    tapDescription("清除搜索")
    await("all of them again") { people.all { has(it.name) } }
    tap("林晓")
    check(done.last() == "open 2") { "A tap on a member did ${done.last()}" }

    runOnMainSync { perms = ManagePermissions(ManageRole.Owner, canBlockUsers = true, canAddUsers = true, canAddAdmins = true, canChangeInfo = true) }
    await("the sections of a manager") { has(ManageSection.Settings.label) && nodes().count { it.contentDescription?.toString() == "管理" } == 2 }
    keepShot("members-manager")
    fun manage(name: String) {
        val row = box(name)
        val button = nodes().first { it.contentDescription?.toString() == "管理" && box(it).centerY() in row.top - dp(24)..row.bottom + dp(24) }
        check(button.andAround().first { it.isClickable }.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Cannot manage $name" }
        settle()
    }
    manage("王明")
    await("what can be done with him") { has("设为管理员") && has("禁言 1 小时") && has("移出群组") }
    keepShot("member-menu")
    check(box("移出群组").top > box("永久禁言").top) { "What cannot be undone is not the last" }
    tap("禁言 1 小时")
    await("asked before") { has("将「王明」禁言 1 小时？") && "mute 3" !in done }
    tap("禁言")
    await("muted") { "mute 3" in done && has("受限") }
    manage("王明")
    tap("移出群组")
    await("asked again") { has("将「王明」移出群组？") && "remove 3" !in done }
    keepShot("member-remove")
    tap("移出")
    await("he is gone, and the others are not") { "remove 3" in done && !has("王明") && has("林晓") }

    tapDescription("添加成员")
    await("the contacts") { has("韩梅梅") && has("李雷") }
    tap("韩梅梅")
    tap("李雷")
    await("how many they are") { has("添加（2）") }
    keepShot("members-add")
    tap("添加（2）")
    await("added") { "add [11, 12]" in done && has("已添加 2 位成员") }
}

/** Topics that do not come say so, and can be asked for again. */
internal fun ReadOnlyDialogsCheck.checkTopicList(activity: Activity) {
    var known = emptyList<ManagedTopic>()
    var asked = 0
    var onTheirWay = false
    val provider = GroupManagementProvider(
        permissions = { ManagePermissions(ManageRole.Admin, isForum = true) },
        loadTopics = { known }, hasAllTopics = { known.isNotEmpty() }, loadsTopics = { onTheirWay }, requestTopics = { asked++; onTheirWay = true }
    )
    fun answer(topics: List<ManagedTopic>) = runOnMainSync {
        onTheirWay = false
        known = topics
        NotificationCenter.getInstance(0).postNotificationName(NotificationCenter.topicsDidLoaded, 9602L, false)
    }
    page(activity, "研发协作群") { GroupManagementScreen(TEAM, provider, ManageSection.Topics) }
    await("they are on their way") { asked == 1 && hasDescription("正在加载") && !has("重试") }
    answer(emptyList())
    await("they did not come") { has("话题没有加载出来") && has("重试") && !hasDescription("正在加载") }
    tap("重试")
    await("asked again") { asked == 2 && hasDescription("正在加载") && !has("重试") }
    answer(listOf(ManagedTopic(5, "发布计划")))
    await("the topics") { has("发布计划") && !has("重试") && !hasDescription("正在加载") }
}

internal fun ReadOnlyDialogsCheck.checkInviteLinks(activity: Activity) {
    fun invite(name: String, set: TLRPC.TL_chatInviteExported.() -> Unit) = TLRPC.TL_chatInviteExported().apply { link = "https://t.me/+$name"; set() }
    val links = listOf(invite("main") { permanent = true }, invite("party") { title = "周末活动"; usage = 3; usage_limit = 10 }, invite("old") { revoked = true })
    val done = Collections.synchronizedList(ArrayList<String>())
    page(activity, "邀请链接") { InviteRows(links, rememberPageTask(), onEdit = { _, _ -> }, onRevoke = { done += "revoke $it" }, onDelete = { done += "delete $it" }) }
    await("the links") { has("t.me/+main") && has("周末活动") && has("已用 3/10") && has("已吊销") }
    keepShot("invites")
    tapDescription("管理链接 周末活动")
    await("what can be done with it") { has("编辑") && has("吊销") }
    tap("吊销")
    await("asked before") { has("吊销这个链接？") }
    keepShot("invites-revoke")
    check(done.isEmpty()) { "It was revoked at once" }
    tap("吊销")
    await("revoked") { done.toList() == listOf("revoke https://t.me/+party") }
    tapDescription("管理链接 t.me/+old")
    await("a link that leads nowhere can only go") { has("删除") && !has("编辑") && !has("吊销") }
}

internal fun ReadOnlyDialogsCheck.checkReactionRank(activity: Activity) {
    val now = (System.currentTimeMillis() / 1000).toInt()
    val posts = (1..40).map { number ->
        CachedMessage(number, "第 $number 期", now - 60 * number, false, true, source = TLRPC.TL_message().apply {
            id = number; message = "第 $number 期"; date = now - 60 * number; post = true
            dialog_id = WEEKLY.dialogId; peer_id = TLRPC.TL_peerChannel().apply { channel_id = -WEEKLY.dialogId }
            reactions = TLRPC.TL_messageReactions().apply {
                results.add(TLRPC.TL_reactionCount().apply { reaction = TLRPC.TL_reactionEmoji().apply { emoticon = "👍" }; count = number })
            }
        })
    }
    val opened = Collections.synchronizedList(ArrayList<Int>())
    val visit = onMain { RankVisit(RankSource(WEEKLY, posts)) }
    fun mount() = page(activity, "回应排行") { ExpressiveReactionRankScreen(WEEKLY, emptyList(), { opened += it }, visit) }

    mount()
    await("the post with the most reactions") { has("第 40 期") }
    keepShot("rank")
    check(chosen("近 7 天")) { "It does not begin with the last week" }
    check(nodes().none { node -> node.className == "android.widget.EditText" || listOf("已加载", "缓存").any { node.text?.contains(it) == true } }) { "More than the ranking is there" }
    check(box("第 40 期").top - box("近 7 天").bottom < 60 * activity.resources.displayMetrics.density) { "There is more than a line above the first post" }

    tapDescription("搜索")
    await("somewhere to type") { nodes().any { it.className == "android.widget.EditText" } }
    search("3")
    await("only those") { has("第 39 期") && !has("第 40 期") }
    tap("第 39 期")
    check(opened.toList() == listOf(39)) { "It opened $opened" }
    show(activity) { Text("聊天") }
    mount()
    await("the same search") { has("第 39 期") && !has("第 40 期") && searchText() == "3" }
    keepShot("rank-search")
    tapDescription("返回")
    await("the whole ranking") { has("第 40 期") && nodes().none { it.className == "android.widget.EditText" } }

    runOnMainSync { visit.position.requestScrollToItem(20) }
    settle()
    show(activity) { Text("聊天") }
    mount()
    await("the same place") { has("第 20 期") && onMain { visit.position.firstVisibleItemIndex } == 20 }
}
