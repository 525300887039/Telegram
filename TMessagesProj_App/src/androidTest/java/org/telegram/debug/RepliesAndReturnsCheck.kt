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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.ChatObject
import org.telegram.messenger.DialogObject
import org.telegram.messenger.Emoji
import org.telegram.messenger.MediaDataController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.MessagesStorage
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
internal fun <T> onStorage(work: SQLiteDatabase.() -> T): T {
    val storage = MessagesStorage.getInstance(0)
    var result: Result<T>? = null
    val done = CountDownLatch(1)
    storage.storageQueue.postRunnable { result = runCatching { storage.database.work() }; done.countDown() }
    check(done.await(10, TimeUnit.SECONDS)) { "The database is busy" }
    return checkNotNull(result).getOrThrow()
}
internal fun forget(vararg rows: String) = onStorage { rows.forEach { executeFast("DELETE FROM $it").stepThis().dispose() } }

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
        replyToMsgId = 5, replyToDialogId = -8, replyMissing = missing,
        replySender = if (missing) "" else "示例频道", replyPreview = if (missing) "原消息未加载" else "很久以前的话"
    )
    var rows by mutableStateOf((60 downTo 1).map { if (it == 60 || it == 10) reply(it, missing = true) else channelPost(9247, it).shown() })
    var underCall by mutableStateOf(true)
    val actions = ChatMessageActions(loadReplies = { messages -> asked += messages.map { it.id } })
    show(activity) {
        CompositionLocalProvider(LocalChatInView provides !underCall) {
            CachedChatBody(ChatKey(DialogAccount(0, 101, 89), -9247), Result.success(rows), store, messageActions = actions, onOpenPeer = { dialog, message -> opened += dialog to message }, onRefresh = {})
        }
    }
    await("the chat") { has("消息 60") && has("原消息未加载") }
    SystemClock.sleep(500)
    check(asked.isEmpty()) { "Asked under a full-screen call: $asked" }
    runOnMainSync { underCall = false }
    await("asks for what is missing, also where it is not in view") { asked.toList() == listOf(listOf(60, 10)) }
    runOnMainSync { rows = listOf(channelPost(9247, 61).shown()) + rows }
    await("another message comes in") { has("消息 61") }
    SystemClock.sleep(500)
    check(asked.size == 1) { "Asked once more: $asked" }
    runOnMainSync { rows = rows.map { if (it.id == 60) reply(60, missing = false) else it } }
    await("the answer") { has("示例频道") && has("很久以前的话") }
    tap("很久以前的话")
    await("it leads to the chat that it is from") { opened.toList() == listOf(-8L to 5) }
    val bar = generateSequence(nodes().first { it.text?.toString() == "很久以前的话" }) { it.parent }.first { it.isLongClickable }
    check(bar.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) { "It swallows a long press" }
    await("held down, it selects the message") { has("已选 1 条消息") }
    tapDescription("退出多选")
    await("selection closed") { !hasDescription("退出多选") }
    runOnMainSync { rows = rows.map { if (it.id == 60) reply(60, missing = true) else it } }
    await("lost again, it is asked for again") { asked.toList() == listOf(listOf(60, 10), listOf(60)) }
}

/** Real native SQL on a scratch database, then the home list with an intentionally late first request. */
internal fun ReadOnlyDialogsCheck.checkOfflineDialogNames(activity: Activity) {
    val evidence = onStorage {
        val file = File.createTempFile("home-dialogs", ".db", activity.cacheDir)
        val db = SQLiteDatabase(file.absolutePath)
        fun sql(statement: String) = db.executeFast(statement).stepThis().dispose()
        val secret = DialogObject.makeEncryptedDialogId(71L)
        try {
            MessagesStorage.createTables(db)
            sql("INSERT INTO users(uid, name) VALUES(11, '李雷;;;lilei')")
            sql("INSERT INTO users(uid, name) VALUES(12, '雷婷;;;')")
            sql("INSERT INTO contacts VALUES(12, 1)")
            sql("INSERT INTO chats(uid, name) VALUES(21, '雷达小组 100%_a\\b')")
            sql("INSERT INTO enc_chats(uid, user) VALUES(71, 11)")
            sql("INSERT INTO dialogs(did, date) VALUES(11, 90)")
            sql("INSERT INTO dialogs(did, date) VALUES($secret, 90)")
            sql("INSERT INTO dialogs(did, date, folder_id, flags, unread_count_i, unread_reactions) VALUES(-21, 80, 1, 1, 2, 3)")
            fun ids(q: String) = storedHomeDialogsByName(db, q).map { it.id }
            check(ids("雷") == listOf(secret, 11L, -21L))
            check(ids("@LiLei") == listOf(secret, 11L))
            check(ids("@").isEmpty() && ids("  ").isEmpty() && ids("'").isEmpty())
            listOf("%", "_", "\\").forEach { check(ids(it) == listOf(-21L)) }
            val first = storedHomeDialogsByName(db, "雷", limit = 1).single()
            val rest = storedHomeDialogsByName(db, "雷", OfflineDialogCursor(first.last_message_date, first.id))
            check(rest.map { it.id } == listOf(11L, -21L))
            check(rest.last().run { folder_id == 1 && unread_mark && unread_mentions_count == 2 && unread_reactions_count == 3 })

            // Mirror MessagesStorage.putChatsInternal: the name column holds only the title.
            fun channel(uid: Long, primary: String?, vararg aliases: Pair<String, Boolean>) {
                val chat = TLRPC.TL_channel().apply {
                    id = uid; title = if (uid == 923023L) "beta_team 读书会" else "读书会"
                    megagroup = true; forum = true; photo = TLRPC.TL_chatPhotoEmpty()
                    if (primary != null) { flags = 64; username = primary }
                    flags2 = 1
                    for ((name, enabled) in aliases) usernames.add(TLRPC.TL_username().apply {
                        username = name; active = enabled; editable = !enabled
                    })
                }
                val data = org.telegram.tgnet.NativeByteBuffer(chat.objectSize)
                val stmt = db.executeFast("INSERT INTO chats(uid, name, data) VALUES(?, ?, ?)")
                try {
                    chat.serializeToStream(data)
                    stmt.bindLong(1, uid); stmt.bindString(2, chat.title); stmt.bindByteBuffer(3, data); stmt.step()
                } finally { stmt.dispose(); data.reuse() }
            }
            channel(923022, "Alpha_Team", "Beta_Team" to true, "Gamma_Team" to true, "Dormant_Team" to false)
            channel(923023, "AlphaXTeam", "bETA_Team_Old" to true)
            channel(923024, "Beta_Team_No_Dialog")
            channel(923025, null, "Vector_Only" to true)
            sql("INSERT INTO dialogs(did, date) VALUES(-923022, 75), (-923023, 75), (-923025, 76)")
            val names = OfflineChatNames()
            fun lookup(q: String, before: OfflineDialogCursor? = null, limit: Int = 10) =
                storedHomeDialogsByName(db, q, before, limit, names).map { it.id }
            check(lookup("@vector_only") == listOf(-923025L))
            check(lookup("@alpha_team") == listOf(-923022L))
            check(lookup("@DORMANT_team").isEmpty())
            check(lookup("gamma_tea") == listOf(-923022L))
            check(lookup("@BeTa_") == listOf(-923022L, -923023L))
            check(lookup("@beta_team", limit = 1) == listOf(-923022L))
            check(lookup("@beta_team", OfflineDialogCursor(75, -923022), 1) == listOf(-923023L))
            check(lookup("@beta_team_old") == listOf(-923023L))
            check(lookup("@beta_team", OfflineDialogCursor(75, -923023)).isEmpty())

            sql("""INSERT INTO topics(did, topic_id, unread_count, unread_mentions, unread_reactions) VALUES
                (-923022, 0, 90, 90, 90), (-923022, 1, 0, 0, 3), (-923023, 1, 2, 0, 0),
                (-923023, 17, 1, 2, 0), (-923024, 2, 42, 0, 0)""")
            storedForumEvidence(db, lookup("读")).also { stored ->
                check(stored.keys == setOf(-923022L, -923023L))
                check(stored[-923022L] == DialogBadges(reactions = 3))
                check(stored[-923023L] == DialogBadges(3, 2, 0))
            }
        } finally { db.close(); file.delete() }
    }

    val checks = onMain {
        val instance = org.telegram.messenger.AccountInstance.getInstance(0)
        val controller = instance.messagesController
        val filter = MessagesController.DialogFilter().apply {
            flags = MessagesController.DIALOG_FILTER_FLAG_GROUPS or MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_READ
        }
        evidence.map { (did, stored) ->
            val forum = TLRPC.TL_channel().apply { id = -did; megagroup = true; forum = true }
            val dialog = TLRPC.TL_dialog().apply { id = did }
            val previous = controller.getChats().put(forum.id, forum)
            try {
                val badges = DialogListBadges(instance, evidence)
                runCatching {
                    check(!controller.isDialogUnreadForList(dialog))
                    // SQL yields message totals. Without a complete topic list only presence is known.
                    val actual = badges.badges(dialog, forum)
                    check(actual == stored.copy(unit = DialogBadgeUnit.UnknownTopics)) { "Forum $did totals $stored, badge $actual" }
                    check(badges.includes(filter, dialog) && badges.count(listOf(dialog), filter) == 1)
                    filter.neverShow.add(did)
                    check(!badges.includes(filter, dialog))
                }
            } finally {
                if (previous == null) controller.getChats().remove(forum.id) else controller.getChats().put(forum.id, previous)
            }
        }
    }

    checks.forEach { it.getOrThrow() }

    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val late = DialogRow(30, "雷达旧结果", 0, false)
    val current = DialogRow(31, "猫友", 0, false)
    val old = DialogRow(-32, "老猫群", 0, true, kind = PeerKind.Group)
    val opening = CompletableDeferred<Unit>()
    val finishOpen = CompletableDeferred<Unit>()
    var detail by mutableStateOf<Long?>(null)
    val search = OfflineDialogSearch(account(), { true }, recheck = { _, row ->
        if (opening.complete(Unit)) withContext(NonCancellable) { finishOpen.await() }
        row
    }) { request, cursor ->
        when {
            request.text == "雷" -> {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                OfflineDialogPage(listOf(late))
            }
            cursor == null -> OfflineDialogPage(listOf(current), OfflineDialogCursor(10, current.id))
            else -> OfflineDialogPage(listOf(old))
        }
    }
    var opened: DialogRow? = null
    var cloudRequests = 0
    val provider = GlobalSearchProvider(isOnline = { cloudRequests++; false })
    val view = DialogListView(query = "雷")
    try {
        show(activity) {
            ReadOnlyDialogRows(listOf(current), view = view, activeDialogId = detail, offlineSearch = search, globalSearch = provider,
                actions = DialogListActions(), onOpen = { opened = it })
        }
        await("local search began") { entered.isCompleted }
        runOnMainSync { view.query = "猫" }
        await("the second page has a chat outside the list") { has(old.name) }
        runOnMainSync { release.complete(Unit) }
        settle()
        check(!has(late.name) && has(old.name))
        filterUnread()
        await("only the marked chat") { has(old.name) && !has(current.name) }
        tap(old.name)
        await("the stored dialog is being checked again") { opening.isCompleted }
        runOnMainSync { detail = current.id }
        settle()
        runOnMainSync { finishOpen.complete(Unit) }
        settle()
        check(onMain { opened == null })
        tap(old.name)
        await("only the new click opens the old chat") { onMain { opened == old } }
        check(onMain { cloudRequests == 0 && view.selectedIds.isEmpty() })
        runOnMainSync { view.stepBack() }
        await("back clears the stored result") { !has(old.name) }
    } finally {
        release.complete(Unit)
        finishOpen.complete(Unit)
        show(activity) {}
    }
}

// ---- Coming back to a chat ----
internal fun ReadOnlyDialogsCheck.checkComingBack(activity: Activity, store: ChatDraftStore) {
    checkOfflineDialogNames(activity)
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
        await("the list at rest") { inView().let { SystemClock.sleep(300); it == inView() } }
        val place = inView()
        check(place.isNotEmpty() && "消息 60" !in place) { "Still at the message: $place" }
        // Kept is the lowest row in view, however little of it: its text can already be below the edge.
        val lowest = place.maxOf { it.removePrefix("消息 ").toInt() }
        fun kept() = store.read(key).anchor
        runCatching { await("its place is kept") { kept() in lowest..lowest + 1 } }
            .onFailure { error("${it.message}: ${kept()}, with $place in view") }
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

        // A link to a message that is not here, and that nobody can ask the server for.
        runOnMainSync { nav.openChat(chat, initialAnchorId = 9_000) }
        await("a way into the chat without it") { has("直接看聊天") && inView().isEmpty() }
        keepShot("chat-waiting")
        tap("直接看聊天")
        await("the chat") { inView().isNotEmpty() && !has("直接看聊天") }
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
        await("the cards") { has("人民公园") && has("李雷") && has("韩梅梅") }
        val map = leaving("人民公园")
        check(map.action == Intent.ACTION_VIEW && map.dataString == "geo:31.234500,121.473700?q=31.234500,121.473700(${Uri.encode("人民公园")})") { "$map" }
        without = setOf("geo")
        check(leaving("人民公园").dataString.orEmpty().startsWith("https://www.openstreetmap.org/?mlat=31.234500&mlon=121.473700")) { "Without a map: ${left.single()}" }
        without = setOf("geo", "https")
        tap("人民公园")
        await("nothing can show it") { has("没有可以显示地图的应用") && has("知道了") }
        tap("知道了")
        await("venue visible after dismissing the error") { !has("没有可以显示地图的应用") && has("人民公园") }
        without = emptySet()
        val held = generateSequence(nodes().first { it.text?.toString() == "人民公园" }) { it.parent }.first { it.isLongClickable }
        check(held.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) { "The card swallows a long press" }
        await("held down, it selects the message") { has("已选 1 条消息") }
        tap("李雷")
        await("while selecting, a tap selects") { has("已选 2 条消息") }
        tapDescription("退出多选")
        await("selection closed") { !hasDescription("退出多选") }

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
        show(activity) { if (open) ChatEmojiStickerPanel(provider, onInsertEmoji = { typed += it }, onDelete = {}, onSent = {}) }
        /** What stands under the first heading, as far as it is on the screen. */
        fun inPanel() = nodes().mapNotNull { it.text?.toString() }.dropWhile { it != "最近" }.drop(1).takeWhile { it != "表情与人物" }
        await("those from before") { inPanel() == listOf("😂", "👍") }
        await("every kind of emoji") { hasDescription("食物与饮料") }
        tapDescription("食物与饮料")
        await("another kind of emoji") { has("🍋") && inPanel().isEmpty() }
        tap("🍋")
        if (!hasDescription("最近")) { // The kinds are wider than a phone.
            check(nodes().first { it.isScrollable }.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
            settle()
        }
        tapDescription("最近")
        await("the new one is the first") { inPanel() == listOf("🍋", "😂", "👍") }
        tap("👍")
        check(typed.toList() == listOf("🍋", "👍")) { "Typed $typed" }
        check(inPanel() == listOf("🍋", "😂", "👍")) { "They move under the finger: ${inPanel()}" }
        runOnMainSync { open = false }
        await("the panel is closed") { inPanel().isEmpty() }
        runOnMainSync { // Like a new start of the app.
            Emoji.emojiUseHistory.clear()
            Emoji.recentEmoji.clear()
            Emoji::class.java.getDeclaredField("recentEmojiLoaded").apply { isAccessible = true }.setBoolean(null, false)
            open = true
        }
        await("kept over a restart, the last one first") { inPanel() == listOf("👍", "🍋", "😂") }
        val hearts = onMain { RecentEmoji.picked("❤"); RecentEmoji.picked("❤\uFE0F"); RecentEmoji.list() }
        check(hearts == listOf("❤\uFE0F", "👍", "🍋", "😂")) { "A heart is a heart: $hearts" }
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

/** Isolate both the media tree and the native path tables, even on an account-free device. */
internal fun ReadOnlyDialogsCheck.checkClearedCache() {
    val root = File(targetContext.cacheDir, "cache-check-${System.nanoTime()}")
    check(root.mkdir())
    val db = SQLiteDatabase(":memory:")
    try {
        val sandbox = File(root, "sandbox").apply { check(mkdir()) }
        val albums = File(root, "public").apply { check(mkdir()) }
        val images = File(sandbox, "images").apply { check(mkdir()) }
        val other = File(sandbox, "other").apply { check(mkdir()) }
        fun sample(dir: File, name: String) = File(dir, name).apply { check(createNewFile()); writeText("sample") }
        val picture = sample(images, "picture.jpg")
        val outside = sample(albums, picture.name)
        val document = sample(other, "kept.pdf")
        val queued = sample(images, "queued.jpg")
        val active = sample(images, "active.jpg")
        val partial = sample(other, "123_456.temp")
        val tables = listOf("paths", "paths_by_dialog_id")
        for (table in tables) {
            db.executeFast("CREATE TABLE $table(path TEXT)").stepThis().dispose()
            for (file in listOf(picture, outside, document, queued, active, partial)) {
                val statement = db.executeFast("INSERT INTO $table VALUES(?)")
                try { statement.bindString(1, file.path); statement.step() } finally { statement.dispose() }
            }
        }
        val cache = MediaCacheFiles(mapOf(CacheBucket.Photos to listOf(images, albums), CacheBucket.Other to listOf(other)),
            setOf(sandbox.canonicalFile), emptySet()) // No explicit public paths on older Android.
        val protectedPaths = setOf(queued.canonicalPath)
        fun clear(bucket: CacheBucket) {
            val files = cache.candidates(setOf(bucket), protectedPaths) { false }
            check(cache.delete(files) { it.name == active.name } == 0)
            org.telegram.messenger.FilePathDatabase.forgetMissingPaths(db)
            for (table in tables) {
                val cursor = db.queryFinalized("SELECT path FROM $table")
                val known = mutableSetOf<String>()
                try { while (cursor.next()) known.add(cursor.stringValue(0)) } finally { cursor.dispose() }
                val kept = listOf(outside, queued, active, partial) + if (bucket == CacheBucket.Photos) listOf(document) else emptyList()
                check(known == kept.map { it.path }.toSet())
                check(kept.all { it.readText() == "sample" })
            }
        }
        check(cache.sizes()[CacheBucket.Photos] == 18L)
        clear(CacheBucket.Photos)
        check(!picture.exists() && document.exists())
        clear(CacheBucket.Other)
        check(!document.exists())
    } finally {
        db.close()
        check(root.deleteRecursively())
    }
}
