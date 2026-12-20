package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.app.Instrumentation
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.ContactsContract
import android.util.SparseArray
import android.view.accessibility.AccessibilityNodeInfo
import androidx.collection.LongSparseArray
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.ChatObject
import org.telegram.messenger.DialogObject
import org.telegram.messenger.Emoji
import org.telegram.messenger.FileLoader
import org.telegram.messenger.MediaDataController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.UserConfig
import org.telegram.messenger.Utilities
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_update
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// What a message replies to, coming back to a chat, what a message shares besides files, and what was just picked, joined or
// cleared. Like the repairs of the audit, this is for a signed-out device: nothing is asked of an account.

private fun account() = DialogAccount(0, 0, UserConfig.getInstance(0).loginTime)

/** Works with the database of the account, after everything that was asked of it before. */
private fun <T> onStorage(work: SQLiteDatabase.() -> T): T {
    val storage = MessagesStorage.getInstance(0)
    var result: Result<T>? = null
    val done = CountDownLatch(1)
    storage.storageQueue.postRunnable { result = runCatching { storage.database.work() }; done.countDown() }
    check(done.await(10, TimeUnit.SECONDS)) { "The database is busy" }
    return checkNotNull(result).getOrThrow()
}
private fun forget(vararg rows: String) = onStorage { rows.forEach { executeFast("DELETE FROM $it").stepThis().dispose() } }

private fun channelPost(channel: Long, id: Int, text: String = "消息 $id", build: TLRPC.Message.() -> Unit = {}) = TLRPC.TL_message().apply {
    this.id = id; date = 1_700_000_000 + id * 60; message = text; flags = 256
    peer_id = TLRPC.TL_peerChannel().apply { channel_id = channel }
    from_id = TLRPC.TL_peerUser().apply { user_id = 7 }
    build()
}
private fun TLRPC.Message.shown(media: CachedMedia? = null) = cachedMessage(this, id, date, false, 0).copy(media = media)

// ---- Replies ----

/** The answer of the server says what a message replies to. It stays with that message, also when the history comes in once more. */
internal fun checkReplyOriginals() {
    val key = ChatKey(account(), -9247)
    fun answer() = runBlocking {
        val page = TLRPC.TL_messages_channelMessages().apply {
            count = 300
            for (id in 300 downTo 281) messages.add(channelPost(9247, id) {
                if (id == 290) { flags = flags or 8; reply_to = TLRPC.TL_messageReplyHeader().apply { flags = 16; reply_to_msg_id = 5 } }
            })
        }
        storeHistoryPage(key, page, 0, HistoryPage.Latest)
    }
    fun reply() = runBlocking { loadCachedMessages(key, CacheQuery(limit = null)) }.first { it.id == 290 }
    fun originalComes(original: TLRPC.Message) {
        original.dialog_id = key.dialogId
        val owners = LongSparseArray<SparseArray<ArrayList<MessageObject>>>()
        owners.put(key.dialogId, SparseArray<ArrayList<MessageObject>>().apply { put(original.id, arrayListOf(MessageObject(0, reply().source, false, false))) })
        MediaDataController::class.java.getDeclaredMethod("saveReplyMessages", LongSparseArray::class.java, ArrayList::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(MediaDataController.getInstance(0), owners, arrayListOf(original), false)
    }
    fun expect(label: String, preview: String, missing: Boolean = false) =
        reply().let { check(it.replyPreview == preview && it.replyMissing == missing) { "$label: ${it.replyPreview}, missing: ${it.replyMissing}" } }
    fun clear() = forget("messages_v2 WHERE uid = -9247", "messages_holes WHERE uid = -9247", "media_holes_v2 WHERE uid = -9247")
    clear()
    try {
        answer()
        expect("nobody asked yet", "原消息未加载", missing = true)
        originalComes(channelPost(9247, 5, "很久以前的话"))
        expect("it came", "很久以前的话")
        answer()
        expect("the history came once more", "很久以前的话")
        originalComes(TLRPC.TL_messageEmpty().apply { id = 5; peer_id = TLRPC.TL_peerChannel().apply { channel_id = 9247 } })
        answer()
        expect("it was deleted", "原消息已删除")
        onStorage { put(key.dialogId, channelPost(9247, 5, "在本机的话")) }
        expect("this device has the message itself", "在本机的话")
    } finally { clear() }
}

internal fun ReadOnlyDialogsCheck.checkReplyBar(activity: Activity, store: ChatDraftStore) {
    val asked = Collections.synchronizedList(ArrayList<List<Int>>())
    val opened = Collections.synchronizedList(ArrayList<Pair<Long, Int>>())
    fun reply(id: Int, missing: Boolean) = channelPost(9247, id).shown().copy(
        replyToMsgId = 5, replyToDialogId = -8, replyMissing = missing, replyPreview = if (missing) "原消息未加载" else "示例频道：很久以前的话"
    )
    var rows by mutableStateOf((60 downTo 1).map { if (it == 60 || it == 10) reply(it, missing = true) else channelPost(9247, it).shown() })
    var underCall by mutableStateOf(true)
    val actions = ChatMessageActions(loadReplies = { messages -> asked += messages.map { it.id } })
    show(activity) {
        CompositionLocalProvider(LocalChatInView provides !underCall) {
            CachedChatBody(ChatKey(DialogAccount(0, 101, 89), -9247), Result.success(rows), store, messageActions = actions, onOpenPeer = { dialog, message -> opened += dialog to message }, onRefresh = {})
        }
    }
    await("the chat") { has("消息 60") && has("回复：原消息未加载") }
    SystemClock.sleep(500)
    check(asked.isEmpty()) { "Asked under a full-screen call: $asked" }
    runOnMainSync { underCall = false }
    await("asks for what is missing, also where it is not in view") { asked.toList() == listOf(listOf(60, 10)) }
    runOnMainSync { rows = listOf(channelPost(9247, 61).shown()) + rows }
    await("another message comes in") { has("消息 61") }
    SystemClock.sleep(500)
    check(asked.size == 1) { "Asked once more: $asked" }
    runOnMainSync { rows = rows.map { if (it.id == 60) reply(60, missing = false) else it } }
    await("the answer") { has("回复：示例频道：很久以前的话") }
    tap("回复：示例频道：很久以前的话")
    await("it leads to the chat that it is from") { opened.toList() == listOf(-8L to 5) }
    val bar = generateSequence(nodes().first { it.text?.toString() == "回复：示例频道：很久以前的话" }) { it.parent }.first { it.isLongClickable }
    check(bar.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) { "It swallows a long press" }
    await("held down, it selects the message") { has("已选 1 条消息") }
    tap("退出多选")
    await("selection closed") { !has("退出多选") }
    runOnMainSync { rows = rows.map { if (it.id == 60) reply(60, missing = true) else it } }
    await("lost again, it is asked for again") { asked.toList() == listOf(listOf(60, 10), listOf(60)) }
}

// ---- Coming back to a chat ----
internal fun ReadOnlyDialogsCheck.checkComingBack(activity: Activity, store: ChatDraftStore) {
    val channel = TLRPC.TL_channel().apply { id = 9252; access_hash = 1; title = "示例频道"; broadcast = true; left = true; photo = TLRPC.TL_chatPhotoEmpty() }
    val chat = ChatSelection(account(), -channel.id, channel.title, PeerKind.Channel)
    val key = ChatKey(chat.account, chat.dialogId)
    val nav = ExpressiveNavState()
    fun visit() = onMain { (nav.current as ExpressiveDestination.Chat).visit }
    fun inView() = nodes().filter { it.isVisibleToUser }.mapNotNull { it.text?.toString() }.filter { it.startsWith("消息 ") }
    fun scroll() {
        val list = nodes().filter { it.isScrollable }.maxBy { node -> Rect().also(node::getBoundsInScreen).height() }
        check(list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) { "The list does not move" }
        settle()
        SystemClock.sleep(300)
    }
    /** Looks at another page for [pause] milliseconds. */
    fun awayAndBack(pause: Long) {
        runOnMainSync { nav.push(ExpressiveDestination.Profile(chat)) }
        await("another page") { has("资料页") }
        SystemClock.sleep(pause)
        runOnMainSync { nav.pop() }
    }
    fun clear() = forget("messages_v2 WHERE uid = ${key.dialogId}", "messages_holes WHERE uid = ${key.dialogId}", "chats WHERE uid = ${channel.id}")
    clear()
    try {
        onStorage { for (id in 1..120) put(key.dialogId, channelPost(channel.id, id)) }
        runOnMainSync {
            MessagesController.getInstance(0).putChat(channel, false)
            nav.openChat(chat, initialAnchorId = 60)
        }
        show(activity) {
            when (val place = nav.current) {
                is ExpressiveDestination.Chat -> key(place) {
                    CachedChat(place.selection, store, nav, place.visit, autoOpenSearch = place.autoOpenSearch, onAccountGone = {})
                }
                else -> Text("资料页")
            }
        }
        await("the message that the link leads to") { "消息 60" in inView() && visit().arrived }
        SystemClock.sleep(1_000)
        repeat(2) { scroll() }
        val place = inView()
        check(place.isNotEmpty() && "消息 60" !in place) { "Still at the message: $place" }
        await("its place is kept") { "消息 ${store.read(key).anchor}" in place }
        for (pause in listOf(0L, 2_500L)) { // A short look away counts as none at all.
            awayAndBack(pause)
            await("back where it was left, after $pause ms") { inView() == place }
            SystemClock.sleep(1_500)
            check(inView() == place) { "It went on to ${inView()} from $place" }
        }
        runOnMainSync { nav.openChat(chat, initialAnchorId = 60) }
        await("the same link leads there again") { "消息 60" in inView() }
        fun searching() = nodes().any { it.className == "android.widget.EditText" }
        check(!searching()) { "The search is open" }
        runOnMainSync { nav.popToChatOrOpen(chat, autoOpenSearch = true) }
        await("the search, as asked for") { searching() }
        awayAndBack(0)
        await("the chat") { inView().isNotEmpty() }
        SystemClock.sleep(500)
        check(!searching()) { "The search opens again" }
    } finally {
        show(activity) {}
        settle()
        clear()
    }
}

// ---- Places and contacts ----
internal fun ReadOnlyDialogsCheck.checkSharedCards(activity: Activity, store: ChatDraftStore) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return // ActivityMonitor cannot intercept every intent there.
    fun shared(id: Int, media: TLRPC.MessageMedia) = channelPost(9249, id, "") { this.media = media }.let { it.shown(cachedMedia(it, 0)) }
    fun contact(name: String, phone: String, user: Long) = TLRPC.TL_messageMediaContact().apply { first_name = name; last_name = ""; phone_number = phone; user_id = user; vcard = "" }
    val rows = listOf(
        shared(3, contact("韩梅梅", "202-555-0123", 0)),
        shared(2, contact("李雷", "12025550123", 9_249_001)),
        shared(1, TLRPC.TL_messageMediaVenue().apply { title = "人民公园"; address = "示例路 1 号"; geo = TLRPC.TL_geoPoint().apply { lat = 31.2345; _long = 121.4737 } })
    )
    val left = Collections.synchronizedList(ArrayList<Intent>())
    val opened = Collections.synchronizedList(ArrayList<Pair<Long, Int>>())
    var without = emptySet<String>()
    val monitor = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
            if (intent.scheme in without) throw ActivityNotFoundException()
            left.add(Intent(intent))
            return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        }
    }
    fun leaving(tapped: String): Intent {
        left.clear()
        tap(tapped)
        await("$tapped leads out of the app") { left.size == 1 }
        return left.single()
    }
    fun card(name: String, action: String) {
        tap(name)
        await("the card of $name") { has(action) }
    }
    addMonitor(monitor)
    try {
        show(activity) {
            CachedChatBody(ChatKey(DialogAccount(0, 101, 91), -9249), Result.success(rows), store, messageActions = ChatMessageActions(), onOpenPeer = { dialog, message -> opened += dialog to message }, onRefresh = {})
        }
        await("the cards") { has("人民公园") && has("打开地图") && has("李雷") && has("韩梅梅") }
        for (way in listOf("打开地图", "人民公园")) {
            val map = leaving(way)
            check(map.action == Intent.ACTION_VIEW && map.dataString == "geo:31.234500,121.473700?q=31.234500,121.473700(${Uri.encode("人民公园")})") { "$way: $map" }
        }
        without = setOf("geo")
        check(leaving("打开地图").dataString.orEmpty().startsWith("https://www.openstreetmap.org/?mlat=31.234500&mlon=121.473700")) { "Without a map: ${left.single()}" }
        without = setOf("geo", "https")
        tap("打开地图")
        await("nothing can show it") { has("没有可以显示地图的应用") && has("知道了") }
        tap("知道了")
        await("venue visible after dismissing the error") { !has("没有可以显示地图的应用") && has("人民公园") }
        without = emptySet()
        val held = generateSequence(nodes().first { it.text?.toString() == "人民公园" }) { it.parent }.first { it.isLongClickable }
        check(held.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) { "The card swallows a long press" }
        await("held down, it selects the message") { has("已选 1 条消息") }
        tap("李雷")
        await("while selecting, a tap selects") { has("已选 2 条消息") }
        tap("退出多选")
        await("selection closed") { !has("退出多选") }

        card("李雷", "查看资料")
        check(has("+12025550123")) { "The number cannot be called like this" }
        tap("查看资料")
        await("the profile") { opened.toList() == listOf(9_249_001L to 0) && !has("拨打电话") }
        card("李雷", "拨打电话")
        check(leaving("拨打电话").let { it.action == Intent.ACTION_DIAL && it.dataString == "tel:+12025550123" }) { "To the dialer: ${left.single()}" }
        await("the card is closed") { !has("拨打电话") }
        card("李雷", "存到手机通讯录")
        val entry = leaving("存到手机通讯录")
        check(entry.action == Intent.ACTION_INSERT && entry.getStringExtra(ContactsContract.Intents.Insert.NAME) == "李雷" && entry.getStringExtra(ContactsContract.Intents.Insert.PHONE) == "+12025550123") {
            "To the address book: $entry ${entry.extras?.keySet()}"
        }
        card("韩梅梅", "拨打电话")
        check(!has("查看资料")) { "Nobody knows of an account" }
        check(leaving("拨打电话").dataString == "tel:2025550123") { "To the dialer: ${left.single()}" }
        check(opened.size == 1) { "Opened $opened" }
    } finally { removeMonitor(monitor) }
}

// ---- Emoji ----
internal fun ReadOnlyDialogsCheck.checkRecentEmoji(activity: Activity) {
    val before = onMain { Emoji.loadRecentEmoji(); HashMap(Emoji.emojiUseHistory) }
    fun known(counts: Map<String, Int>) = runOnMainSync {
        Emoji.emojiUseHistory.clear()
        Emoji.emojiUseHistory.putAll(counts)
        Emoji.sortEmoji()
        Emoji.saveRecentEmoji()
    }
    try {
        known(mapOf("😂" to 40, "👍" to 12)) // As the app counted until now.
        val typed = Collections.synchronizedList(ArrayList<String>())
        var open by mutableStateOf(true)
        val provider = StickerPanelProvider(recentEmojis = RecentEmoji::list, emojiPicked = RecentEmoji::picked)
        show(activity) { if (open) ChatEmojiStickerPanel(provider, onInsertEmoji = { typed += it }, onStickerSent = {}, onClose = {}) }
        fun inPanel() = nodes().mapNotNull { it.text?.toString() }.filter { it in setOf("😂", "👍", "🥳") }
        await("those from before") { inPanel() == listOf("😂", "👍") }
        tap("常用")
        await("a page of emoji") { has("🥳") }
        tap("🥳")
        tap("最近")
        await("the new one is the first") { inPanel() == listOf("🥳", "😂", "👍") }
        tap("👍")
        check(typed.toList() == listOf("🥳", "👍")) { "Typed $typed" }
        check(inPanel() == listOf("🥳", "😂", "👍")) { "They move under the finger: ${inPanel()}" }
        runOnMainSync { open = false }
        await("the panel is closed") { inPanel().isEmpty() }
        runOnMainSync { // Like a new start of the app.
            Emoji.emojiUseHistory.clear()
            Emoji.recentEmoji.clear()
            Emoji::class.java.getDeclaredField("recentEmojiLoaded").apply { isAccessible = true }.setBoolean(null, false)
            open = true
        }
        await("kept over a restart, the last one first") { inPanel() == listOf("👍", "🥳", "😂") }
        val hearts = onMain { RecentEmoji.picked("❤"); RecentEmoji.picked("❤\uFE0F"); RecentEmoji.list() }
        check(hearts == listOf("❤\uFE0F", "👍", "🥳", "😂")) { "A heart is a heart: $hearts" }
        val faces = (0x1F600..0x1F63B).map { String(Character.toChars(it)) }
        val many = onMain { faces.forEach(RecentEmoji::picked); RecentEmoji.list() }
        check(many == faces.reversed().take(48)) { "The last ones: $many" }
    } finally { known(before) }
}

// ---- Joining by a link ----

/** The notes of the core to ask the server for the row that [dialogId] has in the list. Without an account they would stay for good. */
private fun rowRequests(dialogId: Long): List<Long> = onStorage {
    val cursor = queryFinalized("SELECT id, data FROM pending_tasks")
    try {
        buildList {
            while (cursor.next()) {
                val data = cursor.byteBufferValue(1) ?: continue
                try {
                    if (data.readInt32(false) == 15 && DialogObject.getPeerDialogId(TLRPC.InputPeer.TLdeserialize(data, data.readInt32(false), false)) == dialogId) add(cursor.longValue(0))
                } finally { data.reuse() }
            }
        }
    } finally { cursor.dispose() }
}

internal fun ReadOnlyDialogsCheck.checkJoinedChat() {
    val controller = MessagesController.getInstance(0)
    // Nothing newer than this is left out of the list. For an account it comes with the first chats.
    val loadedTill = MessagesController::class.java.getDeclaredField("dialogsLoadedTillDate").apply { isAccessible = true }
    val tillNow = loadedTill.getInt(controller)
    val storage = MessagesStorage.getInstance(0)
    val member = TLRPC.TL_user().apply { id = 9_248_001; flags = 2; first_name = "示例成员" }
    val group = TLRPC.TL_chat().apply { id = 9248; title = "示例小组"; photo = TLRPC.TL_chatPhotoEmpty(); participants_count = 2; left = true }
    val pts = storage.lastPtsValue
    val now = (System.currentTimeMillis() / 1000).toInt()
    val answer = TLRPC.TL_updates().apply {
        date = now
        users.add(member)
        chats.add(group)
        updates.add(TL_update.TL_updateNewMessage().apply {
            this.pts = pts + 1
            pts_count = 1
            message = TLRPC.TL_messageService().apply {
                id = 9_248_100; date = now; out = true; flags = 256 or 2
                from_id = TLRPC.TL_peerUser().apply { user_id = member.id }
                peer_id = TLRPC.TL_peerChat().apply { chat_id = group.id }
                action = TLRPC.TL_messageActionChatJoinedByLink().apply { inviter_id = member.id }
            }
        })
    }
    fun row() = onMain { controller.getDialogs(0).firstOrNull { it.id == -group.id } }
    fun clearRequests() {
        rowRequests(-group.id).forEach { forget("pending_tasks WHERE id = $it") }
        // One that a run left behind is under way since the start, and is not made twice.
        val underWay = MessagesController::class.java.getDeclaredField("gettingUnknownDialogs").apply { isAccessible = true }.get(controller) as LongSparseArray<*>
        Utilities.stageQueue.postRunnable { underWay.remove(-group.id) }
    }
    clearRequests()
    check(row() == null) { "The group is in the list already" }
    try {
        loadedTill.setInt(controller, now - 60)
        val joined = onMain { takeJoinedChat(0, answer) }
        check(joined != null && joined.id == group.id && !ChatObject.isNotInChat(joined)) { "Joined $joined" }
        await("the group is in the list") { row()?.top_message == 9_248_100 }
        await("the server is asked for its unread count and settings") { rowRequests(-group.id).isNotEmpty() }
        check(onMain { takeJoinedChat(0, null) } == null && onMain { takeJoinedChat(0, TLRPC.TL_updates()) } == null)
    } finally {
        clearRequests()
        runOnMainSync {
            loadedTill.setInt(controller, tillNow)
            controller.dialogs_dict.get(-group.id)?.let { row ->
                MessagesController::class.java.getDeclaredMethod("removeDialog", TLRPC.Dialog::class.java).apply { isAccessible = true }.invoke(controller, row)
                controller.sortDialogs(null)
            }
        }
        forget("messages_v2 WHERE uid = -9248", "messages_topics WHERE uid = -9248", "dialogs WHERE did = -9248", "chats WHERE uid = 9248", "users WHERE uid = 9248001")
        storage.lastPtsValue = pts
        storage.saveDiffParams(storage.lastSeqValue, pts, storage.lastDateValue, storage.lastQtsValue)
        onStorage {}
    }
}

// ---- Clearing the cache ----

/** Clears the pictures, and then everything else that is not a document. Keep this the last one that needs files. */
internal fun ReadOnlyDialogsCheck.checkClearedCache() {
    val paths = FileLoader.getInstance(0).fileDatabase
    fun file(directory: Int, name: String) = File(checkNotNull(FileLoader.checkDirectory(directory)), name).apply { writeBytes(ByteArray(16)) }
    val picture = file(FileLoader.MEDIA_DIR_IMAGE, "expressive-cleared.jpg")
    val document = file(FileLoader.MEDIA_DIR_DOCUMENT, "expressive-kept.pdf")
    val loading = file(FileLoader.MEDIA_DIR_CACHE, "expressive-cleared.temp")
    val numbers = mapOf(picture to 9_251_001L, document to 9_251_002L)
    fun known(file: File) = paths.getPath(numbers.getValue(file), 2, FileLoader.MEDIA_DIR_DOCUMENT, true)
    var told = 0
    val observer = NotificationCenter.NotificationCenterDelegate { _, _, _ -> told++ }
    val currentUser = UserConfig::class.java.getDeclaredField("currentUser").apply { isAccessible = true }
    /** Only accounts that are signed in have anything to clear, so one stands in for the length of this call. */
    fun clear(bucket: CacheBucket) = runBlocking {
        withContext(Dispatchers.Main) {
            currentUser.set(UserConfig.getInstance(0), TLRPC.TL_user().apply { id = 101; first_name = "fixture" })
            try { clearCache(setOf(bucket)) } finally { currentUser.set(UserConfig.getInstance(0), null) }
        }
    }
    try {
        numbers.forEach { (file, number) -> paths.putPath(number, 2, FileLoader.MEDIA_DIR_DOCUMENT, 0, file.path) }
        check(known(picture) == picture.path && known(document) == document.path)
        runOnMainSync { NotificationCenter.getInstance(0).addObserver(observer, NotificationCenter.dialogsNeedReload) }
        clear(CacheBucket.Photos)
        check(!picture.exists() && document.exists() && loading.exists()) { "It clears something else" }
        check(known(picture) == null) { "The picture is still taken for loaded" }
        check(known(document) == document.path) { "The document would be loaded once more" }
        check(onMain { told } == 1) { "Nobody hears of it" }
        val start = SystemClock.uptimeMillis()
        clear(CacheBucket.Other)
        check(!loading.exists() && document.exists()) { "What was coming in is still there" }
        check(SystemClock.uptimeMillis() - start < 2_500) { "The downloads did not stop" }
    } finally {
        runOnMainSync { NotificationCenter.getInstance(0).removeObserver(observer, NotificationCenter.dialogsNeedReload) }
        numbers.forEach { (file, number) -> paths.putPath(number, 2, FileLoader.MEDIA_DIR_DOCUMENT, 0, null); file.delete() }
        loading.delete()
    }
}
