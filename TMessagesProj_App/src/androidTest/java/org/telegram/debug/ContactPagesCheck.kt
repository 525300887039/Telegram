package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import org.telegram.messenger.AndroidUtilities
import java.util.Collections

/** The contacts, and the pages that make something new or change the own profile. Fixtures only, nothing is asked of an account. */

private fun people(): List<ContactRow> = listOf(
    ContactRow(9401, "王明", "wangming", "8613800138001", "昨天 21:30 上线", 1_766_000_000),
    ContactRow(9402, "林晓", "linxiao", "8613800138002", "在线", Int.MAX_VALUE, online = true),
    ContactRow(9403, "韩梅梅", "hanmeimei", "", "很久以前上线"),
    ContactRow(9404, "陈越", "chenyue", "", "最近上线过", 3),
    ContactRow(9405, "李雷", "", "", "很久以前上线")
) + (10..33).map { ContactRow(9500L + it, "同学 $it 号", "", "", "很久以前上线") }

/** Under the bar that the app has above a page, with the arrow and what the page puts there. */
private fun ReadOnlyDialogsCheck.page(activity: Activity, title: String, onLeave: () -> Unit = {}, content: @Composable ColumnScope.() -> Unit) = show(activity) {
    ExpressiveTheme(dark = false, dynamicColor = false) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            val bar = remember { ChatBarSlot() }
            CompositionLocalProvider(LocalChatBar provides bar) {
                Column {
                    BarRow({ BarButton(ExpressiveIcons.Back, "返回") { (bar.back.lastOrNull() ?: onLeave)() } }, { Text(title, style = MaterialTheme.typography.titleLarge) }) { bar.shownTools?.invoke() }
                    content()
                }
            }
        }
    }
}

private fun ReadOnlyDialogsCheck.box(text: String) = Rect().also { nodes().first { node -> node.text?.toString() == text }.getBoundsInScreen(it) }
private fun ReadOnlyDialogsCheck.fields() = nodes().filter { it.className == "android.widget.EditText" }

/** Types into one of the fields, counted from the top. */
private fun ReadOnlyDialogsCheck.type(index: Int, text: String) {
    val typed = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
    check(fields()[index].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, typed)) { "Cannot type $text" }
    settle()
}

/** Whether the button that says this, in words or by its icon, can be pressed. Null if there is none. */
private fun ReadOnlyDialogsCheck.canPress(label: String): Boolean? =
    nodes().firstOrNull { it.text?.toString() == label || it.contentDescription?.toString() == label }?.andAround()?.take(3)?.all { it.isEnabled }

private fun ReadOnlyDialogsCheck.keepWithoutKeyboard(activity: Activity, name: String) {
    runOnMainSync { AndroidUtilities.hideKeyboard(activity.window.decorView) }
    settle()
    android.os.SystemClock.sleep(400)
    keepShot(name)
}

/** Pulls a list down at its top, by the row that says [text]: far enough for what is out of view above it. */
internal fun ReadOnlyDialogsCheck.pullDown(text: String) {
    val row = box(text)
    val slop = android.view.ViewConfiguration.get(targetContext).scaledTouchSlop
    drag(row.exactCenterX(), row.exactCenterY(), row.exactCenterY() + slop + 72 * targetContext.resources.displayMetrics.density)
}

internal fun ReadOnlyDialogsCheck.checkContactList(activity: Activity) {
    fun dp(size: Int) = (size * activity.resources.displayMetrics.density).toInt()
    val done = Collections.synchronizedList(ArrayList<String>())
    var known by mutableStateOf<List<ContactRow>?>(null)
    val view = ContactListView()
    fun mount() = page(activity, "联系人") {
        ExpressiveContactsBody(
            known, view,
            ContactActions({ done += "secret ${it.name}" }, { contact, first, last -> done += "rename ${contact.name} $first $last" }, { done += "delete ${it.name}" }),
            onSync = { done += "sync" }, onAddContact = { done += "add" }, onOpen = { done += "open ${it.name}" }
        )
    }
    fun inOrder(vararg names: String) = names.toList().zipWithNext().all { (before, after) -> box(before).top < box(after).top }
    fun hold(name: String) {
        check(nodes().first { it.text?.toString() == name }.andAround().first { it.isLongClickable }.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) { "Cannot hold $name" }
        await("what can be done with $name") { has("发起私密聊天") && has("编辑") && has("删除") }
    }

    mount()
    await("the contacts are on their way") { hasDescription("正在加载") && !has("还没有联系人") }
    runOnMainSync { known = people() }
    await("the contacts") { has("林晓") }
    keepShot("contacts")
    check(inOrder("林晓", "王明", "陈越", "韩梅梅", "李雷")) { "Not in the order in which they were here" }
    check(has("@hanmeimei") && has("很久以前上线") && has("最近上线过") && !has("@linxiao")) { "The second line does not say when they were here" }
    check(hasDescription("在线")) { "Nothing shows that somebody is online" }
    check(!has("姓名") && !has("同步通讯录") && fields().isEmpty()) { "More than the contacts is there without being asked for" }
    check(box("林晓").top - box("联系人").bottom < dp(40)) { "There is room above the first contact" }

    pullDown("林晓")
    await("the order") { has("最近上线") && has("姓名") }
    keepShot("contacts-pulled")
    tap("同步通讯录")
    tap("姓名")
    await("by pinyin") { inOrder("陈越", "韩梅梅", "李雷", "林晓") }
    check(done.toList() == listOf("sync"))

    // On a phone the list makes way for the chat.
    runOnMainSync { view.position.requestScrollToItem(12) }
    settle()
    val name = onMain { view.position.layoutInfo.visibleItemsInfo[1].key }.let { id -> people().first { it.userId == id }.name }
    tap(name)
    check(done.last() == "open $name") { "It opened ${done.last()}" }
    show(activity) { Text("聊天") }
    mount()
    await("the list again") { has(name) }
    check(onMain { view.position.firstVisibleItemIndex == 12 && view.sort == ContactSort.Name }) { "The list is not where it was" }
    runOnMainSync { view.position.requestScrollToItem(0) }
    settle()

    hold("林晓")
    keepShot("contacts-menu")
    tap("编辑")
    await("the name to edit") { fields().size == 2 && canPress("保存") == false }
    type(0, "林小晓")
    keepWithoutKeyboard(activity, "contacts-edit")
    tap("取消")
    await("typed words are not thrown away") { has("放弃修改？") }
    tap("取消")
    await("still typing") { fields().firstOrNull()?.text?.toString() == "林小晓" }
    tap("保存")
    await("renamed") { done.last() == "rename 林晓 林小晓 " && fields().isEmpty() }
    hold("林晓")
    tap("删除")
    await("asked before") { has("删除「林晓」？") && done.last() != "delete 林晓" }
    keepShot("contacts-delete")
    tap("删除")
    await("deleted") { done.last() == "delete 林晓" && !has("删除「林晓」？") }
    hold("林晓")
    tap("发起私密聊天")
    await("a secret chat") { done.last() == "secret 林晓" }

    runOnMainSync { known = emptyList() }
    await("nobody") { has("还没有联系人") }
    tap("添加联系人")
    check(done.last() == "add")
}

internal fun ReadOnlyDialogsCheck.checkNewPages(activity: Activity) {
    val account = DialogAccount(0, 101, 86)
    val made = ChatSelection(account, -9490, "周末徒步", PeerKind.Group)
    val asked = Collections.synchronizedList(ArrayList<Any>())
    val opened = Collections.synchronizedList(ArrayList<ChatSelection>())
    var answer = CompletableDeferred<ChatSelection>()
    page(activity, "消息") {
        Box(Modifier.fillMaxSize().padding(16.dp), Alignment.BottomEnd) { NewChatButton(account, onPickContact = { asked += "contacts" }) { asked += it } }
    }
    await("the button") { hasDescription("新建聊天") }
    tapDescription("新建聊天")
    await("what can be begun") { has("选择联系人") && has("新建群组") && has("新建频道") && has("添加联系人") }
    keepShot("new-menu")
    tap("新建群组")
    await("the page of a new group") { asked.toList() == listOf(ExpressiveDestination.CreateGroup(account)) }

    asked.clear()
    page(activity, "新建群组") { CreateGroupPage(people(), { name, about, members -> asked.add(listOf(name, about, members)); answer.await() }) { opened += it } }
    await("the people for it") { has("林晓") }
    await("without a name it cannot be created") { canPress("创建") == false }
    check(nodes().none { it.text?.startsWith("已选") == true || it.text?.contains("超级群组") == true }) { "It counts nobody, or asks what kind of group it should be" }
    type(0, "周末徒步")
    type(1, "集合地点改到东门")
    tap("林晓")
    tap("王明")
    await("two are chosen") { has("已选 2 人") && hasDescription("移除 林晓") && hasDescription("已选中") }
    check(fields()[1].text?.toString() == "集合地点改到东门") { "The description is gone" }
    keepWithoutKeyboard(activity, "new-group")
    type(2, "chen")
    await("found by the username") { has("陈越") && !has("韩梅梅") && has("已选 2 人") }
    tap("陈越")
    tapDescription("清除搜索")
    tapDescription("移除 陈越")
    await("one is taken out again") { has("已选 2 人") && has("韩梅梅") }
    tap("创建")
    await("it is being created") { hasDescription("正在处理") && !has("创建") }
    keepShot("new-group-busy")
    runOnMainSync { answer.completeExceptionally(ExpressiveRpcException(400, "CHANNELS_TOO_MUCH")) }
    await("it says why not, and keeps everything") { has("你加入或创建的频道/超级群数量已达上限。") && has("已选 2 人") && fields()[0].text?.toString() == "周末徒步" }
    keepShot("new-group-failed")
    answer = CompletableDeferred(made)
    tap("创建")
    await("the new group opens") { opened.toList() == listOf(made) }
    check(asked.toList() == List(2) { listOf("周末徒步", "集合地点改到东门", listOf(9402L, 9401L)) }) { "It was asked for $asked" }

    asked.clear()
    page(activity, "新建群组") { CreateGroupPage(emptyList(), { _, _, _ -> made }) {} }
    await("a group without contacts") { has("还没有联系人，建好后可以用链接邀请。") && fields().size == 2 }

    page(activity, "新建频道") { CreateChannelPage({ name, about -> asked.add(listOf(name, about)); made }) { opened += it } }
    await("the page of a new channel") { has("新建频道") && fields().size == 2 && canPress("创建") == false }
    type(0, "设计周刊")
    keepWithoutKeyboard(activity, "new-channel")
    tap("创建")
    await("the new channel opens") { opened.size == 2 && asked.toList() == listOf(listOf("设计周刊", "")) }

    asked.clear()
    page(activity, "添加联系人") {
        AddContactPage("86", { number, first, last -> asked.add(listOf(number, first, last)); made }, { asked += it; error("没有找到这个人。") }) { opened += it }
    }
    await("the page of a new contact") { fields().size == 3 && fields()[0].text?.toString() == "+86 " && canPress("添加") == false }
    type(0, "+86 138 0013 8000")
    check(canPress("添加") == false) { "Somebody can be added without a name" }
    type(1, "李雷")
    keepWithoutKeyboard(activity, "new-contact")
    tap("添加")
    await("the new contact opens") { opened.size == 3 && asked.toList() == listOf(listOf("8613800138000", "李雷", "")) }
    tap("用户名")
    await("by the username") { fields().size == 1 && canPress("添加") == false }
    type(0, "@lilei")
    tap("添加")
    await("nobody has it") { has("没有找到这个人。") && asked.last() == "lilei" && canPress("添加") == true }
    keepWithoutKeyboard(activity, "new-contact-username")
}

internal fun ReadOnlyDialogsCheck.checkOwnProfile(activity: Activity) {
    var saved by mutableStateOf(ProfileText("林", "晓", null, "linxiao"))
    val changes = Collections.synchronizedList(ArrayList<ProfileChange>())
    var refuse = false
    var left = 0
    val picking = CompletableDeferred<Unit>()
    val editor = ProfileEditor(
        checkUsername = { name -> if (name == "nobody_knows") throw ExpressiveRpcException(420, "FLOOD_WAIT_30") else if (name == "telegram") "已被占用" else null },
        save = { change ->
            changes += change
            change.name?.let { saved = saved.copy(first = it.first, last = it.second) }
            change.about?.let { saved = saved.copy(about = it) }
            if (refuse) throw ExpressiveRpcException(400, "USERNAME_OCCUPIED")
            change.username?.let { saved = saved.copy(username = it) }
        },
        changePicture = { picking.await() }
    )
    page(activity, "编辑个人资料", onLeave = { left++ }) { EditProfilePage(9402, 0, saved, 70, editor) { left++ } }
    await("the own profile") { fields().size == 4 }
    keepShot("own-profile")
    check(!hasDescription("保存")) { "There is a button to save what did not change" }
    // It comes from the server a moment later, and an empty field before that must not wipe it.
    runOnMainSync { saved = saved.copy(about = "设计与工程") }
    await("the description comes in") { fields()[2].text?.toString() == "设计与工程" && !hasDescription("保存") }

    type(3, "ab")
    await("too short") { nodes().any { it.text?.startsWith("太短") == true } && canPress("保存") == false }
    type(3, "lin-xiao")
    await("a sign that cannot be in it") { nodes().any { it.text?.startsWith("只能用字母") == true } && canPress("保存") == false }
    type(3, "telegram")
    await("taken") { has("已被占用") && canPress("保存") == false }
    keepWithoutKeyboard(activity, "own-profile-taken")
    type(3, "nobody_knows")
    await("a check that fails is in nobody's way") { has("操作过于频繁，请 30 秒后再试。") && canPress("保存") == true }
    type(3, "lin_xiao")
    await("free") { has("可以使用") && canPress("保存") == true }

    tapDescription("返回")
    await("asked before it is lost") { has("放弃修改？") && left == 0 }
    keepShot("own-profile-leave")
    tap("取消")
    await("still there") { fields().getOrNull(3)?.text?.toString() == "lin_xiao" }
    type(0, "林小")
    refuse = true
    tapDescription("保存")
    await("the username was refused, and the rest is saved") { has("这个用户名已被占用。") && saved.first == "林小" && hasDescription("保存") }
    refuse = false
    tapDescription("保存")
    await("all is saved") { !hasDescription("保存") && saved.username == "lin_xiao" }
    check(changes.toList() == listOf(ProfileChange("林小" to "晓", null, "lin_xiao"), ProfileChange(null, null, "lin_xiao"))) { "It sent $changes" }
    tapDescription("返回")
    check(left == 1) { "It asks although nothing was changed" }

    type(2, "")
    await("the description can be taken away") { hasDescription("保存") }
    sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    settle()
    // With a keyboard in the way, the first of them only closes that.
    if (!has("放弃修改？")) sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    await("the back key asks as well") { has("放弃修改？") }
    tap("放弃")
    await("left without it") { left == 2 && saved.about == "设计与工程" }

    tapDescription("更换头像")
    await("the picture is on its way") { canPress("更换头像") == false }
    keepWithoutKeyboard(activity, "own-profile-picture")
    runOnMainSync { picking.complete(Unit) }
    await("it is there") { canPress("更换头像") == true }
}
