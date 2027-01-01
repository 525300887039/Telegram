package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.tgnet.NativeByteBuffer
import org.telegram.tgnet.TLRPC
import java.io.File
import kotlinx.coroutines.runBlocking

/** Uses its own SQLite file and preferences; never inserts fixtures into a Telegram account. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun ReadOnlyDialogsCheck.checkCachedChat(activity: Activity, restore: Boolean) {
    fun progress(text: String) = sendStatus(0, Bundle().apply { putString("stream", "Chat: $text\n") })
    val a = DialogAccount(0, 101)
    val b = DialogAccount(1, 202)
    val root = ChatKey(a, -77)
    val topic = root.copy(topicId = 10)
    val other = root.copy(account = b)
    val prefs = targetContext.getSharedPreferences("expressive_chat_check", Context.MODE_PRIVATE)
    val store = ChatDraftStore(prefs)
    val persistent = LocalChatDraft("重启草稿 👋\n第二行", 7, 30, 12)
    if (restore) {
        check(store.read(topic) == persistent) { "Draft did not survive process restart" }
        check(store.read(root).text == "main draft")
        prefs.edit().clear().commit()
        progress("fresh process restored text/reply/anchor/offset; fixture preferences cleaned")
        return
    }
    prefs.edit().clear().commit()
    check(runCatching { runBlocking { loadCachedMessages(root) } }.exceptionOrNull()?.message == "Account changed") {
        "Signed-out source must reject a stale account identity before reading messages"
    }
    progress("local SQLite reader")
    val file = File(targetContext.cacheDir, "expressive-chat-check.db")
    file.delete()
    val db = SQLiteDatabase(file.absolutePath)
    try {
        for (table in listOf("messages_v2", "messages_topics")) {
            db.executeFast("CREATE TABLE $table(mid INTEGER, uid INTEGER, topic_id INTEGER, date INTEGER, out INTEGER, ttl INTEGER, data BLOB, send_state INTEGER DEFAULT 0)").stepThis().dispose()
        }
        db.executeFast("CREATE TABLE randoms_v2(random_id INTEGER, mid INTEGER, uid INTEGER)").stepThis().dispose()
        db.executeFast("CREATE TABLE messages_holes(uid INTEGER, start INTEGER, end INTEGER)").stepThis().dispose()
        db.executeFast("CREATE TABLE messages_holes_topics(uid INTEGER, topic_id INTEGER, start INTEGER, end INTEGER)").stepThis().dispose()
        fun insert(table: String, id: Int, dialog: Long, thread: Long = 0, ttl: Int = 0, spoiler: Boolean = false) {
            val message = TLRPC.TL_message().apply {
                this.id = id; date = id; peer_id = TLRPC.TL_peerChat().apply { chat_id = 77 }
                this.message = "cache $id"; out = id % 2 == 0
                if (spoiler) { flags = flags or 128; entities.add(TLRPC.TL_messageEntitySpoiler().apply { offset = 0; length = 5 }) }
            }
            val buffer = NativeByteBuffer(message.objectSize)
            val statement = db.executeFast("INSERT INTO $table(mid, uid, topic_id, date, out, ttl, data) VALUES(?, ?, ?, ?, ?, ?, ?)")
            try {
                message.serializeToStream(buffer)
                statement.bindInteger(1, id); statement.bindLong(2, dialog); statement.bindLong(3, thread)
                statement.bindInteger(4, id); statement.bindInteger(5, if (message.out) 1 else 0)
                statement.bindInteger(6, ttl); statement.bindByteBuffer(7, buffer); statement.step()
            } finally { statement.dispose(); buffer.reuse() }
        }
        for (id in 1..105) insert("messages_v2", id, -77, ttl = if (id == 105) 30 else 0, spoiler = id == 104)
        insert("messages_v2", 999, -88)
        insert("messages_topics", 7, -77, 10)
        insert("messages_topics", 8, -77, 20)
        val rows = readCachedMessages(db, root)
        check(rows.size == 100 && rows.first().id == 105 && rows.last().id == 6) { "Wrong order/cache limit" }
        check(rows.none { it.id == 999 }) { "Dialog boundary crossed" }
        check(rows[0].text == "cache 105" && rows[0].autoDeleteSeconds == 30 && rows[0].replyable)
        check(rows[1].text == "cache 104" && rows[1].hasTextSpoiler && rows[1].replyable)
        check(rows[2].text == "cache 103")
        check(readCachedMessages(db, topic).single().id == 7)
        check(readCachedMessages(db, topic.copy(topicId = 20)).single().id == 8)
        check(readCachedMessages(db, root.copy(dialogId = -123)).isEmpty())
        check(runCatching { readCachedMessages(db, root.copy(dialogId = 0)) }.isFailure)
        check(runCatching { readCachedMessages(db, root.copy(dialogId = 5, topicId = 10)) }.isFailure)
        check(db.executeInt("SELECT COUNT(*) FROM messages_v2") == 106) { "Reader changed the database" }
        db.executeFast("UPDATE messages_v2 SET data = NULL WHERE mid = 105").stepThis().dispose()
        check(runCatching { readCachedMessages(db, root) }.isFailure) { "Missing cache payload was silently accepted" }
    } finally { db.close(); file.delete() }

    store.write(root, LocalChatDraft("main draft"))
    store.write(topic, persistent)
    store.write(other, LocalChatDraft("other account"))
    check(ChatDraftStore(prefs).read(topic) == persistent)
    check(store.read(root.copy(dialogId = -88)) == LocalChatDraft())
    check(store.read(root.copy(account = DialogAccount(0, 303))) == LocalChatDraft())
    check(store.read(root.copy(account = a.copy(loginTime = 123))) == LocalChatDraft()) { "A new login inherited the old session draft" }
    store.retainAccounts(listOf(a))
    check(store.read(other) == LocalChatDraft() && store.read(topic) == persistent)
    store.retainAccounts(listOf(a.copy(loginTime = 123)))
    check(store.read(root) == LocalChatDraft() && store.read(topic) == LocalChatDraft())
    prefs.edit().putString(root.storageKey, "broken json").commit()
    check(runCatching { store.read(root) }.isFailure && prefs.getString(root.storageKey, null) == "broken json")
    prefs.edit().clear().commit()
    progress("chat UI, topics and local drafts")
    var selected by mutableStateOf(root)
    var opened by mutableStateOf(false)
    var visible by mutableStateOf(true)
    var failed by mutableStateOf(false)
    var empty by mutableStateOf(false)
    val fixture = List(80) { CachedMessage(80 - it, "Message ${80 - it}", 1700000000 - it, it % 2 == 0, true, sender = if (it % 2 == 0) "我" else "林晓") }
    runOnMainSync {
        checkNotNull(composeView(activity.window.decorView)).setContent {
            MaterialExpressiveTheme {
                Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                    Row {
                        TextButton(onClick = { selected = root }) { Text("会话一") }
                        TextButton(onClick = { selected = other }) { Text("账号二") }
                    }
                    TopicSelector(listOf(CachedTopic(10, "话题甲"), CachedTopic(20, "话题乙")), selected.topicId) { selected = selected.copy(topicId = it) }
                    if (!opened) ReadOnlyDialogRows(listOf(DialogRow(-77, "Cache chat", 7, false)), onOpen = {
                        check(it.id == root.dialogId); opened = true
                    })
                    else if (visible) key(selected) {
                        CachedChatBody(selected, if (failed) Result.failure(IllegalStateException("fixture")) else Result.success(if (empty) emptyList() else fixture), store) { failed = false }
                    }
                }
            }
        }
    }
    await("cache navigation row") { has("Cache chat") }
    tap("Cache chat")
    await("chat fixture") { has("本机草稿 · 不发送或同步") && has("Message 80") }
    check(!has("发送")) { "Real chat exposes a send action" }
    search("main draft")
    runOnMainSync {
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
        activity.currentFocus?.clearFocus()
    }
    settle()
    val input = nodes().first { it.className == "android.widget.EditText" }
    check(input.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
        putCharSequence(android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "x".repeat(4097))
    })) { "Cannot inject oversize input" }
    await("oversize draft rejected visibly") { has("草稿最多 4096 字符，原内容已保留") }
    check(store.read(root).text == "main draft")
    search("main draft")
    actOn("Message 80", "回复此消息")
    await("reply saved") { store.read(root).replyId != 0 }
    val reply = store.read(root).replyId
    tap("话题甲")
    await("empty topic draft") { searchText().isEmpty() && !hasDescription("取消回复") }
    search("topic draft")
    tap("账号二")
    await("empty other account draft") { searchText().isEmpty() }
    search("other draft")
    tap("会话一")
    await("main draft restored") { searchText() == "main draft" && hasDescription("取消回复") }
    check(store.read(root).replyId == reply)
    runOnMainSync {
        val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
        activity.currentFocus?.clearFocus()
    }
    settle()

    var scrollNode = nodes().first { it.text?.startsWith("Message ") == true }
    while (!scrollNode.isScrollable) scrollNode = checkNotNull(scrollNode.parent)
    val bounds = Rect().also { scrollNode.getBoundsInScreen(it) }
    val start = SystemClock.uptimeMillis()
    for (step in 0..10) {
        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), if (step == 0) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_MOVE,
            bounds.exactCenterX(), bounds.top + 30f + (bounds.height() - 60f) * step / 10f, 0)
        sendPointerSync(event); event.recycle(); SystemClock.sleep(25)
    }
    SystemClock.sleep(200)
    MotionEvent.obtain(start, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, bounds.exactCenterX(), bounds.bottom - 30f, 0).also { sendPointerSync(it); it.recycle() }
    settle()
    await("reading position saved") { store.read(root).anchor != 0 && store.read(root).anchor != 80 }
    // The row that the place is kept by can be cut off at the edge, so that its text is not in view.
    fun shown() = nodes().mapNotNull { it.text?.toString() }.filter { it.startsWith("Message ") }
    val before = shown()
    tap("账号二"); tap("会话一")
    await("the same messages are in view after return") { shown() == before }
    uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply {
        flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
    }
    check(nodes().first { it.className == "android.widget.EditText" }.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
    if (skipImeForEmulator) {
        progress("keyboard geometry SKIPPED (ime=known-mumu-no-keyboard-window)")
        settle()
    } else {
        await("cached composer keyboard") { uiAutomation.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
        settle()
        val keyboard = Rect().also { rect -> uiAutomation.windows.first { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }.getBoundsInScreen(rect) }
        val editor = Rect().also { rect -> nodes().first { it.className == "android.widget.EditText" }.getBoundsInScreen(rect) }
        check(editor.bottom <= keyboard.top && editor.height() > 0) { "Cached draft hidden by IME: $editor / $keyboard" }
        val keyboardShot = checkNotNull(uiAutomation.takeScreenshot())
        File(targetContext.filesDir, "cached-chat-keyboard.png").outputStream().use { keyboardShot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        keyboardShot.recycle()
        sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        await("cached IME hidden") { uiAutomation.windows.none { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
    }
    check(searchText() == "main draft")
    runOnMainSync { failed = true }
    await("cache error keeps draft") { has("缓存读取失败，草稿已保留。") && searchText() == "main draft" }
    tap("重试加载")
    await("retry clears error") { !has("缓存读取失败，草稿已保留。") && searchText() == "main draft" }
    val image = checkNotNull(uiAutomation.takeScreenshot())
    File(targetContext.filesDir, "cached-chat.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    image.recycle()
    runOnMainSync { empty = true }
    await("missing reply source retained") { has("原消息不在这一页") && searchText() == "main draft" }
    tapDescription("取消回复")
    check(store.read(root).replyId == 0)
    runOnMainSync { empty = false }
    // Unmount before seeding the explicit process-restart check, so no scroll observer overwrites it.
    runOnMainSync { visible = false }
    await("body disposed") { !has("本机草稿 · 不发送或同步") }
    store.write(topic, persistent)
    store.write(root, LocalChatDraft("main draft"))
    check(runBlocking { store.flushSuspend() }) { "Final draft flush failed" }
    check(store.read(topic) == persistent)
    check(!prefs.contains(other.copy(account = DialogAccount(1, 303)).storageKey))
    progress("fixture-only state saved for fresh-process restore check")
}
