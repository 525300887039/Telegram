package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.content.ContextWrapper
import android.content.res.Configuration
import android.net.Uri
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_keyboard
import java.io.File
import java.util.Collections

// What is above and below the field of a chat, and what waits to be sent later. Parts of the "fixes" suite, fixtures only.

private const val DELETE_KEY = "删除前一个字"
private const val ONE_HOUR = 3_600

private fun composerKey(id: Int) = ChatKey(DialogAccount(0, 101, 94), -9400L - id)
private fun ReadOnlyDialogsCheck.described(name: String) = nodes().first { it.contentDescription?.toString() == name }
private fun ReadOnlyDialogsCheck.composerField() = nodes().first { it.className == "android.widget.EditText" }
private fun now() = (System.currentTimeMillis() / 1000).toInt()

/** The keyboard of a bot, the emoji and what can be attached take turns in one place. */
internal fun ReadOnlyDialogsCheck.checkComposerPanels(activity: Activity, store: ChatDraftStore) {
    val key = composerKey(1)
    val sent = Collections.synchronizedList(ArrayList<String>())
    val business = ChatBusiness(
        { NativeDraft() }, { null }, { _, _, _ -> error("expected the variant with options") }, {}, sendWithOptions = { draft, _, _, _ -> sent += draft.text }
    )
    val question = CachedMessage(5, "晚上吃什么？", 1_700_000_000, false, true, source = TLRPC.TL_message().apply {
        id = 5
        reply_markup = TLRPC.TL_replyKeyboardMarkup().apply {
            rows.add(TL_keyboard.KeyboardButtonRow().apply {
                for (label in listOf("面条", "米饭")) buttons.add(TL_keyboard.TL_keyboardButton().apply { text = label; type = TL_keyboard.TL_buttonTypeDefault() })
            })
        }
    })
    val stickers = StickerPanelProvider(recentEmojis = { listOf("😂", "👍") })
    var back: (() -> Boolean)? = null
    show(activity) {
        CompositionLocalProvider(LocalMultiAttachmentPicker provides { emptyList() }) {
            CachedChatBody(
                key, Result.success(listOf(question)), store, business = business, messageActions = ChatMessageActions(), stickerProvider = stickers,
                onRegisterBackHandler = { back = it }, onRefresh = {}
            )
        }
    }
    fun open() = buildList {
        if (has("面条")) add("bot")
        if (hasDescription(DELETE_KEY)) add("emoji")
        if (has("照片和视频")) add("attach")
    }
    fun goBack() = onMain { checkNotNull(back)() }

    await("the keyboard of the bot opens by itself") { open() == listOf("bot") }
    check(!has("机器人快捷键盘") && !has("收起")) { "The buttons need no heading" }
    keepShot("composer-bot")
    tapDescription("打开表情与贴纸面板")
    await("the emoji take its place") { open() == listOf("emoji") }
    tapDescription("打开快捷键盘")
    await("and the other way round") { open() == listOf("bot") }
    tapDescription("添加附件")
    await("what can be attached takes the place of both") { open() == listOf("attach") }
    check(has("文件") && !has("选择视频") && !has("录制语音") && !has("原生草稿") && !has("提交副本"))
    keepShot("composer-attach")
    check(goBack()) { "Back leaves the chat instead of closing the panel" }
    await("closed") { open().isEmpty() }
    check(!goBack()) { "Nothing is left to close" }

    tapDescription("添加附件")
    await("open again") { open() == listOf("attach") }
    check(composerField().performAction(AccessibilityNodeInfo.ACTION_CLICK))
    await("gives way to the text") { open().isEmpty() }

    tapDescription("打开表情与贴纸面板")
    await("every kind of emoji") { hasDescription("最近") && hasDescription("食物与饮料") && has("😂") && has("贴纸") && has("GIF") }
    keepShot("composer-emoji")
    tapDescription("食物与饮料")
    await("the food") { has("🍋") }
    tap("🍋")
    await("into the field") { searchText() == "🍋" }
    tapDescription(DELETE_KEY)
    await("and out of it again") { searchText().isEmpty() }
    val family = String(intArrayOf(0x1F468, 0x200D, 0x1F469, 0x200D, 0x1F467), 0, 5)
    search("好$family")
    tapDescription(DELETE_KEY)
    await("a family leaves together") { searchText() == "好" }
    check(open() == listOf("emoji") && sent.isEmpty())
    search("")

    // The menu has a place for what did not go out, but only while there is something.
    tapDescription("更多会话操作")
    check(!has("没有发出的内容")) { "There is nothing that did not go out" }
    sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    settle()

    // A phone that is held sideways: most of the page is for the messages.
    var height by mutableIntStateOf(0)
    show(activity) {
        val low = Configuration(LocalConfiguration.current).apply { screenHeightDp = 360 }
        CompositionLocalProvider(LocalConfiguration provides low) {
            Box(Modifier.onSizeChanged { height = it.height }) { ChatEmojiStickerPanel(stickers, onInsertEmoji = {}, onDelete = {}, onSent = {}) }
        }
    }
    await("a low panel") { hasDescription(DELETE_KEY) && onMain { height } > 0 }
    val most = 360 * .45f * activity.resources.displayMetrics.density
    check(onMain { height } <= most + 1) { "The panel takes ${onMain { height }} of at most $most" }
}

/** What was picked stands above the field. It is looked at when it is tapped, and not before. */
internal fun ReadOnlyDialogsCheck.checkAttachmentStrip(activity: Activity, folder: File, store: ChatDraftStore) {
    val key = composerKey(2)
    val sent = Collections.synchronizedList(ArrayList<LocalChatDraft>())
    val business = ChatBusiness(
        { NativeDraft() }, { null }, { _, _, _ -> error("expected the variant with options") }, {}, sendWithOptions = { draft, _, _, _ -> sent += draft }
    )
    // Where the provider of the app finds files, and copies that go away with the folder of this suite.
    val gallery = File(targetContext.filesDir, "cache/strip-check").apply { mkdirs() }
    val context = object : ContextWrapper(activity) { override fun getFilesDir() = File(folder, "strip").apply { mkdirs() } }
    fun uri(file: File) = Uri.Builder().scheme("content").authority(targetContext.packageName + ".provider")
        .appendPath("cache").appendPath("strip-check").appendPath(file.name).build()
    val photos = (1..12).map { picture(File(gallery, "照片$it.png"), 160, 120, 0xff000000.toInt() or it * 0x141c0c + 0x305060) }
    val files = listOf("行程安排.txt", "清单.txt").map { File(gallery, it).apply { writeText(it) } }
    fun names() = onMain { store.read(key).allAttachments.map { it.name } }
    fun add(what: String) { tapDescription("添加附件"); await("what can be attached") { has(what) }; tap(what) }
    try {
        show(activity) {
            CompositionLocalProvider(LocalContext provides context, LocalMultiAttachmentPicker provides { kind -> (if (kind == MediaKind.Photo) photos else files).map(::uri) }) {
                CachedChatBody(
                    key, Result.success(listOf(CachedMessage(1, "把照片发我", 1_700_000_000, false, true))), store,
                    business = business, messageActions = ChatMessageActions(), onRefresh = {}
                )
            }
        }
        await("composer") { hasDescription("添加附件") }
        add("照片和视频")
        await("the first ten, and a word about the others") { names().size == MAX_DRAFT_ATTACHMENTS && has("一次最多发送 10 个附件，已加入前 10 个。") }
        await("in a row above the field") { hasDescription("预览 照片1.png") && hasDescription("发送 10 个附件") }
        check(!hasDescription(CLOSE_VIEWER)) { "A preview opened by itself" }
        settle()
        keepShot("composer-attachments")

        tapDescription("预览 照片2.png")
        await("a tap looks at it") { hasDescription(CLOSE_VIEWER) }
        tapDescription(CLOSE_VIEWER)
        await("back at the row") { !hasDescription(CLOSE_VIEWER) && hasDescription("移除 照片2.png") }
        tapDescription("移除 照片2.png")
        await("only this one is gone") { names() == listOf(1, 3, 4, 5, 6, 7, 8, 9, 10).map { "照片$it.png" } && !hasDescription("预览 照片2.png") }
        check(described("预览 照片3.png").andAround().first { it.isLongClickable }.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
        await("the rest is under a long press") { has("前移") && has("全部移除") }
        tap("前移")
        await("it is the first now") { names().take(2) == listOf("照片3.png", "照片1.png") }
        add("照片和视频")
        await("there was room for one") { names().size == MAX_DRAFT_ATTACHMENTS && has("一次最多发送 10 个附件，已加入前 1 个。") }

        add("文件")
        await("files do not go out with pictures") { has("替换已选的附件？") }
        tap("取消")
        check(names().size == MAX_DRAFT_ATTACHMENTS)
        add("文件")
        await("asked again") { has("替换") }
        tap("替换")
        await("both files, by their names") { names() == files.map { it.name } && has("行程安排.txt") && has("清单.txt") }
        settle()
        keepShot("composer-files")
        check(sent.isEmpty())
        tapDescription("发送 2 个附件")
        await("both go out, once") { sent.size == 1 }
        settle()
        check(sent.single().allAttachments.map { it.name } == files.map { it.name }) { "Sent ${sent.single()}" }
    } finally { gallery.deleteRecursively() }
}

/** A time takes one tap more than sending at once. A message that nobody confirmed can go out again just as it was meant. */
internal fun ReadOnlyDialogsCheck.checkHowItGoesOut(activity: Activity, store: ChatDraftStore) {
    val key = composerKey(3)
    val sent = Collections.synchronizedList(ArrayList<Pair<String, SendOptions>>())
    val business = ChatBusiness(
        { NativeDraft() }, { null }, { _, _, _ -> error("expected the variant with options") }, {},
        sendWithOptions = { draft, _, _, options -> sent += draft.text to options }, notifications = NotificationCenter(0), verifyHandoff = { _, _ -> false }
    )
    show(activity) {
        CachedChatBody(
            key, Result.success(listOf(CachedMessage(1, "明天几点见？", 1_700_000_000, false, true))), store,
            business = business, messageActions = ChatMessageActions(), onRefresh = {}
        )
    }
    fun options() {
        check(described("发送").performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
        await("how it is sent") { has("发送选项") && has("静音发送") }
        tap("10 分钟后")
        await("the button says what it does") { has("定时发送") }
    }
    await("composer") { nodes().any { it.className == "android.widget.EditText" } }
    search("九点见")
    options()
    keepShot("composer-schedule")
    tap("取消")
    await("nothing went out") { !has("发送选项") }
    check(sent.isEmpty() && searchText() == "九点见")
    options()
    tap("定时发送")
    await("that was all") { sent.size == 1 }
    val later = sent[0].second.scheduleDate
    check(sent[0].first == "九点见" && later - now() in 500..700) { "Sent ${sent[0]}" }

    await("it does not show up") { has("这条可能没有发出") && has("已经发出") && has("放回输入框") && has("再发一次") }
    keepShot("composer-unconfirmed")
    tap("再发一次")
    await("again") { sent.size == 2 }
    check(sent[1].first == "九点见" && sent[1].second.scheduleDate == later) { "A message for later went out as ${sent[1]}" }
    await("asks about that one, too") { has("再发一次") }
    search("在老地方")
    await("what was typed since does not go along") { !has("再发一次") && has("放回输入框") }
    tap("放回输入框")
    await("both are in the field") { searchText() == "九点见\n在老地方" && !has("这条可能没有发出") }
    settle()
    check(sent.size == 2)

    // Bold, a link and the like are only there for words that are selected.
    var words by mutableStateOf(TextRange(2))
    val styled = Collections.synchronizedList(ArrayList<String>())
    show(activity) {
        ComposerFormatBar(words, emptyList(), onToggleStyle = { range, style, url -> styled += "${range.min} ${range.max} $style $url" }, onClearAll = {})
    }
    settle()
    check(!has(ComposerFormatStyle.Bold.label))
    runOnMainSync { words = TextRange(0, 2) }
    await("what can be done with them") { has(ComposerFormatStyle.Bold.label) }
    keepShot("composer-format")
    tap(ComposerFormatStyle.Bold.label)
    if (!has(ComposerFormatStyle.Link.label)) { // A phone shows the first few, and the rest further along.
        check(nodes().first { it.isScrollable }.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
        settle()
    }
    tap(ComposerFormatStyle.Link.label)
    await("where the link leads") { has("添加链接") }
    search("https://example.org")
    tap("添加")
    await("both") { styled.toList() == listOf("0 2 Bold ", "0 2 Link https://example.org") && !has("添加链接") }
}

/** What waits to be sent later. A time that was changed needs no second tap, and nothing is deleted without a question. */
internal fun ReadOnlyDialogsCheck.checkScheduledMessages(activity: Activity) {
    fun waiting(id: Int, text: String, date: Int) = TLRPC.TL_message().apply { this.id = id; message = text; this.date = date }
    val soon = now() + 2 * ONE_HOUR
    var server = mapScheduledTlMessages(listOf(waiting(1, "带上身份证", soon), waiting(2, "周报发出去了吗", soon + ONE_HOUR)))
    var down = true
    val deleted = Collections.synchronizedList(ArrayList<Int>())
    val moved = Collections.synchronizedList(ArrayList<Pair<Int, Int>>())
    val sentNow = Collections.synchronizedList(ArrayList<Int>())
    val provider = ScheduledMessagesProvider(
        load = { if (down) error("没有网络") else server },
        sendNow = { items -> sentNow += items.map { it.id }; server = server - items.toSet(); ScheduledSendResult.Sent },
        delete = { ids -> deleted += ids; server = server.filterNot { it.id in ids } },
        reschedule = { item, date -> moved += item.id to date; server = server.map { if (it.id == item.id) it.copy(date = date) else it } }
    )
    var open by mutableStateOf(true)
    show(activity) { if (open) ChatScheduledQueueDialog(provider, server, onChanged = {}, onDismiss = { open = false }) else Text("列表关闭了") }
    await("not up to date") { has("带上身份证") && has("没有网络") && has("重试") }
    runOnMainSync { down = false }
    tap("重试")
    await("up to date") { !has("没有网络") && !has("重试") }
    settle()
    keepShot("scheduled")

    tap("取消定时")
    await("asks first") { has("取消定时并删除这条消息？") }
    keepShot("scheduled-delete")
    tap("取消")
    await("still there") { !has("取消定时并删除这条消息？") && has("带上身份证") }
    check(deleted.isEmpty())
    tap("取消定时")
    await("asks again") { has("删除") }
    tap("删除")
    await("only this one is gone") { !has("带上身份证") && has("周报发出去了吗") }
    check(deleted.toList() == listOf(1))

    tap("改时间")
    await("another time") { has("定时发送") }
    tap("1 小时后")
    tap("定时发送")
    await("that was all") { moved.size == 1 && !has("定时发送") }
    check(moved[0].first == 2 && moved[0].second - now() in ONE_HOUR - 100..ONE_HOUR + 100) { "Moved ${moved[0]}" }
    await("listed with its new time") { has(formatScheduleLabel(moved[0].second)) }
    tap("立即发送")
    await("nothing is left to look at") { has("列表关闭了") }
    check(sentNow.toList() == listOf(2) && deleted.size == 1)
}
