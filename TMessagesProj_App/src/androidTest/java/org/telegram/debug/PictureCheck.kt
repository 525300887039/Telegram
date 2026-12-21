package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.compose.runtime.*
import org.telegram.tgnet.TLRPC
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs

/** Pictures as a device shows them: in a chat, in a link preview and on a page of the viewer. Parts of the "fixes" suite, fixtures only. */

internal fun picture(file: File, width: Int, height: Int, color: Int = Color.MAGENTA): File {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    bitmap.recycle()
    return file
}

private fun ReadOnlyDialogsCheck.bounds(text: String) = Rect().also { nodes().first { node -> node.text?.toString() == text }.getBoundsInScreen(it) }

/** Of a picture, by what it is described as. */
private fun ReadOnlyDialogsCheck.frame(description: String) =
    Rect().also { nodes().first { node -> node.contentDescription?.toString() == description }.getBoundsInScreen(it) }

/** What is on the screen now. There is nothing to be had while a protected page is still closing. */
private fun ReadOnlyDialogsCheck.screen(): Bitmap {
    var shot: Bitmap? = null
    await("a screenshot") { uiAutomation.takeScreenshot()?.also { shot = it } != null }
    return checkNotNull(shot).copy(Bitmap.Config.ARGB_8888, false)
}

private fun near(color: Int, wanted: Int) =
    abs(Color.red(color) - Color.red(wanted)) < 30 && abs(Color.green(color) - Color.green(wanted)) < 30 && abs(Color.blue(color) - Color.blue(wanted)) < 30

internal fun ReadOnlyDialogsCheck.checkPicturePlaces(activity: Activity, folder: File, store: ChatDraftStore) {
    val file = picture(File(folder, "later.png"), 1280, 720)
    val preview = ByteArrayOutputStream().also { out ->
        Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }.compress(Bitmap.CompressFormat.PNG, 100, out)
    }.toByteArray()
    fun row(here: File?) = CachedMessage(
        1, "图片说明", 1_700_000_000, false, true, source = TLRPC.TL_message().apply { id = 1; message = "图片说明" },
        media = CachedMedia(MediaKind.Photo, "图 1", file = here, image = here, width = 1280, height = 720, preview = preview)
    )
    var rows by mutableStateOf(listOf(row(null)))
    show(activity) { CachedChatBody(ChatKey(DialogAccount(0, 101, 83), -9230), Result.success(rows), store, onRefresh = {}) }
    await("the place of the picture") { hasDescription("图 1") && has("图片说明") }
    settle()
    val place = frame("图 1")
    val text = bounds("图片说明")
    fun middle() = screen().getPixel(place.centerX(), place.centerY())
    check(place.width() > place.height() && abs(place.width() * 720f / 1280 - place.height()) < 4) { "Not the shape of the picture: $place" }
    check(near(middle(), Color.CYAN)) { "The preview from the message does not show: ${Integer.toHexString(middle())}" }
    runOnMainSync { rows = listOf(row(file)) }
    await("the picture itself") { near(middle(), Color.MAGENTA) }
    check(frame("图 1") == place && bounds("图片说明") == text) { "The chat moved when the picture came: $place to ${frame("图 1")}, $text to ${bounds("图片说明")}" }
    val sharpness = checkNotNull(ExpressiveBitmapCache.getCached(file.absolutePath, 1024)).width
    check(sharpness in 1020..1024) { "Read with only $sharpness pixels" }
}

internal fun ReadOnlyDialogsCheck.checkLinkPreview(activity: Activity, folder: File, store: ChatDraftStore) {
    val file = picture(File(folder, "link.png"), 1280, 640)
    val text = "看看 https://example.com/page"
    fun row(small: Boolean, above: Boolean) = CachedMessage(
        2, text, 1_700_000_000, false, true,
        source = TLRPC.TL_message().apply {
            id = 2; message = text; invert_media = above
            media = TLRPC.TL_messageMediaWebPage().apply { webpage = TLRPC.TL_webPage().apply { url = "https://example.com/page" } }
        },
        media = CachedMedia(MediaKind.WebPage, "网页标题", "网页描述", image = file, width = 1280, height = 640, site = "Example", link = LinkPicture(small, video = false))
    )
    var rows by mutableStateOf(listOf(row(small = false, above = false)))
    show(activity) { CachedChatBody(ChatKey(DialogAccount(0, 101, 84), -9231), Result.success(rows), store, onRefresh = {}) }
    // Switching picture sizes can temporarily remove the image while the new bitmap is decoded.
    // Read each node once per attempt so the picture and its neighbours come from the same traversal.
    fun preview(small: Boolean = false, above: Boolean = false): Boolean {
        val snapshot = nodes()
        fun label(value: String) = snapshot.firstOrNull { it.text?.toString() == value }
            ?.let { Rect().also(it::getBoundsInScreen) }
        val picture = snapshot.firstOrNull { it.contentDescription?.toString() == "链接预览图" }
            ?.let { Rect().also(it::getBoundsInScreen) } ?: return false
        if (picture.isEmpty) return false
        val message = label(text) ?: return false
        val site = label("Example") ?: return false
        val title = label("网页标题") ?: return false
        val detail = label("网页描述") ?: return false
        if (small) {
            if (picture.width() != picture.height() || picture.left < title.right || picture.top >= detail.bottom) return false
        } else {
            if (picture.top < detail.bottom || picture.width() <= 2 * picture.height() - 4) return false
            if (above) {
                if (picture.bottom > message.top) return false
            } else if (message.bottom > site.top) return false
        }
        val shot = screen()
        return try {
            val x = picture.centerX()
            val y = picture.centerY()
            x in 0 until shot.width && y in 0 until shot.height && near(shot.getPixel(x, y), Color.MAGENTA)
        } finally { shot.recycle() }
    }
    await("the large picture below the description and the message") { preview() }
    runOnMainSync { rows = listOf(row(small = true, above = false)) }
    await("a small picture beside the text") { preview(small = true) }
    runOnMainSync { rows = listOf(row(small = false, above = true)) }
    await("the preview above the text") { preview(above = true) }
}

internal fun ReadOnlyDialogsCheck.checkPicturePage(activity: Activity, folder: File, clip: File) {
    for ((shape, side) in listOf((1280 to 960) to 1024, (2560 to 1440) to 1024, (2560 to 1440) to 2560, (800 to 600) to 1024)) {
        val read = checkNotNull(decodeCachedImage(picture(File(folder, "scale.png"), shape.first, shape.second), side))
        val wanted = minOf(side, shape.first)
        check(read.width in wanted - 3..wanted && abs(read.width * shape.second / shape.first - read.height) < 3) { "$shape read for $side is ${read.width} x ${read.height}" }
    }
    val metrics = activity.resources.displayMetrics
    // The platform fits this dialog outside a side cutout. Measure its available width independently.
    val availableWidth = if (android.os.Build.VERSION.SDK_INT >= 30) {
        val window = activity.windowManager.currentWindowMetrics
        val safe = window.windowInsets.getInsetsIgnoringVisibility(
            android.view.WindowInsets.Type.displayCutout() or android.view.WindowInsets.Type.navigationBars())
        window.bounds.width() - safe.left - safe.right
    } else metrics.widthPixels
    val image = picture(File(folder, "page.png"), 2560, 1440)
    fun photo(id: Int, timer: Int = 0) = CachedMessage(id, "", id, mine = timer > 0, replyable = true, secretMediaTtlSeconds = timer,
        media = CachedMedia(MediaKind.Photo, "图 $id", file = image, image = image, secretTtlSeconds = timer))
    show(activity) { LocalMediaViewer(listOf(photo(1), photo(2)), 1, onClose = {}) }
    val label = "全屏本机图片"
    await("the page") { hasDescription(label) && has("关闭查看器") && has("放大") && has("1 / 2") }
    val page = frame(label)
    check(page.width() >= availableWidth * 0.95f && page.height() >= metrics.heightPixels * 0.8f) { "The picture has only $page" }

    /** How much of the page is picture, along the lines through its middle. */
    fun covered(color: Int = Color.MAGENTA): Pair<Float, Float> {
        val shot = screen()
        val across = (page.left until page.right).count { near(shot.getPixel(it, page.centerY()), color) }
        val down = (page.top until page.bottom).count { near(shot.getPixel(page.centerX(), it), color) }
        return across / page.width().toFloat() to down / page.height().toFloat()
    }
    tapDescription(label)
    await("a tap leaves nothing but the picture") { !has("关闭查看器") && !has("放大") && covered().let { maxOf(it.first, it.second) } > 0.98f }
    val whole = covered()
    tapDescription(label)
    await("a tap brings the controls back") { has("关闭查看器") && has("放大") }
    tap("放大")
    await("twice as large") { has("2×") }
    tapDescription(label)
    await("a larger picture goes on beyond the place it had") {
        covered().let { it.first > minOf(whole.first * 2, 1f) - 0.02f && it.second > minOf(whole.second * 2, 1f) - 0.02f }
    }
    tapDescription(label)
    tap("适合屏幕")
    await("all of it again") { has("1×") }

    // What says that a picture is timed is on the same page, above the picture.
    show(activity) { LocalMediaViewer(listOf(photo(3, timer = 30)), 3, onClose = {}) }
    await("the timed picture") { hasDescription(label) && has("限时媒体 · 30秒") }
    check(frame(label).let { it.width() >= availableWidth * 0.95f && it.contains(bounds("限时媒体 · 30秒")) }) { "The notice is beside the page: ${bounds("限时媒体 · 30秒")}" }

    val film = CachedMessage(4, "", 4, false, true, media = CachedMedia(MediaKind.Video, "视频 4", file = clip))
    show(activity) { LocalMediaViewer(listOf(film), 4, onClose = {}) }
    await("the video") { has("播放本机视频") && has("视频 4") }
    // Black until it plays.
    await("the video uses the height beside its controls") { covered(Color.BLACK).let { it.second > 0.65f || it.first > 0.9f } }
}
