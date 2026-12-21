package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import org.telegram.messenger.MessageObject
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import java.io.File

/** No real account, draft storage, sender or networking. Uses the production action and viewer components. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun ReadOnlyDialogsCheck.checkMediaBusiness(activity: Activity) {
    fun progress(text: String) = sendStatus(0, Bundle().apply { putString("stream", "Business: $text\n") })
    val key = ChatKey(DialogAccount(0, 101, 77), -77)
    val prefs = targetContext.getSharedPreferences("expressive-business-check", Context.MODE_PRIVATE)
    prefs.edit().clear().commit()
    val store = ChatDraftStore(prefs)
    val originalAccount = UserConfig.selectedAccount
    val folder = File(targetContext.cacheDir, "expressive-media-check").apply { mkdirs() }
    val image = File(folder, "sample.png")
    val video = File(folder, "sample.mp4")
    context.assets.open("expressive-local-video.mp4").use { input -> video.outputStream().use { input.copyTo(it) } }
    val bitmap = Bitmap.createBitmap(640, 400, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(android.graphics.Color.rgb(103, 80, 164))
    image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
    val imageBytes = image.readBytes()
    val rotatedFile = File(folder, "rotated.jpg")
    val rotatedSource = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
    rotatedFile.outputStream().use { rotatedSource.compress(Bitmap.CompressFormat.JPEG, 95, it) }; rotatedSource.recycle()
    android.media.ExifInterface(rotatedFile.absolutePath).apply {
        setAttribute(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_ROTATE_90.toString()); saveAttributes()
    }
    val oriented = checkNotNull(decodeCachedImage(rotatedFile))
    check(oriented.width == 100 && oriented.height == 200); oriented.recycle()
    var native = NativeDraft("原生草稿 👋", 0, "v1")
    var restriction: String? = null
    var sends = 0
    var retries = 0
    var rejectBeforeDispatch = false
    val business = ChatBusiness({ native }, { restriction }, { submitted, token, expected ->
        check(token.isNotEmpty() && submitted.submission == token && expected == native)
        if (rejectBeforeDispatch) throw NotSubmitted("回复源不可用")
        sends++
    }, { retries++ })
    val owner = object : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    runOnMainSync { owner.registry.currentState = Lifecycle.State.CREATED }
    fun capture(name: String) {
        settle()
        val shot = checkNotNull(uiAutomation.takeScreenshot())
        File(targetContext.filesDir, "business-$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }; shot.recycle()
    }
    try {
        progress("B4 media preflight: ordinary photo, long photo and ultra-long photo in a no-file chat")
        check(photoQuality(640, 400, files = false) == PhotoQuality.Standard)
        check(photoQuality(1080, 4800, files = false) == PhotoQuality.Sharp)
        check(photoQuality(1080, 12000, files = false) == PhotoQuality.Original)
        check(photoSendProblem(PhotoQuality.Original, files = false)?.contains("不能发文件") == true)
        val preflightNormal = DraftAttachment("/preflight-normal.png", "normal.png", "image/png", MediaKind.Photo, 1)
        val preflightLong = preflightNormal.copy(path = "/preflight-long.png", name = "long.png")
        val preflight = reviewPhotos(listOf(preflightNormal, preflightLong), files = false, qualities = mapOf(
        preflightNormal.path to PhotoQuality.Standard,
        preflightLong.path to PhotoQuality.Original
        ))
        check(preflight.blockingReason?.startsWith("第 2 个附件的") == true)
        progress("opening a chat must not publish a restored draft or typing status")
        val syncs = mutableListOf<String>()
        val typing = mutableListOf<Boolean>()
        val events = NotificationCenter(key.account.slot)
        var directToken = ""
        var committed = false
        val probe = ChatBusiness({ native }, { null }, { _, token, _ -> directToken = token }, {},
            syncNativeDraft = { text, _ -> syncs.add(text) }, notifications = events, verifyHandoff = { _, proof -> committed && proof.complete })
        var probeRows by mutableStateOf(emptyList<CachedMessage>())
        var scheduledLoads = 0
        val scheduled = ScheduledMessagesProvider(load = { scheduledLoads++; emptyList() })
        fun showComposer() = runOnMainSync {
            checkNotNull(composeView(activity.window.decorView)).setContent {
                MaterialExpressiveTheme {
                    Column(Modifier.fillMaxSize().systemBarsPadding()) {
                        CachedChatBody(key, Result.success(probeRows), store, business = probe, scheduledProvider = scheduled,
                            onTypingActivity = { typing.add(it) }, onRefresh = {})
                    }
                }
            }
        }
        fun closeComposer() = runOnMainSync { checkNotNull(composeView(activity.window.decorView)).setContent {} }
        if (!skipVideoForEmulator) {
            progress("local video: switching account with the same file and id must discard the previous player")
            val row = CachedMessage(22, "video", 1, false, true, source = TLRPC.TL_message(),
                media = CachedMedia(MediaKind.Video, "local", file = video))
            var slot by mutableIntStateOf(0)
            runOnMainSync {
                checkNotNull(composeView(activity.window.decorView)).setContent {
                    MaterialExpressiveTheme { Column(Modifier.fillMaxSize().systemBarsPadding()) {
                        Text("slot $slot")
                        ExpressiveExoVideo(slot, row, active = true, modifier = Modifier.width(380.dp))
                    } }
                }
            }
            await("first player") { has("播放视频") }
            tap("播放视频"); await("active player") { has("暂停播放") }
            runOnMainSync { slot = 1 }
            await("second account") { has("slot 1") }
            settle()
            check(has("播放视频") && !has("暂停播放") && !has("继续播放")) { "Same-file player survived the account change" }
            closeComposer(); settle()
        }
        store.write(key, LocalChatDraft("本机未发送"))
        showComposer()
        await("restored local draft") { nodes().any { it.text?.toString() == "本机未发送" } }
        closeComposer(); settle()
        check(syncs.isEmpty() && typing.isEmpty()) { "Passive open triggered sync=$syncs typing=$typing" }
        progress("direct send: returning from dispatch without a matching row must retain the draft")
        store.write(key, LocalChatDraft(native.text))
        showComposer()
        await("direct send action") { hasDescription("发送") }
        tapDescription("发送")
        await("direct dispatch returned") { directToken.isNotEmpty() }
        settle()
        val pending = store.read(key)
        check(pending.submission == directToken && pending.text == native.text) { "Direct send unlocked without a local handoff" }
        closeComposer(); settle()
        progress("unconfirmed direct send: another device's outgoing message is not an acknowledgement")
        showComposer()
        await("pending draft restored") { nodes().any { it.text?.toString() == pending.text } }
        runOnMainSync { probeRows = listOf(CachedMessage(31, "另一台设备发出", 20, true, true)) }
        settle()
        check(store.read(key).submission == pending.submission) { "Unrelated outgoing row unlocked the composer" }
        check(has("保留提交副本，写新草稿"))
        runOnMainSync {
            val source = TLRPC.TL_message().apply { params = hashMapOf("expressive_submission" to directToken) }
            probeRows = listOf(CachedMessage(-33, pending.text, 21, true, true, source = source, sendState = 2))
        }
        settle()
        check(store.read(key).submission == directToken) { "A failed row unlocked the composer" }
        runOnMainSync {
            val source = TLRPC.TL_message().apply { params = hashMapOf("expressive_submission" to pending.submission) }
            probeRows = listOf(CachedMessage(-33, pending.text, 21, true, true, source = source, sendState = 1))
        }
        settle()
        check(store.read(key).submission == directToken) { "Memory-only SENDING row consumed the draft" }
        check(runCatching { store.restoreUnsubmitted(key, directToken) }.isFailure)
        runOnMainSync { committed = true; probeRows = probeRows.map { it.copy(date = 22) } }
        await("matching handoff unlocks composer") { store.read(key).submission.isEmpty() && searchText().isEmpty() }
        closeComposer(); settle()
        progress("isolated native queue: scheduled album needs both distinct items and the right dialog")
        val photo = DraftAttachment(image.path, image.name, "image/png", MediaKind.Photo, image.length())
        val album = LocalChatDraft("相册", submission = "scheduled-album").withAttachments(listOf(photo, photo.copy(name = "2.png")))
        store.write(key, album)
        showComposer()
        await("legacy album lock") { has("核对附件，写新草稿") }
        check(!has("没有发出，放回输入框"))
        tap("核对附件，写新草稿")
        await("review the actual files before giving up the draft") {
            has("放弃这 2 个待核对附件？") && has("2. 2.png") && has("放弃附件，写新草稿")
        }
        tap("保留原稿")
        await("dismissal keeps the pending album") { !has("放弃附件，写新草稿") && has("核对附件，写新草稿") }
        check(store.read(key).sameContent(album) && store.submittedCopies(key).isEmpty())
        fun queued(id: Int, dialog: Long = key.dialogId, slot: Int = key.account.slot, index: Int = if (id == -55) 0 else 1) = runOnMainSync {
            val message = TLRPC.TL_message().apply {
                this.id = id; dialog_id = dialog; out = true; send_state = 1; message = "本机入队"
                peer_id = TLRPC.TL_peerChannel().apply { channel_id = -dialog }
                params = hashMapOf("expressive_submission" to album.submission, "expressive_album_index" to index.toString())
            }
            val row = MessageObject(slot, message, false, false)
            events.postNotificationName(NotificationCenter.didReceiveNewMessages, dialog, arrayListOf(row), true, 1)
        }
        queued(-55); queued(-55); queued(-56, -88); queued(-56, slot = 1)
        queued(23, index = 0)
        settle()
        check(store.read(key).submission == album.submission) { "A remapped album item unlocked both slots" }
        runOnMainSync {
            events.postNotificationName(NotificationCenter.messageSendError, -55)
            events.postNotificationName(NotificationCenter.messageSendError, 23)
        }
        queued(-56)
        settle()
        check(store.read(key).submission == album.submission) { "Failed album member remained counted" }
        runOnMainSync { events.postNotificationName(NotificationCenter.messagesDeleted, arrayListOf(-56), 77L, true) }
        queued(-55)
        settle()
        check(store.read(key).submission == album.submission) { "Cancelled album member remained counted" }
        queued(-56)
        progress("album: id remap, failure and cancellation cannot complete a partial handoff")
        await("scheduled album handoff") { store.read(key).submission.isEmpty() && store.read(key).allAttachments.isEmpty() }
        settle()
        val beforeAck = scheduledLoads
        fun ack() = runOnMainSync {
            events.postNotificationName(NotificationCenter.messageReceivedByServer, -56, 23, null, key.dialogId, 0L, 0, true)
        }
        ack()
        await("refresh scheduled queue after server acknowledgement") { scheduledLoads > beforeAck }
        closeComposer(); settle()
        val afterClose = scheduledLoads
        ack(); settle()
        check(scheduledLoads == afterClose)
        progress("reopen damaged album: long journal and conflicting handoff keep a usable review")
        runOnMainSync { committed = false; probeRows = emptyList() }
        val marker = "${key.storageKey}:handoff"
        val journal = "${key.storageKey}:dispatch"
        val conflicted = album.copy(submission = "partial", nextText = "下一条")
        store.beginSubmission(key, conflicted)
        val attempted = TLRPC.TL_message().apply {
            id = -58; dialog_id = key.dialogId; out = true; random_id = 58L
            params = hashMapOf("expressive_submission" to "partial", "expressive_album_index" to "0")
        }
        check(store.checkpoint(key, "partial", listOf(attempted)))
        check(prefs.edit().putString(marker, "previous-token").commit())
        showComposer()
        await("stale handoff survives reopen") { has("核对附件，写新草稿") }
        check(prefs.getString(marker, null) == "previous-token" && store.read(key).sameContent(conflicted))
        closeComposer(); settle()
        val damaged = conflicted.copy(submission = "truncated").withAttachments(List(10) {
            photo.copy(name = "附件$it-" + "长文件名".repeat(40) + ".png")
        })
        store.beginSubmission(key, damaged)
        val truncated = checkNotNull(prefs.getString(journal, null)).dropLast(2)
        check(prefs.edit().putString(journal, truncated).commit())
        showComposer()
        await("truncated journal still permits review") { has("核对附件，写新草稿") }
        check(nodes().none { it.text?.contains("truncated") == true })
        tap("核对附件，写新草稿")
        await("all pending files require confirmation") { has("放弃这 10 个待核对附件？") && has("放弃附件，写新草稿") }
        tap("放弃附件，写新草稿")
        await("explicit discard retains later input") { store.read(key).submission.isEmpty() && searchText() == "下一条" }
        check(store.read(key).allAttachments.isEmpty() && !prefs.contains(journal) && directToken == pending.submission)
        closeComposer(); settle()
        prefs.edit().clear().commit()
        progress("draft snapshot, conflict, permission, handoff persistence and duplicate prevention")
        val nativeTl = TLRPC.TL_draftMessage().apply { message = "native"; date = 5 }
        val snapshot = nativeDraftSnapshot(nativeTl)
        check(snapshot.text == "native" && snapshot.simple && snapshot.token.isNotBlank())
        nativeTl.entities.add(TLRPC.TL_messageEntityBold().apply { offset = 0; length = 2 })
        check(!nativeDraftSnapshot(nativeTl).simple)
        check(mergeNativeDraft(LocalChatDraft("本机"), native).text == "本机\n\n原生草稿 👋")
        check(runCatching { mergeNativeDraft(LocalChatDraft("本机", 5), native.copy(replyId = 9)) }.isFailure)
        check(runCatching { mergeNativeDraft(LocalChatDraft("x".repeat(4096)), native) }.isFailure)
        check(runCatching { mergeNativeDraft(LocalChatDraft(), native.copy(simple = false)) }.isFailure)
        check(nativeSendRestriction(key) != null) { "Signed-out identity was allowed to send" }
        val plain = textSendParams(key, LocalChatDraft("text"), null, null, "probe")
        // P1-2: link previews are on by default and can be disabled per send.
        check(plain.peer == -77L && plain.message == "text" && plain.notify && plain.searchLinks && plain.replyToMsg == null && plain.scheduleDate == 0)
        check(!textSendParams(key, LocalChatDraft("text"), null, null, "probe-np", SendOptions(linkPreview = false)).searchLinks)
        check(plain.params["expressive_submission"] == "probe")
        val top = TLRPC.TL_messageService().apply { id = 10; action = TLRPC.TL_messageActionTopicCreate().apply { title = "话题" }; peer_id = TLRPC.TL_peerChannel().apply { channel_id = 77 } }
        val reply = TLRPC.TL_message().apply { id = 11; message = "reply"; peer_id = top.peer_id }
        val threaded = textSendParams(key.copy(topicId = 10), LocalChatDraft("reply", 11), reply, top, "probe2")
        check(threaded.replyToTopMsg.isTopicMainMessage && threaded.replyToTopMsg.id == 10 && threaded.replyToMsg.id == 11)
        check(runCatching { textSendParams(key.copy(topicId = 20), LocalChatDraft("bad"), null, top, "probe") }.isFailure)
        check(runCatching { textSendParams(key, LocalChatDraft("bad", 19), reply, null, "probe") }.isFailure)
        runBlocking {
            val draft = LocalChatDraft("原生草稿 👋")
            store.write(key, draft)
            restriction = "权限已撤销"
            check(runCatching { submitChatDraft(key, native, draft, store, business) }.isFailure)
            restriction = null
            check(runCatching { submitChatDraft(key, native.copy(token = "old"), draft, store, business) }.isFailure)
            check(runCatching { submitChatDraft(key, native, draft.copy(text = "conflict"), store, business) }.isFailure)
            val stale = draft.copy(entitySpans = listOf(ComposerEntitySpan(0, 2, ComposerFormatStyle.Bold)))
            check(runCatching { submitChatDraft(key, native, stale, store, business) }.isFailure)
            check(sends == 0 && store.read(key).submission.isEmpty())
            rejectBeforeDispatch = true
            check(runCatching { submitChatDraft(key, native, draft, store, business) }.isFailure)
            check(store.read(key) == draft && sends == 0)
            rejectBeforeDispatch = false
            val interrupted = ChatBusiness({ native }, { null }, { _, _, _ -> throw CancellationException("interrupted") }, {})
            check(runCatching { submitChatDraft(key, native, draft, store, interrupted) }.exceptionOrNull() is CancellationException)
            val uncertain = ChatDraftStore(prefs).read(key)
            check(uncertain.submission.isNotBlank() && uncertain.text == draft.text)
            check(runCatching { submitChatDraft(key, native, draft, store, business) }.isFailure && sends == 0)
            store.nextDraft(key, uncertain.submission)
            progress("interrupted dispatch survives reopen and cannot be sent again automatically")
            store.write(key, draft.copy(anchor = 32, offset = 17))
            val submitted = submitChatDraft(key, native, draft, store, business)
            check(submitted.anchor == 32 && submitted.offset == 17)
            check(sends == 1 && submitted.text == draft.text && submitted.submission.isNotBlank())
            check(runCatching { submitChatDraft(key, native, draft, store, business) }.isFailure && sends == 1)
            val reopened = ChatDraftStore(prefs)
            check(reopened.read(key) == submitted)
            check(runCatching { reopened.nextDraft(key, "unrelated") }.isFailure)
            check(reopened.read(key) == submitted)
            check(reopened.nextDraft(key, submitted.submission).text.isEmpty())
            check(prefs.all.keys.any { it.contains(":sent:${submitted.submission}") })
            check(store.read(key.copy(account = key.account.copy(loginTime = 88))) == LocalChatDraft())
        }
        sends = 0; prefs.edit().clear().commit()
        progress("same UI: native draft import, cancel, stale confirmation, send once and original-message retry")
        val failed = CachedMessage(-5, "失败样本", 1700000000, true, true,
            source = TLRPC.TL_message().apply { id = -5; dialog_id = key.dialogId; random_id = 75; params = hashMapOf("expressive_submission" to "fixture") }, sendState = 2)
        runOnMainSync {
            checkNotNull(composeView(activity.window.decorView)).setContent {
                MaterialExpressiveTheme {
                    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                        CachedChatBody(key, Result.success(listOf(failed)), store, business = business, confirmBeforeSend = true, onRefresh = {})
                    }
                }
            }
        }
        await("tools button") { hasDescription("附件与工具") }
        tapDescription("附件与工具")
        await("native draft entry") { has("原生草稿") }
        progress("open native draft")
        tap("原生草稿"); await("native text preview") { has("原生草稿 👋") }
        tap("复制到本机"); await("native copied locally") { searchText() == "原生草稿 👋" }
        check(native.token == "v1")
        uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply { flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        check(nodes().first { it.className == "android.widget.EditText" }.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        if (skipImeForEmulator) {
            progress("keyboard geometry SKIPPED (ime=known-mumu-no-keyboard-window)")
            settle()
        } else {
            await("business keyboard visible") { uiAutomation.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
            settle()
            val keyboard = android.graphics.Rect().also { uiAutomation.windows.first { window -> window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }.getBoundsInScreen(it) }
            for (node in nodes().filter { it.className == "android.widget.EditText" || it.contentDescription?.toString() == "发送" }) {
                val bounds = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                check(bounds.height() > 0 && bounds.bottom <= keyboard.top) { "Business action hidden by keyboard: $bounds / $keyboard" }
            }
            capture("keyboard")
            sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            await("business keyboard hidden") { uiAutomation.windows.none { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
        }
        check(store.read(key).text == native.text)
        progress("cancel send review")
        tapDescription("发送"); await("send review") { has("确认发送") }
        tap("取消"); check(sends == 0)
        progress("reject stale native draft")
        tapDescription("发送"); await("second review") { has("确认发送") }
        native = native.copy(token = "v2")
        tap("确认发送"); await("stale native draft rejected") { has("原生草稿已变化，请重新核对。") }
        check(sends == 0 && store.read(key).submission.isEmpty())
        progress("submit once")
        tapDescription("发送"); await("final review") { has("确认发送") }
        capture("send-review")
        tap("确认发送"); await("submission recorded and review closed") { store.read(key).submission.isNotEmpty() && !has("确认发送") && has("保留提交副本，写新草稿") }
        check(sends == 1 && store.read(key).text == native.text)
        capture("submitted")
        tap("保留提交副本，写新草稿"); await("new draft blank") { searchText().isEmpty() }
        if (!has("提交副本")) {
            tapDescription("附件与工具")
            await("submitted copies tool") { has("提交副本") }
        }
        tap("提交副本"); await("archived copy visible") { has("原生草稿 👋") }
        tap("关闭"); await("archive dialog closed") { !has("关闭") }
        tap("重试原消息"); await("same original retry callback") { retries == 1 }
        check(sends == 1)
        progress("viewer: image zoom, album navigation, video prepare/seek/pause, lifecycle, missing/corrupt file retry")
        val source = TLRPC.TL_message().apply { grouped_id = 7; message = "相册说明" }
        val rows = listOf(
            CachedMessage(1, "相册说明", 1, false, true, source = source, media = CachedMedia(MediaKind.Photo, "相册图片 1", file = image, image = image)),
            CachedMessage(2, "相册说明", 2, false, true, source = source, media = CachedMedia(MediaKind.Video, "本机视频 2", file = video)),
            CachedMessage(3, "other", 3, false, true, media = CachedMedia(MediaKind.Photo, "other", file = image, image = image))
        )
        // P2-B3: photos / videos page through every loaded visual item of the chat, not only the album.
        check(viewerItems(rows, 1).map { it.id } == listOf(1, 2, 3))
        check(viewerItems(rows, 3).map { it.id } == listOf(1, 2, 3) && viewerItems(rows, 99).isEmpty())
        var opened by mutableStateOf(true)
        var hostActive by mutableStateOf(true)
        var viewed by mutableStateOf(rows)
        runOnMainSync {
            owner.registry.currentState = Lifecycle.State.RESUMED
            checkNotNull(composeView(activity.window.decorView)).setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalChatMediaActive provides hostActive) {
                    MaterialExpressiveTheme {
                        Column(Modifier.fillMaxSize().systemBarsPadding()) {
                            Text("查看器已返回，草稿仍在")
                            TextButton(onClick = { opened = true }) { Text("重开查看器") }
                            if (opened) LocalMediaViewer(viewed, 1) { opened = false }
                        }
                    }
                }
            }
        }
        await("full image") { nodes().any { it.contentDescription?.toString() == "全屏本机图片" } }
        tap("放大"); await("zoom button") { has("2×") }
        tap("适合屏幕"); await("zoom reset") { has("1×") }
        capture("image")
        // Real (server-backed) video rows play through ExpressiveExoVideo since P2-B3.
        // On short landscape screens (e.g. a 1600px-tall tablet) its controls sit below the fold of the viewer's
        // scrollable column, outside the accessibility tree; scroll down while waiting, as a user would. Only the
        // vertical column offers ACTION_SCROLL_DOWN, so the horizontal media pager is not paged by mistake.
        fun scrollViewerDown() {
            val scrollDown = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
            nodes().firstOrNull { n -> n.actionList.any { it.id == scrollDown } }?.performAction(scrollDown)
        }
        fun awaitControl(label: String, text: String) = await(label) { has(text) || run { scrollViewerDown(); false } }
        tap("下一项"); awaitControl("local video", "播放视频")
        if (!skipVideoForEmulator) {
        tap("播放视频"); awaitControl("video starts", "暂停播放")
        tap("暂停播放"); awaitControl("video pauses", "继续播放")
        val slider = nodes().first { it.contentDescription?.toString() == "播放进度" }
        val beforeSeek = slider.rangeInfo.current
        check(slider.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) { "Cannot seek with accessible slider" }
        await("seek changed playback position") { nodes().firstOrNull { it.contentDescription?.toString() == "播放进度" }?.rangeInfo?.current?.let { it > beforeSeek } == true }
        settle(); capture("video")
        val resume = nodes().first { it.text?.toString() == "继续播放" }
        val button = generateSequence(resume) { it.parent }.first { it.isClickable }
        check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        awaitControl("video resumes", "暂停播放")
        runOnMainSync { owner.registry.currentState = Lifecycle.State.STARTED }
        awaitControl("lifecycle pause", "继续播放")
        tap("继续播放")
        check(has("继续播放") && !has("暂停播放")) { "Video restarted while the host was paused" }
        runOnMainSync { owner.registry.currentState = Lifecycle.State.RESUMED }
        settle()
        check(has("继续播放") && !has("暂停播放"))
        video.delete()
        tap("继续播放"); awaitControl("missing video retry", "重试播放")
        context.assets.open("expressive-local-video.mp4").use { input -> video.outputStream().use { input.copyTo(it) } }
        tap("重试播放"); awaitControl("restored video plays", "暂停播放")
        } else {
            progress("BLOCKED API21 video playback: mediaserver goldfish_dma_write SIGSEGV; explicit test-only skip, see saved native crash evidence")
            capture("video")
        }
        tap("上一项"); await("return to image") { has("相册图片 1") }
        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        await("back closes viewer only") { !has("关闭查看器") && has("查看器已返回，草稿仍在") }
        image.writeBytes(byteArrayOf(1, 2, 3))
        tap("重开查看器"); await("corrupt image retry") { has("重新读取图片") }
        capture("missing")
        image.writeBytes(imageBytes)
        tap("重新读取图片"); await("restored image") { nodes().any { it.contentDescription?.toString() == "全屏本机图片" } }
        runOnMainSync { hostActive = false }
        settle()
        check(has("关闭查看器")) { "The picture is gone after a look at another app" }
        runOnMainSync { hostActive = true; viewed = listOf(rows[0].copy(secretMediaTtlSeconds = 60)) }
        settle()
        check(has("关闭查看器"))
        runOnMainSync { hostActive = false }
        await("timed media does not stay open") { !has("关闭查看器") && has("查看器已返回，草稿仍在") }
        check(UserConfig.selectedAccount == originalAccount)
        store.retainAccounts(emptyList()); check(prefs.all.isEmpty())
        progress("PASS: ${if (skipVideoForEmulator) "image viewer (video BLOCKED)" else "file-only viewer"}${if (skipImeForEmulator) ", keyboard geometry SKIPPED" else ""} and isolated business callbacks; real server sending NOT executed")
    } catch (error: Exception) {
        capture("failure")
        throw error
    } finally {
        runOnMainSync { owner.registry.currentState = Lifecycle.State.DESTROYED; checkNotNull(composeView(activity.window.decorView)).setContent { Text("检查完成") } }
        store.flush(); prefs.edit().clear().commit()
        folder.listFiles()?.forEach { it.delete() }; folder.delete()
    }
}
