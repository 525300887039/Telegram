package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.*
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.DialogObject
import org.telegram.messenger.FileLoader
import org.telegram.messenger.LocalMessageArchive
import org.telegram.messenger.SharedConfig
import org.telegram.tgnet.NativeByteBuffer
import org.telegram.tgnet.TLRPC
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Synthetic database + temporary media only, on devices whose accounts are all signed out. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun ReadOnlyDialogsCheck.checkCachedHistory(activity: Activity) {
    fun progress(text: String) = sendStatus(0, Bundle().apply { putString("stream", "History: $text\n") })
    val key = ChatKey(DialogAccount(0, 101), -77)
    val prefs = targetContext.getSharedPreferences("expressive_history_check", Context.MODE_PRIVATE)
    prefs.edit().clear().commit()
    val store = ChatDraftStore(prefs)
    val dbFile = File(targetContext.cacheDir, "expressive-history-check.db")
    dbFile.delete()
    val db = SQLiteDatabase(dbFile.absolutePath)
    val voice = File(targetContext.cacheDir, "expressive-history-voice.wav")
    val photoId = System.nanoTime()
    val size = TLRPC.TL_photoSize().apply {
        type = "x"; w = 1800; h = 900
        location = TLRPC.TL_fileLocationToBeDeprecated().apply { volume_id = -photoId; local_id = 'x'.code }
    }
    val picture = FileLoader.getInstance(0).getPathToAttach(size, true)
    check(!picture.exists()) { "Refuse to overwrite a cached media file" }
    val bytes = ByteBuffer.allocate(44 + 16000 * 10).order(ByteOrder.LITTLE_ENDIAN)
    bytes.put("RIFF".toByteArray()).putInt(bytes.capacity() - 8).put("WAVEfmt ".toByteArray()).putInt(16)
        .putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16).put("data".toByteArray()).putInt(bytes.capacity() - 44)
    voice.writeBytes(bytes.array())
    picture.parentFile?.mkdirs()
    val image = Bitmap.createBitmap(1800, 900, Bitmap.Config.ARGB_8888)
    image.eraseColor(android.graphics.Color.rgb(103, 80, 164))
    picture.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }; image.recycle()
    check(decodeCachedImage(picture)?.let { it.width <= 1024 && it.height <= 1024 } == true)
    check(decodeCachedImage(voice) == null)
    val queries = mutableListOf<CacheQuery>()
    var failNext = false
    var mounted = true
    try {
        for (table in listOf("messages_v2", "messages_topics")) {
            db.executeFast("CREATE TABLE $table(mid INTEGER, uid INTEGER, topic_id INTEGER, date INTEGER, out INTEGER, ttl INTEGER, data BLOB, send_state INTEGER DEFAULT 0, reply_to_message_id INTEGER, replydata BLOB, PRIMARY KEY(mid, uid, topic_id))").stepThis().dispose()
            db.executeFast("CREATE INDEX ${table}_date ON $table(uid, topic_id, date, mid)").stepThis().dispose()
        }
        db.executeFast("CREATE TABLE randoms_v2(random_id INTEGER, mid INTEGER, uid INTEGER)").stepThis().dispose()
        db.executeFast("CREATE TABLE messages_holes(uid INTEGER, start INTEGER, end INTEGER)").stepThis().dispose()
        db.executeFast("CREATE TABLE messages_holes_topics(uid INTEGER, topic_id INTEGER, start INTEGER, end INTEGER)").stepThis().dispose()
        fun message(id: Int, text: String = "History $id") = TLRPC.TL_message().apply {
            this.id = id; date = 1700000000 + id / 3; this.message = text
            peer_id = TLRPC.TL_peerChat().apply { chat_id = 77 }
            from_id = TLRPC.TL_peerUser().apply { user_id = 101 }; flags = 256; out = id % 2 == 0
        }
        fun put(message: TLRPC.Message, table: String = "messages_v2", dialog: Long = -77, topic: Long = 0, ttl: Int = 0) {
            val buffer = NativeByteBuffer(message.objectSize)
            val statement = db.executeFast("REPLACE INTO $table(mid, uid, topic_id, date, out, ttl, data) VALUES(?, ?, ?, ?, ?, ?, ?)")
            try {
                message.serializeToStream(buffer)
                statement.bindInteger(1, message.id); statement.bindLong(2, dialog); statement.bindLong(3, topic)
                statement.bindInteger(4, message.date); statement.bindInteger(5, if (message.out) 1 else 0)
                statement.bindInteger(6, ttl); statement.bindByteBuffer(7, buffer); statement.step()
            } finally { statement.dispose(); buffer.reuse() }
        }
        fun reply(message: TLRPC.Message, id: Int, peer: Long = 0) {
            message.flags = message.flags or 8
            message.reply_to = TLRPC.TL_messageReplyHeader().apply {
                flags = 16; reply_to_msg_id = id
                if (peer != 0L) { flags = flags or 1; reply_to_peer_id = TLRPC.TL_peerChat().apply { chat_id = peer } }
            }
        }
        put(message(-42).apply { out = true; params = hashMapOf("expressive_submission" to "test-send") })
        db.executeFast("UPDATE messages_v2 SET send_state = 2 WHERE mid = -42").stepThis().dispose()
        db.executeFast("INSERT INTO randoms_v2 VALUES(777, -42, -77)").stepThis().dispose()
        db.executeFast("INSERT INTO randoms_v2 VALUES(888, -42, -88)").stepThis().dispose()
        val failed = readCachedMessages(db, key).single()
        check(failed.id == -42 && failed.sendState == 2 && failed.source?.random_id == 777L && failed.source?.dialog_id == -77L)
        check(failed.source?.params?.get("expressive_submission") == "test-send")
        db.executeFast("DELETE FROM messages_v2 WHERE mid = -42").stepThis().dispose()
        for (id in 1..235) put(message(id))
        put(message(999), dialog = -88)
        put(message(52), dialog = -99); put(message(43), dialog = -99)
        db.executeFast("INSERT INTO messages_holes VALUES(-99, 44, 51)").stepThis().dispose()
        check(readCachedMessages(db, key.copy(dialogId = -99)).first().olderGap)
        check(readCachedMessages(db, key.copy(dialogId = -99), CacheQuery(after = message(43).let { CacheCursor(it.date, it.id) }, ascending = true)).single().olderGap)
        check(readCachedMessages(db, key).none { it.olderGap })
        put(message(5), "messages_topics", topic = 20)
        put(message(7).also { reply(it, 5) }, "messages_topics", topic = 10)
        val rich = message(235, "重点：缓存阅读\nhttps://example.com").apply {
            flags = flags or 128 or 4 or 32768
            edit_date = date + 10
            entities.add(TLRPC.TL_messageEntityBold().apply { offset = 0; length = 2 })
            entities.add(TLRPC.TL_messageEntityUrl().apply { offset = 8; length = 19 })
            fwd_from = TLRPC.TL_messageFwdHeader().apply { flags = 32; from_name = "设计读书会"; date = 1700000000 }
        }
        reply(rich, 5); put(rich)
        put(message(234, "本机图片说明").apply {
            flags = flags or 512
            media = TLRPC.TL_messageMediaPhoto().apply {
                flags = 1
                photo = TLRPC.TL_photo().apply { id = photoId; file_reference = byteArrayOf(); sizes.add(size) }
            }
        })
        fun documentMessage(id: Int, audio: Boolean) = message(id, "").apply {
            flags = flags or 512; out = true
            attachPath = if (audio) voice.absolutePath else ""
            media = TLRPC.TL_messageMediaDocument().apply {
                flags = 1
                document = TLRPC.TL_document().apply {
                    this.id = -id.toLong(); dc_id = 1; file_reference = byteArrayOf(); this.size = 160000
                    mime_type = if (audio) "audio/wav" else "application/pdf"
                    attributes.add(TLRPC.TL_documentAttributeFilename().apply { file_name = if (audio) "本机语音.wav" else "阅读计划.pdf" })
                    if (audio) attributes.add(TLRPC.TL_documentAttributeAudio().apply { this.voice = true; duration = 10.0 })
                }
            }
        }
        put(documentMessage(233, true)); put(documentMessage(232, false))
        put(TLRPC.TL_messageService().apply {
            id = 231; date = 1700000000 + id / 3; out = true
            peer_id = TLRPC.TL_peerChat().apply { chat_id = 77 }
            action = TLRPC.TL_messageActionChatEditTitle().apply { title = "缓存读书会" }
        })
        put(message(230).also { reply(it, 5, 88) })
        val read: suspend (CacheQuery) -> List<CachedMessage> = { query ->
            queries.add(query)
            if (failNext) { failNext = false; error("fixture read failure") }
            val rows = withContext(Dispatchers.IO) {
                readCachedMessages(db, key, query).map { row -> row.copy(media = row.source?.let { cachedMedia(it, key.account.slot) }) }
            }
            withContext(Dispatchers.Main) { rows.map { enrichCachedMessage(it, key.account.slot) } }
        }
        // As in a chat, what lies beyond the window is only looked for.
        val exists: suspend (CacheQuery) -> Boolean = { query -> withContext(Dispatchers.IO) { hasCachedMessages(db, key, query) } }
        progress("keyset ordering, ties, cross-dialog/topic replies and protected previews")
        check(readCachedMessages(db, key.copy(topicId = 10)).single().let { it.replyPreview == "History 5" && !it.replyMissing }) { "The original is in the chat, only not in this topic" }
        fun elsewhere() = readCachedMessages(db, key).first { it.id == 230 }
        check(elsewhere().let { it.replyPreview == "原消息未加载" && it.replyMissing && it.replyToDialogId == -88L }) { "This chat has a message with the same number: ${elsewhere().replyPreview}" }
        val fetched = db.executeFast("UPDATE messages_v2 SET reply_to_message_id = ?, replydata = ? WHERE uid = -77 AND mid = 230")
        fun fetch(original: TLRPC.Message, id: Int = original.id) {
            fetched.requery(); fetched.bindInteger(1, id); fetched.bindTlObject(2, original); fetched.step()
        }
        fetch(message(5, "原来的话"))
        check(elsewhere().let { it.replyPreview == "原来的话" && !it.replyMissing }) { "The copy from the server: ${elsewhere().replyPreview}" }
        check(enrichCachedMessage(elsewhere(), key.account.slot).let { it.replySender == "其他会话" && it.replyPreview == "原来的话" }) { "It does not say that this is from elsewhere" }
        fetch(message(6, "别的话"))
        check(elsewhere().replyMissing) { "The copy is of another message" }
        fetch(TLRPC.TL_messageEmpty().apply { id = 5 })
        check(elsewhere().let { it.replyPreview == "原消息已删除" && !it.replyMissing }) { "Deleted: ${elsewhere().replyPreview}" }
        fetched.dispose()
        put(message(5, "那边的话"), dialog = -88)
        check(elsewhere().let { it.replyPreview == "那边的话" && !it.replyMissing }) { "The other chat is on this device: ${elsewhere().replyPreview}" }
        put(message(5), ttl = 30)
        check(readCachedMessages(db, key).first().replyPreview == "History 5")
        put(message(5))
        val hiddenPhoto = message(88, "hidden caption").apply { media = TLRPC.TL_messageMediaPhoto().apply { spoiler = true } }
        check(cachedMessage(hiddenPhoto, 88, 1, false, 0).let { it.source === hiddenPhoto && it.hasMediaSpoiler && it.text == "hidden caption" })
        val annotated = cachedRichText("粗体 https://example.com 👋", listOf(
            TLRPC.TL_messageEntityBold().apply { offset = 0; length = 2 },
            TLRPC.TL_messageEntityUrl().apply { offset = 3; length = 19 },
            TLRPC.TL_messageEntityBold().apply { offset = 24; length = Int.MAX_VALUE },
            TLRPC.TL_messageEntityItalic().apply { offset = -1; length = 10 },
            TLRPC.TL_messageEntityTextUrl().apply { offset = 0; length = 2; url = "javascript:alert(1)" }
        ), Color.Blue)
        check(annotated.spanStyles.any { it.item.fontWeight == FontWeight.Bold && it.start == 0 && it.end == 2 })
        check(annotated.getLinkAnnotations(0, annotated.length).single().item is LinkAnnotation.Url)
        val history = CachedHistory(read, exists = exists)
        runBlocking {
            history.open(); check(history.failure == null) { history.failure.toString() }
            check(history.messages.size == 100 && history.messages.first().id == 235 && history.messages.last().id == 136)
            check(history.messages.first().forwarded == "设计读书会" && history.messages.first().edited)
            check(history.messages.first().replyPreview == "History 5")
            check(history.messages.first { it.id == 234 }.media?.image == picture) { "Photo cache path: ${history.messages.first { it.id == 234 }.media}; expected $picture" }
            check(history.messages.first { it.id == 233 }.media?.file == voice) { "Voice cache path: ${history.messages.first { it.id == 233 }.media}; expected $voice" }
            check(history.messages.first { it.id == 232 }.media?.file == null)
            check(history.messages.first { it.id == 231 }.text.contains("缓存读书会"))
            failNext = true; history.older()
            check(history.failure != null && history.messages.size == 100 && history.hasOlder)
            history.retry(); check(history.failure == null && history.messages.size == 200)
            coroutineScope { launch { history.older() }; launch { history.older() } }
            check(history.messages.map { it.id } == (235 downTo 1).toList() && !history.hasOlder)
            put(message(-10, "newly cached older row").apply { date = 1699990000 })
            history.refresh(); check(history.hasOlder) { "Refresh failed to rediscover older cache" }
            history.older(); check(history.messages.last().id == -10)
            db.executeFast("DELETE FROM messages_v2 WHERE mid = -10").stepThis().dispose()
            history.refresh(); check(!history.hasOlder)
            val previous = history.messages
            failNext = true; history.refresh()
            check(history.failure != null && history.messages == previous)
            history.retry(); check(history.failure == null)
            put(message(236)); put(message(150, "Edited older page"))
            db.executeFast("DELETE FROM messages_v2 WHERE uid = -77 AND mid IN (200, 5)").stepThis().dispose()
            history.refresh()
            check(history.messages.first().id == 236 && history.messages.none { it.id == 200 || it.id == 5 })
            check(history.messages.first { it.id == 150 }.text == "Edited older page")
            check(history.messages.first { it.id == 235 }.let { it.replyPreview == "原消息未加载" && it.replyMissing })
            history.open(30)
            check(history.messages.first().id == 30 && history.hasNewer && !history.hasOlder)
            history.newer(); history.newer(); history.newer()
            check(history.messages.first().id == 236 && !history.hasNewer && history.messages.map { it.id }.distinct().size == history.messages.size)
            history.open(99999); check(history.messages.first().id == 236)
            history.open()
        }
        check(queries.all { it.limit != null && it.limit!! <= 101 }) { "Unexpected unbounded query: ${queries.filter { it.limit == null }}" }
        progress("same UI: pagination, anchor/offset, update/delete, rich content, local image/audio")
        val position = LazyListState()
        runOnMainSync {
            checkNotNull(composeView(activity.window.decorView)).setContent {
                MaterialExpressiveTheme {
                    val scope = rememberCoroutineScope()
                    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                        Text("缓存消息阅读")
                        if (mounted) CachedChatBody(key, history.failure?.let { Result.failure(it) } ?: Result.success(history.messages), store,
                            loading = history.loading, hasOlder = history.hasOlder, hasNewer = history.hasNewer,
                            onOlder = { scope.launch { history.older() } }, onNewer = { scope.launch { history.newer() } },
                            onRetry = { scope.launch { history.retry() } }, position = position,
                            onRefresh = { scope.launch { history.refresh() } })
                    }
                }
            }
        }
        await("rich forward/reply visible") { has("转发自 设计读书会") }
        fun capture(name: String) {
            settle()
            val shot = checkNotNull(uiAutomation.takeScreenshot())
            File(targetContext.filesDir, "history-$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }; shot.recycle()
        }
        capture("rich")
        runBlocking { withContext(Dispatchers.Main) { position.scrollToItem(history.messages.indexOfFirst { it.id == 234 }) } }
        await("image caption") { has("本机图片说明") && nodes().any { it.contentDescription?.toString() == "图片" } }
        capture("image")
        val validImage = picture.readBytes()
        picture.writeBytes(byteArrayOf(1, 2, 3))
        picture.setLastModified(System.currentTimeMillis() + 2000)
        runBlocking { withContext(Dispatchers.Main) { history.refresh() } }
        await("corrupt image visible retry") { has("图片无法显示，点按重试") }
        picture.writeBytes(validImage)
        tap("图片无法显示，点按重试")
        await("image retry decodes replaced file") { !has("图片无法显示，点按重试") && nodes().any { it.contentDescription?.toString() == "图片" } }
        runBlocking { withContext(Dispatchers.Main) { position.scrollToItem(history.messages.indexOfFirst { it.id == 233 }) } }
        await("local voice action") { hasDescription("播放") }
        tapDescription("播放"); await("local audio starts") { hasDescription("暂停播放") }
        tapDescription("暂停播放"); await("local audio pauses") { hasDescription("继续播放") }
        capture("audio")
        runBlocking { withContext(Dispatchers.Main) { position.scrollToItem(history.messages.lastIndex, 12) } }
        await("automatic older page") { history.messages.size >= 199 && !history.loading }
        runBlocking { withContext(Dispatchers.Main) { position.scrollToItem(120, 13) } }
        settle()
        fun anchor(): Pair<Any?, Int> {
            var value: Pair<Any?, Int> = null to 0
            runOnMainSync { value = position.layoutInfo.visibleItemsInfo.firstOrNull { it.index == position.firstVisibleItemIndex }?.key to position.firstVisibleItemScrollOffset }
            return value
        }
        val before = anchor()
        put(message(237)); put(message(110, "updated while reading"))
        runBlocking { withContext(Dispatchers.Main) { history.refresh() } }
        await("new row preserves anchor and pixels") { anchor() == before }
        check(history.messages.any { it.id == 110 && it.text == "updated while reading" })
        val id = before.first as Int
        db.executeFast("DELETE FROM messages_v2 WHERE uid = -77 AND mid = $id").stepThis().dispose()
        runBlocking { withContext(Dispatchers.Main) { history.refresh() } }
        await("deleted anchor removed") { !history.messages.any { it.id == id } && anchor().first != id }
        search("分页后草稿 👋")
        capture("history")
        picture.delete(); voice.delete()
        runBlocking { withContext(Dispatchers.Main) { history.refresh() } }
        check(history.messages.first { it.id == 234 }.media?.file == null)
        check(history.messages.first { it.id == 233 }.media?.file == null)
        check(store.read(key).text == "分页后草稿 👋")
        await("current reading position persisted") { store.read(key).anchor == anchor().first }
        val saved = store.read(key)
        check(saved.anchor != 0)
        runOnMainSync { mounted = false; checkNotNull(composeView(activity.window.decorView)).setContent { Text("重新打开缓存") } }
        check(store.flush())
        val restored = CachedHistory(read, exists = exists)
        runBlocking { restored.open(saved.anchor) }
        check(restored.messages.size <= 100 && restored.messages.first().id == saved.anchor)
        val restoredPosition = LazyListState()
        runOnMainSync {
            checkNotNull(composeView(activity.window.decorView)).setContent {
                MaterialExpressiveTheme {
                    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                        CachedChatBody(key, Result.success(restored.messages), store, hasNewer = restored.hasNewer,
                            hasOlder = restored.hasOlder, position = restoredPosition, onRefresh = {})
                    }
                }
            }
        }
        await("deep history anchor and offset restored") {
            var matches = false
            runOnMainSync {
                matches = restoredPosition.layoutInfo.visibleItemsInfo.firstOrNull { it.index == restoredPosition.firstVisibleItemIndex }?.key == saved.anchor &&
                    restoredPosition.firstVisibleItemScrollOffset == saved.offset
            }
            matches && searchText() == saved.text
        }
        capture("restored")
        progress("explicit notification anchor is consumed once, even when still in the latest page")
        val jump = CachedHistory(read, exists = exists)
        runBlocking { jump.open(190) }
        check(jump.hasNewer && jump.messages.first().id == 190)
        val jumpPosition = LazyListState()
        runOnMainSync {
            checkNotNull(composeView(activity.window.decorView)).setContent {
                MaterialExpressiveTheme {
                    val scope = rememberCoroutineScope()
                    Column(Modifier.fillMaxSize().systemBarsPadding()) {
                        CachedChatBody(key, Result.success(jump.messages), store, loading = jump.loading,
                            hasNewer = jump.hasNewer, position = jumpPosition, initialAnchorId = 190,
                            onLatest = { scope.launch { jump.open() } }, onRefresh = {})
                    }
                }
            }
        }
        await("explicit target wins over the saved position") { store.read(key).anchor == 190 && hasDescription("滚动到底部") }
        tapDescription("滚动到底部")
        await("latest does not restore the notification target again") {
            !jump.hasNewer && jumpPosition.firstVisibleItemIndex == 0 && store.read(key).anchor == 237
        }
        check(store.read(key).text == saved.text)
        progress("PASS: bounded pages, updates/deletes, position, rich text, media and draft preserved")
    } finally {
        runOnMainSync { checkNotNull(composeView(activity.window.decorView)).setContent { Text("检查完成") } }
        store.flush(); prefs.edit().clear().commit()
        db.close(); dbFile.delete(); picture.delete(); voice.delete()
    }
}

/**
 * Whether the cache goes on beyond a window is answered without reading it, and a read has to agree. The rows are in the database of the
 * signed-out account, which has the tables of every kind of chat, and are taken out again.
 */
internal fun ReadOnlyDialogsCheck.checkCachedExistence() {
    sendStatus(0, Bundle().apply { putString("stream", "History: what lies beyond the window, in every kind of chat and in the archive\n") })
    val account = DialogAccount.of(0)
    val group = ChatKey(account, -9_400_031)
    val topic = ChatKey(account, -9_400_032, 20)
    val comments = ChatKey(account, -9_400_033, 30, isCommentThread = true)
    val secret = ChatKey(account, DialogObject.makeEncryptedDialogId(9_400_034))
    val empty = ChatKey(account, -9_400_035)
    // From the oldest to the newest. The first two came within one second, and so did the last two: only the ids tell which of them is an end.
    // The ids of a secret chat fall.
    val start = 1_700_000_000
    val times = listOf(start, start, start + 1, start + 2, start + 2)
    val ids = listOf(11, 12, 13, 14, 15)
    val chats = mapOf(group to ids, topic to ids, comments to ids, secret to ids.map { -it })
    val archive = LocalMessageArchive.getInstance(0)
    val antiDelete = SharedConfig.antiDeleteEnabled
    val repeatViewOnce = SharedConfig.repeatViewOnceEnabled
    fun message(id: Int, date: Int) = TLRPC.TL_message().apply {
        this.id = id; this.date = date; message = "消息 $id"; flags = 256
        peer_id = TLRPC.TL_peerChannel().apply { channel_id = -group.dialogId }
        from_id = TLRPC.TL_peerUser().apply { user_id = 7 }
    }
    fun clear() {
        for (key in chats.keys) for (table in listOf("messages_v2", "messages_topics", "messages_holes", "messages_holes_topics")) forget("$table WHERE uid = ${key.dialogId}")
        archive.writableDatabase.delete("archived_messages", "dialog_id = ?", arrayOf(group.dialogId.toString()))
    }
    fun exists(key: ChatKey, query: CacheQuery) = runBlocking { cachedMessagesExist(key, query) }
    fun expect(label: String, key: ChatKey, query: CacheQuery, wanted: Boolean) {
        val found = exists(key, query)
        val read = onStorage { readCachedMessages(this, key, query).isNotEmpty() }
        check(found == wanted && read == wanted) { "$label in $key: $found, and a read says $read" }
    }
    clear()
    try {
        SharedConfig.antiDeleteEnabled = false
        SharedConfig.repeatViewOnceEnabled = false
        onStorage {
            for ((key, own) in chats) {
                own.forEachIndexed { at, id -> put(key.dialogId, message(id, times[at]), key.topicId) }
                // Another topic, and the comments of another post, go on in both directions.
                if (key.topicId != 0L) for ((id, date) in listOf(1 to start - 9, 99 to start + 9)) put(key.dialogId, message(id, date), key.topicId + 1)
            }
            executeFast("INSERT INTO messages_topics(mid, uid, topic_id, read_state, date, out, ttl, data) " +
                "SELECT mid, uid, thread_reply_id, read_state, date, out, ttl, data FROM messages_v2 WHERE uid = ${topic.dialogId}").stepThis().dispose()
        }
        expect("anything", empty, CacheQuery(limit = 1), wanted = false)
        for ((key, own) in chats) {
            expect("anything", key, CacheQuery(limit = 1), wanted = true)
            own.forEachIndexed { at, id ->
                val cursor = CacheCursor(times[at], id)
                expect("older than $id", key, CacheQuery(before = cursor, limit = 1), wanted = at > 0)
                expect("newer than $id", key, CacheQuery(after = cursor, limit = 1), wanted = at < own.lastIndex)
            }
            // The history as a chat has it. All of the window is on this device, so nobody is asked for it.
            val history = nativeCachedHistory(key, CloudHistoryLoader({ true }) { _, _, _ -> error("Unexpected request") })
            fun window(label: String, wanted: List<Int>, newer: Boolean) = check(history.failure == null && history.messages.map { it.id } == wanted && history.hasNewer == newer) {
                "$label in $key: ${history.messages.map { it.id }}, newer ${history.hasNewer}, ${history.failure}"
            }
            runBlocking { history.open(own[2]) }
            window("opened in the middle", own.take(3).reversed(), newer = true)
            runBlocking { history.refresh() }
            window("read again in the middle", own.take(3).reversed(), newer = true)
            runBlocking { history.open() }
            window("opened at the end", own.reversed(), newer = false)
            runBlocking { history.refresh() }
            window("read again at the end", own.reversed(), newer = false)
            if (key == secret) check(!history.hasOlder) { "There is nothing before the first message, and no server to ask" }
        }
        val beforeFirst = CacheQuery(before = CacheCursor(times.first(), ids.first()), limit = 1)
        val afterLast = CacheQuery(after = CacheCursor(times.last(), ids.last()), limit = 1)
        archive.archiveMessage(group.dialogId, message(10, start - 1), LocalMessageArchive.REASON_REMOTE_DELETE)
        check(!exists(group, beforeFirst)) { "The archive counts although it is off" }
        SharedConfig.antiDeleteEnabled = true
        check(exists(group, beforeFirst)) { "What was taken back before the first message is only in the archive, and was not found" }
        check(!exists(group, afterLast)) { "The archive has nothing after the last message" }
        SharedConfig.antiDeleteEnabled = false
        check(exists(group.copy(account = account.copy(userId = 1)), afterLast)) { "Nobody could look, and that was taken for the end" }
    } finally {
        SharedConfig.antiDeleteEnabled = antiDelete
        SharedConfig.repeatViewOnceEnabled = repeatViewOnce
        clear()
    }
}
