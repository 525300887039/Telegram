package org.telegram.debug

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.ChatObject
import org.telegram.messenger.DialogObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.TopicsController
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.NativeByteBuffer
import org.telegram.tgnet.TLRPC
import org.telegram.messenger.UserConfig
import org.telegram.ui.expressive.*
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Signed-out fixtures. No account or service is asked to deliver anything. */
internal fun ReadOnlyDialogsCheck.checkDailyDriver(activity: Activity) {
    fun progress(text: String) = sendStatus(0, Bundle().apply { putString("stream", "Reliability: $text\n") })
    val prefs = targetContext.getSharedPreferences("expressive-reliability-check", Context.MODE_PRIVATE)
    val folder = File(targetContext.filesDir, "cache/reliability-check").apply { mkdirs() }
    val store = ChatDraftStore(prefs, folder)
    val account = DialogAccount(0, 0, UserConfig.getInstance(0).loginTime)
    val key = ChatKey(account, -9411, 12)
    val other = key.copy(topicId = 13)
    val secret = ChatKey(account, DialogObject.makeEncryptedDialogId(9412))
    val rows = listOf(CachedMessage(7, "本机记录", 1_700_000_000, false, true))
    val file = File(folder, "draft.txt").apply { writeText("附件") }
    val attachment = DraftAttachment(file.path, file.name, "text/plain", MediaKind.Document, file.length())
    val original = LocalChatDraft("原稿", replyId = 7, quoteReplyId = 7, quoteStart = 1, quoteEnd = 2,
        attachment = attachment, entitySpans = listOf(ComposerEntitySpan(0, 2, ComposerFormatStyle.Bold)))
    val pending = original.copy(submission = "token", nextText = "下一条")
    val voice = VoiceRecording(File(folder, "recording.ogg").apply { writeText("未发录音") }, "audio/ogg", null, 2)
    prefs.edit().clear().commit()
    try {
        progress("prune stale copies without touching a pending draft, next text or recording")
        val now = System.currentTimeMillis()
        store.write(key, pending)
        store.keepRecording(key, voice)
        prefs.edit().putString("${key.storageKey}:sent:old", prefs.getString(key.storageKey, null)).commit()
        store.pruneUnreferencedAttachments(now + COPY_LIFETIME_MS, 0)
        check(store.read(key) == pending && store.keptRecording(key)?.file == voice.file && file.isFile)
        check(store.submittedCopies(key).isEmpty())
        check(runBlocking { store.endSubmission(key, "token", failed = false) })
        check(store.read(key).text == "下一条" && store.submittedCopies(key).isEmpty())
        for (target in listOf(secret, other, key)) {
            store.write(target, pending.copy(noHistory = target == other))
            check(runBlocking { store.nextDraft(target, "token", now, confirmedDiscard = store.read(target)) }.text == "下一条")
            check(store.submittedCopies(target, now).isEmpty() == (target != key))
        }
        val copy = checkNotNull(prefs.getString("${key.storageKey}:sent:token", null))
        check("原稿" in copy && "draft.txt" in copy && "下一条" !in copy && "path" !in copy && "quote" !in copy)
        store.write(key, pending)
        check(store.submittedCopies(key, now + COPY_LIFETIME_MS).isEmpty())
        store.write(other, pending)
        runBlocking { store.nextDraft(other, "token", confirmedDiscard = pending) }
        store.clearSubmittedCopies(key)
        check(store.submittedCopies(other).isNotEmpty())
        store.clearSubmittedCopies(key, allTopics = true)
        check(store.submittedCopies(other).isEmpty() && store.read(key) == pending && store.keptRecording(key) != null)
        progress("durable message rows, remapped ids and queued upload ownership")
        checkSubmissionRows(folder, key, store)
        progress("mixed batch receipts, stale handoff, damaged journal and next composer text")
        checkDraftRecovery(key, store, attachment, prefs)
        progress("two shared files with a bad second item cannot turn into a text message")
        fun uri(name: String) = Uri.Builder().scheme("content").authority(targetContext.packageName + ".provider")
            .appendPath("cache").appendPath(folder.name).appendPath(name).build()
        val empty = File(folder, "empty.txt").apply { createNewFile() }
        val missing = checkNotNull(extractPendingShare(Intent(Intent.ACTION_SEND).apply {
            type = "image/png"; putExtra(Intent.EXTRA_TEXT, "只有说明")
        }))
        check(missing.attachmentIssue != null)
        val payload = checkNotNull(extractPendingShare(Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, "说明")
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(uri(file.name), uri(empty.name)))
        }))
        check(payload.uris.size == 2)
        val session = ShareSession(payload, account)
        session.targets += ChatSelection(account, -9411, "示例", initialTopicId = 12)
        runBlocking {
            val failed = runCatching { stageShareUris(targetContext, payload, account.slot) }.exceptionOrNull()
            check(failed?.message.orEmpty().contains(empty.name)) { "Bad item not named: $failed" }
            session.fileError = failed?.message
            session.preparing = false
            session.caption = "改了说明"
            check(!session.send({ error("Unexpected validation") }, { error("Unexpected dispatch") }))
            empty.writeText("已恢复")
            session.prepareAgain()
            session.staged = stageShareUris(targetContext, payload, account.slot)
            session.preparing = false
            check(session.canSubmit)
            session.staged.forEach { File(it.path).delete() }
        }
        progress("sharing to a forum asks for the topic, also when the topics come in later")
        checkShareTopics(activity, account)
        progress("secret search has only a local match even when a jump callback is installed")
        store.write(secret, LocalChatDraft())
        show(activity) {
            CachedChatBody(secret, Result.success(rows), store, autoOpenSearch = true,
                messageActions = ChatMessageActions(), onJumpToMessage = { error("Unexpected lookup") }, onRefresh = {})
        }
        await("local search") { hasDescription("返回") }
        search("本机")
        await("local results") { nodes().any { it.text?.startsWith("1 / ") == true } }
        check(!hasDescription("正在搜索"))
        progress("same-chat and cross-topic inline replacements require a fresh decision")
        store.write(key, original)
        store.write(other, original)
        fun query(destination: ForwardTarget?, confirm: Boolean, change: Boolean = false) {
            var open by mutableStateOf(true)
            val request = InlineQueryRequest(destination, "@示例 查询")
            show(activity) {
                if (open) InlineQueryReplacement(request, key, store, null,
                    onApplyHere = { store.write(key, it) }, onOpen = { check(it.initialTopicId == other.topicId) }, onClose = { open = false })
                else Text("操作结束")
            }
            await("inline replacement question") { has("替换已有草稿？") }
            if (change) store.write(other, original.copy(text = "后来写的"))
            tap(if (confirm) "替换草稿" else "保留原稿")
            await("inline replacement finished") { has("操作结束") }
        }
        query(null, false)
        check(store.read(key) == original)
        val dest = ForwardTarget(other.dialogId, "另一话题", topicId = other.topicId)
        query(dest, false)
        check(store.read(other) == original)
        query(dest, true, change = true)
        check(store.read(other).text == "后来写的")
        query(dest, true)
        check(store.read(other) == LocalChatDraft("@示例 查询") && store.read(key) == original)
        query(null, true)
        check(store.read(key) == LocalChatDraft("@示例 查询"))
        progress("an old camera result requires a decision even if the original text comes back")
        var cameraDraft by mutableStateOf(LocalChatDraft("新草稿"))
        store.write(key, cameraDraft)
        val taken = LocalChatDraft("拍摄前")
        var consumed by mutableStateOf(false)
        val capture = RecoveredCameraCapture(uri(file.name), false, key.cameraTarget, taken) { consumed = true }
        fun mountCamera() = show(activity) {
            CompositionLocalProvider(LocalRecoveredCameraCaptures provides if (consumed) emptyList() else listOf(capture)) {
                rememberAttachmentPickerController(key, cameraDraft, store) { error("Stale result replayed") }
            }
        }
        mountCamera()
        await("stale capture blocked") { has("将拍摄内容加入当前草稿？") }
        tap("稍后处理")
        show(activity) { Text("返回") }
        settle()
        store.write(key, taken)
        cameraDraft = taken
        mountCamera()
        await("stale capture still blocked") { has("丢弃拍摄内容") }
        tap("丢弃拍摄内容")
        await("discard result") { consumed }
        check(store.read(key) == taken)
        progress("voice replacement cancellation and stale confirmation preserve the recording")
        store.write(key, original)
        runOnMainSync {
            val recorder = VoiceRecorderController(activity, key, store)
            recorder.onVoiceReady = { voice, _ -> store.write(key, store.read(key).withAttachments(listOf(voice))) }
            recorder.enter()
            recorder.attachRecorded()
            check(recorder.replace == original)
            recorder.confirmReplacement(false)
            check(store.read(key) == original && store.keptRecording(key) != null)
            recorder.attachRecorded()
            store.write(key, original.copy(text = "已变化"))
            recorder.confirmReplacement(true)
            check(store.read(key).text == "已变化" && store.keptRecording(key) != null)
            recorder.attachRecorded()
            recorder.confirmReplacement(true)
            check(store.read(key).primaryAttachment?.kind == MediaKind.Voice && store.keptRecording(key) == null)
        }
        progress("poll review cancellation leaves both question and options intact")
        show(activity) {
            CreatePollDialog(key.copy(isCommentThread = true), 7, { "账号 1 · 发言身份 编辑 · 帖子 #16" },
                { error("Unexpected poll") }, { error("Unexpected close") },
                ChatBusiness({ NativeDraft() }, { null }, { _, _, _ -> error("Unexpected send") }, {}))
        }
        fun fields() = nodes().filter { it.className == "android.widget.EditText" }
        fun fillPoll() {
            await("poll inputs") { fields().size >= 3 }
            listOf("周末活动", "跑步", "游泳").forEachIndexed { index, text ->
                check(fields()[index].performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }))
                settle()
            }
        }
        fillPoll()
        tap(Ex.send)
        await("poll destination and post") { has("发送这个投票？") && nodes().any { it.text?.contains("帖子 #16") == true } }
        tap(Ex.cancel)
        await("poll restored") { fields().map { it.text.toString() }.containsAll(listOf("周末活动", "跑步", "游泳")) }
        progress("channel poll survives permission failure, loss of posting rights and manual retry")
        checkChannelPollPermissions(activity, account, store, ::fillPoll)
        progress("comment button and Ctrl+Enter both require review and preserve a cancelled draft")
        val thread = key.copy(dialogId = -9414, isCommentThread = true)
        val calls = AtomicInteger()
        val sender = ChatBusiness({ NativeDraft() }, { null }, { _, _, _ -> calls.incrementAndGet() }, {},
            destination = { "账号 1 · 发言身份 编辑 · 帖子 #16" })
        store.write(thread, LocalChatDraft("新评论"))
        show(activity) {
            CachedChatBody(thread, Result.success(rows), store, business = sender, confirmBeforeSend = true, onRefresh = {})
        }
        await("comment editor") { hasDescription("发送") }
        tapDescription("发送")
        await("comment review") { has("发布这条评论？") && has(sender.destination()) }
        tap("取消")
        check(calls.get() == 0 && store.read(thread).text == "新评论")
        val field = nodes().first { it.className == "android.widget.EditText" }
        check(field.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        settle()
        val time = SystemClock.uptimeMillis()
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            sendKeySync(KeyEvent(time, time, action, KeyEvent.KEYCODE_ENTER, 0, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON))
        }
        await("keyboard review") { has("发布这条评论？") }
        check(calls.get() == 0)
        tap("发布")
        await("exactly one comment submission") { calls.get() == 1 && store.read(thread).submission.isNotEmpty() }
    } finally {
        show(activity) { Text("核对完成") }
        settle()
        prefs.edit().clear().commit()
        folder.deleteRecursively()
    }
}

private fun ReadOnlyDialogsCheck.checkChannelPollPermissions(
    activity: Activity, account: DialogAccount, store: ChatDraftStore, fillPoll: () -> Unit
) {
    val channel = TLRPC.TL_channel().apply {
        id = 9_411_016; title = "投票示例频道"; broadcast = true; creator = true; photo = TLRPC.TL_chatPhotoEmpty()
    }
    val key = ChatKey(account, -channel.id)
    runOnMainSync { MessagesController.getInstance(account.slot).putChat(channel, false) }
    val events = NotificationCenter(account.slot)
    var connection = ConnectionsManager.ConnectionStateConnected
    var checks = 0
    var reviews = 0
    val permissions = ChatPermissions({ true }, initialReady = true) { refresh ->
        check(refresh)
        when (++checks) {
            1 -> error("本次权限核对失败。")
            2 -> { channel.creator = false; channel.left = true }
            3 -> { channel.creator = true; channel.left = false }
            else -> error("Unexpected permission check")
        }
    }
    val denied = "当前没有发送投票的权限。"
    val business = ChatBusiness(
        { NativeDraft() }, { permissions.sendRestriction() }, { _, _, _ -> error("Unexpected send") }, {},
        destination = { reviews++; "编辑 → 投票示例频道" },
        mediaPermission = { kind ->
            permissions.sendRestriction() ?: denied.takeIf { kind == MediaKind.Poll && !ChatObject.canPost(channel) }
        },
        clearNativeDraft = { error("Unexpected draft clear") }, permissionState = permissions
    )
    fun connect(state: Int) = runOnMainSync {
        connection = state
        events.postNotificationName(NotificationCenter.didUpdateConnectionState)
    }
    fun disabled(label: String): Boolean {
        var node = nodes().firstOrNull { it.text?.toString() == label }
        while (node != null) {
            if (!node.isEnabled) return true
            node = node.parent
        }
        return false
    }
    try {
        show(activity) {
            ChatPermissionEffect(key, permissions, true, events) { connection }
            val mode = remember(permissions.revision) {
                if (channel.left) ChatBottomBarMode.JoinChannel else ChatBottomBarMode.Normal
            }
            CachedChatBody(key, Result.success(emptyList()), store, business = business, confirmBeforeSend = true,
                bottomBarMode = mode, onRefresh = {})
        }
        await("channel composer") { hasDescription("添加附件") }
        tapDescription("添加附件")
        tap("投票")
        fillPoll()
        tap(Ex.send)
        await("channel poll review") { has("发送这个投票？") && has("周末活动") }
        connect(ConnectionsManager.ConnectionStateWaitingForNetwork)
        await("review offline") { has(CHAT_PERMISSION_WAITING) && disabled(Ex.send) && !has("重试加载权限") }
        connect(ConnectionsManager.ConnectionStateConnected)
        await("retry in review") { has("本次权限核对失败。") && disabled(Ex.send) && has("重试加载权限") }
        tap("重试加载权限")
        await("lost channel post rights") { has(denied) && disabled(Ex.send) && has("周末活动") && has("编辑 → 投票示例频道") }
        tap(Ex.cancel)
        fun intact() = nodes().filter { it.className == "android.widget.EditText" }.map { it.text.toString() }
            .containsAll(listOf("周末活动", "跑步", "游泳"))
        await("retry in editor") { has(denied) && disabled(Ex.send) && intact() }
        tap("重试加载权限")
        await("restored poll requires manual send") { has(Ex.send) && !disabled(Ex.send) && !has(denied) && intact() }
        check(onMain { checks == 3 && reviews == 1 && store.read(key) == LocalChatDraft() })
        tap(Ex.cancel)
        await("asked before it is lost") { has("放弃修改？") }
        tap("放弃")
        await("back to channel") { hasDescription("添加附件") }
    } finally {
        show(activity) { Text("投票权限核对结束") }
        await("channel poll disposed") { has("投票权限核对结束") }
        runOnMainSync { permissions.close() }
    }
}

/** Sharing to a forum asks for the topic, and the topics may come in only while that question is on the screen. Nothing is sent. */
private fun ReadOnlyDialogsCheck.checkShareTopics(activity: Activity, account: DialogAccount) {
    val controller = MessagesController.getInstance(account.slot)
    val topics = controller.topicsController
    val forum = TLRPC.TL_channel().apply {
        id = 9_411_070; access_hash = 1; title = "示例论坛"; megagroup = true; forum = true
        photo = TLRPC.TL_chatPhotoEmpty(); default_banned_rights = TLRPC.TL_chatBannedRights()
    }
    val none = "暂无可用话题，请加载后重试。"
    val names = setOf("综合", "出行", "美食", "读书", "旧活动", "管理")
    fun topic(id: Int, name: String, build: TLRPC.TL_forumTopic.() -> Unit = {}) = TLRPC.TL_forumTopic().apply { this.id = id; title = name; build() }
    fun arrive(vararg news: TLRPC.TL_forumTopic) =
        runOnMainSync { topics.processTopics(forum.id, arrayListOf(*news), null, false, TopicsController.LOAD_TYPE_LOAD_UNKNOWN, -1) }
    fun offered() = nodes().mapNotNull { it.text?.toString() }.filterTo(HashSet()) { it in names }
    fun share(): ShareSession {
        val pending = ExpressivePendingShare("周末去哪里", emptyList(), null, preselectedDialogId = -forum.id, preselectedAccountKey = account.key)
        val session = ShareSession(pending, account)
        show(activity) {
            key(session) { ExpressiveShareSheetScreen(account, pending, session, { true }, { error("Unexpected send") }, {}) }
        }
        await("the question for the topic") { has("示例论坛 · 选择话题") }
        return session
    }
    runOnMainSync { controller.putChat(forum, false) }
    val cancelled = share()
    await("none is known, and this device was searched for them") { has(none) && has("加载更多话题") && onMain { topics.getTopics(forum.id) != null } }
    arrive(topic(1, "综合"), topic(12, "出行"), topic(13, "美食"), topic(14, "旧活动") { closed = true }, topic(15, "管理") { hidden = true })
    await("the open ones, as soon as they come in") { offered() == setOf("综合", "出行", "美食") && !has(none) }
    runOnMainSync { checkNotNull(topics.findTopic(forum.id, 13)).closed = true }
    arrive(topic(16, "读书"))
    await("one was closed meanwhile, and one is new") { offered() == setOf("综合", "出行", "读书") }
    tap(Ex.cancel)
    await("without a topic nothing is chosen") { has(Ex.send) && !has("示例论坛 · 选择话题") && !hasDescription("移除 示例论坛 · 出行") }
    check(onMain { cancelled.targets.isEmpty() })
    val session = share()
    await("those that are known already") { offered() == setOf("综合", "出行", "读书") }
    tap("出行")
    await("the topic is chosen") { has(Ex.send) && hasDescription("移除 示例论坛 · 出行") }
    keepShot("share")
    check(onMain { session.canSubmit && session.results.isEmpty() && session.targets.single().let { it.dialogId == -forum.id && it.initialTopicId == 12L } })
}

private fun checkDraftRecovery(key: ChatKey, store: ChatDraftStore, file: DraftAttachment, prefs: SharedPreferences) {
    val first = file.copy(name = "A.gif", kind = MediaKind.Gif)
    val second = file.copy(name = "B.png", kind = MediaKind.Photo)
    val original = LocalChatDraft("相册说明", replyId = 7, entitySpans = listOf(ComposerEntitySpan(0, 2, ComposerFormatStyle.Bold)))
        .withAttachments(listOf(first, second))
    fun begin(token: String) = runBlocking { store.beginSubmission(key, original.copy(submission = token, nextText = "下一条")) }
    fun row(token: String, index: Int) = TLRPC.TL_message().apply {
        id = -44 - index
        dialog_id = key.dialogId
        random_id = 44L + index
        out = true
        params = hashMapOf("expressive_submission" to token, "expressive_album_index" to index.toString())
    }
    fun locked(token: String) {
        val pending = store.read(key)
        val review = store.recovery(key, token)
        check(!review.canRestore && review.hint()?.contains("重试") != true)
        check(runCatching { runBlocking { store.restoreUnsubmitted(key, token) } }.isFailure)
        check(!runBlocking { store.endSubmission(key, token, failed = true) } && store.read(key) == pending)
    }
    begin("before")
    check(store.recovery(key, "before").canRestore)
    locked("stale")
    runBlocking { store.restoreUnsubmitted(key, "before") }
    check(store.read(key) == original.copy(text = "相册说明\n下一条"))
    fun keepPending(token: String) {
        val previous = store.read(key)
        val before = prefs.all.toMap()
        check(runCatching { runBlocking { store.nextDraft(key, token) } }.isFailure && prefs.all == before &&
            ChatDraftStore(prefs).read(key) == previous && previous.allAttachments == original.allAttachments) {
            "Uncertain $token lost its submission lock or attachments without explicit confirmation"
        }
    }
    begin("stale-marker")
    check(store.checkpoint(key, "stale-marker", listOf(row("stale-marker", 0))))
    check(prefs.edit().putString("${key.storageKey}:handoff", "earlier").commit())
    locked("stale-marker")
    keepPending("stale-marker")
    val snapshot = store.read(key)
    check(runCatching { runBlocking { store.nextDraft(key, "stale-marker", confirmedDiscard = snapshot.copy(nextText = "过期")) } }.isFailure)
    check(store.read(key) == snapshot)
    check(prefs.edit().remove("${key.storageKey}:handoff").commit())
    check(runCatching { runBlocking { store.nextDraft(key, "stale-marker", confirmedDiscard = snapshot) } }.isFailure)
    check(runBlocking { store.nextDraft(key, "stale-marker") } == LocalChatDraft("下一条", attachment = second))
    begin("observed")
    store.noteHandoff(key, "observed")
    locked("observed")
    keepPending("observed")
    check(runBlocking { store.nextDraft(key, "observed", confirmedDiscard = store.read(key)) } == LocalChatDraft("下一条"))

    begin("damaged")
    val journal = "${key.storageKey}:dispatch"
    val raw = checkNotNull(prefs.getString(journal, null))
    fun damaged(change: JSONObject.() -> Unit) = JSONObject(raw).apply {
        getJSONArray("entries").getJSONObject(0).change()
    }.toString()
    for (broken in listOf(null, "{", damaged { remove("local") }, damaged { put("local", "0") },
            damaged { put("random", 7) }, damaged { put("server", 31) }, damaged { put("index", 1) })) {
        check(prefs.edit().putString(journal, broken).commit())
        locked("damaged")
        keepPending("damaged")
    }
    for (ack in listOf(false, true)) {
        val token = "partial-$ack"
        begin(token)
        val a = row(token, 0)
        check(store.checkpoint(key, token, listOf(a)))
        store.recordReceipt(key, token, arrayOf(-44, 31, a, key.dialogId - 1, 0L, 0, false))
        check(store.dispatchEntries(key, token).first().serverId == 0)
        if (ack) store.recordReceipt(key, token, arrayOf(-44, 31, a, key.dialogId, 0L, 0, false))
        locked(token)
        check(store.recovery(key, token).attempted == 1)
        val remaining = runBlocking { store.nextDraft(key, token) }
        check(remaining == LocalChatDraft("下一条", attachment = second) && store.read(key) == remaining) { "Only B and the next text should survive" }
    }
    begin("entire")
    check(store.checkpoint(key, "entire", listOf(row("entire", 0), row("entire", 1))))
    check(runBlocking { store.nextDraft(key, "entire") } == LocalChatDraft("下一条"))
    begin("invalid")
    check(!store.checkpoint(key, "invalid", listOf(row("invalid", 0), row("other", 1))))
    check(store.dispatchEntries(key, "invalid").none { it.localId != 0 })
    runBlocking { store.restoreUnsubmitted(key, "invalid") }
}

private fun checkSubmissionRows(folder: File, key: ChatKey, store: ChatDraftStore) {
    val dbFile = File.createTempFile("handoff", ".db", folder.parentFile)
    val db = SQLiteDatabase(dbFile.absolutePath)
    val paths = listOf("queued.ogg", "scheduled.ogg", "retry.ogg", "unused.ogg").map { File(folder, it).apply { writeText("voice") } }
    try {
        db.executeFast("CREATE TABLE randoms_v2(random_id INTEGER, mid INTEGER, uid INTEGER, PRIMARY KEY(random_id, mid, uid))").stepThis().dispose()
        for (table in listOf("messages_v2", "scheduled_messages_v2")) {
            db.executeFast("CREATE TABLE $table(mid INTEGER, uid INTEGER, send_state INTEGER, data BLOB, PRIMARY KEY(mid, uid))").stepThis().dispose()
        }
        fun put(id: Int, index: Int, state: Int, scheduled: Boolean = false) {
            val table = if (scheduled) "scheduled_messages_v2" else "messages_v2"
            val row = TLRPC.TL_message().apply {
                this.id = id
                date = 1700000001
                message = "test"
                out = true
                peer_id = TLRPC.TL_peerChannel().apply { channel_id = -key.dialogId }
                flags = flags or TLRPC.MESSAGE_FLAG_REPLY
                reply_to = TLRPC.TL_messageReplyHeader().apply { flags = 16; forum_topic = true; reply_to_msg_id = key.topicId.toInt() }
                send_state = state
                random_id = if (id == 31) 5678L else id.toLong()
                attachPath = paths[index].path
                params = if (id == 31) hashMapOf("other" to "server") else hashMapOf("expressive_submission" to "one", "expressive_album_index" to index.toString())
            }
            val data = NativeByteBuffer(row.objectSize)
            val stmt = db.executeFast("REPLACE INTO $table VALUES(?, ?, ?, ?)")
            try {
                row.serializeToStream(data)
                stmt.bindInteger(1, id)
                stmt.bindLong(2, key.dialogId)
                stmt.bindInteger(3, state)
                stmt.bindByteBuffer(4, data)
                stmt.step()
                db.executeFast("REPLACE INTO randoms_v2 VALUES(?, ?, ?)").apply {
                    bindLong(1, row.random_id); bindInteger(2, id); bindLong(3, key.dialogId); step()
                }.dispose()
            } finally { stmt.dispose(); data.reuse() }
        }
        fun stored(id: Int, index: Int, token: String = "one", serverId: Int = 0) =
            hasStoredSubmission(db, key, token, id, index, 5678L, serverId)
        check(!stored(-1, 0))
        put(-1, 0, 1)
        check(stored(-1, 0) && !stored(-1, 1) && !stored(-1, 0, "other") && !stored(-2, 1))
        put(-2, 1, 1, scheduled = true)
        put(-3, 2, 2)
        check(stored(-2, 1) && !stored(-3, 2))
        val failedRow = DispatchEntry(2, localId = -3, randomId = -3L)
        fun failed(entry: DispatchEntry = failedRow, target: ChatKey = key, token: String = "one") =
            submissionFailure(db, target, token, entry) != null
        check(failed() && !failed(token = "other") && !failed(target = key.copy(dialogId = -9412)) && !failed(target = key.copy(topicId = 13)))
        check(!failed(failedRow.copy(index = 1)) && !failed(failedRow.copy(randomId = 33L)) && !failed(failedRow.copy(serverId = 31)))
        db.executeFast("INSERT INTO randoms_v2 VALUES(-4, -4, ${key.dialogId})").stepThis().dispose()
        check(!failed(DispatchEntry(0, localId = -1, randomId = -1L)) && !failed(DispatchEntry(3, localId = -4, randomId = -4L)))
        check(runBlocking { submissionFailures(key, "one", listOf(failedRow)) }.isEmpty()) // Signed out, even with a matching fixture row.
        val scheduled = DispatchEntry(1, localId = -2, randomId = -2L)
        check(!failed(scheduled))
        db.executeFast("UPDATE scheduled_messages_v2 SET send_state = 2 WHERE mid = -2").stepThis().dispose()
        val scheduledFailure = checkNotNull(submissionFailure(db, key, "one", scheduled))
        val ordinaryFailure = checkNotNull(submissionFailure(db, key, "one", failedRow))
        check(scheduledFailure == SubmissionFailure.Scheduled && ordinaryFailure == SubmissionFailure.Ordinary)
        val review = SubmissionReview(listOf(scheduled, failedRow))
        val hint = checkNotNull(review.hint(listOf(scheduledFailure)))
        check("定时发送失败" in hint && "消息上重试" !in hint)
        val mixedHint = checkNotNull(review.hint(listOf(scheduledFailure, ordinaryFailure)))
        check("1 项定时发送失败" in mixedHint && "1 项发送失败，请在会话里的那条消息上重试" in mixedHint)
        db.executeFast("UPDATE scheduled_messages_v2 SET send_state = 1 WHERE mid = -2").stepThis().dispose()
        db.executeFast("INSERT INTO randoms_v2 VALUES(-3, 31, ${key.dialogId})").stepThis().dispose()
        check(!failed()) // An error blob can outlive the remapping.
        db.executeFast("DELETE FROM randoms_v2 WHERE random_id = -3 AND mid = 31").stepThis().dispose()
        put(-3, 2, 1, scheduled = true)
        check(!failed()) // A second, in-flight row takes precedence.
        db.executeFast("DELETE FROM scheduled_messages_v2 WHERE mid = -3").stepThis().dispose()
        put(31, 3, 0)
        check(stored(-4, 3) && stored(-4, 3, serverId = 31))
        // Ordinary album responses replace the blob but can leave the random mapping at the negative id.
        db.executeFast("UPDATE randoms_v2 SET mid = -44 WHERE mid = 31").stepThis().dispose()
        check(!stored(-44, 3) && !stored(-45, 3, serverId = 31))
        check(stored(-44, 3, serverId = 31)) { "The matching ordinary receipt lost its local random mapping" }
        check(!hasStoredSubmission(db, key, "one", -44, 3, 1234L, 31))
        val partial = DraftAttachment(paths[0].path, paths[0].name, "audio/ogg", MediaKind.Voice, paths[0].length())
        val pending = LocalChatDraft("部分相册", submission = "partial", attachment = partial)
        runBlocking { store.beginSubmission(key, pending) }
        val queuedRow = TLRPC.TL_message().apply { id = -44; random_id = 44; out = true; dialog_id = key.dialogId; params = hashMapOf("expressive_submission" to "partial", "expressive_album_index" to "0") }
        check(store.checkpoint(key, "partial", listOf(queuedRow)))
        check(!runBlocking { store.endSubmission(key, "partial", failed = true) } && store.read(key).submission == "partial")
        check(runCatching { runBlocking { store.restoreUnsubmitted(key, "partial") } }.isFailure)
        runBlocking { store.nextDraft(key, "partial") }
        check(store.read(key).submission.isEmpty())
        val secret = ChatKey(key.account, DialogObject.makeEncryptedDialogId(9412))
        val text = TLRPC.TL_message_secret().apply {
            id = -51
            dialog_id = secret.dialogId
            random_id = 785L
            out = true
            send_state = 1
            from_id = TLRPC.TL_peerUser().apply { user_id = 4 }
            peer_id = TLRPC.TL_peerUser().apply { user_id = 5 }
            media = TLRPC.TL_messageMediaEmpty()
            message = "密聊纯文字"
            attachPath = ""
            params = hashMapOf("expressive_submission" to "secret")
        }
        fun putSecret() {
            val blob = NativeByteBuffer(text.objectSize)
            val stmt = db.executeFast("REPLACE INTO messages_v2 VALUES(-51, ?, ?, ?)")
            try {
                text.serializeToStream(blob)
                stmt.bindLong(1, secret.dialogId)
                stmt.bindInteger(2, text.send_state)
                stmt.bindByteBuffer(3, blob)
                stmt.step()
            } finally { stmt.dispose(); blob.reuse() }
        }
        putSecret()
        check(hasStoredSubmission(db, secret, "secret", -51, null, 785L, 0))
        check(!hasStoredSubmission(db, secret, "other", -51, null, 785L, 0))
        db.executeFast("INSERT INTO randoms_v2 VALUES(785, -51, ${secret.dialogId})").stepThis().dispose()
        val secretDraft = LocalChatDraft(text.message, submission = "secret", noHistory = true)
        runBlocking { store.beginSubmission(secret, secretDraft) }
        check(store.checkpoint(secret, "secret", listOf(text)))
        val entry = store.dispatchEntries(secret, "secret").single()
        db.executeFast("UPDATE messages_v2 SET send_state = 2 WHERE mid = -51").stepThis().dispose()
        check(failed(entry, secret, "secret"))
        check(store.recovery(secret, "secret").hint(listOf(SubmissionFailure.Ordinary))?.contains("请在会话里的那条消息上重试") == true && store.read(secret) == secretDraft)
        text.send_state = 0
        putSecret()
        check(!failed(entry, secret, "secret"))
        store.recordReceipt(secret, "secret", arrayOf(-51, -51, text, secret.dialogId, 0L, 0, false))
        check(store.dispatchEntries(secret, "secret").single().serverId == -51)
        check(hasStoredSubmission(db, secret, "secret", -51, -1, 785L, -51))
        check(!hasStoredSubmission(db, secret, "secret", -51, -1, 786L, -51))
        check(runBlocking { store.endSubmission(secret, "secret", failed = false) })
        val uploads = queuedAttachmentPaths(db, key.account.userId)
        check(uploads == paths.take(3).map { it.path }.toSet())
        store.pruneUnreferencedAttachments(System.currentTimeMillis() + COPY_LIFETIME_MS, nativePaths = uploads + File(folder, "draft.txt").absolutePath)
        check(paths.take(3).all { it.isFile } && !paths.last().exists())
    } finally { db.close(); dbFile.delete() }
}
