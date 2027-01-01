package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.*
import androidx.core.graphics.ColorUtils
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import org.telegram.tgnet.TLRPC
import java.io.File

/** The viewer as a hand or a screen reader works it, and what it does by itself. Fixtures only. */

private const val VIDEO = "视频画面"
internal const val CLOSE_VIEWER = "关闭查看器"

/** Like tapDescription(), but without waiting for the UI to go idle: it never does while a player runs. */
internal fun ReadOnlyDialogsCheck.pressDescription(text: String) {
    val label = nodes().first { it.contentDescription?.toString() == text }
    val button = generateSequence(label) { it.parent }.first { it.isClickable }
    check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Cannot press $text" }
}

/** Whether a video plays. That is known also while its controls are hidden. */
internal fun ReadOnlyDialogsCheck.videoPlays(): Boolean =
    nodes().firstOrNull { it.contentDescription?.toString() == VIDEO }?.let { AccessibilityNodeInfoCompat.wrap(it).stateDescription?.toString() } == "正在播放"

/** How far a video has come, from 0 to 1. Its controls go away while it plays, and are fetched back for this. */
internal fun ReadOnlyDialogsCheck.playbackPosition(): Float {
    var position: Float? = null
    await("the position of the video") {
        position = nodes().firstOrNull { it.contentDescription?.toString() == "播放进度" }?.rangeInfo?.current
        if (position == null && hasDescription(VIDEO)) pressDescription(VIDEO)
        position != null
    }
    return checkNotNull(position)
}

/** Presses a button of a video, whose controls go away while it plays. */
internal fun ReadOnlyDialogsCheck.pressControl(label: String) = await("pressing $label") {
    val icon = nodes().firstOrNull { it.contentDescription?.toString() == label }
    if (icon == null && !hasDescription("播放进度") && hasDescription(VIDEO)) pressDescription(VIDEO)
    icon != null && generateSequence(icon) { it.parent }.firstOrNull { it.isClickable }?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
}

/** To the next page of the viewer, or back. */
internal fun ReadOnlyDialogsCheck.turnPage(forward: Boolean = true) {
    val action = (if (forward) AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_RIGHT else AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_LEFT).id
    check(nodes().first { node -> node.actionList.any { it.id == action } }.performAction(action)) { "Cannot turn the page" }
}

/** Something that a gesture does, by the name that a screen reader has for it. */
internal fun ReadOnlyDialogsCheck.gesture(on: String, name: String) {
    val node = nodes().first { it.contentDescription?.toString() == on }
    check(node.performAction(node.actionList.first { it.label?.toString() == name }.id)) { "Cannot do $name" }
}

/** From the chat to a film that plays, and all that there is to see and to do then. */
internal fun ReadOnlyDialogsCheck.checkVideoOpens(activity: Activity, folder: File, clip: File, store: ChatDraftStore) {
    fun film(id: Int, text: String = "") = CachedMessage(
        id, text, 1_700_000_000 + id * 60, false, true, source = TLRPC.TL_message().apply { this.id = id; message = text },
        media = CachedMedia(MediaKind.Video, "片段 $id.mp4", "0:06 · 40 KB · video/mp4", file = clip, image = picture(File(folder, "cover-$id.png"), 640, 360), width = 640, height = 360, durationSeconds = 6)
    )
    show(activity) {
        CachedChatBody(ChatKey(DialogAccount(0, 101, 84), -9240), Result.success(listOf(film(1, "视频说明"))), store, messageActions = ChatMessageActions(), onRefresh = {})
    }
    await("the cover") { hasDescription("片段 1.mp4") }
    pressDescription("片段 1.mp4")
    await("a tap on a video plays it") { videoPlays() }
    pressControl(CLOSE_VIEWER)
    await("closed") { !hasDescription(VIDEO) && hasDescription("片段 1.mp4") }

    var front by mutableStateOf(true)
    var open by mutableStateOf(true)
    val files = ArrayList<Int>()
    show(activity) {
        CompositionLocalProvider(LocalChatMediaActive provides front) {
            if (open) LocalMediaViewer(
                listOf(film(1, "视频说明"), film(2)), 1, onOpenExternal = { files += it.id }, onSaveToLocal = { files += -it.id; Result.success("已保存") }
            ) { open = false }
        }
    }
    await("it plays") { videoPlays() }
    val words = listOf("视频说明", "0:06", "1x")
    await("only the caption, speed, and the time are to be read") {
        pressMissingControls()
        val shown = nodes().mapNotNull { it.text?.toString()?.ifBlank { null } }
        shown.containsAll(words) && shown.all { it in words || Regex("0:0\\d").matches(it) }
    }
    check(listOf(CLOSE_VIEWER, "保存", "更多", "暂停播放", "快退 10 秒", "快进 10 秒", "播放进度", "静音", "播放速度 1x").all(::hasDescription)) {
        "Controls: ${nodes().mapNotNull { it.contentDescription }}"
    }
    await("the controls leave by themselves") { videoPlays() && nodes().none { it.contentDescription?.toString() in listOf(CLOSE_VIEWER, "播放进度", "暂停播放") } && !has("视频说明") }
    val swipes = Settings.Secure.getInt(targetContext.contentResolver, "navigation_mode", 0) == 2
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) await("so do the bars of the system, but for the one that a swipe back needs") {
        val insets = activity.window.decorView.rootWindowInsets
        !insets.isVisible(WindowInsets.Type.statusBars()) && insets.isVisible(WindowInsets.Type.navigationBars()) == swipes
    }
    keepShot("video-bare")
    // On a slow device the six seconds are over by now. Then it begins once more.
    if (!videoPlays()) pressControl("继续播放")
    pressControl("暂停播放")
    await("it stops") { hasDescription("继续播放") && !videoPlays() }
    SystemClock.sleep(4_000)
    check(hasDescription(CLOSE_VIEWER) && hasDescription("继续播放")) { "The controls left a video that does not play" }
    keepShot("video")

    pressDescription("播放速度 1x")
    await("the next speed inline") { hasDescription("播放速度 1.5x") && has("1.5x") }
    if (hasDescription("横屏观看")) { // A phone that is held upright.
        fun lies() = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        pressDescription("横屏观看")
        await("the phone turns, the film stays where it was") { lies() && hasDescription("继续播放") && playbackPosition() > 0.3f }
        keepShot("video-turned")
        pressDescription("恢复竖屏")
        await("upright again") { !lies() && hasDescription("继续播放") && playbackPosition() > 0.3f }
        await("inline controls stay intact") { hasDescription("播放速度 1.5x") && hasDescription("横屏观看") }
    }
    pressDescription("静音")
    await("muted inline") { hasDescription("取消静音") }

    pressDescription("更多")
    await("the menu has only secondary actions and file metadata") { has("用其他应用打开") && has("片段 1.mp4") && !has("静音") && !has("播放速度 1.5x") }
    keepShot("video-menu")
    sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    await("the menu closes") { hasDescription(VIDEO) && !has("用其他应用打开") }

    turnPage()
    await("the next one plays") { videoPlays() }
    pressMissingControls()
    await("it is played the same way") { hasDescription("播放速度 1.5x") && hasDescription("取消静音") }
    pressControl("更多")
    await("open external action in menu") { has("用其他应用打开") }
    press("用其他应用打开")
    await("the file is handed over") { files.toList() == listOf(2) }
    pressControl("保存")
    await("it says that the file was saved") { has("已保存") && files.toList() == listOf(2, -2) }
    await("only for a while") { !has("已保存") }

    await("the end, and a way to see it again") { hasDescription("继续播放") && !videoPlays() }
    pressDescription("继续播放")
    await("from the start") { videoPlays() && playbackPosition() < 0.5f }
    runOnMainSync { front = false }
    await("it stops when the app is left") { hasDescription(VIDEO) && !videoPlays() }
    runOnMainSync { front = true }
    SystemClock.sleep(1_000)
    check(!videoPlays() && hasDescription("继续播放")) { "It started by itself when the app came back" }
    turnPage(forward = false)
    await("but a page that is turned to plays") { videoPlays() }
    await("nothing but the video") { videoPlays() && !hasDescription(CLOSE_VIEWER) }
    if (swipes) {
        val screen = activity.resources.displayMetrics
        uiAutomation.executeShellCommand("input swipe 1 ${screen.heightPixels / 2} ${screen.widthPixels / 2} ${screen.heightPixels / 2} 150").close()
    } else sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    await("back closes it at once") { !open && !hasDescription(VIDEO) }
}

/** What is not a picture says what it is. What nothing here can show has its buttons on the page. */
internal fun ReadOnlyDialogsCheck.checkOtherPages(activity: Activity, folder: File, sound: File) {
    fun row(id: Int, kind: MediaKind, file: File, detail: String) = CachedMessage(
        id, "", id, false, true, source = TLRPC.TL_message().apply { this.id = id; grouped_id = 78 }, media = CachedMedia(kind, file.name, detail, file = file)
    )
    val rows = listOf(row(1, MediaKind.Document, File(folder, "说明.pdf").apply { writeText("pdf") }, "3 B · application/pdf"), row(2, MediaKind.Audio, sound, "0:06 · 40 KB"))
    val done = ArrayList<String>()
    show(activity) { LocalMediaViewer(rows, 1, onOpenExternal = { done += "open ${it.id}" }, onSaveToLocal = { done += "save ${it.id}"; Result.success("已保存") }) {} }
    await("a file") { has("说明.pdf") && has("3 B · application/pdf") && has("1 / 2") && has("保存") }
    check(!hasDescription("更多") && !hasDescription("保存")) { "The same buttons twice" }
    keepShot("file")
    press("用其他应用打开")
    await("it is opened") { done.toList() == listOf("open 1") }
    turnPage()
    await("something to listen to") { has(sound.name) && hasDescription("播放") && has("2 / 2") }
    keepShot("sound")
    pressDescription("保存")
    await("it is saved") { done.toList() == listOf("open 1", "save 2") && has("已保存") }
    pressDescription("更多")
    await("a menu") { has("用其他应用打开") }
    press("用其他应用打开")
    await("it is opened as well") { done.last() == "open 2" }

    val gif = CachedMessage(3, "", 3, false, true, media = CachedMedia(MediaKind.Gif, "动图", file = movingGif(File(folder, "round.gif")), isGif = true, width = 100, height = 100))
    show(activity) { LocalMediaViewer(listOf(gif), 3) {} }
    for (next in listOf("暂停动图", "继续播放动图", "暂停动图")) {
        await("the GIF") { hasDescription("动图") && hasDescription("更多") && nodes().all { it.text.isNullOrBlank() } }
        pressDescription("更多")
        await("$next is offered") { has(next) }
        press(next)
    }
}

/** Most screenshots are white, and so is what stands on them. */
internal fun ReadOnlyDialogsCheck.checkWhitePage(activity: Activity, folder: File) {
    val screen = activity.resources.displayMetrics
    val page = picture(File(folder, "white.png"), screen.widthPixels / 2, screen.heightPixels / 2, Color.WHITE)
    val row = CachedMessage(5, "白底截图的说明", 5, false, true, source = TLRPC.TL_message().apply { id = 5; message = "白底截图的说明"; grouped_id = 79 }, media = CachedMedia(MediaKind.Photo, "图", file = page, image = page))
    show(activity) { LocalMediaViewer(listOf(row, row.copy(id = 6)), 5, onOpenExternal = {}, onSaveToLocal = { Result.success("") }) {} }
    await("the page") { hasDescription("全屏本机图片") && has("白底截图的说明") && has("1 / 2") }
    settle()
    keepShot("white")
    val shot = checkNotNull(uiAutomation.takeScreenshot()).let { raw -> raw.copy(Bitmap.Config.ARGB_8888, false).also { raw.recycle() } }
    /** White against what is just beside something. */
    fun contrast(node: AccessibilityNodeInfo): Double {
        val place = Rect().also(node::getBoundsInScreen)
        return ColorUtils.calculateContrast(Color.WHITE, shot.getPixel((place.left - 3).coerceAtLeast(0), place.centerY()) or (0xFF shl 24))
    }
    try {
        for (text in listOf("白底截图的说明", "1 / 2")) contrast(nodes().first { it.text?.toString() == text }).let { check(it >= 4.5) { "$text: $it" } }
        for (icon in listOf(CLOSE_VIEWER, "保存", "更多")) contrast(nodes().first { it.contentDescription?.toString() == icon }).let { check(it >= 3.0) { "$icon: $it" } }
    } finally { shot.recycle() }
}

/** For a person to look at. Only fixtures are in it. */
internal fun ReadOnlyDialogsCheck.keepShot(name: String) {
    uiAutomation.takeScreenshot()?.let { shot -> File(targetContext.filesDir, "viewer-$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }; shot.recycle() }
}

/** The controls of a video that plays go away. A tap brings them back. */
private fun ReadOnlyDialogsCheck.pressMissingControls() {
    if (!hasDescription("播放进度") && hasDescription(VIDEO)) pressDescription(VIDEO)
}
