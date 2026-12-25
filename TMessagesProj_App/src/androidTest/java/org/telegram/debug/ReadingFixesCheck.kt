package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.FileLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MessagesController
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Repairs found while reading real channels on 2026-12-15, as parts of the "fixes" suite. Fixtures only. */

private fun message(id: Int, text: String = "消息 $id", media: CachedMedia? = null) = CachedMessage(
    id, text, 1_700_000_000 + id * 60, false, true, source = TLRPC.TL_message().apply { this.id = id; message = text }, media = media
)

internal fun ReadOnlyDialogsCheck.checkPicturesOpen(activity: Activity, folder: File, store: ChatDraftStore) {
    val image = File(folder, "picture.png")
    Bitmap.createBitmap(640, 48, Bitmap.Config.ARGB_8888).let { page -> page.eraseColor(Color.MAGENTA); image.outputStream().use { page.compress(Bitmap.CompressFormat.PNG, 100, it) }; page.recycle() }
    val rows = (2 downTo 1).map { message(it, "", CachedMedia(MediaKind.Photo, "图 $it", file = image, image = image)) } // Two fit the height in landscape.
    show(activity) {
        CachedChatBody(ChatKey(DialogAccount(0, 101, 80), -9220), Result.success(rows), store, messageActions = ChatMessageActions(), onRefresh = {})
    }
    await("pictures") { hasDescription("图 1") && hasDescription("图 2") }
    tapDescription("图 1")
    await("a tap opens the picture") { hasDescription(CLOSE_VIEWER) && hasDescription("全屏本机图片") }
    tapDescription(CLOSE_VIEWER)
    await("viewer closed") { !hasDescription(CLOSE_VIEWER) }
    check(nodes().first { it.contentDescription?.toString() == "图 2" }.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) { "The picture swallows a long press" }
    await("a long press selects the message") { has("已选 1 条消息") }
    tapDescription("图 1")
    await("while selecting, a tap selects") { has("已选 2 条消息") }
    tapDescription("图 1")
    await("and deselects") { has("已选 1 条消息") && !hasDescription(CLOSE_VIEWER) }
    tapDescription("退出多选")
    await("selection closed") { !hasDescription("退出多选") }
}

internal fun ReadOnlyDialogsCheck.checkSearchStaysPut(activity: Activity, store: ChatDraftStore) {
    fun rows(ids: IntRange) = ids.reversed().map { id ->
        when (id) {
            99, 38, 5 -> message(id, "关键 $id")
            98 -> message(id).copy(replyPreview = "更早的内容", replyToMsgId = 20)
            else -> message(id)
        }
    }
    var loaded by mutableStateOf(rows(61..100))
    var newer by mutableStateOf(false)
    val asked = ArrayList<String>()
    val server: ChatSearchLoader = { request ->
        asked += request.query
        ChatSearchPage(listOf(99, 38, 5).map { CloudSearchHit(it, 1_700_000_000 + it * 60, "关键 $it") }, total = 3)
    }
    val position = LazyListState()
    show(activity) {
        CompositionLocalProvider(LocalChatSearchLoader provides server) {
            CachedChatBody(
                ChatKey(DialogAccount(0, 101, 81), -9221), Result.success(loaded), store, hasNewer = newer, autoOpenSearch = true,
                position = position,
                onJumpToMessage = { loaded = rows(1..40); newer = true }, onRefresh = {} // What opening the history around a far message does.
            )
        }
    }
    await("search box has the focus") { nodes().filter { it.className == "android.widget.EditText" }.let { it.size == 1 && it[0].isFocused } }
    search("关键")
    await("the server is asked without a further tap, and its messages count") { has("1 / 3") && has("关键 99") && onMain { asked.toList() } == listOf("关键") }
    tap("更早的内容") // The way to a found message moves the list the same way.
    await("jump") { has("消息 20") && has("3 条") && onMain { !position.isScrollInProgress } }
    settle()
    await("jump settled") { onMain { !position.isScrollInProgress } }
    fun place() = Rect().also { nodes().first { node -> node.text?.toString() == "消息 20" }.getBoundsInScreen(it) }
    val there = place()
    SystemClock.sleep(1500)
    check(place() == there) { "The list went on from the message, from $there to ${place()}" }
    tapDescription("更早的结果")
    await("a step starts from where the list is") { has("关键 5") && has("3 / 3") }
    tapDescription("较新的结果")
    await("and back") { has("关键 38") && has("2 / 3") }
    tapDescription("更早的结果")
    await("older again") { has("关键 5") && has("3 / 3") }
    tapDescription("较新的结果")
    runOnMainSync { loaded = rows(1..100); newer = false } // Newer messages arrive while the list is still on its way.
    await("the place stays when newer ones are loaded") { has("关键 38") && has("2 / 3") }
    SystemClock.sleep(1000)
    check(has("关键 38")) { "The list went past the match" }
    tapDescription("较新的结果")
    await("the newest match") { has("关键 99") && has("1 / 3") }
    val older = nodes().first { it.contentDescription?.toString() == "更早的结果" }.andAround().first { it.isClickable }
    repeat(2) { older.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
    await("two quick taps are two steps") { has("关键 5") && has("3 / 3") }
    check(onMain { asked.size } == 1) { "Asked again: $asked" }
    tapDescription("返回")
    await("the composer is back") { hasDescription("搜索") && !hasDescription("更早的结果") }
    checkCommentReturn(activity, store)
    checkOriginCancellationAndEmptyTopic(activity, store)
}

/** What is typed comes letter by letter. Each one goes behind the last, also where the field stands in the bar and in one that has words already. */
internal fun ReadOnlyDialogsCheck.checkTypedInOrder(activity: Activity, store: ChatDraftStore) {
    typeInBar(activity, store)
    typeBehindWords(activity)
}

private fun ReadOnlyDialogsCheck.typingField() = nodes().singleOrNull { it.className == "android.widget.EditText" }

/** Every letter is on the screen before the next one comes. */
private fun ReadOnlyDialogsCheck.typeSlowly(letters: String) = letters.forEach { sendStringSync("$it"); settle() }

@OptIn(ExperimentalComposeUiApi::class)
private fun ReadOnlyDialogsCheck.typeInBar(activity: Activity, store: ChatDraftStore) {
    // It stands in for the keyboard of the device, which would take what is spelled here for its own and put an end to it.
    var keyboard: InputConnection? = null
    val stand = PlatformTextInputInterceptor { request, _ -> keyboard = request.createInputConnection(EditorInfo()); awaitCancellation() }
    show(activity) {
        val bar = remember { ChatBarSlot() }
        CompositionLocalProvider(LocalChatBar provides bar) {
            InterceptPlatformTextInput(stand) {
                Column {
                    Box(Modifier.fillMaxWidth().height(56.dp)) { bar.title?.invoke() }
                    CachedChatBody(ChatKey(DialogAccount(0, 101, 81), -9223), Result.success(listOf(message(2, "gifts"), message(1, "gift"))), store, autoOpenSearch = true, onRefresh = {})
                }
            }
        }
    }
    await("the search in the bar, ready to type in") { typingField()?.isFocused == true }
    typeSlowly("gift")
    check(searchText() == "gift") { "Typed slowly: ${searchText()}" }
    await("both messages") { has("1 / 2") }
    sendStringSync("s and more")
    settle()
    check(searchText() == "gifts and more") { "Typed fast: ${searchText()}" }
    tapDescription("清除搜索")
    await("nothing is searched for") { searchText().isEmpty() }
    // As a keyboard for Chinese does it: the letters stand in the field until a word is chosen for them.
    fun type(change: InputConnection.() -> Unit) { runOnMainSync { checkNotNull(keyboard).change() }; settle() }
    for ((letters, word) in listOf("nihao" to "你好", "shijie" to "世界")) {
        val before = searchText()
        for (end in 1..letters.length) {
            type { setComposingText(letters.take(end), 1) }
            check(searchText() == before + letters.take(end)) { "Spelled $letters: ${searchText()}" }
        }
        type { commitText(word, 1) }
        check(searchText() == before + word) { "Chose $word: ${searchText()}" }
    }
}

/** The search of the chat list can be asked for again while it still has its words. The keyboard of the device would take the keys. */
@OptIn(ExperimentalComposeUiApi::class)
private fun ReadOnlyDialogsCheck.typeBehindWords(activity: Activity) {
    var query by mutableStateOf("gift")
    var asked by mutableIntStateOf(0)
    val noKeyboard = PlatformTextInputInterceptor { request, _ ->
        request.createInputConnection(EditorInfo())
        awaitCancellation()
    }
    show(activity) { InterceptPlatformTextInput(noKeyboard) { BarSearchField(query, asked) { query = it } } }
    await("the words of last time, and no keyboard") { typingField()?.isFocused == false && searchText() == "gift" }
    runOnMainSync { asked++ }
    await("ready to go on typing") { typingField()?.isFocused == true }
    typeSlowly("s")
    check(searchText() == "gifts" && onMain { query } == "gifts") { "Went on typing: ${searchText()}, ${onMain { query }}" }
    runOnMainSync { query = "tag" }
    await("other words") { searchText() == "tag" }
    typeSlowly("s")
    check(searchText() == "tags" && onMain { query } == "tags") { "Went on typing behind other words: ${searchText()}" }
}

/** No account or RPC needed. Open a reply outside the loaded window, then return before the draft debounce. */
private fun ReadOnlyDialogsCheck.checkCommentReturn(activity: Activity, store: ChatDraftStore) {
    val account = DialogAccount(0, 101, 81)
    val thread = ChatKey(account, -9284, 7, isCommentThread = true)
    val post = ChatSelection(account, -9283, "示例频道", PeerKind.Channel)
    val source = ExpressiveDestination.ChannelComments(post, 4, thread.dialogId)
    source.visit.discussion = DiscussionAnchor(thread.dialogId, 7)
    val nav = ExpressiveNavState().also { it.openChat(post); it.push(source) }
    val draft = LocalChatDraft(text = "未提交的评论", replyId = 91)
    store.write(thread, draft)
    val initialPosition = LazyListState()
    val postLink = "t.me/A/4"
    show(activity) {
        val page = nav.current
        if (page is ExpressiveDestination.Chat) {
            androidx.compose.material3.Text("已打开原帖 #${page.initialAnchorId}")
            return@show
        }
        check(page is ExpressiveDestination.ChannelComments)
        key(page) {
            val origins = remember { ChatOriginNavigation(page) }
            fun follow() {
                val request = checkNotNull(origins.pending)
                val next = runBlocking {
                    request.resolve(byName = { acc, name -> check(acc == account && name == "A"); post }) { _, _ -> error("wrong dialog") }
                }
                check(origins.current(request, nav.current, account))
                origins.cancel()
                nav.push(checkNotNull(next))
            }
            val position = remember { if (page === source && page.visit.place == null) initialPosition else LazyListState() }
            TrackChatReadingPlace(page.visit, thread, position)
            val opening = remember { ChatOpening(restored = page.visit.placeFor(thread)) }
            val rows = if (page === source) (100 downTo 61).map { id ->
                if (id == 96) message(id, postLink).copy(replyPreview = "更早的评论", replyToMsgId = 20,
                    richEntities = listOf(TLRPC.TL_messageEntityUrl().apply { offset = 0; length = postLink.length }))
                else message(id)
            } else (20 downTo 8).map { message(it) }
            CachedChatBody(thread, Result.success(rows), store, position = position, opening = opening,
                onOpenPeer = { dialog, id -> origins.openPeer(dialog, id); follow() },
                onOpenUrl = { url -> origins.openUrl(url) { error("消息链接进入了外部入口") }; follow() },
                onCancelPendingOrigin = origins::cancel, onRefresh = {})
        }
    }
    fun current() = onMain { source.visit.reader?.invoke() }
    await("the comment list") { has("消息 100") }
    settle()
    runOnMainSync { initialPosition.requestScrollToItem(4, 13) }
    val place = ChatReadingPlace(thread, 96, 13)
    await("an offset inside a comment") { current() == place && has("更早的评论") }
    tap("更早的评论")
    await("the earlier comment in this discussion") { has("消息 20") && onMain { nav.current !== source } }
    runOnMainSync {
        store.write(thread, store.read(thread).copy(anchor = 20, offset = 0))
        nav.pop()
    }
    await("same comment and offset despite the other visit") { current() == place && has("更早的评论") }
    await("评论中的频道链接") { has(postLink) }
    val bounds = Rect().also { nodes().first { it.text?.toString() == postLink }.getBoundsInScreen(it) }
    val down = SystemClock.uptimeMillis()
    for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0)
        try { sendPointerSync(event) } finally { event.recycle() }
    }
    await("文本链接定位原帖并保留评论") { has("已打开原帖 #4") && onMain { nav.backStack.size == 4 } }
    runOnMainSync { nav.pop() }
    await("从原帖返回原评论和偏移") { current() == place && has(postLink) }
    check(store.read(thread).let { it.text == draft.text && it.replyId == draft.replyId })
}

/** Keep the remote result pending while the local action runs, even when its row is already visible. */
private fun ReadOnlyDialogsCheck.checkOriginCancellationAndEmptyTopic(activity: Activity, store: ChatDraftStore) {
    val account = DialogAccount(0, 101, 81)
    val first = ChatKey(account, -9285, 11)
    val second = first.copy(topicId = 22)
    val forum = ChatSelection(account, first.dialogId, "示例论坛", PeerKind.Group, initialTopicId = first.topicId)
    val page = ExpressiveDestination.Chat(forum)
    val nav = ExpressiveNavState().also { it.push(page) }
    val origins = ChatOriginNavigation(page)
    val loaded = LazyListState()
    var newer by mutableStateOf(true)
    var switchTopic by mutableStateOf(false)
    show(activity) {
        if (nav.current !== page) return@show
        val initialTopic = remember { page.visit.topicFor(forum) }
        val target = if (switchTopic) second else first.copy(topicId = initialTopic)
        val position = remember(target) { if (target == first) loaded else LazyListState() }
        TrackChatReadingPlace(page.visit, target, position)
        if (target == second) {
            androidx.compose.material3.Text("话题暂无消息")
            return@show
        }
        val rows = remember { (100 downTo 61).map { message(it) } }
        CachedChatBody(target, Result.success(rows), store, position = position, initialAnchorId = 100, pinnedMessageId = 100,
            hasNewer = newer, onLatest = { check(origins.pending == null); newer = false },
            onCancelPendingOrigin = origins::cancel, onRefresh = {})
    }
    fun begin(url: String) = onMain {
        origins.openUrl(url) { error("未拦截 Telegram 消息链接") }
        val request = checkNotNull(origins.pending)
        check(request.messageId == 42 && origins.current(request, page, account))
        if ("comment=" in url) {
            val channel = ChatSelection(account, -9876, "目标频道", PeerKind.Channel)
            val result = runBlocking {
                request.resolve(byName = { acc, name -> check(acc == account && name == "news"); channel }) { acc, id ->
                    check(acc == account && id == channel.dialogId)
                    channel
                }
            }
            check(result is ExpressiveDestination.ChannelComments && result.channelMessageId == 42 && result.commentId == 88)
        }
    }
    await("置顶与最新消息入口") { hasDescription("置顶消息") && hasDescription("滚动到底部") && has("消息 100") }
    begin("https://t.me/news/42?comment=88")
    tapDescription("置顶消息")
    check(onMain { origins.pending == null }) { "跳转到已可见的置顶时旧链接仍可生效" }
    begin("https://t.me/c/9876/42?comment=88")
    tapDescription("滚动到底部")
    await("拉取最新消息前已取消原请求") { onMain { !newer && origins.pending == null } }
    runOnMainSync { loaded.requestScrollToItem(6, 9) }
    await("本地回底部入口") { hasDescription("滚动到底部") }
    begin("tg://resolve?domain=news&post=42")
    tapDescription("滚动到底部")
    await("本地滚动前已取消原请求") { onMain { origins.pending == null && loaded.firstVisibleItemIndex == 0 } }
    runOnMainSync {
        for (url in listOf("https://example.org/a", "https://t.me/share?url=abc", "https://t.me/addstickers/example")) {
            var fallback: String? = null
            origins.openUrl(url) { fallback = it }
            check(fallback == url && origins.pending == null)
        }
        switchTopic = true
    }
    await("已切到空话题") { has("话题暂无消息") && onMain { page.visit.placeFor(first) != null && page.visit.reader?.invoke() == null } }
    runOnMainSync { nav.push(ExpressiveDestination.Profile(forum)) }
    await("空话题已离开") { onMain { page.visit.reader == null } }
    runOnMainSync { switchTopic = false; nav.pop() }
    await("资料返回空话题") { has("话题暂无消息") && onMain { page.visit.selectedKey == second } }
}

/** Stores a message the way the app does. */
internal fun SQLiteDatabase.put(dialogId: Long, row: TLRPC.Message, thread: Long = 0) {
    val statement = executeFast("INSERT INTO messages_v2(mid, uid, read_state, date, out, ttl, thread_reply_id, data) VALUES(?, ?, 0, ?, 0, 0, ?, ?)")
    try {
        statement.bindInteger(1, row.id); statement.bindLong(2, dialogId); statement.bindInteger(3, row.date); statement.bindLong(4, thread); statement.bindTlObject(5, row)
        statement.step()
    } finally { statement.dispose() }
}

/** After a restart the people who wrote the cached messages are known to the database only. */
internal fun checkSenderNames() {
    val key = ChatKey(DialogAccount(0, 0, UserConfig.getInstance(0).loginTime), -9225)
    val storage = MessagesStorage.getInstance(0)
    val member = TLRPC.TL_user().apply { id = 9_225_001; flags = 2; first_name = "示例成员" }
    val source = TLRPC.TL_channel().apply { id = 9226; title = "示例来源"; photo = TLRPC.TL_chatPhotoEmpty() }
    fun onStorage(work: SQLiteDatabase.() -> Unit) {
        var result = Result.success(Unit)
        val done = CountDownLatch(1)
        storage.storageQueue.postRunnable { result = runCatching { storage.database.work() }; done.countDown() }
        check(done.await(10, TimeUnit.SECONDS)) { "The database is busy" }
        result.getOrThrow()
    }
    fun clear() = onStorage {
        listOf("messages_v2 WHERE uid = ${key.dialogId}", "users WHERE uid = ${member.id}", "chats WHERE uid = ${source.id}")
            .forEach { executeFast("DELETE FROM $it").stepThis().dispose() }
    }
    clear()
    try {
        onStorage {
            storage.putUsersAndChats(listOf(member), listOf(source), false, false)
            put(key.dialogId, TLRPC.TL_message().apply {
                id = 5; date = 5; message = "你好"; flags = 256 or 4
                peer_id = TLRPC.TL_peerChat().apply { chat_id = 9225 }
                from_id = TLRPC.TL_peerUser().apply { user_id = member.id }
                fwd_from = TLRPC.TL_messageFwdHeader().apply { flags = 1; date = 4; from_id = TLRPC.TL_peerChannel().apply { channel_id = source.id } }
            })
        }
        check(MessagesController.getInstance(0).getUser(member.id) == null) { "The member is known already" }
        val row = runBlocking { loadCachedMessages(key) }.single()
        check(row.sender == "示例成员" && row.forwarded == "示例来源") { "Names: ${row.sender} / ${row.forwarded}" }
    } finally { clear() }
}

/** Comments and topic messages name the thread they are in the same way as a message they reply to. */
internal fun checkThreadHeaders(folder: File) {
    val db = SQLiteDatabase(File(folder, "threads.db").absolutePath)
    try {
        MessagesStorage.createTables(db)
        val comments = ChatKey(DialogAccount(0, 101), -9222, 70, isCommentThread = true)
        fun comment(id: Int, replyTo: Int, top: Int = 0) {
            db.put(comments.dialogId, TLRPC.TL_message().apply {
                this.id = id; date = id; message = "评论 $id"; flags = flags or 256 or 8
                peer_id = TLRPC.TL_peerChat().apply { chat_id = 9222 }
                from_id = TLRPC.TL_peerUser().apply { user_id = 7 }
                reply_to = TLRPC.TL_messageReplyHeader().apply {
                    flags = 16 or if (top != 0) 2 else 0
                    reply_to_msg_id = replyTo
                    reply_to_top_id = top
                }
            }, thread = 70)
        }
        comment(71, replyTo = 70)
        comment(72, replyTo = 71, top = 70)
        val quotes = readCachedMessages(db, comments).associate { it.id to it.replyPreview }
        check(quotes == mapOf(71 to "", 72 to "评论 71")) { "Quotes in the comments: $quotes" }
    } finally { db.close() }
}

/** A chat with a new message moves up, in view for somebody who is at the top of the list and nowhere else. */
internal fun ReadOnlyDialogsCheck.checkChatListTop(activity: Activity) {
    var order by mutableStateOf((101L..160L).toList())
    var shown by mutableStateOf(true)
    val position = LazyListState()
    show(activity) { if (shown) ReadOnlyDialogRows(order.map { DialogRow(it, "会话 $it", 0, false) }, position) }
    fun moveUp(id: Long) { runOnMainSync { order = listOf(id) + (order - id) }; settle() }
    await("list") { has("会话 101") }
    moveUp(140)
    await("the chat that moved up") { has("会话 140") && has("会话 101") }
    runOnMainSync { shown = false }
    settle()
    moveUp(150)
    runOnMainSync { shown = true }
    await("also after another list was open") { has("会话 150") && has("会话 140") }
    runOnMainSync { position.requestScrollToItem(20) }
    await("further down") { has("会话 119") && !has("会话 150") }
    moveUp(155)
    check(has("会话 119") && !has("会话 155") && position.firstVisibleItemIndex == 21) { "The list moved under the reader: ${position.firstVisibleItemIndex}" }
}

internal fun ReadOnlyDialogsCheck.checkChannelProfile(activity: Activity) {
    val channel = TLRPC.TL_channel().apply {
        id = 9223; title = "示例频道"; broadcast = true; left = true; photo = TLRPC.TL_chatPhotoEmpty()
        usernames.add(TLRPC.TL_username().apply { username = "retired_name" })
        usernames.add(TLRPC.TL_username().apply { username = "sample_channel"; active = true })
    }
    fun profile(): ProfileSnapshot {
        var snapshot: ProfileSnapshot? = null
        runOnMainSync {
            MessagesController.getInstance(0).putChat(channel, false)
            snapshot = readNativeProfileSnapshot(ChatSelection(DialogAccount(0, 0, UserConfig.getInstance(0).loginTime), -9223, "示例频道", PeerKind.Channel))
        }
        return checkNotNull(snapshot)
    }
    val visitor = profile()
    check(visitor.username == "@sample_channel" && visitor.inviteLink == "https://t.me/sample_channel") { "Public name: ${visitor.username} / ${visitor.inviteLink}" }
    var snapshot by mutableStateOf(visitor)
    show(activity) { ExpressiveProfileScreen(snapshot, ProfileActions(), SharedMediaRepository()) }
    await("profile") { has("t.me/sample_channel") && has("搜索") }
    check(!has("@sample_channel")) { "Its name is there twice" }
    check(!hasDescription("更多操作")) { "A visitor is offered to leave" }
    channel.left = false
    val member = profile()
    runOnMainSync { snapshot = member }
    await("a subscriber has a menu") { hasDescription("更多操作") }
    tapDescription("更多操作")
    await("a subscriber can leave") { has("退出频道") }
}

internal fun ReadOnlyDialogsCheck.checkCustomEmoji(activity: Activity) {
    val known = 9_224_001L
    val document = TLRPC.TL_document().apply {
        id = known; dc_id = 2; mime_type = "image/webp"; size = 900; file_reference = ByteArray(0); flags = 1
        thumbs.add(TLRPC.TL_photoSize().apply { type = "m"; w = 100; h = 100; size = 900 })
        attributes.add(TLRPC.TL_documentAttributeCustomEmoji().apply { alt = "🎉"; stickerset = TLRPC.TL_inputStickerSetEmpty() })
    }
    // Where the thumbnail of a document read from the database is expected.
    val picture = File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE), "-${known}_${1000 + 'm'.code}.jpg")
    check(!picture.exists()) { "Refuse to overwrite a cached media file" }
    val paint = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
    try {
        picture.outputStream().use { paint.compress(Bitmap.CompressFormat.PNG, 100, it) }
        CustomEmojiDocuments.store(0, listOf(document))
        val account = DialogAccount(0, 101, 82)
        show(activity) {
            ReactionText(account, listOf(ReactionOption(documentId = known) to "3", ReactionOption("👍") to "2"))
            ReactionText(account, listOf(ReactionOption(documentId = known + 1) to "5"))
        }
        await("the plain emoji it stands for is in the text, an unknown one has no number") { has("🎉 3  👍 2") && has("$CUSTOM_EMOJI_FALLBACK 5") }
        await("picture") {
            val bounds = Rect().also { nodes().first { node -> node.text?.toString() == "🎉 3  👍 2" }.getBoundsInScreen(it) }
            val shot = uiAutomation.takeScreenshot()?.let { it.copy(Bitmap.Config.ARGB_8888, false) } ?: return@await false
            (bounds.left until bounds.right).any { shot.getPixel(it, bounds.centerY()) == Color.MAGENTA }
        }
    } finally {
        paint.recycle()
        picture.delete()
        MessagesStorage.getInstance(0).storageQueue.postRunnable {
            MessagesStorage.getInstance(0).database.executeFast("DELETE FROM animated_emoji WHERE document_id = $known").stepThis().dispose()
        }
    }
}

/** A Chinese system is offered the pack that the server suggests, until the pack is here or the user declines. */
internal fun ReadOnlyDialogsCheck.checkLanguageCard(activity: Activity) {
    if (Resources.getSystem().configuration.locales[0].language != "zh") return
    val settings = MessagesController.getGlobalMainSettings()
    val messages = MessagesController.getInstance(0)
    val controller = LocaleController.getInstance()
    val before = controller.currentLocaleInfo
    val chosen = settings.getString("expressive_explicit_language", null)
    val closed = settings.getBoolean(LANGUAGE_CARD_CLOSED, false)
    val suggested = messages.suggestedLangCode
    val pack = LocaleController.LocaleInfo().apply { name = "示例语言包"; nameEnglish = "Example"; shortName = "zh_example"; pathToFile = "remote"; pluralLangCode = "zh" }
    val file = pack.getPathToFile()
    var answer = {}
    fun open() = show(activity) { LanguageCard(0) { language, onDone -> check(language === pack); answer = onDone } }
    fun typing() = LocaleController.getString(R.string.Typing)
    try {
        runOnMainSync {
            controller.applyLanguage(controller.getLanguageFromDict("en"), false, false, 0)
            controller.languagesDict[pack.shortName] = pack
            messages.suggestedLangCode = "zh-example"
        }
        settings.edit().remove("expressive_explicit_language").remove(LANGUAGE_CARD_CLOSED).commit()
        open()
        await("the pack is offered") { has("切换") && has("不用了") && nodes().any { it.text?.contains("「示例语言包」") == true } }

        tap("切换")
        await("it loads") { has("正在下载…") && has("关闭") }
        runOnMainSync { answer() }
        await("a failure can be repeated") { has("重试") }
        tap("重试")
        await("it loads again") { has("正在下载…") }
        file.writeText("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources>\n<string name=\"Typing\">示例文字</string>\n</resources>\n")
        runOnMainSync {
            controller.applyLanguage(pack, false, false, 0)
            check(LocaleController.usesBundledChinese() && typing() == "正在输入…") { "English until the pack is here: ${typing()}" }
            pack.version = 1
            answer()
            check(!LocaleController.usesBundledChinese() && typing() == "示例文字") { "The pack is not used: ${typing()}" }
        }
        await("the card goes when the pack is here") { !has("正在下载…") && !has("关闭") }

        runOnMainSync { controller.applyLanguage(controller.getLanguageFromDict("en"), false, false, 0); pack.version = 0 }
        open()
        await("offered again") { has("不用了") }
        tap("不用了")
        await("declined") { !has("切换") }
        show(activity) {}
        open()
        settle()
        check(!has("切换")) { "Offered again after it was declined" }
    } finally {
        runOnMainSync {
            messages.suggestedLangCode = suggested
            controller.applyLanguage(before, false, false, 0)
            controller.languagesDict.remove(pack.shortName)
        }
        file.delete()
        settings.edit().putString("expressive_explicit_language", chosen).putBoolean(LANGUAGE_CARD_CLOSED, closed).commit()
    }
}

/** The texts of the core library follow a Chinese system until a language is chosen in the settings. */
internal fun ReadOnlyDialogsCheck.checkCoreTextLanguage() {
    if (Resources.getSystem().configuration.locales[0].language != "zh") return
    val latin = Regex("[A-Za-z]")
    val settings = MessagesController.getGlobalMainSettings()
    val chosen = settings.getString("expressive_explicit_language", null)
    val controller = LocaleController.getInstance()
    val before = controller.currentLocaleInfo
    fun texts() = buildList {
        runOnMainSync {
            controller.recreateFormatters()
            add(LocaleController.getString(R.string.Typing))
            add(LocaleController.formatPluralString("Minutes", 1)) // English has a form of its own for one, Chinese has not.
            add(LocaleController.formatDateTime(1_700_000_000, true))
            add(formatBubbleDateTime(1_700_000_000))
        }
    }
    try {
        runOnMainSync { controller.applyLanguage(controller.getLanguageFromDict("en"), false, false, 0) } // What a new install starts with.
        settings.edit().remove("expressive_explicit_language").commit()
        texts().let { check(it[0] == "正在输入…" && it.none(latin::containsMatchIn)) { "Not Chinese: $it" } }
        settings.edit().putString("expressive_explicit_language", "en").commit()
        texts().let { check(it.take(3).all(latin::containsMatchIn)) { "English was chosen: $it" } }
    } finally {
        settings.edit().putString("expressive_explicit_language", chosen).commit()
        runOnMainSync { controller.applyLanguage(before, false, false, 0) }
    }
}
