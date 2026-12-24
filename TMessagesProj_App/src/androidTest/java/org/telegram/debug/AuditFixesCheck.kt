package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.app.Instrumentation
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.MessagesController
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.UnconfirmedAuthController
import org.telegram.messenger.UserConfig
import org.telegram.messenger.browser.Browser
import org.telegram.messenger.checkReplyKept
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.NativeByteBuffer
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_keyboard
import org.telegram.tgnet.tl.TL_update
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Repairs from the 2026-12-15 audit that only a device can show: intents that leave the app, players, the screen wake
 * lock and what counts as seen in a real message list. Signed-out device only, and nothing is asked of an account.
 */
internal fun ReadOnlyDialogsCheck.checkAuditFixes(activity: Activity) {
    val prefs = targetContext.getSharedPreferences("expressive-fixes-check", Context.MODE_PRIVATE)
    // A process crash can leave the previous run’s tables behind. Never reuse or clear that directory.
    val folder = File(targetContext.cacheDir, "expressive-fixes-${java.util.UUID.randomUUID()}").apply { check(mkdir()) }
    prefs.edit().clear().commit()
    val failures = ArrayList<Throwable>()
    /** The repairs have nothing to do with each other, so one failure does not hide the next. */
    fun part(name: String, run: () -> Unit) {
        if (onlyParts?.split('|')?.none { it in name } == true) return
        progress(name)
        try { run() } catch (failure: Throwable) {
            progress("FAILED: ${failure.message}")
            failures.add(IllegalStateException(name, failure))
            uiAutomation.takeScreenshot()?.let { shot ->
                File(targetContext.filesDir, "fixes-failure-${failures.size}.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        } finally {
            if (nodes().isEmpty()) sendKeyDownUpSync(KeyEvent.KEYCODE_BACK) // A dialog of the platform is in the way.
            show(activity) { Text("下一项") }
            settle()
        }
    }
    // The first app that hides the bars of the system has this explained by a page over everything else.
    val explained = shell("settings get secure immersive_mode_confirmations").trim()
    shell("settings put secure immersive_mode_confirmations confirmed")
    try {
        part("links: pages that no screen here shows go to the browser") { checkLinksLeaveTheApp(activity) }
        part("bot keyboard: a button sends its own text, and the draft in the composer stays") { checkBotKeyboard(activity, ChatDraftStore(prefs)) }
        part("video: the finished download takes over without starting again") { checkPlayback(activity, folder) }
        part("screen: stays on while a video plays, and only then") { checkScreenLock(activity, folder) }
        part("GIFs: run at the speed they were made for") { checkAnimationSpeed(activity, folder) }
        part("mentions and reactions: seen after a moment on screen, not under a call, in the background or in passing") { checkSeenContent(activity, ChatDraftStore(prefs)) }
        part("viewer: every page that is shown counts as opened") { checkViewerPages(activity, folder) }
        part("cache: a mention read earlier does not come back") { checkStoredReadState(folder) }
        part("chat list: a mention or a reaction alone keeps its badge and counts as unread") { checkUnreadBadges(activity) }
        part("block list: a failure, a further page and the end are told apart") { checkBlockedList(activity) }
        part("login: the page keeps its connection awake, but only while it shows") { checkLoginConnection(activity) }
        part("new login: the card stays until it is answered, also over a restart and a failed answer") { checkUnconfirmedLogin(activity) }
        part("pictures: a tap opens them, a long press selects the message") { checkPicturesOpen(activity, folder, ChatDraftStore(prefs)) }
        part("pictures: in their place before they are here, and then sharp") { checkPicturePlaces(activity, folder, ChatDraftStore(prefs)) }
        part("links: the preview shows the picture of the page") { checkLinkPreview(activity, folder, ChatDraftStore(prefs)) }
        part("chat pages: filled with messages") { checkChatPages(activity, folder, clip(folder, "said.m4a"), ChatDraftStore(prefs)) }
        part("chat pages: a tap on the words is for the message") { checkTapsOnWords(activity, ChatDraftStore(prefs)) }
        part("chat pages: the own bubble has the chosen colour, by day and by night") { checkBubbleColours(activity, ChatDraftStore(prefs)) }
        part("chat pages: what others say stands out from every background, and dots are dots") { checkChatBackgrounds(activity, ChatDraftStore(prefs)) }
        part("theme: the system hears of it, for what it draws by itself") { checkSystemTheme(activity) }
        part("notifications: who has no picture gets a colour, the same by day and by night") { checkNotificationAvatars() }
        part("message menu: short, in order, and what was typed is not lost") { checkMessageMenu(activity, folder, ChatDraftStore(prefs)) }
        part("jumps: to the middle of the page, and back to where the reader was") { checkWayBack(activity, ChatDraftStore(prefs)) }
        part("forward window: most of it is for the chats") { checkForwardWindow(activity); checkUprightPicture(activity, folder, ChatDraftStore(prefs)) }
        part("chat list: one bar and then chats, the rest when it is asked for") { checkChatListPage(activity) }
        part("search in the chat list: the messages are in sight at once, with the words that were looked for") { checkFoundChats(activity) }
        part("panes: the list has the window to itself until something is open, and a page is found as it was left") { checkPanes(activity) }
        part("calls: above the page and never over it, and every button says what it does") { checkCallWindow(activity) }
        part("accounts: behind one picture, for those who have more than one") { checkAccountButton(activity) }
        part("invitation: says what it leads to, and can be closed at any time") { checkInvitation(activity) }
        part("other pages: what they are for comes first") { checkLeanPages(activity) }
        part("profile: writing to somebody is the first thing to do, and what was shared fills the page") { checkProfile(activity) }
        part("members: a tap leads to them, and what can be done stands at the end of the line") { checkGroupMembers(activity); checkTopicList(activity); checkInviteLinks(activity) }
        part("ranking: the first post is below one line, and it stays as it was left") { checkReactionRank(activity) }
        part("contacts: a list like that of the chats, which stays where it was") { checkContactList(activity) }
        part("settings: act at once, ask before files go, and keep what was typed") { checkSettingsPages(activity) }
        part("a new group, channel or contact: one page and one button at the end of its bar") { checkNewPages(activity) }
        part("own profile: what was changed is saved at once, and asked about before it is lost") { checkOwnProfile(activity) }
        part("viewer: a video plays when it is opened, with little else to see") { checkVideoOpens(activity, folder, clip(folder, "opened.mp4"), ChatDraftStore(prefs)) }
        part("viewer: a file says what it is, and a GIF goes round") { checkOtherPages(activity, folder, clip(folder, "sound.m4a")) }
        part("viewer: what is on top of a white page can be read") { checkWhitePage(activity, folder) }
        part("viewer: a picture has the whole page") { checkPicturePage(activity, folder, clip(folder, "viewer.mp4")); checkOriginalPicture(activity, folder) }
        part("reactions: a pick shows at once, goes to the right message and goes back if it is refused") { checkReactions(activity, folder, ChatDraftStore(prefs)) }
        part("search in a chat: ready to type, and the list stays at the result that was chosen") { checkSearchStaysPut(activity, ChatDraftStore(prefs)) }
        part("typing: letter after letter stays in order, also in the bar and behind words that are there") { checkTypedInOrder(activity, ChatDraftStore(prefs)) }
        part("opening a chat: at the first new message, and only what was in view is read") { checkChatOpening(activity, ChatDraftStore(prefs)) }
        part("new messages: the list follows them as far as they were seen") { checkFollowing(activity, ChatDraftStore(prefs)) }
        part("history: no message is left out on the way to the first or the last one") { checkHistoryPages(activity, ChatDraftStore(prefs)) }
        part("history: the database knows which messages are missing") { checkHistoryRecord() }
        part("composer: the next message can be typed while the last one is on its way") { checkComposerWhileSending(activity, ChatDraftStore(prefs)) }
        part("composer: a message goes out after its chat was left") { checkSendingAfterLeaving(activity, ChatDraftStore(prefs)) }
        part("drafts: another device's goes on here, and does not hold up a message") { checkDraftsElsewhere(activity, ChatDraftStore(prefs)) }
        part("Ctrl+Enter: sends once") { checkCtrlEnter(activity, ChatDraftStore(prefs)) }
        part("composer: one panel at a time, and what was picked stands above the field") {
            checkComposerPanels(activity, ChatDraftStore(prefs)); checkAttachmentStrip(activity, folder, ChatDraftStore(prefs))
        }
        part("composer: a time is a single tap, and a message that may be lost can go out again") {
            checkHowItGoesOut(activity, ChatDraftStore(prefs)); checkScheduledMessages(activity)
        }
        part("comments: only a real reply shows a quote") { checkThreadHeaders(folder) }
        part("cached messages: names after a restart") { checkSenderNames() }
        part("chat list: a chat that moves up is in view at the top") { checkChatListTop(activity) }
        part("channel profile: shows its public name, and leaving only to subscribers") { checkChannelProfile(activity) }
        part("custom emoji: drawn as a picture") { checkCustomEmoji(activity) }
        part("core texts: follow a Chinese system") { checkCoreTextLanguage() }
        part("language card: offers the Chinese pack until it is here or declined") { checkLanguageCard(activity) }
        part("chat list: calls and pinned messages are told in words") { checkServiceTexts() }
        part("chat list: says what clearing a history does") { checkClearedHistory() }
        part("open chat: buttons lead through its mentions and reactions") { checkUnreadJumps(activity) }
        part("turning the device: the panes keep what they remember") { checkPanesKeepState(activity) }
        part("recording: not lost when the chat or the app is left") { checkRecordingIsKept(activity, folder, ChatDraftStore(prefs)) }
        part("voice messages and music: one after the other") { checkPlaysOn(activity, folder) }
        part("streamed video: stops loading when it is closed, unless it is a download") { checkStreamEndsWithPlayer(activity) }
        part("a sticker that could not be sent: again or away") { checkFailedSticker(activity, ChatDraftStore(prefs)) }
        part("reply to a notification of a locked app: kept as a draft") { checkReplyKept { label, condition -> await(label, condition) } }
        part("sending: an album, a GIF and long screenshots, each the way it is meant") { checkPicturesGoOut() }
        part("sending: a message for a topic of a bot says which one") { checkBotTopics() }
        part("forwarding: the list goes on, and a search has every chat") { checkForwardList(activity); checkStoredChatNames(folder) }
        part("pinned message: what it says, also when it was never loaded") { checkStoredPins(folder); checkNamedPin(activity); checkPinNews(activity); checkPinnedBar(activity, ChatDraftStore(prefs)) }
        part("names over a message: lead to whoever it is") { checkNamesLead(activity, ChatDraftStore(prefs)) }
        part("views and votes: of what is in view, and from the database") { checkStoredCounts(folder); checkLiveMessages(activity, ChatDraftStore(prefs)) }
        part("headphones: without them it stops") { checkHeadphonesOff(activity, clip(folder, "noisy.mp4")) }
        part("replies: what they answer is asked for once, kept, and leads to its chat") { checkReplyOriginals(); checkReplyBar(activity, ChatDraftStore(prefs)) }
        part("coming back to a chat: where it was left, not where a link led") { checkComingBack(activity, ChatDraftStore(prefs)) }
        part("places and contacts: lead to a map, a profile and the phone") { checkSharedCards(activity, ChatDraftStore(prefs)) }
        part("emoji: the last ones are the first") { checkRecentEmoji(activity) }
        part("joined by a link: the group is in the list at once") { checkJoinedChat() }
        part("cleared cache: files are looked for again without a restart") { checkClearedCache() }
    } finally {
        shell(if (explained == "null") "settings delete secure immersive_mode_confirmations" else "settings put secure immersive_mode_confirmations $explained")
        prefs.edit().clear().commit()
        folder.deleteRecursively()
    }
    failures.firstOrNull()?.let { first ->
        failures.drop(1).forEach(first::addSuppressed)
        throw first
    }
}

private fun ReadOnlyDialogsCheck.progress(text: String) =
    sendStatus(0, Bundle().apply { putString("stream", "Fixes: $text\n") })

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun ReadOnlyDialogsCheck.show(activity: Activity, content: @Composable ColumnScope.() -> Unit) = runOnMainSync {
    checkNotNull(composeView(activity.window.decorView)).setContent {
        MaterialExpressiveTheme { Column(Modifier.fillMaxSize().systemBarsPadding(), content = content) }
    }
}

/** Like tap(), but without waiting for the UI to go idle: it never does while a player runs. */
internal fun ReadOnlyDialogsCheck.press(text: String) {
    val label = nodes().first { it.text?.toString() == text }
    val button = generateSequence(label) { it.parent }.first { it.isClickable }
    check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Cannot press $text" }
}

private fun ReadOnlyDialogsCheck.shell(command: String): String =
    ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand(command)).use { it.readBytes().decodeToString() }

// ---- Links ----
private fun ReadOnlyDialogsCheck.checkLinksLeaveTheApp(activity: Activity) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return // ActivityMonitor cannot intercept every intent there.
    val opened = Collections.synchronizedList(ArrayList<Intent>())
    val monitor = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
            // Browser first asks for an app that is not a browser. A page without such an app ends like this:
            if (intent.flags and Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER != 0) throw ActivityNotFoundException()
            opened.add(Intent(intent))
            return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        }
    }
    val config = UserConfig.getInstance(UserConfig.selectedAccount)
    val currentUser = UserConfig::class.java.getDeclaredField("currentUser").apply { isAccessible = true }
    val someone = TLRPC.TL_user().apply { id = 101; first_name = "fixture" }
    fun open(url: String): Intent {
        opened.clear()
        runOnMainSync {
            // These links only ever failed for a signed-in user, so one stands in for the length of this call.
            currentUser.set(config, someone)
            try { Browser.openUrl(activity, url) } finally { currentUser.set(config, null) }
        }
        await("an activity for $url") { opened.isNotEmpty() }
        settle()
        check(opened.size == 1) { "$url started ${opened.size} activities: ${opened.toList()}" }
        return opened.single()
    }
    addMonitor(monitor)
    try {
        for (url in listOf("https://telegra.ph/Sample-12-15", "https://telegram.org/blog/sample", "https://telegram.org/faq", "https://example.com/page")) {
            val intent = open(url)
            check(intent.action == Intent.ACTION_VIEW && intent.dataString == url) { "$url became $intent" }
            check(intent.component?.packageName != targetContext.packageName && intent.`package` != targetContext.packageName) {
                "$url came back to this app: $intent"
            }
        }
        val own = open("https://t.me/telegram")
        check(own.component?.packageName == targetContext.packageName) { "A t.me link left the app: $own" }
    } finally {
        removeMonitor(monitor)
    }
}

// ---- Bot keyboards ----
private fun ReadOnlyDialogsCheck.checkBotKeyboard(activity: Activity, store: ChatDraftStore) {
    val key = ChatKey(DialogAccount(0, 101, 78), 9001)
    val typed = "没写完的话"
    val sent = Collections.synchronizedList(ArrayList<Pair<LocalChatDraft, SendOptions>>())
    var refusal: String? = null
    val business = ChatBusiness(
        { NativeDraft("云端草稿", 0, "cloud") }, { null }, { _, _, _ -> error("expected the variant with options") }, {},
        sendWithOptions = { draft, _, _, options -> refusal?.let { throw NotSubmitted(it) }; sent.add(draft to options) }
    )
    fun question(id: Int, singleUse: Boolean, vararg labels: String) = CachedMessage(
        id, "问题 $id", 1_700_000_000 + id, false, true,
        source = TLRPC.TL_message().apply {
            this.id = id
            reply_markup = TLRPC.TL_replyKeyboardMarkup().apply {
                single_use = singleUse
                rows.add(TL_keyboard.KeyboardButtonRow().apply {
                    for (label in labels) buttons.add(TL_keyboard.TL_keyboardButton().apply {
                        text = label
                        type = TL_keyboard.TL_buttonTypeDefault()
                    })
                })
            }
        }
    )
    var rows by mutableStateOf(listOf(question(5, false, "是的", "不是")))
    var confirm by mutableStateOf(false)
    fun draftIntact() = searchText() == typed && store.read(key).let { it.text == typed && it.submission.isEmpty() }
    store.write(key, LocalChatDraft(typed))
    show(activity) {
        CachedChatBody(key, Result.success(rows), store, business = business, confirmBeforeSend = confirm, onRefresh = {})
    }
    await("keyboard of the newest question") { has("是的") && has("不是") && searchText() == typed }
    tap("是的")
    await("first answer") { sent.size == 1 }
    settle()
    check(sent[0].first.text == "是的" && !sent[0].first.hasAttachments && sent[0].second == SendOptions(keepDraft = true)) { "Sent ${sent[0]}" }
    check(draftIntact()) { "The answer replaced the draft: ${searchText()} / ${store.read(key)}" }

    refusal = "慢速模式冷却中"
    tap("不是")
    await("refusal shown") { has("慢速模式冷却中") }
    check(sent.size == 1 && draftIntact()) { "A refused answer touched the draft" }
    refusal = null

    runOnMainSync { confirm = true }
    settle()
    tap("不是")
    await("asks before sending") { has("发送这条消息？") }
    tap("取消")
    await("question closed") { !has("发送这条消息？") }
    check(sent.size == 1)
    tap("不是")
    await("asks again") { has("发送这条消息？") }
    tap("发送")
    await("confirmed answer") { sent.size == 2 }
    settle()
    check(sent[1].first.text == "不是" && draftIntact())

    runOnMainSync { confirm = false; rows = listOf(question(9, true, "开始")) + rows }
    await("single-use keyboard") { has("开始") && !has("是的") }
    tap("开始")
    await("single-use answer") { sent.size == 3 }
    await("single-use keyboard closes") { !has("开始") }
    check(sent[2].first.text == "开始" && draftIntact())
}

// ---- Playback ----
private fun ReadOnlyDialogsCheck.clip(folder: File, name: String, asset: String = "expressive-local-video.mp4") = File(folder, name).also { file ->
    context.assets.open(asset).use { input -> file.outputStream().use { input.copyTo(it) } }
}

private val videoSource = TLRPC.TL_message().apply { id = 21 }

private fun video(file: File) =
    CachedMessage(21, "video", 1, false, true, source = videoSource, media = CachedMedia(MediaKind.Video, "video", file = file))

private fun ReadOnlyDialogsCheck.checkPlayback(activity: Activity, folder: File) {
    val first = clip(folder, "first.mp4")
    var row by mutableStateOf(video(first))
    show(activity) { ExpressiveExoVideo(0, row, active = true, modifier = Modifier.width(380.dp)) }
    await("it plays as soon as it is opened") { videoPlays() && playbackPosition() > 0.1f }
    val before = playbackPosition()
    runOnMainSync { row = video(clip(folder, "second.mp4")) }
    repeat(6) {
        SystemClock.sleep(150)
        val now = playbackPosition()
        check(now >= before && videoPlays()) { "Playback started again: $before -> $now" }
    }
    // With the file it opened gone, the player moves to the one that can still be read.
    check(first.delete())
    runOnMainSync { row = video(clip(folder, "third.mp4")) }
    await("player for the remaining file") { hasDescription("播放视频") && !videoPlays() }
}

private fun ReadOnlyDialogsCheck.checkScreenLock(activity: Activity, folder: File) {
    /** The window manager holds this lock for as long as a visible window asks to keep the screen on. */
    // Android 15's WindowManager adds a display id to the lock name.
    fun screenHeld() = shell("dumpsys power").lineSequence().any {
        "WAKE_LOCK" in it && ("'WindowManager'" in it || "'WindowManager/displayId:0'" in it)
    }
    val row = video(clip(folder, "screen.mp4"))
    check(!screenHeld()) { "The screen is held before anything plays" }
    show(activity) { ExpressiveExoVideo(0, row, active = true, modifier = Modifier.width(380.dp)) }
    await("screen held while playing") { videoPlays() && screenHeld() }
    pressControl("暂停播放")
    await("screen released after a pause") { hasDescription("继续播放") && !screenHeld() }
    pressControl("继续播放")
    await("screen held again") { videoPlays() && screenHeld() }
    await("clip runs out, and says how to see it again") { hasDescription("继续播放") && !videoPlays() }
    await("screen released at the end") { !screenHeld() }
}

private fun ReadOnlyDialogsCheck.checkAnimationSpeed(activity: Activity, folder: File) {
    fun check(asset: String, durationMs: Long, pictures: ClosedFloatingPointRange<Float>) {
        val shown = ArrayList<Pair<Long, Long>>()
        runBlocking {
            withTimeoutOrNull(4_000) {
                playVideoFile(clip(folder, asset, asset), 0, false, 640) { _, _, time -> shown.add(SystemClock.uptimeMillis() to time) }
            }
        }
        check(shown.size > 20) { "$asset: only ${shown.size} pictures" }
        val wall = (shown.last().first - shown.first().first) / 1000f
        val speed = shown.zipWithNext { (_, a), (_, b) -> if (b > a) b - a else durationMs - a + b }.sum() / 1000f / wall
        val rate = (shown.size - 1) / wall
        check(speed in 0.95f..1.05f && rate in pictures) { "$asset runs at $speed of its speed, $rate pictures a second" }
    }
    check("expressive-local-video.mp4", 6_000, 9f..11f) // 10 frames a second
    check("expressive-60fps.mp4", 1_000, 27f..33f) // Every other one is enough.
    // On screen: a pause keeps the picture.
    var paused by mutableStateOf(false)
    val file = clip(folder, "gif.mp4", "expressive-60fps.mp4")
    show(activity) { AnimatedVideoFrameView(file, 0, active = !paused, preserveNativeSize = false, contentDescription = "动图", modifier = Modifier.size(240.dp)) }
    await("the GIF") { hasDescription("动图") }
    fun picture(): Int = checkNotNull(uiAutomation.takeScreenshot()).let { shot ->
        val bounds = android.graphics.Rect().also { area -> nodes().first { it.contentDescription?.toString() == "动图" }.getBoundsInScreen(area) }
        val soft = shot.copy(Bitmap.Config.ARGB_8888, false)
        val pixels = IntArray(bounds.width() * bounds.height())
        soft.getPixels(pixels, 0, bounds.width(), bounds.left, bounds.top, bounds.width(), bounds.height())
        pixels.contentHashCode()
    }
    check(List(5) { picture().also { SystemClock.sleep(70) } }.toSet().size > 1) { "The GIF does not move" }
    runOnMainSync { paused = true }
    SystemClock.sleep(200)
    val stopped = picture()
    SystemClock.sleep(300)
    check(picture() == stopped) { "The GIF goes on although it is paused" }
    runOnMainSync { paused = false }
    await("the GIF goes on") { picture() != stopped }
}

// ---- Seen mentions and reactions ----
private fun ReadOnlyDialogsCheck.checkSeenContent(activity: Activity, store: ChatDraftStore) {
    class Report(val at: Long, val ids: List<Int>, val opened: Boolean)
    val key = ChatKey(DialogAccount(0, 101, 79), -9210)
    val reports = Collections.synchronizedList(ArrayList<Report>())
    fun seen() = synchronized(reports) { reports.flatMapTo(sortedSetOf()) { it.ids } }
    fun message(id: Int, mine: Boolean = false, build: TLRPC.Message.() -> Unit = {}) = CachedMessage(
        id, "消息 $id", 1_700_000_000 + id, mine, true,
        source = TLRPC.TL_message().apply { this.id = id; message = "消息 $id"; build() }
    )
    fun TLRPC.Message.unreadMention() { mentioned = true; media_unread = true }
    // A screen holds more than twenty of these, so what must not be on it yet is further away than that.
    val rows = (160 downTo 1).map { id ->
        when (id) {
            160, 110, 60, 5 -> message(id) { unreadMention() }
            159 -> message(id, mine = true) {
                reactions = TLRPC.TL_messageReactions().apply {
                    recent_reactions.add(TLRPC.TL_messagePeerReaction().apply {
                        peer_id = TLRPC.TL_peerUser().apply { user_id = 7 }
                        reaction = TLRPC.TL_reactionEmoji().apply { emoticon = "👍" }
                        date = 1_700_000_100
                        unread = true
                    })
                }
            }
            158 -> message(id) { // A voice message counts once it is played, not when it scrolls by.
                unreadMention()
                media = TLRPC.TL_messageMediaDocument().apply {
                    document = TLRPC.TL_document().apply {
                        mime_type = "audio/ogg"
                        attributes.add(TLRPC.TL_documentAttributeAudio().apply { voice = true })
                    }
                }
            }
            else -> message(id)
        }
    }
    val position = LazyListState()
    var underCall by mutableStateOf(true)
    var foreground by mutableStateOf(true)
    show(activity) {
        CompositionLocalProvider(LocalChatInView provides !underCall, LocalChatMediaActive provides foreground) {
            CachedChatBody(key, Result.success(rows), store, position = position, autoMarkReadEnabled = true,
                onContentSeen = { seen, opened -> reports.add(Report(SystemClock.uptimeMillis(), seen.map { it.id }, opened)) }, onRefresh = {})
        }
    }
    fun scrollTo(id: Int) = runOnMainSync { position.requestScrollToItem(160 - id) }
    await("newest messages") { has("消息 160") && has("消息 159") && has("消息 158") }
    SystemClock.sleep(SEEN_DWELL_MS * 3)
    check(reports.isEmpty()) { "Reported under a full-screen call: ${seen()}" }

    val uncovered = SystemClock.uptimeMillis()
    runOnMainSync { underCall = false }
    await("what is on screen is reported") { seen() == sortedSetOf(159, 160) }
    check(reports.first().at - uncovered >= SEEN_DWELL_MS) { "Reported after only ${reports.first().at - uncovered} ms" }
    check(reports.none { it.opened })
    SystemClock.sleep(SEEN_DWELL_MS * 2)
    check(seen() == sortedSetOf(159, 160)) { "Reported off screen: ${seen()}" }

    scrollTo(110)
    SystemClock.sleep(SEEN_DWELL_MS / 3)
    scrollTo(103)
    SystemClock.sleep(SEEN_DWELL_MS * 3)
    check(has("消息 103") && !has("消息 110")) { "The list did not move on" }
    check(110 !in seen()) { "A message that only passed by was reported" }
    scrollTo(110)
    await("a message that stays is reported") { 110 in seen() }

    runOnMainSync { foreground = false }
    scrollTo(60)
    SystemClock.sleep(SEEN_DWELL_MS * 3)
    check(has("消息 60") && 60 !in seen()) { "Reported in the background" }
    runOnMainSync { foreground = true }
    await("reported after coming back") { 60 in seen() }
    check(158 !in seen() && 5 !in seen()) { "Reported too much: ${seen()}" }
}

private fun ReadOnlyDialogsCheck.checkViewerPages(activity: Activity, folder: File) {
    val image = File(folder, "page.png")
    Bitmap.createBitmap(64, 40, Bitmap.Config.ARGB_8888).let { page -> image.outputStream().use { page.compress(Bitmap.CompressFormat.PNG, 100, it) }; page.recycle() }
    val shown = Collections.synchronizedList(ArrayList<Int>())
    // Two pictures of an album, and one after it.
    val pages = (1..3).map {
        CachedMessage(it, "", it, false, true, source = TLRPC.TL_message().apply { id = it; grouped_id = if (it < 3) 77L else 0L }, media = CachedMedia(MediaKind.Photo, "图 $it", file = image, image = image))
    }
    show(activity) { LocalMediaViewer(pages, 1, onShown = { shown.add(it.id) }, onClose = {}) }
    // The pager callback precedes the dialog's accessibility window on a busy device.
    await("first page, and its place in the album") { shown.toList() == listOf(1) && has("1 / 2") }
    turnPage()
    await("second page") { shown.toList() == listOf(1, 2) && has("2 / 2") }
    turnPage()
    await("a picture of its own has no place") { shown.toList() == listOf(1, 2, 3) && !has("2 / 2") && hasDescription(CLOSE_VIEWER) }
}

// ---- What the cache remembers ----
private fun checkStoredReadState(folder: File) {
    val db = SQLiteDatabase(File(folder, "read-state.db").apply { delete() }.absolutePath) // A run that was cut short leaves it.
    try {
        MessagesStorage.createTables(db)
        val key = ChatKey(DialogAccount(0, 101), -9211)
        for ((id, readState) in listOf(1 to 0, 2 to 1, 3 to 2, 4 to 3)) {
            val message = TLRPC.TL_message().apply {
                this.id = id; date = id; message = "mention"; mentioned = true; media_unread = true; flags = flags or 256
                peer_id = TLRPC.TL_peerChat().apply { chat_id = 9211 }
                from_id = TLRPC.TL_peerUser().apply { user_id = 7 }
            }
            val buffer = NativeByteBuffer(message.objectSize)
            val statement = db.executeFast("INSERT INTO messages_v2(mid, uid, read_state, date, out, ttl, data) VALUES(?, ?, ?, ?, 0, 0, ?)")
            try {
                message.serializeToStream(buffer)
                statement.bindInteger(1, id); statement.bindLong(2, key.dialogId); statement.bindInteger(3, readState)
                statement.bindInteger(4, id); statement.bindByteBuffer(5, buffer); statement.step()
            } finally { statement.dispose(); buffer.reuse() }
        }
        val unseen = readCachedMessages(db, key).filter { it.unseenMention() != null }.map { it.id }.sorted()
        check(unseen == listOf(1, 2)) { "Mentions still unread in the cache: $unseen" }
    } finally {
        db.close()
    }
}

// ---- Chat list badges ----
private fun ReadOnlyDialogsCheck.checkUnreadBadges(activity: Activity) {
    show(activity) {
        ReadOnlyDialogRows(listOf(
            DialogRow(1, "没有未读", 0, false),
            DialogRow(2, "只有提及", 0, false, mentions = 2),
            DialogRow(3, "只有回应", 0, false, unreadReactions = 1)
        ))
    }
    await("badges") { has("没有未读") && hasDescription("2 条提及") && hasDescription("1 个未读回应") }
    filterUnread()
    await("unread only") { has("只有提及") && has("只有回应") && !has("没有未读") }
}

// ---- Block list ----
private fun ReadOnlyDialogsCheck.checkBlockedList(activity: Activity) {
    val controller = MessagesController.getInstance(0)
    fun publish(change: MessagesController.() -> Unit) = runOnMainSync {
        controller.change()
        NotificationCenter.getInstance(0).postNotificationName(NotificationCenter.blockedUsersDidLoad)
    }
    fun reveal(text: String) {
        repeat(30) {
            if (has(text)) return
            nodes().lastOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) // It may all fit.
            settle()
        }
        error("Cannot find $text")
    }
    /** Everything else on this page is still on its way, since nobody is signed in. The list is at the end of it. */
    fun reads(): Boolean {
        fun AccessibilityNodeInfo.top() = Rect().also(::getBoundsInScreen).top
        val title = nodes().firstOrNull { it.text?.startsWith("黑名单（") == true || it.text?.toString() == "黑名单" }?.top() ?: 0
        return nodes().any { it.contentDescription?.toString() == "正在加载" && it.top() > title }
    }
    show(activity) { ExpressivePrivacySettingsScreen(0) {} }
    await("privacy settings") { has("应用密码锁") }
    try {
        reveal("黑名单读取失败") // Nobody is signed in, so the list cannot be read.
        publish { loadingBlockedPeers = true }
        await("reading") { reads() && !has("黑名单读取失败") }
        publish { loadingBlockedPeers = false; totalBlockedCount = 3; blockePeers.put(9301, 1); blockePeers.put(9302, 1) }
        reveal("加载更多")
        check(nodes().count { it.text?.toString() == "解除屏蔽" } == 2)
        publish { blockePeers.put(9303, 1); blockedEndReached = true }
        await("last page") { !has("加载更多") && nodes().count { it.text?.toString() == "解除屏蔽" } == 3 }
        check(has("黑名单（3）"))
        publish { blockePeers.clear(); totalBlockedCount = 0 }
        await("empty list") { has("黑名单为空。") && !has("加载更多") && !reads() }
    } finally {
        publish { blockePeers.clear(); totalBlockedCount = -1; blockedEndReached = false; loadingBlockedPeers = false }
    }
}

// ---- Login ----
private fun ReadOnlyDialogsCheck.checkLoginConnection(activity: Activity) {
    // The activity looks after the selected account, so for another slot it is up to the page alone.
    val connection = ConnectionsManager.getInstance(1)
    check(connection.pauseTime != 0L) { "The unused slot is awake already" }
    show(activity) { ExpressiveAuthScreen(accountSlot = 1, canCancel = true) {} }
    await("login page") { has("添加账号") }
    check(connection.pauseTime == 0L) { "The login page lets its connection go to sleep" }
    show(activity) { Text("离开登录页") }
    await("login page closed") { has("离开登录页") && !has("添加账号") }
    check(connection.pauseTime != 0L) { "The connection stays awake without the login page" }
}

// ---- New logins ----
private fun ReadOnlyDialogsCheck.checkUnconfirmedLogin(activity: Activity) {
    val account = DialogAccount(0, 0, UserConfig.getInstance(0).loginTime)
    var controller: UnconfirmedAuthController? = null
    runOnMainSync { controller = MessagesController.getInstance(0).unconfirmedAuthController }
    fun update(pending: Boolean) = runOnMainSync {
        checkNotNull(controller).processUpdate(TL_update.TL_updateNewAuthorization().apply {
            unconfirmed = pending
            hash = 9401
            date = ConnectionsManager.getInstance(0).currentTime
            device = "Chrome on Windows"
            location = "Berlin, Germany"
        })
    }
    /** What the next start of the app would read. */
    fun stored(): List<String> {
        val written = CountDownLatch(1)
        MessagesStorage.getInstance(0).storageQueue.postRunnable { written.countDown() }
        check(written.await(5, TimeUnit.SECONDS))
        var restarted: UnconfirmedAuthController? = null
        runOnMainSync { restarted = UnconfirmedAuthController(0) }
        val read = CountDownLatch(1)
        MessagesStorage.getInstance(0).storageQueue.postRunnable { read.countDown() }
        check(read.await(5, TimeUnit.SECONDS))
        settle()
        val devices = ArrayList<String>()
        runOnMainSync { checkNotNull(restarted).auths.mapTo(devices) { it.device } }
        return devices
    }
    update(pending = false) // A run that was cut short leaves it.
    show(activity) { UnconfirmedLoginCard(account) }
    settle()
    check(!has("是我本人"))
    try {
        update(pending = true)
        await("login card") { has("有新设备登录了你的账号") && has("是我本人") && has("不是我，终止登录") }
        check(nodes().any { it.text?.contains("Chrome on Windows，Berlin, Germany") == true })
        check(stored() == listOf("Chrome on Windows")) { "The login would be forgotten at the next start" }
        press("不是我，终止登录")
        // Nobody answers on a signed-out device: that has to end in an error, never in "ended".
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (nodes().none { it.text?.contains("网络超时") == true }) {
            check(!has("已终止该登录")) { "Claims to have ended a login the server never heard about" }
            check(SystemClock.uptimeMillis() < deadline) { "A failed answer was never reported" }
            SystemClock.sleep(300)
        }
        check(has("不是我，终止登录")) { "The card went away without an answer" }
    } finally {
        update(pending = false) // Answered on another device.
    }
    await("card closed") { !has("是我本人") }
    check(stored().isEmpty()) { "The answered login would come back at the next start" }
}
