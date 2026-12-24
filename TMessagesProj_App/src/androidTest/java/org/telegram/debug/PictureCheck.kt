package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.util.TypedValue
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.toArgb
import org.telegram.messenger.FileLoader
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.NotificationsController
import org.telegram.messenger.ThemePalette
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
internal fun ReadOnlyDialogsCheck.screen(): Bitmap {
    var shot: Bitmap? = null
    await("a screenshot") { uiAutomation.takeScreenshot()?.also { shot = it } != null }
    val raw = checkNotNull(shot)
    return try { raw.copy(Bitmap.Config.ARGB_8888, false) } finally { raw.recycle() }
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
    fun middle(): Int {
        val shot = screen()
        return try { shot.getPixel(place.centerX(), place.centerY()) } finally { shot.recycle() }
    }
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
    // An unzoomed 16:9 photo can already fill a landscape page. The centre marker is
    // one eighth of each dimension, so it remains measurable at both 1x and 2x.
    val image = File(folder, "page.png")
    val fixture = Bitmap.createBitmap(2560, 1440, Bitmap.Config.ARGB_8888)
    try {
        fixture.eraseColor(Color.MAGENTA)
        Canvas(fixture).drawRect(1120f, 630f, 1440f, 810f, Paint().apply { color = Color.CYAN })
        image.outputStream().use { check(fixture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    } finally { fixture.recycle() }
    fun photo(id: Int, timer: Int = 0) = CachedMessage(id, "", id, mine = timer > 0, replyable = true, secretMediaTtlSeconds = timer,
        media = CachedMedia(MediaKind.Photo, "图 $id", file = image, image = image, secretTtlSeconds = timer))
    show(activity) { LocalMediaViewer(listOf(photo(1), photo(2)), 1, onClose = {}) }
    val label = "全屏本机图片"
    await("the page, and nothing to read on it") { hasDescription(label) && hasDescription(CLOSE_VIEWER) && nodes().all { it.text.isNullOrBlank() } }
    check(!hasDescription("更多")) { "There is a menu with nothing in it" }
    keepShot("picture")
    tapDescription(label)
    await("a tap leaves nothing but the picture") { hasDescription(label) && !hasDescription(CLOSE_VIEWER) }
    // Wait for the dialog's insets before fixing the measurement area. Zooming changes
    // the rendered image, not the viewport used to measure it.
    settle()
    val page = frame(label)
    check(page.width() >= availableWidth * 0.95f && page.height() >= metrics.heightPixels * 0.8f) { "The picture has only $page" }

    data class Axis(val pixels: Int, val marker: Int) {
        fun fits(length: Int, expected: Float): Boolean =
            abs(pixels - minOf(expected, length.toFloat())) <= length * 0.02f &&
                marker > 0 && abs(marker - expected / 8f) <= 4f
    }
    val fitted = minOf(page.width() / 2560f, page.height() / 1440f)
    fun checkPhoto(scale: Int) {
        var measured = "no frame"
        try {
            await("picture and centre marker at $scale×") {
                if (!hasDescription(label) || hasDescription(CLOSE_VIEWER)) return@await false
                val shot = screen()
                try {
                    fun scan(range: IntRange, pixel: (Int) -> Int): Axis {
                        var background = 0
                        var marker = 0
                        for (i in range) {
                            val color = pixel(i)
                            if (near(color, Color.CYAN)) marker++ else if (near(color, Color.MAGENTA)) background++
                        }
                        return Axis(background + marker, marker)
                    }
                    val x = scan(page.left until page.right) { shot.getPixel(it, page.centerY()) }
                    val y = scan(page.top until page.bottom) { shot.getPixel(page.centerX(), it) }
                    measured = "x=$x y=$y"
                    x.fits(page.width(), 2560f * fitted * scale) && y.fits(page.height(), 1440f * fitted * scale)
                } finally { shot.recycle() }
            }
        } catch (failure: IllegalStateException) {
            throw IllegalStateException("$scale× viewport=$page $measured", failure)
        }
    }
    checkPhoto(1)
    gesture(label, "放大")
    checkPhoto(2)
    gesture(label, "适合屏幕")
    checkPhoto(1)
    tapDescription(label)
    await("a tap brings the controls back") { hasDescription(CLOSE_VIEWER) }

    // What says that a picture is timed is on the same page, above the picture.
    show(activity) { LocalMediaViewer(listOf(photo(3, timer = 30)), 3, onClose = {}) }
    await("the timed picture") { hasDescription(label) && has("限时媒体 · 30秒") }
    check(frame(label).let { it.width() >= availableWidth * 0.95f && it.contains(bounds("限时媒体 · 30秒")) }) { "The notice is beside the page: ${bounds("限时媒体 · 30秒")}" }

    // Without a message: a video that was picked and not sent yet.
    val film = CachedMessage(4, "", 4, false, true, media = CachedMedia(MediaKind.Video, "视频 4", file = clip))
    show(activity) { LocalMediaViewer(listOf(film), 4, onClose = {}) }
    await("the video plays") { videoPlays() }
    await("the video is as wide or as tall as the page") {
        if (hasDescription(CLOSE_VIEWER)) return@await false // Its button is in the middle, over the picture.
        val shot = screen()
        try {
            val across = (page.left until page.right).count { !near(shot.getPixel(it, page.centerY()), Color.BLACK) }
            val down = (page.top until page.bottom).count { !near(shot.getPixel(page.centerX(), it), Color.BLACK) }
            across > page.width() * 0.95f || down > page.height() * 0.95f
        } finally { shot.recycle() }
    }
}

/** A page shows the copy that is here until the original of the same photo comes. Nothing is loaded: the test puts the file there and tells of it. */
internal fun ReadOnlyDialogsCheck.checkOriginalPicture(activity: Activity, folder: File) {
    val number = System.nanoTime()
    fun size(kind: Char, width: Int, height: Int) = TLRPC.TL_photoSize().apply {
        type = kind.toString(); w = width; h = height
        location = TLRPC.TL_fileLocationToBeDeprecated().apply { volume_id = -number; local_id = kind.code }
    }
    val smaller = size('x', 1280, 720)
    val original = size('y', 2560, 1440)
    val here = picture(File(folder, "smaller.png"), 1280, 720)
    val arrived = FileLoader.getInstance(0).getPathToAttach(original, true)
    check(!arrived.exists()) { "Refuse to overwrite a cached media file" }
    fun photo(id: Int, timer: Int = 0) = CachedMessage(id, "", id, mine = timer > 0, replyable = true, secretMediaTtlSeconds = timer,
        source = TLRPC.TL_message().apply {
            this.id = id
            media = TLRPC.TL_messageMediaPhoto().apply { photo = TLRPC.TL_photo().apply { this.id = number; sizes.add(smaller); sizes.add(original) } }
        },
        media = CachedMedia(MediaKind.Photo, "图 $id", file = here, image = here, secretTtlSeconds = timer))
    val label = "全屏本机图片"
    /** The menu has nothing else for these pages, so there is only one while there is something to load. */
    fun offered(): Boolean {
        if (!hasDescription("更多")) return false
        // A menu that is just closing can still be the window on top.
        await("the menu") { has("加载原图") || run { if (hasDescription("更多")) runCatching { pressDescription("更多") }; settle(); has("加载原图") } }
        sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        await("the menu is closed") { hasDescription(label) && !has("加载原图") }
        settle()
        return true
    }
    fun shows(color: Int): Boolean {
        val page = frame(label)
        val shot = screen()
        return try { near(shot.getPixel(page.centerX(), page.centerY()), color) } finally { shot.recycle() }
    }
    fun tell(name: String, file: File) = runOnMainSync { NotificationCenter.getInstance(0).postNotificationName(NotificationCenter.fileLoaded, name, file) }
    try {
        show(activity) { LocalMediaViewer(listOf(photo(5, timer = 30)), 5, onClose = {}) }
        await("the timed picture") { hasDescription(label) && has("限时媒体 · 30秒") }
        settle()
        check(!offered()) { "The original of a timed picture is offered" }
        show(activity) { LocalMediaViewer(listOf(photo(6)), 6, onClose = {}) }
        await("the copy that is here, and the offer") { hasDescription(label) && offered() && shows(Color.MAGENTA) }
        arrived.parentFile?.mkdirs()
        picture(arrived, 2560, 1440, Color.CYAN)
        // The original is there from now on, but only its own name says so.
        for (name in listOf(FileLoader.getAttachFileName(smaller), "${-number - 1}_${'y'.code}.jpg")) {
            tell(name, here)
            settle()
            check(offered() && shows(Color.MAGENTA)) { "The page looked for its original again because $name came" }
        }
        tell(FileLoader.getAttachFileName(original), arrived)
        await("the original, and nothing left to load") { hasDescription(label) && !hasDescription("更多") && shows(Color.CYAN) }
    } finally { arrived.delete() }
}

/** The bubble of an own message while its chat is open: it has the colour that was chosen at once, by day and by night. */
internal fun ReadOnlyDialogsCheck.checkBubbleColours(activity: Activity, store: ChatDraftStore) {
    val words = "我的气泡"
    val row = CachedMessage(1, words, 1_700_000_000, true, true, source = TLRPC.TL_message().apply { id = 1; message = words })
    val look = ExpressiveAppearanceStore
    val chosen = onMain { look.ensureLoaded(); look.bubbleColor }
    var dark by mutableStateOf(false)
    fun page(content: @Composable ColumnScope.() -> Unit) = show(activity) { ExpressiveTheme(dark = dark, dynamicColor = false) { content() } }
    fun paper(): Int {
        val place = bounds(words)
        val shot = screen()
        return try { shot.getPixel(place.left - (6 * activity.resources.displayMetrics.density).toInt(), place.centerY()) } finally { shot.recycle() }
    }
    page { CachedChatBody(ChatKey(DialogAccount(0, 101, 83), -9240), Result.success(listOf(row)), store, onRefresh = {}) }
    await("the message") { has(words) }
    try {
        for (night in listOf(false, true, false)) for (choice in BubbleColorChoice.entries) {
            runOnMainSync { dark = night; look.bubbleColor = choice }
            val wanted = (choice.paper(night) ?: (if (night) ExpressiveDarkColors else ExpressiveLightColors).primaryContainer).toArgb()
            await("$choice, dark $night") { paper() == wanted }
            keepShot("bubble-${if (night) "dark" else "light"}-$choice")
        }
        for (night in listOf(false, true)) {
            runOnMainSync { dark = night; look.bubbleColor = BubbleColorChoice.Green }
            page { Surface { SettingsPage { AppearanceLines() } } }
            await("the choices") { has(BubbleColorChoice.Green.label) }
            settle()
            keepShot("bubble-choices-${if (night) "dark" else "light"}")
        }
    } finally { runOnMainSync { look.bubbleColor = chosen } }
}

/** The bubble of the others can be told from the page on every background. */
internal fun ReadOnlyDialogsCheck.checkChatBackgrounds(activity: Activity, store: ChatDraftStore) {
    val words = "对方的气泡"
    val row = CachedMessage(1, words, 1_700_000_000, false, true, source = TLRPC.TL_message().apply { id = 1; message = words })
    val look = ExpressiveAppearanceStore
    val chosen = onMain { look.ensureLoaded(); look.chatBackground }
    var dark by mutableStateOf(false)
    show(activity) {
        val column = this
        ExpressiveTheme(dark = dark, dynamicColor = false) {
            with(column) { CachedChatBody(ChatKey(DialogAccount(0, 101, 83), -9241), Result.success(listOf(row)), store, onRefresh = {}) }
        }
    }
    await("the message") { has(words) }
    val dp = activity.resources.displayMetrics.density
    try {
        for (night in listOf(false, true)) for (choice in ChatBackgroundChoice.entries) {
            runOnMainSync { dark = night; look.chatBackground = choice }
            val colors = if (night) ExpressiveDarkColors else ExpressiveLightColors
            val plain = choice == ChatBackgroundChoice.Plain
            val bubble = (if (plain) colors.surfaceContainer else colors.surface).toArgb()
            val page = (if (plain) colors.surface else colors.surfaceContainer).toArgb()
            await("$choice, dark $night") {
                val place = bounds(words)
                val shot = screen()
                try {
                    val beside = HashSet<Int>()
                    val left = shot.width * 3 / 4
                    for (y in place.centerY() until place.centerY() + (24 * dp).toInt()) for (x in left until left + (80 * dp).toInt()) beside += shot.getPixel(x, y)
                    shot.getPixel(place.left - (6 * dp).toInt(), place.centerY()) == bubble && bubble !in beside && when (choice) {
                        ChatBackgroundChoice.Gradient -> true
                        ChatBackgroundChoice.Dots -> page in beside && colors.outlineVariant.toArgb() in beside
                        else -> beside == setOf(page)
                    }
                } finally { shot.recycle() }
            }
            keepShot("background-${if (night) "dark" else "light"}-$choice")
        }
    } finally { runOnMainSync { look.chatBackground = chosen } }
}

/** The start of the app and the windows for a date and a time go by the theme of the app, which can differ from that of the system. */
internal fun ReadOnlyDialogsCheck.checkSystemTheme(activity: Activity) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    fun dark() = activity.resources.configuration.isNightModeActive
    val system = onMain { dark() }
    try {
        for (mode in listOf(ExpressiveThemeMode.Dark, ExpressiveThemeMode.Light, ExpressiveThemeMode.Dark)) {
            runOnMainSync { tellSystemTheme(activity, mode) }
            await("$mode") { onMain { dark() } == (mode == ExpressiveThemeMode.Dark) }
        }
    } finally { runOnMainSync { tellSystemTheme(activity, ExpressiveThemeMode.System) } }
    await("the theme of the system again") { onMain { dark() } == system }
    // The start is drawn with a theme other than that of the system only if its ground is a resource.
    for (night in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
        val start = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply { uiMode = uiMode and Configuration.UI_MODE_NIGHT_MASK.inv() or night })
        start.setTheme(activity.packageManager.getActivityInfo(activity.componentName, 0).themeResource)
        check(TypedValue().also { start.theme.resolveAttribute(android.R.attr.windowBackground, it, true) }.resourceId != 0) { "The start keeps to the theme of the system, night mode $night" }
    }
}

internal fun ReadOnlyDialogsCheck.checkNotificationAvatars() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
    fun colours(dark: Boolean) = (1L..7L).map { person ->
        ThemePalette.setCurrentThemeDark(dark)
        val picture = checkNotNull(NotificationsController.loadMultipleAvatars(arrayListOf<Any>(TLRPC.TL_user().apply { id = person; first_name = "林" })))
        try { picture.getPixel(picture.width / 2, picture.height / 12) } finally { picture.recycle() }
    }
    val before = ThemePalette.isCurrentThemeDark()
    try {
        val day = colours(false)
        check(day.toSet().size == 7) { "Some have the same: ${day.map(Integer::toHexString)}" }
        for (colour in day) listOf(Color.red(colour), Color.green(colour), Color.blue(colour)).let { check(it.max() - it.min() > 60) { "Grey: ${Integer.toHexString(colour)}" } }
        check(day == colours(true)) { "Not the same at night" }
    } finally { ThemePalette.setCurrentThemeDark(before) }
}
