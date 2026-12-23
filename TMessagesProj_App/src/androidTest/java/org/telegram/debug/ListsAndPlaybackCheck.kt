package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.telegram.messenger.FileLoader
import org.telegram.messenger.MediaController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// The chat list, recording and playback in everyday use. Like the repairs of the audit, this is for a signed-out device, and
// nothing is asked of an account.

/** Silence will do: what matters is that it ends. */
private fun silence(file: File, ms: Int): File {
    val size = 8 * ms * 2 // 8 kHz, one channel, 16 bits
    val sound = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
    sound.put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
    sound.putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
    sound.put("data".toByteArray()).putInt(size)
    file.writeBytes(sound.array())
    return file
}

// ---- The chat list ----
internal fun checkServiceTexts() {
    fun text(action: TLRPC.MessageAction) = serviceMessageText(0, TLRPC.TL_messageService().apply {
        id = 5
        date = 1_700_000_000
        dialog_id = 7
        peer_id = TLRPC.TL_peerUser().apply { user_id = 7 }
        from_id = TLRPC.TL_peerUser().apply { user_id = 7 }
        this.action = action
    })
    val texts = listOf(
        text(TLRPC.TL_messageActionPhoneCall().apply { reason = TLRPC.TL_phoneCallDiscardReasonMissed() }),
        text(TLRPC.TL_messageActionContactSignUp()),
        text(TLRPC.TL_messageActionHistoryClear()),
        text(TLRPC.TL_messageActionPinMessage())
    )
    check(texts.none { it.isBlank() || it == "系统通知" } && texts.toSet().size == texts.size) { "The service messages say $texts" }
}

/** The history of a channel or a public group belongs to everybody, so it can only be cleared here. */
internal fun checkClearedHistory() {
    fun channel(build: TLRPC.Chat.() -> Unit) = clearsCacheOnly(TLRPC.TL_channel().apply(build))
    check(channel { } && channel { megagroup = true; username = "somewhere" })
    check(!channel { megagroup = true } && !clearsCacheOnly(TLRPC.TL_chat()) && !clearsCacheOnly(null))
}

// ---- Mentions and reactions of an open chat ----
internal fun ReadOnlyDialogsCheck.checkUnreadJumps(activity: Activity) {
    val counts = hashMapOf(UnreadJump.Mention to 2, UnreadJump.Reaction to 0)
    val waiting = ArrayDeque(listOf(41, 44))
    val gone = Collections.synchronizedList(ArrayList<Int>())
    val screen = ChatScreenState()
    val delayed = kotlinx.coroutines.CompletableDeferred<Unit>()
    val release = kotlinx.coroutines.CompletableDeferred<Unit>()
    val returned = kotlinx.coroutines.CompletableDeferred<Unit>()
    val notes = Collections.synchronizedList(ArrayList<String>())
    fun count(kind: UnreadJump, value: Int) = runOnMainSync {
        counts[kind] = value
        NotificationCenter.getInstance(0).postNotificationName(NotificationCenter.dialogsNeedReload)
    }
    val jumps = UnreadJumps(
        count = { counts.getValue(it) },
        next = { kind ->
            if (kind == UnreadJump.Reaction) {
                delayed.complete(Unit)
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
                returned.complete(Unit)
                UnreadJumpTarget(99)
            } else waiting.removeFirstOrNull()?.let { UnreadJumpTarget(it) } ?: error("网络超时，请稍后重试。")
        },
        clear = { kind -> counts[kind] = 0; NotificationCenter.getInstance(0).postNotificationName(NotificationCenter.dialogsNeedReload) }
    )
    show(activity) {
        Text("会话")
        UnreadJumpButtons(ChatKey(DialogAccount(0, 101, 78), -9310), screen, {}, { notes += it }, jumps) { gone += it.id }
    }
    await("a button for mentions only") { hasDescription("跳到提到你的消息，还有 2 条") && nodes().none { it.contentDescription?.contains("新回应") == true } }
    tapDescription("跳到提到你的消息，还有 2 条")
    await("the first one") { gone.toList() == listOf(41) && onMain { screen.jump == null } }
    count(UnreadJump.Mention, 1)
    await("one is left") { hasDescription("跳到提到你的消息，还有 1 条") }
    tapDescription("跳到提到你的消息，还有 1 条")
    await("the next one") { gone.toList() == listOf(41, 44) }
    tapDescription("跳到提到你的消息，还有 1 条")
    await("a failure is told") { notes.size == 1 }
    check(gone.size == 2)

    count(UnreadJump.Reaction, 3)
    await("a button for reactions as well") { hasDescription("跳到新回应，还有 3 条") }
    val latest = ChatJump(0, fromSearch = false)
    try {
        tapDescription("跳到新回应，还有 3 条")
        await("unread lookup outstanding") { delayed.isCompleted }
        runOnMainSync { screen.replaceJump(latest) }
    } finally { release.complete(Unit) }
    await("late unread response") { returned.isCompleted }
    settle()
    check(gone.toList() == listOf(41, 44) && notes.size == 1 && onMain { screen.jump === latest })
    val button = generateSequence(nodes().first { it.contentDescription?.toString() == "跳到新回应，还有 3 条" }) { it.parent }.first { it.isLongClickable }
    check(button.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
    await("the menu") { has("全部标为已读") }
    tap("全部标为已读")
    await("all reactions are read") { nodes().none { it.contentDescription?.contains("新回应") == true } }
    check(counts[UnreadJump.Mention] == 1 && hasDescription("跳到提到你的消息，还有 1 条")) { "The mentions went with them" }

    val cached = CachedMessage(51, "旧缓存", 1_700_000_000, true, true)
    val fresh = cached.copy(source = TLRPC.TL_message().apply {
        id = cached.id; out = true
        reactions = TLRPC.TL_messageReactions().apply {
            recent_reactions.add(TLRPC.TL_messagePeerReaction().apply {
                peer_id = TLRPC.TL_peerUser().apply { user_id = 7 }; unread = true; date = 1_700_000_100
            })
        }
    })
    val seenAt = Collections.synchronizedList(ArrayList<Long>())
    val position = androidx.compose.foundation.lazy.LazyListState()
    var settled by mutableStateOf(false)
    show(activity) {
        androidx.compose.foundation.lazy.LazyColumn(state = position) {
            item(key = cached.id) { Text(cached.text) }
        }
        SeenContentEffect(listOf(ChatDisplayItem.Single(cached)), position, settled, unreadFromJump = fresh) { rows ->
            if (rows.singleOrNull() === fresh) seenAt.add(SystemClock.uptimeMillis())
        }
    }
    await("cached message without reaction metadata") { has(cached.text) }
    SystemClock.sleep(SEEN_DWELL_MS + 100)
    check(seenAt.isEmpty())
    val start = SystemClock.uptimeMillis()
    runOnMainSync { settled = true }
    await("server-only reaction reported after dwell") { seenAt.size == 1 }
    SystemClock.sleep(SEEN_DWELL_MS)
    check(seenAt.single() - start >= SEEN_DWELL_MS)
}

// ---- Turning the device ----
internal fun ReadOnlyDialogsCheck.checkPanesKeepState(activity: Activity) {
    var windowClass by mutableStateOf(ExpressiveWindowClass.Compact)
    var chatOpen by mutableStateOf(false)
    var lists = 0
    var chats = 0
    show(activity) {
        ExpressiveAdaptiveShell(
            windowClass = windowClass, hasDetail = chatOpen, rail = { ExpressiveNavRail(HomeTab.Chats, {}, tabsEnabled = true) },
            listPane = { val number = remember { ++lists }; Text("列表 $number") },
            detailPane = { val number = remember { ++chats }; Text("会话 $number") }
        )
    }
    val turns = listOf(ExpressiveWindowClass.Medium, ExpressiveWindowClass.Expanded, ExpressiveWindowClass.Compact, ExpressiveWindowClass.Expanded, ExpressiveWindowClass.Medium)
    await("the list") { has("列表 1") }
    for (next in turns) {
        runOnMainSync { windowClass = next }
        settle()
        check(has("列表 1") && lists == 1) { "The list started over at $next" }
    }
    runOnMainSync { chatOpen = true }
    await("the chat") { has("会话 1") }
    for (next in turns.reversed()) {
        runOnMainSync { windowClass = next }
        settle()
        check(has("会话 1") && chats == 1) { "The chat started over at $next" }
    }
}

// ---- Recording ----
private class StillRecorder(override val file: File) : VoiceRecorderEngine {
    override val mime = "audio/ogg"
    override fun currentAmplitude() = 0.5f
    override fun stop(keepFile: Boolean): ByteArray? { silence(file, 500); return ByteArray(63) }
    override fun cancelQuick() { file.delete() }
}

internal fun ReadOnlyDialogsCheck.checkRecordingIsKept(activity: Activity, folder: File, store: ChatDraftStore) {
    val key = ChatKey(DialogAccount(0, 101, 80), 9311)
    /** The microphone is never asked for, and the files are those of this check. */
    val context = object : ContextWrapper(targetContext) {
        override fun checkPermission(permission: String, pid: Int, uid: Int) = PackageManager.PERMISSION_GRANTED
        override fun getFilesDir() = folder
    }
    val owner = object : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    val attached = Collections.synchronizedList(ArrayList<DraftAttachment>())
    val sentAtOnce = Collections.synchronizedList(ArrayList<Boolean>())
    var slowStart: CountDownLatch? = null
    var controller: VoiceRecorderController? = null
    var open by mutableStateOf(true)
    runOnMainSync { owner.registry.currentState = Lifecycle.State.RESUMED }
    show(activity) {
        Text("会话")
        if (open) CompositionLocalProvider(LocalLifecycleOwner provides owner) {
            val recorder = remember {
                VoiceRecorderController(context, key, store) { slowStart?.await(5, TimeUnit.SECONDS); StillRecorder(it) }.also { it.onVoiceReady = { voice, send -> attached += voice; sentAtOnce += send } }
            }
            controller = recorder
            VoiceRecorderEffects(recorder)
            ChatVoiceRecorderBar(recorder)
        }
    }
    val player = MediaController.getInstance()
    fun start() = runOnMainSync { checkNotNull(controller).requestAndStartRecording() }
    fun record() { start(); await("recording") { hasDescription("正在录音") } }
    fun files() = folder.walkTopDown().filter { it.name.startsWith("voice_") }.toList()
    fun verifyAttachment(count: Int) {
        // onVoiceReady publishes the attachment before addVoice clears the preview on the same main-thread turn.
        runOnMainSync {
            check(attached.size == count) { "Expected $count voice attachments, got ${attached.size}" }
            check(store.keptRecording(key) == null) { "Attached voice still has a saved preview" }
            check(checkNotNull(controller).recorded == null) { "Attached voice still has an in-memory preview" }
        }
        val voice = File(attached[count - 1].path)
        check(voice.isFile && voice.length() > 0L) { "Attached voice file is missing or empty" }
        check(voice.delete()) { "Could not remove the checked voice file" }
    }
    settle()

    record()
    check(player.isRecordingAudio) { "The sounds of the app would be in the recording" }
    keepShot("recording")
    runOnMainSync { open = false }
    await("kept when the chat is left") { store.keptRecording(key) != null }
    check(!player.isRecordingAudio)
    runOnMainSync { open = true }
    await("there again") { has("先不发") }
    keepShot("recorded")
    press("先不发")
    await("attached") { attached.size == 1 }
    verifyAttachment(1)

    record()
    runOnMainSync { owner.registry.currentState = Lifecycle.State.STARTED }
    await("kept when the app is left") { store.keptRecording(key) != null }
    runOnMainSync { owner.registry.currentState = Lifecycle.State.RESUMED }
    await("waits to be used") { has("先不发") }
    press("丢弃")
    await("thrown away") { store.keptRecording(key) == null && files().isEmpty() && !has("先不发") }

    record()
    press("取消")
    await("cancelled") { !hasDescription("正在录音") }
    settle()
    check(store.keptRecording(key) == null && files().isEmpty() && !has("先不发"))

    // A release while starting must stop the same engine even after a recomposition. Nothing was said by then.
    slowStart = CountDownLatch(1)
    runOnMainSync { checkNotNull(controller).apply { beginHold(); finishHold(350) } }
    settle()
    checkNotNull(slowStart).countDown()
    await("slow recorder stopped, and it says why nothing was sent") { has(VOICE_TOO_SHORT) && !player.isRecordingAudio && files().isEmpty() }
    settle()
    check(attached.size == 1 && store.keptRecording(key) == null && !hasDescription("正在录音"))

    // Letting go sends what was said, or puts it into the draft where every message is asked about.
    slowStart = null
    for (atOnce in listOf(true, false)) {
        val before = attached.size
        runOnMainSync { checkNotNull(controller).apply { sendOnRelease = atOnce; beginHold() } }
        await("held") { hasDescription("正在录音") }
        SystemClock.sleep(SHORTEST_VOICE_MS + 100)
        runOnMainSync { checkNotNull(controller).finishHold(SHORTEST_VOICE_MS + 100) }
        await("handed over when the button is let go") { attached.size == before + 1 && !player.isRecordingAudio }
        verifyAttachment(before + 1)
        check(sentAtOnce.last() == atOnce) { "Let go with $atOnce, but handed over with ${sentAtOnce.last()}" }
    }

    // The chat is left while the recorder is still on its way.
    slowStart = CountDownLatch(1)
    start()
    runOnMainSync { open = false }
    settle()
    checkNotNull(slowStart).countDown()
    await("a late start comes to nothing") { !player.isRecordingAudio }
    check(store.keptRecording(key) == null && files().isEmpty())

    // What else is attached stays.
    slowStart = null
    runOnMainSync { open = true }
    settle()
    runOnMainSync { checkNotNull(controller).occupied = true }
    start()
    settle()
    check(!hasDescription("正在录音") && !player.isRecordingAudio) { "A recording would replace what is attached" }
    check(has("上一条还没有发完，稍后再录。")) { "The button does nothing, and does not say why" }
    runOnMainSync { open = false; owner.registry.currentState = Lifecycle.State.DESTROYED }
}

// ---- Playing on ----
internal fun ReadOnlyDialogsCheck.checkPlaysOn(activity: Activity, folder: File) {
    val dialog = -9312L
    fun sound(id: Int, isVoice: Boolean, ms: Int = 700): CachedMessage {
        val file = silence(File(folder, "sound-$id.wav"), ms)
        val source = TLRPC.TL_message().apply {
            this.id = id
            date = 1_700_000_000 + id
            dialog_id = dialog
            peer_id = TLRPC.TL_peerChat().apply { chat_id = -dialog }
            from_id = TLRPC.TL_peerUser().apply { user_id = 7 }
            attachPath = file.absolutePath
            media = TLRPC.TL_messageMediaDocument().apply {
                document = TLRPC.TL_document().apply {
                    this.id = 9_312_000L + id
                    size = file.length()
                    mime_type = if (isVoice) "audio/ogg" else "audio/mpeg"
                    attributes.add(TLRPC.TL_documentAttributeAudio().apply { voice = isVoice; duration = ms / 1000.0; title = "曲目 $id" })
                }
            }
        }
        return CachedMessage(id, "", source.date, false, true, source = source, media = CachedMedia(if (isVoice) MediaKind.Voice else MediaKind.Audio, "声音 $id", file = file))
    }
    val player = MediaController.getInstance()
    val heard = Collections.synchronizedList(ArrayList<Int>())
    val observer = NotificationCenter.NotificationCenterDelegate { _, _, args -> heard += (args[0] as MessageObject).id }
    fun play(id: Int, rows: List<CachedMessage>) = runOnMainSync {
        heard.clear()
        playWithQueue(0, MessageObject(0, rows.first { it.id == id }.source, false, false), AudioQueue(0L).apply { messages = rows })
    }
    runOnMainSync { NotificationCenter.getInstance(0).addObserver(observer, NotificationCenter.messagePlayingDidStart) }
    show(activity) {
        ExpressiveAudioPlayerBar { _, _, _ -> }
        Text("会话")
    }
    try {
        play(2, listOf(sound(5, true), sound(4, false), sound(3, true), sound(2, true), sound(1, true)))
        await("voice messages up to the newest one") { heard.toList() == listOf(2, 3, 5) }
        await("then it is quiet") { player.playingMessageObject == null }

        play(13, listOf(sound(13, false, ms = 30_000), sound(12, false), sound(11, false), sound(10, true)))
        await("music can be skipped") { heard.toList() == listOf(13) && hasDescription("下一首") }
        val next = generateSequence(nodes().first { it.contentDescription?.toString() == "下一首" }) { it.parent }.first { it.isClickable }
        check(next.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        await("the other music of the chat") { heard.toList() == listOf(13, 12, 11) }
    } finally {
        runOnMainSync {
            NotificationCenter.getInstance(0).removeObserver(observer, NotificationCenter.messagePlayingDidStart)
            player.cleanupPlayer(true, true)
        }
    }
}

// ---- Streamed video ----
internal fun ReadOnlyDialogsCheck.checkStreamEndsWithPlayer(activity: Activity) {
    val document = TLRPC.TL_document().apply {
        id = 9_313_000
        access_hash = 1
        dc_id = 2
        size = 5_000_000
        mime_type = "video/mp4"
        file_reference = ByteArray(0)
        attributes.add(TLRPC.TL_documentAttributeVideo().apply { w = 640; h = 360; duration = 10.0; supports_streaming = true })
    }
    val source = TLRPC.TL_message().apply {
        id = 31
        dialog_id = -9313
        peer_id = TLRPC.TL_peerChat().apply { chat_id = 9313 }
        from_id = TLRPC.TL_peerUser().apply { user_id = 7 }
        media = TLRPC.TL_messageMediaDocument().apply { this.document = document }
    }
    val row = CachedMessage(31, "", 1, false, true, source = source, media = CachedMedia(MediaKind.Video, "video"))
    val loader = FileLoader.getInstance(0)
    val name = FileLoader.getAttachFileName(document)
    var open by mutableStateOf(true)
    show(activity) {
        Text("会话")
        if (open) ExpressiveExoVideo(0, row, active = true, modifier = Modifier.width(380.dp))
    }
    try {
        await("the stream loads") { loader.isLoadingFile(name) }
        SystemClock.sleep(500) // It waits for its first bytes, which never come here.
        runOnMainSync { open = false }
        await("it stops with the player") { !loader.isLoadingFile(name) }

        runOnMainSync { loader.loadFile(document, source, FileLoader.PRIORITY_NORMAL, 0) }
        await("a download") { loader.isLoadingFile(name) }
        runOnMainSync { open = true }
        await("the player") { hasDescription("视频画面") }
        runOnMainSync { open = false }
        await("the player is gone") { !hasDescription("视频画面") }
        settle()
        check(loader.isLoadingFile(name)) { "Closing the video stopped a download that was asked for" }
    } finally {
        runOnMainSync { loader.cancelLoadFile(document) }
    }
}

// ---- What could not be sent ----
internal fun ReadOnlyDialogsCheck.checkFailedSticker(activity: Activity, store: ChatDraftStore) {
    val key = ChatKey(DialogAccount(0, 101, 81), 9314)
    val again = Collections.synchronizedList(ArrayList<Int>())
    val business = ChatBusiness({ NativeDraft() }, { null }, { _, _, _ -> error("Nothing was written") }, { again += it.id })
    val sticker = CachedMessage(
        -5, "", 1_700_000_000, true, true, sendState = MessageObject.MESSAGE_SEND_STATE_SEND_ERROR,
        source = TLRPC.TL_message().apply { id = -5; random_id = 77; out = true; params = HashMap() },
        media = CachedMedia(MediaKind.Sticker, "贴纸", isSticker = true, stickerEmoji = "🙂")
    )
    show(activity) { CachedChatBody(key, Result.success(listOf(sticker)), store, business = business, onRefresh = {}) }
    await("a way to try again") { has("重试") }
    tap("重试")
    await("the sticker goes out again") { again.toList() == listOf(-5) }
    runOnMainSync {
        val actions = nativeChatMessageActions(key, activity)
        check(actions.canDelete(sticker) && !actions.canDeleteForAll(sticker)) { "It cannot be taken back" }
    }
}
