package org.telegram.ui.expressive

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account

// ---------------------------------------------------------------------------------------------
// P2-B7: storage — keep-media period and cache size limit (native AutoDeleteMediaTask settings)
// ---------------------------------------------------------------------------------------------

internal data class KeepMediaChoice(val value: Int, val label: String)

internal val KEEP_MEDIA_CHOICES = listOf(
    KeepMediaChoice(CacheByChatsController.KEEP_MEDIA_ONE_DAY, "1 天"),
    KeepMediaChoice(CacheByChatsController.KEEP_MEDIA_TWO_DAY, "2 天"),
    KeepMediaChoice(CacheByChatsController.KEEP_MEDIA_ONE_WEEK, "1 周"),
    KeepMediaChoice(CacheByChatsController.KEEP_MEDIA_ONE_MONTH, "1 个月"),
    KeepMediaChoice(CacheByChatsController.KEEP_MEDIA_FOREVER, "永久")
)

/** Cache size limits in GB; Int.MAX_VALUE = unlimited (same encoding as the native "cache_limit"). */
internal val CACHE_LIMIT_CHOICES_GB = listOf(5, 16, 32, Int.MAX_VALUE)

internal fun formatCacheLimit(gb: Int): String = if (gb == Int.MAX_VALUE) "不限" else "$gb GB"

/** Frees at once what the settings do not keep any more. */
private fun freeNow() {
    SharedConfig.lastKeepMediaCheckTime = 0
    runCatching { AutoDeleteMediaTask.run() }
}

/** Whether files go at once when [wanted] is chosen instead of [now]. */
internal fun keepsLess(now: Int, wanted: Int): Boolean =
    CacheByChatsController.getDaysInSeconds(wanted) < CacheByChatsController.getDaysInSeconds(now)

private fun keepMediaLabel(value: Int) = KEEP_MEDIA_CHOICES.firstOrNull { it.value == value }?.label ?: "自动"

/** Files of all accounts are kept the same way, and it is not known whose they are. */
private fun alsoOthers(): String =
    if ((0 until UserConfig.MAX_ACCOUNT_COUNT).count { UserConfig.getInstance(it).isClientActivated } > 1) "（包括其他账号的）" else ""

/** Something to keep less of, for which files are deleted at once. */
private class LessKept(val title: String, val about: String, val action: String, val save: () -> Unit)

@Composable
private fun AskToKeepLess(asked: LessKept, onDone: () -> Unit) = AskDialog(asked.title, asked.action, onAction = {
    onDone()
    asked.save()
    freeNow()
}, onDismiss = onDone, dangerous = true) { Text(asked.about) }

/** How long files that nobody opens stay on the device, for each kind of chat. */
@Composable
internal fun KeepMediaLines(accountSlot: Int) {
    val cache = remember(accountSlot) { MessagesController.getInstance(accountSlot).cacheByChatsController }
    var changes by remember { mutableIntStateOf(0) }
    var asked by remember { mutableStateOf<LessKept?>(null) }
    listOf(
        CacheByChatsController.KEEP_MEDIA_TYPE_USER to "私聊",
        CacheByChatsController.KEEP_MEDIA_TYPE_GROUP to "群组",
        CacheByChatsController.KEEP_MEDIA_TYPE_CHANNEL to "频道"
    ).forEach { (type, label) ->
        val now = remember(accountSlot, changes) { cache.getKeepMedia(type) }
        MenuLine(label, KEEP_MEDIA_CHOICES.map { it.value }, now, ::keepMediaLabel) { wanted ->
            fun save() { cache.setKeepMedia(type, wanted); changes++ }
            if (keepsLess(now, wanted)) {
                val time = keepMediaLabel(wanted)
                asked = LessKept(
                    "${label}只保留 ${time}内打开过的文件？", "${label}里超过 ${time}没打开过的图片、视频和文件${alsoOthers()}会马上从本机删除，需要时可以重新下载。", "清除更早的", ::save
                )
            } else {
                save()
                freeNow()
            }
        }
    }
    asked?.let { AskToKeepLess(it) { asked = null } }
}

/** How much the files on the device may take up. */
@Composable
internal fun CacheLimitLine() {
    val prefs = remember { SharedConfig.getPreferences() }
    var now by remember { mutableIntStateOf(prefs.getInt("cache_limit", Int.MAX_VALUE)) }
    var asked by remember { mutableStateOf<LessKept?>(null) }
    MenuLine("缓存最多占用", CACHE_LIMIT_CHOICES_GB, now, ::formatCacheLimit) { wanted ->
        fun save() { now = wanted; prefs.edit().putInt("cache_limit", wanted).apply() }
        if (wanted < now) asked = LessKept(
            "缓存最多占用 ${formatCacheLimit(wanted)}？", "超出的部分${alsoOthers()}会从最久没打开过的文件开始马上从本机删除，需要时可以重新下载。", "清除超出的", ::save
        ) else {
            save()
            freeNow()
        }
    }
    asked?.let { AskToKeepLess(it) { asked = null } }
}

// ---------------------------------------------------------------------------------------------
// P2-B7: privacy — default auto-delete timer and archive & mute new non-contacts
// ---------------------------------------------------------------------------------------------

/** What becomes of messages in new chats, and of chats that strangers begin. */
@Composable
internal fun PrivacyExtrasLines(accountSlot: Int, note: MutableState<ActionNote?>) {
    val scope = rememberCoroutineScope()
    var ttl by remember(accountSlot) { mutableIntStateOf(0) }
    var global by remember(accountSlot) { mutableStateOf<TLRPC.GlobalPrivacySettings?>(null) }
    var failure by remember(accountSlot) { mutableStateOf<String?>(null) }
    var busy by remember(accountSlot) { mutableStateOf(false) }
    var attempt by remember(accountSlot) { mutableIntStateOf(0) }
    LaunchedEffect(accountSlot, attempt) {
        failure = null
        try {
            ttl = (sendExpressiveRpc(accountSlot, TLRPC.TL_messages_getDefaultHistoryTTL()) as TLRPC.TL_defaultHistoryTTL).period
            global = sendExpressiveRpc(accountSlot, TL_account.getGlobalPrivacySettings()) as TLRPC.GlobalPrivacySettings
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = failureText(error, "读取失败")
        }
    }
    fun save(change: suspend () -> Unit) {
        busy = true
        note.value = null
        scope.launch {
            try {
                change()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                note.value = ActionNote(failureText(error, "设置失败"), failed = true)
            } finally {
                busy = false
            }
        }
    }
    SettingsHeading(Ex.privacyExtras)
    val settings = global
    val problem = failure
    when {
        problem != null -> PageNote(problem, onRetry = { attempt++ })
        settings == null -> PageLoading()
        else -> {
            MenuLine("新聊天自动删除消息", HISTORY_TTL_CHOICES, ttl, ::formatHistoryTtlChoice, busy) { period ->
                save {
                    sendExpressiveRpc(accountSlot, TLRPC.TL_messages_setDefaultHistoryTTL().apply { this.period = period })
                    ttl = period
                }
            }
            SwitchLine("自动归档并静音陌生人", settings.archive_and_mute_new_noncontact_peers, enabled = !busy) { on ->
                save {
                    settings.archive_and_mute_new_noncontact_peers = on
                    try {
                        global = sendExpressiveRpc(accountSlot, TL_account.setGlobalPrivacySettings().apply { this.settings = settings }) as TLRPC.GlobalPrivacySettings
                    } catch (error: Exception) {
                        settings.archive_and_mute_new_noncontact_peers = !on
                        throw error
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// P2-B7: appearance — font scale, own-bubble colour and chat background
// ---------------------------------------------------------------------------------------------

internal const val EXPRESSIVE_PREF_FONT_SCALE = "expressive_font_scale"
internal const val EXPRESSIVE_PREF_BUBBLE_COLOR = "expressive_bubble_color"
internal const val EXPRESSIVE_PREF_CHAT_BACKGROUND = "expressive_chat_background"

internal val FONT_SCALE_CHOICES = listOf(0.9f, 1.0f, 1.1f, 1.2f, 1.3f)

/** A pale colour that is only made darker turns grey, so each has one of its own for a dark theme. */
internal enum class BubbleColorChoice(val label: String, private val light: Long, private val dark: Long) {
    Theme("跟随主题", 0, 0),
    Blue("蓝", 0xFFD3E3FD, 0xFF1F4A7C),
    Green("绿", 0xFFD7F5DC, 0xFF1F5434),
    Purple("紫", 0xFFEADDFF, 0xFF4F378B),
    Orange("橙", 0xFFFFE0C2, 0xFF6E4014),
    Pink("粉", 0xFFFFD8E4, 0xFF7A2F50);

    /** Null if the theme decides. */
    fun paper(dark: Boolean): Color? = if (this == Theme) null else Color(if (dark) this.dark else light)
}

internal enum class ChatBackgroundChoice(val label: String) {
    Theme("默认"),
    Plain("纯色"),
    Gradient("渐变"),
    Dots("网点")
}

/** Clamps a stored font scale to the supported range (falls back to 1.0 for corrupted values). */
internal fun sanitizeFontScale(raw: Float): Float =
    if (raw.isNaN() || raw < 0.8f || raw > 1.5f) 1.0f else raw

internal object ExpressiveAppearanceStore {
    private var loaded = false
    var fontScale by mutableStateOf(1.0f)
    var bubbleColor by mutableStateOf(BubbleColorChoice.Theme)
    var chatBackground by mutableStateOf(ChatBackgroundChoice.Theme)

    fun ensureLoaded() {
        if (loaded) return
        val prefs = runCatching { MessagesController.getGlobalMainSettings() }.getOrNull() ?: return
        fontScale = sanitizeFontScale(prefs.getFloat(EXPRESSIVE_PREF_FONT_SCALE, 1.0f))
        bubbleColor = BubbleColorChoice.entries.firstOrNull { it.name == prefs.getString(EXPRESSIVE_PREF_BUBBLE_COLOR, null) } ?: BubbleColorChoice.Theme
        chatBackground = ChatBackgroundChoice.entries.firstOrNull { it.name == prefs.getString(EXPRESSIVE_PREF_CHAT_BACKGROUND, null) } ?: ChatBackgroundChoice.Theme
        loaded = true
    }

    fun save() {
        runCatching {
            MessagesController.getGlobalMainSettings().edit()
                .putFloat(EXPRESSIVE_PREF_FONT_SCALE, fontScale)
                .putString(EXPRESSIVE_PREF_BUBBLE_COLOR, bubbleColor.name)
                .putString(EXPRESSIVE_PREF_CHAT_BACKGROUND, chatBackground.name)
                .apply()
        }
    }
}

/** Applies the user font scale on top of the system one. */
@Composable
internal fun ExpressiveFontScaleProvider(content: @Composable () -> Unit) {
    ExpressiveAppearanceStore.ensureLoaded()
    val base = LocalDensity.current
    val scale = ExpressiveAppearanceStore.fontScale
    if (scale == 1.0f) content()
    else CompositionLocalProvider(LocalDensity provides Density(base.density, base.fontScale * scale), content = content)
}

@Composable
private fun darkPage() = MaterialTheme.colorScheme.surface.luminance() < 0.5f

@Composable
internal fun ownBubbleColor(default: Color): Color {
    ExpressiveAppearanceStore.ensureLoaded()
    return ExpressiveAppearanceStore.bubbleColor.paper(darkPage()) ?: default
}

/** The bubble of the others. A plain page has the colour that it has elsewhere. */
@Composable
internal fun otherBubbleColor(): Color {
    ExpressiveAppearanceStore.ensureLoaded()
    return with(MaterialTheme.colorScheme) { if (ExpressiveAppearanceStore.chatBackground == ChatBackgroundChoice.Plain) surfaceContainer else surface }
}

/** Dots in even rows. They are drawn once, on a tile that is laid out over the whole page. */
private fun Modifier.dots(colour: Color): Modifier = drawWithCache {
    val step = 20.dp.roundToPx()
    val tile = ImageBitmap(step, step)
    Canvas(tile).drawCircle(Offset(step / 2f, step / 2f), 1.5.dp.toPx(), Paint().apply { color = colour })
    val tiles = ShaderBrush(ImageShader(tile, TileMode.Repeated, TileMode.Repeated))
    onDrawBehind { drawRect(tiles) }
}

@Composable
internal fun Modifier.expressiveChatBackground(base: Color): Modifier {
    ExpressiveAppearanceStore.ensureLoaded()
    return when (ExpressiveAppearanceStore.chatBackground) {
        ChatBackgroundChoice.Theme -> this
        ChatBackgroundChoice.Plain -> this.background(MaterialTheme.colorScheme.surface)
        ChatBackgroundChoice.Gradient -> this.background(
            Brush.verticalGradient(listOf(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f), base, MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.35f)))
        )
        ChatBackgroundChoice.Dots -> this.background(base).dots(MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
internal fun AppearanceLines() {
    val store = ExpressiveAppearanceStore
    store.ensureLoaded()
    ChoiceLine(Ex.fontSize) {
        FONT_SCALE_CHOICES.forEach { scale -> ChoiceChip("${(scale * 100).toInt()}%", store.fontScale == scale) { store.fontScale = scale; store.save() } }
    }
    ChoiceLine(Ex.bubbleColor) {
        val dark = darkPage()
        BubbleColorChoice.entries.forEach { choice ->
            ChoiceChip(choice.label, store.bubbleColor == choice, colour = choice.paper(dark)) { store.bubbleColor = choice; store.save() }
        }
    }
    ChoiceLine(Ex.chatBackground) {
        ChatBackgroundChoice.entries.forEach { choice -> ChoiceChip(choice.label, store.chatBackground == choice) { store.chatBackground = choice; store.save() } }
    }
}
