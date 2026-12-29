package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Handler
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLoader
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.SendMessagesHelper
import org.telegram.messenger.UserConfig
import org.telegram.messenger.Utilities
import org.telegram.tgnet.TLRPC
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

// Pictures that are sent, what stands around a message, and the headphones. Like the repairs of the audit, this is for a
// signed-out device: nothing is asked of an account, and what would be sent ends up in a list.

private typealias Outgoing = SendMessagesHelper.SendMessageParams

private val Outgoing.longestSide: Int get() = photo?.sizes.orEmpty().maxOfOrNull { maxOf(it.w, it.h) } ?: 0

// ---- Sending ----

/** Stands in for the only part that talks to Telegram, and keeps what it is handed. */
private class KeptSender : SendMessagesHelper(0) {
    val sent: MutableList<SendMessageParams> = Collections.synchronizedList(ArrayList())
    override fun sendMessage(params: SendMessageParams) { sent += params }
}

/** The app sends with [sender] for the length of [work]. */
private fun ReadOnlyDialogsCheck.sendingWith(sender: KeptSender, work: () -> Unit) {
    @Suppress("UNCHECKED_CAST")
    val senders = SendMessagesHelper::class.java.getDeclaredField("Instance").apply { isAccessible = true }.get(null) as Array<SendMessagesHelper?>
    val own = SendMessagesHelper.getInstance(0)
    senders[0] = sender
    try { work() } finally {
        senders[0] = own
        runOnMainSync { stopListening(sender, 0) }
        sender.sent.forEach { message -> message.photo?.sizes?.forEach { FileLoader.getInstance(0).getPathToAttach(it, true).delete() } }
    }
}

/**
 * What the composer hands over for a topic, up to where the message would be stored and sent. Of the topics of a group, the server finds the
 * right one by the message that is answered. Those of a bot have to be named, or the message ends up outside of them.
 */
internal fun ReadOnlyDialogsCheck.checkBotTopics() {
    val controller = MessagesController.getInstance(0)
    val account = DialogAccount(0, 0, UserConfig.getInstance(0).loginTime)
    val bot = TLRPC.TL_user().apply { id = 9_400_011; access_hash = 1; first_name = "示例机器人"; this.bot = true; bot_forum_view = true }
    val plainBot = TLRPC.TL_user().apply { id = 9_400_013; access_hash = 1; first_name = "普通机器人"; this.bot = true; bot_forum_view = false }
    val person = TLRPC.TL_user().apply { id = 9_400_014; access_hash = 1; first_name = "非论坛用户" }
    val group = TLRPC.TL_channel().apply {
        id = 9_400_012; access_hash = 1; title = "示例话题群"; megagroup = true; forum = true; photo = TLRPC.TL_chatPhotoEmpty()
        default_banned_rights = TLRPC.TL_chatBannedRights()
    }
    runOnMainSync {
        controller.putUser(bot, false); controller.putUser(plainBot, false); controller.putUser(person, false)
        controller.putChat(group, false)
    }
    /** The message that is answered, and the topic, in what would be asked of the server. */
    fun asked(dialogId: Long, topic: Int, answered: Int = 0): Pair<Int, Int> {
        fun message(number: Int) = TLRPC.TL_message().apply { id = number; dialog_id = dialogId; peer_id = controller.getPeer(dialogId); message = "消息 $number" }
        val params = textSendParams(ChatKey(account, dialogId, topic.toLong()), LocalChatDraft("你好", answered), message(answered).takeIf { answered != 0 }, message(topic).takeIf { topic != 0 }, "token")
        var built: TLRPC.Message? = null
        params.beforeEnqueue = Utilities.CallbackReturn { rows -> built = rows.single(); false } // As far as it goes: nothing is kept or sent.
        val sender = SendMessagesHelper.getInstance(0)
        var sent = true
        runOnMainSync { sent = sender.sendPreparedMessages(listOf(params)) }
        check(!sent)
        val header = checkNotNull(built).reply_to
        if (header !is TLRPC.TL_messageReplyHeader) {
            check(header == null) { "Unexpected reply header: $header" }
            return 0 to 0
        }
        val reply = sender.createReplyInput(header) as TLRPC.TL_inputReplyToMessage
        check((reply.flags and 1 != 0) == (reply.top_msg_id != 0)) { "The topic would not be written" }
        return reply.reply_to_msg_id to reply.top_msg_id
    }
    check(asked(bot.id, 70) == 70 to 70) { "In a topic of a bot: ${asked(bot.id, 70)}" }
    check(asked(bot.id, 70, answered = 71) == 71 to 70) { "An answer there: ${asked(bot.id, 70, answered = 71)}" }
    check(asked(bot.id, 1, answered = 0) == 0 to 0) { "Sending straight to the general topic of a bot: ${asked(bot.id, 1)}" }
    check(asked(bot.id, 1, answered = 71) == 71 to 0) { "In the general topic of a bot: ${asked(bot.id, 1, answered = 71)}" }
    check(asked(plainBot.id, 70) == 70 to 0 && asked(plainBot.id, 0, answered = 71) == 71 to 0) { "For a plain bot without forum view" }
    check(asked(person.id, 0, answered = 71) == 71 to 0 && asked(person.id, 0) == 0 to 0) { "For a non-forum user" }
    check(asked(-group.id, 70) == 70 to 0 && asked(-group.id, 70, answered = 71) == 71 to 70) { "In a group: ${asked(-group.id, 70)}" }
    check(asked(-group.id, 0, answered = 71) == 71 to 0) { "An answer outside a group topic: ${asked(-group.id, 0, answered = 71)}" }
}

/** Goes through all that the composer and the share sheet do, up to the door. */
internal fun ReadOnlyDialogsCheck.checkPicturesGoOut() {
    val app = ApplicationLoader.applicationContext
    val controller = MessagesController.getInstance(0)
    val account = DialogAccount(0, 0, UserConfig.getInstance(0).loginTime)
    val friend = TLRPC.TL_user().apply { id = 9_400_001; access_hash = 1; first_name = "示例" }
    fun group(number: Long, build: TLRPC.Chat.() -> Unit) = TLRPC.TL_channel().apply {
        id = number; access_hash = 1; title = "示例群"; megagroup = true; photo = TLRPC.TL_chatPhotoEmpty()
        default_banned_rights = TLRPC.TL_chatBannedRights()
        build()
    }
    val slow = group(9_400_002) { slowmode_enabled = true }
    val strict = group(9_400_003) { default_banned_rights.send_docs = true }
    val here = ChatKey(account, friend.id)
    val inSlow = ChatKey(account, -slow.id)
    val inStrict = ChatKey(account, -strict.id)
    val metadata = PermissionMetadata().apply { userFull = TLRPC.TL_userFull().apply { id = friend.id } }
    runOnMainSync {
        controller.putUser(friend, false)
        for (chat in listOf(slow, strict)) { controller.putChat(chat, false); controller.putChatFull(TLRPC.TL_channelFull().apply { id = chat.id }) }
    }
    val sender = KeptSender()
    val staging = File(shareStagingRoot(app), "check").apply { mkdirs() }
    fun sentSince(before: Int, count: Int): List<Outgoing> {
        await("$count messages go out") { sender.sent.size >= before + count }
        SystemClock.sleep(200)
        return sender.sent.drop(before).also { check(it.size == count) { "${it.size} messages went out, and not $count" } }
    }
    fun photo(key: ChatKey, name: String, width: Int, height: Int): DraftAttachment {
        val file = picture(File(attachmentDirectory(app, key).apply { mkdirs() }, name), width, height)
        return DraftAttachment(file.absolutePath, name, "image/png", MediaKind.Photo, file.length())
    }
    fun gif(key: ChatKey, name: String): DraftAttachment {
        val file = movingGif(File(attachmentDirectory(app, key).apply { mkdirs() }, name))
        return DraftAttachment(file.absolutePath, name, "image/gif", MediaKind.Gif, file.length())
    }
    fun send(key: ChatKey, vararg items: DraftAttachment): List<Outgoing> {
        val before = sender.sent.size
        val draft = LocalChatDraft("说明").withAttachments(items.toList()).copy(submission = "token")
        val business = nativeChatBusiness(key, metadata)
        runBlocking(Dispatchers.Main) { business.send(draft, draft.submission, business.readDraft()) }
        return sentSince(before, items.size)
    }
    try {
        sendingWith(sender) {
            val mixed = send(here, photo(here, "a.png", 1080, 2400), photo(here, "b.png", 1200, 900), gif(here, "c.gif"), photo(here, "d.png", 1080, 6000))
            check(mixed.all { it.peer == friend.id && it.params["expressive_submission"] == "token" && it.params["expressive_keep_draft"] == "1" })
            check(mixed.map { it.params["expressive_album_index"] } == listOf("0", "1", "2", "3")) { "Order: ${mixed.map { it.params["expressive_album_index"] }}" }
            check(mixed.map { it.caption.orEmpty() } == listOf("说明", "", "", "")) { "Texts: ${mixed.map { it.caption }}" }
            val groups = mixed.map { it.params["groupId"] }
            check(groups[0] != null && groups[0] == groups[1] && groups[2] == null && groups[3] == null) { "Albums: $groups" }
            check(mixed[0].longestSide == 1280 && mixed[1].longestSide == 1200) { "A usual photo has ${mixed[0].longestSide} and ${mixed[1].longestSide} pixels" }
            check(MessageObject.isGifDocument(mixed[2].document) && FileLoader.getDocumentFileName(mixed[2].document) == "animation.gif") { "The GIF does not move" }
            check(mixed[3].longestSide == 2560 && mixed[3].sendingHighQuality) { "The long screenshot has ${mixed[3].longestSide} pixels" }

            val album = send(here, photo(here, "e.png", 1200, 900), photo(here, "f.png", 1080, 6000))
            check(album[0].params["groupId"] == album[1].params["groupId"] && album.map { it.longestSide } == listOf(1200, 2560)) { "In an album it has ${album[1].longestSide} pixels" }

            val endless = photo(here, "g.png", 1080, 8000)
            val whole = send(here, endless).single()
            check(whole.photo == null && whole.params["forceDocument"] == "1" && whole.caption == "说明")
            check(whole.document.size == endless.bytes && FileLoader.getDocumentFileName(whole.document) == "g.png") { "It is not the file that was picked" }

            val sharper = send(inStrict, photo(inStrict, "h.png", 1080, 8000)).single()
            check(sharper.document == null && sharper.longestSide == 2560) { "Where files are not allowed, it has to be a photo" }

            val before = sender.sent.size
            val refused = runCatching { send(inSlow, photo(inSlow, "i.png", 600, 400), gif(inSlow, "j.gif")) }.exceptionOrNull()
            check(refused is NotSubmitted && refused.message.orEmpty().startsWith("慢速模式下一次只能发送一条消息") && sender.sent.size == before) { "In slow mode: $refused" }
            runOnMainSync {
                controller.getChatFull(slow.id).default_send_as = TLRPC.TL_peerChannel().apply { channel_id = strict.id }
            }
            val confirmed = send(inSlow, photo(inSlow, "k.png", 600, 400), photo(inSlow, "l.png", 600, 400))
            check(confirmed.all { it.sendMessageChatArguments.confirmedSenderId == -strict.id &&
                it.sendMessageChatArguments.confirmedLogin == account.key })

            fun share(text: String, count: Int, vararg files: StagedShareFile): List<Outgoing> {
                val first = sender.sent.size
                val plan = runBlocking(Dispatchers.Main) { prepareShareMessages(app, here, text, files.toList(), metadata) { true } }
                runOnMainSync { (plan.media + listOfNotNull(plan.plain)).forEach { sender.sendMessage(it) } }
                return sentSince(first, count)
            }
            fun staged(file: File, mime: String, kind: MediaKind, quality: PhotoQuality = PhotoQuality.Standard) = StagedShareFile(file.absolutePath, file.name, mime, kind, file.length(), quality)
            val shared = share("看这个", 3, staged(File(staging, "note.txt").apply { writeText("文件内容") }, "text/plain", MediaKind.Document),
                staged(movingGif(File(staging, "m.gif")), "image/gif", MediaKind.Gif), staged(picture(File(staging, "n.png"), 1080, 6000), "image/png", MediaKind.Photo, PhotoQuality.Sharp))
            check(shared[2].longestSide == 2560 && MessageObject.isGifDocument(shared[1].document) && shared[0].document?.mime_type == "text/plain") { "Shared: ${shared.map { it.document?.mime_type ?: "photo ${it.longestSide}" }}" }
            check(shared.map { it.caption.orEmpty() } == listOf("看这个", "", "")) { "Texts: ${shared.map { it.caption }}" }
            check(shared.all { !it.shouldClearDraft() && it.sendMessageChatArguments.rejectPaidMessages &&
                it.params["expressive_submission"] == shared.first().params["expressive_submission"] })
            check(shared.map { it.params["expressive_album_index"] } == listOf("0", "1", "2"))
            val document = checkNotNull(shared.first().path)
            check(File(document).delete() && File(staging, "note.txt").isFile)
            val again = share("另一目标", 1, staged(File(staging, "note.txt"), "text/plain", MediaKind.Document)).single()
            check(again.path != document && File(again.path).readText() == "文件内容")
            val original = staged(picture(File(staging, "long.png"), 1080, 8000), "image/png", MediaKind.Photo, PhotoQuality.Original)
            val sharp = runBlocking(Dispatchers.Main) { prepareShareMessages(app, inStrict, "", listOf(original), metadata) { true } }
            check(sharp.media.single().longestSide == 2560 && sharp.media.single().document == null)
            val audio = staged(File(staging, "song.mp3").apply { writeText("audio") }, "audio/mpeg", MediaKind.Document)
            val asFile = share("", 1, audio).single()
            check(asFile.params["forceDocument"] == "1" && asFile.document.attributes.none { it is TLRPC.TL_documentAttributeAudio })
            check(runCatching {
                runBlocking(Dispatchers.Main) { prepareShareMessages(app, inStrict, "", listOf(audio), metadata) { true } }
            }.isFailure)
            val plain = share("字".repeat(1100), 1).single()
            check(plain.message.length == 1100 && !plain.shouldClearDraft())
        }
    } finally {
        listOf(here, inSlow, inStrict).forEach { attachmentDirectory(app, it).deleteRecursively() }
        staging.deleteRecursively()
    }
}

/** The list starts with what is in memory, goes on where it ends, and a search has the rest. */
internal fun ReadOnlyDialogsCheck.checkForwardList(activity: Activity) {
    val far = ForwardTarget(900, "很久没聊的人")
    var listed = 40
    val asked = AtomicInteger()
    val gone = Collections.synchronizedList(ArrayList<Long>())
    val actions = ChatMessageActions(
        forwardTargets = { (1..listed).map { ForwardTarget(it.toLong(), "会话 $it") } },
        moreForwardTargets = { asked.incrementAndGet(); delay(100); (listed < 80).also { more -> if (more) listed += 20 } },
        findForwardTargets = { query -> listOf(far, ForwardTarget(3, "会话 3")).filter { query in it.name } },
        forwardWithOptions = { _, target, _ -> gone += target.dialogId }
    )
    show(activity) { AdvancedForwardDialog(listOf(post(1)), actions, onFeedback = {}, onDone = {}, onDismiss = {}) }
    await("the beginning of the list") { has("会话 1") }
    SystemClock.sleep(600)
    check(asked.get() == 0) { "It reads on although the end is not in view" }
    fun list() = generateSequence(nodes().first { it.text?.startsWith("会话 ") == true }) { it.parent }.first { it.isScrollable }
    var pages = 0
    while (!has("会话 80") && pages++ < 40) { list().performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD); settle(); SystemClock.sleep(150) }
    check(has("会话 80")) { "The list ends early" }
    SystemClock.sleep(1500)
    check(asked.get() in 3..6) { "Asked ${asked.get()} times for more" }

    search("很久")
    await("somebody who is not in the list") { has("很久没聊的人") && !has("会话 80") }
    tap("很久没聊的人")
    await("picked") { hasDescription("移除 很久没聊的人") }
    search("会话 3")
    await("found twice, shown once") { nodes().count { it.text?.toString() == "会话 3" && it.className != "android.widget.EditText" } == 1 }
    check(hasDescription("移除 很久没聊的人")) { "Who was picked is out of sight" }
    search("")
    await("all of them, from the first one") { has("会话 1") }
    tap("转发")
    await("it goes there") { gone.toList() == listOf(900L) }
}

internal fun checkStoredChatNames(folder: File) {
    val db = SQLiteDatabase(File(folder, "names.db").absolutePath)
    fun run(sql: String) = db.executeFast(sql).stepThis().dispose()
    try {
        MessagesStorage.createTables(db)
        listOf(11 to "李雷;;;lilei", 12 to "100% 折扣;;;sale_bot", 13 to "韩梅梅;;;hmm", 14 to "雷婷;;;").forEach { (id, name) -> run("INSERT INTO users VALUES($id, '$name', 0, NULL)") }
        listOf(21 to "雷达小组", 22 to "a_b", 23 to "axb").forEach { (id, name) -> run("INSERT INTO chats VALUES($id, '$name', NULL)") }
        listOf(11 to 100, 12 to 90, -21 to 300, -22 to 50, -23 to 40).forEach { (id, date) -> run("INSERT INTO dialogs(did, date) VALUES($id, $date)") }
        listOf(11, 14).forEach { run("INSERT INTO contacts VALUES($it, 1)") }
        fun found(query: String) = storedChatsByName(db, query)
        check(found("雷") == listOf(-21L, 11L, 14L)) { "By a part of the name, the latest first and contacts without a chat last: ${found("雷")}" }
        check(found("@LiLei") == listOf(11L)) { "By the username: ${found("@LiLei")}" }
        check(found("%") == listOf(12L) && found("_") == listOf(12L, -22L) && found("a_b") == listOf(-22L)) { "Signs: ${found("%")} ${found("_")} ${found("a_b")}" }
        check(found("韩").isEmpty() && found("  ").isEmpty()) { "Neither a contact nor a chat" }
        check(storedChatsByName(db, "雷", limit = 1) == listOf(-21L))
    } finally { db.close() }
}

// ---- What stands around a message ----
private fun post(id: Int, text: String = "消息 $id", media: CachedMedia? = null, build: TLRPC.Message.() -> Unit = {}): CachedMessage {
    val source = TLRPC.TL_message().apply { this.id = id; date = 1_700_000_000 + id * 60; message = text; build() }
    return cachedMessage(source, id, source.date, false, 0).copy(media = media)
}

internal fun checkStoredPins(folder: File) {
    val db = SQLiteDatabase(File(folder, "pins.db").absolutePath)
    val chat = ChatKey(DialogAccount(0, 101), -9242)
    fun run(sql: String) = db.executeFast(sql).stepThis().dispose()
    fun message(id: Int, text: String, topic: Int = 0) = TLRPC.TL_message().apply {
        this.id = id; date = id; message = text; flags = 256
        peer_id = TLRPC.TL_peerChannel().apply { channel_id = 9242 }
        from_id = TLRPC.TL_peerUser().apply { user_id = 7 }
        if (topic != 0) {
            flags = flags or 8
            reply_to = TLRPC.TL_messageReplyHeader().apply { forum_topic = true; flags = 8 or 16; reply_to_msg_id = topic }
        }
    }
    fun pin(key: ChatKey, id: Int, copy: TLRPC.Message? = null) {
        val statement = db.executeFast("REPLACE INTO chat_pinned_v2 VALUES(?, ?, ?)")
        try {
            statement.bindLong(1, key.dialogId); statement.bindInteger(2, id)
            if (copy == null) statement.bindNull(3) else statement.bindTlObject(3, copy)
            statement.step()
        } finally { statement.dispose() }
    }
    fun expect(label: String, key: ChatKey, wanted: StoredPin, named: Int? = null, settled: Boolean = false) {
        val found = readPinnedMessage(db, key, named, settled)
        check(found == wanted) { "$label: $found" }
    }
    try {
        MessagesStorage.createTables(db)
        expect("nothing is pinned", chat, StoredPin(null, current = true))
        expect("only the data in memory names it", chat, StoredPin(PinnedMessage(40), current = false), named = 40)
        run("REPLACE INTO chat_settings_v2(uid, pinned) VALUES(9242, 50)")
        expect("only its number is known", chat, StoredPin(PinnedMessage(50), current = false))
        expect("taken down since that was written", chat, StoredPin(null, current = true), named = 0)
        db.put(chat.dialogId, message(50, "活动公告"))
        expect("read before, but the list of pins is old", chat, StoredPin(PinnedMessage(50, "活动公告"), current = false))
        pin(chat, 50)
        expect("everything fits", chat, StoredPin(PinnedMessage(50, "活动公告"), current = true))
        pin(chat, 60, message(60, "新的公告"))
        expect("a newer one came in", chat, StoredPin(PinnedMessage(60, "新的公告"), current = false))
        expect("the server has listed them", chat, StoredPin(PinnedMessage(60, "新的公告"), current = true), settled = true)
        db.put(chat.dialogId, message(60, "改过的公告"))
        expect("edited since", chat, StoredPin(PinnedMessage(60, "改过的公告"), current = true), settled = true)
        run("DELETE FROM chat_pinned_v2")
        expect("taken down", chat, StoredPin(null, current = true), named = 60, settled = true)

        val friend = ChatKey(chat.account, 9243)
        run("REPLACE INTO user_settings(uid, pinned) VALUES(9243, 4)")
        expect("a private chat", friend, StoredPin(PinnedMessage(4), current = false))
        pin(friend, 4, message(4, "地址"))
        expect("a private chat, from the copy", friend, StoredPin(PinnedMessage(4, "地址"), current = true))

        pin(chat, 71, message(71, "第三个话题", topic = 3)); pin(chat, 72, message(72, "第四个话题", topic = 4)); pin(chat, 73)
        expect("a topic has its own", chat.copy(topicId = 3), StoredPin(PinnedMessage(71, "第三个话题"), current = true))
        expect("another topic", chat.copy(topicId = 4), StoredPin(PinnedMessage(72, "第四个话题"), current = true))
        expect("a topic without one", chat.copy(topicId = 5), StoredPin(null, current = false))
    } finally { db.close() }
}

/** The data of most chats stays in memory, and says no more than the number of the pin. */
internal fun ReadOnlyDialogsCheck.checkNamedPin(activity: Activity) {
    val storage = MessagesStorage.getInstance(0)
    val key = UserConfig.getInstance(0).let { ChatKey(DialogAccount(0, it.clientUserId, it.loginTime), -9_400_020) }
    val full = TLRPC.TL_channelFull().apply { id = -key.dialogId }
    fun message(id: Int, text: String) = TLRPC.TL_message().apply {
        this.id = id; date = id; message = text; flags = 256
        peer_id = TLRPC.TL_peerChannel().apply { channel_id = -key.dialogId }
        from_id = peer_id
    }
    val asked = AtomicInteger()
    var pinned = emptyList<TLRPC.Message>()
    var news by mutableIntStateOf(0)
    fun open() {
        show(activity) { Text("会话") }
        await("closed") { has("会话") }
        show(activity) {
            val pin = rememberPinnedMessage(key, news, fetch = { chat ->
                asked.incrementAndGet()
                keepPinnedMessages(chat, TLRPC.TL_messages_channelMessages().apply { messages.addAll(pinned); count = pinned.size })
            })
            Text(if (pin == null) "没有置顶" else "置顶 ${pin.id}：${pin.text}")
        }
    }
    fun expect(label: String, line: String, requests: Int) {
        val found = runCatching { await(label) { runOnMainSync { news++ }; SystemClock.sleep(100); has(line) } }.isSuccess
        check(found && asked.get() == requests) { "$label: ${nodes().mapNotNull { it.text }}, ${asked.get()} requests, named ${full.pinned_msg_id}" }
    }
    try {
        open()
        expect("the data of the chat is not here yet", "没有置顶", requests = 0)
        pinned = listOf(message(233, "频道介绍"), message(100, "旧公告"))
        runOnMainSync { full.pinned_msg_id = 233; MessagesController.getInstance(0).putChatFull(full) }
        expect("it names one, and the server says what is in it", "置顶 233：频道介绍", requests = 1)
        storage.updatePinnedMessages(key.dialogId, arrayListOf(233), false, -1, 0, false, null)
        expect("taken down, the one before it is known", "置顶 100：旧公告", requests = 1)
        open()
        expect("opened again, there is nothing to ask", "置顶 100：旧公告", requests = 1)
        pinned = listOf(message(300, "新公告"), message(100, "旧公告"))
        runOnMainSync { full.pinned_msg_id = 300 }
        open()
        expect("another one since the last look", "置顶 300：新公告", requests = 2)
        pinned = listOf(message(400, "活动公告")) + pinned
        runOnMainSync { full.pinned_msg_id = 400 }
        expect("the data was loaded again while the chat is open", "置顶 400：活动公告", requests = 3)
        pinned = emptyList()
        runOnMainSync { full.pinned_msg_id = 0 }
        expect("none are left", "没有置顶", requests = 4)
    } finally {
        storage.storageQueue.postRunnable {
            for (table in listOf("chat_pinned_v2", "chat_pinned_count")) storage.database.executeFast("DELETE FROM $table WHERE uid = ${key.dialogId}").stepThis().dispose()
        }
    }
}

/**
 * A chat looks for its pinned message again when that may be another one. It does not for the rest of what it hears, which is a lot: every
 * new message, wherever it is, is also news of the chat list.
 */
internal fun ReadOnlyDialogsCheck.checkPinNews(activity: Activity) {
    val account = DialogAccount.of(0)
    val channel = ChatKey(account, -9_400_021)
    val person = ChatKey(account, 9_400_022)
    val otherChannel = 9_400_023L
    var news = 0 to 0
    show(activity) {
        val ofChannel = rememberPinNews(channel)
        val ofPerson = rememberPinNews(person)
        SideEffect { news = ofChannel to ofPerson }
        val pin = rememberPinnedMessage(channel, ofChannel, fetch = { error("Unexpected request") })
        Text(if (pin == null) "没有置顶" else "置顶 ${pin.id}：${pin.text}")
    }
    /** How often the channel and the person look again after an event. */
    fun looks(id: Int, vararg args: Any?): Pair<Int, Int> {
        val before = onMain { news }
        // A debug build holds some of them back for a moment. Who came last hears it last.
        val center = NotificationCenter.getInstance(0)
        val heard = java.util.concurrent.CountDownLatch(1)
        val listener = NotificationCenter.NotificationCenterDelegate { _, _, _ -> heard.countDown() }
        runOnMainSync { center.addObserver(listener, id); center.postNotificationName(id, *args) }
        check(heard.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "The event did not come" }
        runOnMainSync { center.removeObserver(listener, id) }
        settle()
        return onMain { news }.let { it.first - before.first to it.second - before.second }
    }
    fun expect(label: String, wanted: Pair<Int, Int>, id: Int, vararg args: Any?) {
        val found = looks(id, *args)
        check(found == wanted) { "$label: $found instead of $wanted" }
    }
    val inChannel = 1 to 0
    val withPerson = 0 to 1
    val nowhere = 0 to 0
    try {
        await("nothing is pinned") { has("没有置顶") }
        // The database tells of both by itself.
        runOnMainSync {
            keepPinnedMessages(channel, TLRPC.TL_messages_channelMessages().apply {
                count = 1
                messages.add(TLRPC.TL_message().apply {
                    id = 233; date = 233; message = "频道介绍"; flags = 256
                    peer_id = TLRPC.TL_peerChannel().apply { channel_id = -channel.dialogId }
                    from_id = peer_id
                })
            })
        }
        await("pinned while the chat is open") { has("置顶 233：频道介绍") }
        MessagesStorage.getInstance(0).updatePinnedMessages(channel.dialogId, arrayListOf(233), false, -1, 0, false, null)
        await("taken down while the chat is open") { has("没有置顶") }

        expect("a pin in the channel", inChannel, NotificationCenter.didLoadPinnedMessages, channel.dialogId, arrayListOf(5), true, null, null, 0, 1, true)
        expect("a pin with the person", withPerson, NotificationCenter.didLoadPinnedMessages, person.dialogId, arrayListOf(5), true, null, null, 0, 1, true)
        expect("the pins that came with the data of the channel", inChannel, NotificationCenter.pinnedInfoDidLoad, channel.dialogId, ArrayList<Int>(), HashMap<Int, MessageObject>(), 0, true)
        expect("the data of the channel", inChannel, NotificationCenter.chatInfoDidLoad, TLRPC.TL_channelFull().apply { id = -channel.dialogId }, 0, false, false)
        expect("the data of another channel", nowhere, NotificationCenter.chatInfoDidLoad, TLRPC.TL_channelFull().apply { id = otherChannel }, 0, false, false)
        expect("the data of the person", withPerson, NotificationCenter.userInfoDidLoad, person.dialogId, TLRPC.TL_userFull())
        expect("the data of somebody else", nowhere, NotificationCenter.userInfoDidLoad, person.dialogId + 1, TLRPC.TL_userFull())
        expect("an edited message", inChannel, NotificationCenter.replaceMessagesObjects, channel.dialogId, ArrayList<MessageObject>())
        expect("a deleted message", inChannel, NotificationCenter.messagesDeleted, arrayListOf(5), -channel.dialogId, false)
        expect("a deleted message of another channel", nowhere, NotificationCenter.messagesDeleted, arrayListOf(5), otherChannel, false)
        check(looks(NotificationCenter.messagesDeleted, arrayListOf(5), 0L, false).second == 1) { "Only channels are named with a deleted message. This one can be the person's." }
        expect("the messages of the channel are gone", inChannel, NotificationCenter.removeAllMessagesFromDialog, channel.dialogId, false, null)
        expect("the other side has cleared the history", withPerson, NotificationCenter.historyCleared, person.dialogId, 50)

        expect("a new message", nowhere, NotificationCenter.didReceiveNewMessages, channel.dialogId, ArrayList<MessageObject>(), false, 0)
        expect("the chat list", nowhere, NotificationCenter.dialogsNeedReload)
        expect("a voice message was played", nowhere, NotificationCenter.messagesReadContent, channel.dialogId, arrayListOf(5))
        expect("names, pictures and who is online", nowhere, NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_ALL)
    } finally { forget("chat_pinned_v2 WHERE uid = ${channel.dialogId}", "chat_pinned_count WHERE uid = ${channel.dialogId}") }
}

internal fun ReadOnlyDialogsCheck.checkPinnedBar(activity: Activity, store: ChatDraftStore) {
    var text by mutableStateOf<String?>(null)
    var rows by mutableStateOf(listOf(post(5)))
    show(activity) {
        CachedChatBody(ChatKey(DialogAccount(0, 101, 86), -9243), Result.success(rows), store, pinnedMessageId = 4321, pinnedText = text, onRefresh = {})
    }
    await("something is pinned") { has("置顶消息") }
    check(nodes().none { it.text?.contains("4321") == true || it.contentDescription?.contains("4321") == true }) { "It shows a number" }
    runOnMainSync { text = "活动公告\n周六见" }
    await("what it says, in one line") { has("活动公告 周六见") }
    runOnMainSync { rows = listOf(post(4322), post(4321, "改过的公告")) }
    await("the message itself knows better") { has("改过的公告") && !has("活动公告 周六见") }
}

internal fun ReadOnlyDialogsCheck.checkNamesLead(activity: Activity, store: ChatDraftStore) {
    val key = ChatKey(DialogAccount(0, 101, 87), -9244)
    fun TLRPC.Message.by(person: Long) { from_id = TLRPC.TL_peerUser().apply { user_id = person } }
    fun TLRPC.Message.outOf(channel: Long, post: Int) {
        fwd_from = TLRPC.TL_messageFwdHeader().apply { from_id = TLRPC.TL_peerChannel().apply { channel_id = channel }; channel_post = post }
    }
    val rows = listOf(
        post(4) { by(7); outOf(8, post = 41) }.copy(sender = "甲", forwarded = "示例频道"),
        post(3) { by(9); fwd_from = TLRPC.TL_messageFwdHeader().apply { from_name = "某人" } }.copy(sender = "乙", forwarded = "某人"),
        post(2) { by(10); outOf(9244, post = 1) }.copy(sender = "丙", forwarded = "本群"),
        post(1) { by(11) }.copy(sender = "丁")
    )
    val opened = Collections.synchronizedList(ArrayList<Pair<Long, Int>>())
    show(activity) {
        CachedChatBody(key, Result.success(rows), store, messageActions = ChatMessageActions(), onOpenPeer = { dialog, message -> opened += dialog to message }, onRefresh = {})
    }
    await("the names") { has("甲") && has("转发自 示例频道") && has("转发自 某人") && has("转发自 本群") }
    tap("甲")
    tap("转发自 示例频道")
    check(opened.toList() == listOf(7L to 0, -8L to 41)) { "The names lead to $opened" }
    check(nodes().first { it.text?.toString() == "转发自 某人" }.let { !it.isClickable }) { "Nobody knows who that is" }
    tap("转发自 本群")
    check(opened.size == 2) { "A message of this chat opens the chat again: $opened" }
    check(nodes().first { it.text?.toString() == "甲" }.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) { "The name swallows a long press" }
    await("held down, it selects the message") { has("已选 1 条消息") }
    tap("乙")
    await("while selecting, a tap selects") { has("已选 2 条消息") }
    check(opened.size == 2) { "Selecting opened $opened" }
    tapDescription("退出多选")
    await("selection closed") { !hasDescription("退出多选") }
}

internal fun checkStoredCounts(folder: File) {
    val db = SQLiteDatabase(File(folder, "counts.db").absolutePath)
    val key = ChatKey(DialogAccount(0, 101), -9245)
    fun TLRPC.Message.inChannel() { date = id; message = "消息 $id"; peer_id = TLRPC.TL_peerChannel().apply { channel_id = 9245 } }
    try {
        MessagesStorage.createTables(db)
        db.put(key.dialogId, TLRPC.TL_message().apply { id = 1; inChannel(); flags = TLRPC.MESSAGE_FLAG_HAS_VIEWS; views = 100; forwards = 2 })
        db.put(key.dialogId, TLRPC.TL_message().apply { id = 2; inChannel() })
        val statement = db.executeFast("UPDATE messages_v2 SET media = ?, forwards = ?, replies_data = ?")
        try {
            statement.bindInteger(1, 5000); statement.bindInteger(2, 7)
            statement.bindTlObject(3, TLRPC.TL_messageReplies().apply { flags = 1; comments = true; replies = 12; channel_id = 8 })
            statement.step()
        } finally { statement.dispose() }
        val rows = readCachedMessages(db, key).associateBy { it.id }
        val post = rows.getValue(1)
        check(post.views == 5000 && post.source?.forwards == 7 && post.hasComments && post.commentsCount == 12) { "Seen ${post.views} times, ${post.commentsCount} comments" }
        check(rows.getValue(2).views == 0) { "The column means something else for a message without views" }
    } finally { db.close() }
}

internal fun ReadOnlyDialogsCheck.checkLiveMessages(activity: Activity, store: ChatDraftStore) {
    val votes = Collections.synchronizedList(ArrayList<Int>())
    val views = Collections.synchronizedList(ArrayList<Int>())
    val option = CachedPollOption("海边", byteArrayOf(1), 3, chosen = false, correct = false)
    fun poll(closed: Boolean) = CachedMedia(MediaKind.Poll, "去哪里？", poll = CachedPoll("去哪里？", false, closed, false, false, 3, listOf(option)))
    // A screen holds more than twenty of these, so what must not be on it is further away than that.
    val rows = (160 downTo 1).map { id ->
        when (id) {
            160 -> post(id, media = poll(closed = false))
            159 -> post(id, media = poll(closed = true))
            158 -> post(id)
            else -> post(id) { flags = TLRPC.MESSAGE_FLAG_HAS_VIEWS; this.views = 12_345 }
        }
    }
    val actions = ChatMessageActions(pollVotes = { asked -> votes += asked.map { it.id } }, countViews = { seen -> views += seen.map { it.id } })
    val position = LazyListState()
    var underCall by mutableStateOf(true)
    show(activity) {
        CompositionLocalProvider(LocalChatInView provides !underCall) {
            CachedChatBody(ChatKey(DialogAccount(0, 101, 88), -9246), Result.success(rows), store, position = position, messageActions = actions, onRefresh = {})
        }
    }
    await("the newest messages") { has("去哪里？") }
    SystemClock.sleep(3_500)
    check(votes.isEmpty() && views.isEmpty()) { "Counted under a full-screen call" }
    runOnMainSync { underCall = false }
    await("asks how the votes stand") { 160 in votes }
    val firstAsked = SystemClock.uptimeMillis()
    runOnMainSync { position.requestScrollToItem(160 - 110) }
    await("what is in view is seen") { 110 in views && has("1.2万") && hasDescription("浏览") }
    runOnMainSync { position.requestScrollToItem(160 - 60) }
    await("and what comes into view") { 60 in views }
    runOnMainSync { position.requestScrollToItem(160 - 110) }
    SystemClock.sleep(3_500)
    check(views.size == views.toSet().size) { "Counted twice: ${views.groupBy { it }.filter { it.value.size > 1 }.keys}" }
    check(1 !in views && 158 !in views && 160 !in views && 159 !in votes && 158 !in votes) { "Asked too much: views $views, votes $votes" }
    check(votes.size == 1 || SystemClock.uptimeMillis() - firstAsked > 25_000) { "Asked again at once: $votes" }
}

// ---- Headphones ----

/** Only the system may say that the headphones are gone, so this keeps who would hear it. */
private class HeadphoneContext(base: Context) : ContextWrapper(base) {
    val listeners: MutableSet<BroadcastReceiver> = Collections.synchronizedSet(HashSet())
    private fun keep(receiver: BroadcastReceiver?, filter: IntentFilter) {
        if (receiver != null && filter.hasAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)) listeners += receiver
    }
    override fun getApplicationContext(): Context = this
    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
        keep(receiver, filter)
        return super.registerReceiver(receiver, filter)
    }
    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, permission: String?, scheduler: Handler?): Intent? {
        keep(receiver, filter)
        return super.registerReceiver(receiver, filter, permission, scheduler)
    }
    override fun unregisterReceiver(receiver: BroadcastReceiver) {
        listeners -= receiver
        super.unregisterReceiver(receiver)
    }
}

internal fun ReadOnlyDialogsCheck.checkHeadphonesOff(activity: Activity, clip: File) {
    val film = CachedMessage(31, "", 1, false, true, source = TLRPC.TL_message().apply { id = 31 }, media = CachedMedia(MediaKind.Video, "视频", file = clip))
    fun plays() = videoPlays() || hasDescription("暂停播放")
    for ((start, player) in listOf<Pair<String?, @Composable () -> Unit>>(
        null to { ExpressiveExoVideo(0, film, active = true, modifier = Modifier.width(380.dp)) }, // It starts by itself.
        "播放" to { LocalPlayback(clip) }
    )) {
        val context = HeadphoneContext(activity)
        show(activity) { CompositionLocalProvider(LocalContext provides context) { player() } }
        if (start != null) { await("a player") { hasDescription(start) }; pressDescription(start) }
        await("it plays") { plays() && context.listeners.isNotEmpty() }
        SystemClock.sleep(500)
        runOnMainSync { context.listeners.toList().forEach { it.onReceive(context, Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)) } }
        await("without the headphones it stops") { hasDescription("继续播放") && !plays() }
        pressDescription("继续播放")
        await("and goes on when asked to") { plays() && context.listeners.isNotEmpty() }
        show(activity) { Text("会话") }
        await("nobody listens once it is closed") { context.listeners.isEmpty() }
    }
}
