package org.telegram.ui.expressive

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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

private fun scheduleKeepMediaCleanup() {
    SharedConfig.lastKeepMediaCheckTime = 0
    runCatching { AutoDeleteMediaTask.run() }
}

@Composable
internal fun KeepMediaSettingsCard(accountSlot: Int) {
    val cache = remember(accountSlot) { MessagesController.getInstance(accountSlot).cacheByChatsController }
    var revision by remember { mutableIntStateOf(0) }
    val types = listOf(
        CacheByChatsController.KEEP_MEDIA_TYPE_USER to "私聊",
        CacheByChatsController.KEEP_MEDIA_TYPE_GROUP to "群组",
        CacheByChatsController.KEEP_MEDIA_TYPE_CHANNEL to "频道"
    )
    var limit by remember { mutableIntStateOf(SharedConfig.getPreferences().getInt("cache_limit", Int.MAX_VALUE)) }
    SettingsCard(Ex.keepMedia) {
        Text("超过保留期且未打开的媒体会在后台自动从本机删除，可随时从云端重新下载。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        types.forEach { (type, label) ->
            val current = remember(revision) { cache.getKeepMedia(type) }
            Text("$label 媒体保留", style = MaterialTheme.typography.labelMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                KEEP_MEDIA_CHOICES.forEach { choice ->
                    FilterChip(
                        selected = current == choice.value,
                        onClick = { cache.setKeepMedia(type, choice.value); revision++; scheduleKeepMediaCleanup() },
                        label = { Text(choice.label) }
                    )
                }
            }
        }
        HorizontalDivider()
        Text("缓存最大占用", style = MaterialTheme.typography.labelMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CACHE_LIMIT_CHOICES_GB.forEach { gb ->
                FilterChip(
                    selected = limit == gb,
                    onClick = {
                        limit = gb
                        SharedConfig.getPreferences().edit().putInt("cache_limit", gb).apply()
                        scheduleKeepMediaCleanup()
                    },
                    label = { Text(formatCacheLimit(gb)) }
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// P2-B7: privacy — default auto-delete timer and archive & mute new non-contacts
// ---------------------------------------------------------------------------------------------

internal val DEFAULT_TTL_CHOICES = listOf(0, 86_400, 604_800, 2_678_400)

@Composable
internal fun PrivacyExtrasCard(accountSlot: Int) {
    val scope = rememberCoroutineScope()
    var ttl by remember(accountSlot) { mutableStateOf<Int?>(null) }
    var global by remember(accountSlot) { mutableStateOf<TLRPC.GlobalPrivacySettings?>(null) }
    var error by remember(accountSlot) { mutableStateOf<String?>(null) }
    var busy by remember(accountSlot) { mutableStateOf(false) }
    LaunchedEffect(accountSlot) {
        runCatching { (sendExpressiveRpc(accountSlot, TLRPC.TL_messages_getDefaultHistoryTTL()) as? TLRPC.TL_defaultHistoryTTL)?.period ?: 0 }
            .onSuccess { ttl = it }.onFailure { error = formatExpressiveRpcError(it, "读取默认自毁设置失败") }
        runCatching { sendExpressiveRpc(accountSlot, TL_account.getGlobalPrivacySettings()) as? TLRPC.GlobalPrivacySettings }
            .onSuccess { global = it }.onFailure { error = formatExpressiveRpcError(it, "读取隐私设置失败") }
    }
    SettingsCard(Ex.privacyExtras) {
        Text("新聊天的默认消息自动删除", style = MaterialTheme.typography.labelMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            DEFAULT_TTL_CHOICES.forEach { period ->
                FilterChip(
                    selected = ttl == period,
                    enabled = ttl != null && !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            try {
                                sendExpressiveRpc(accountSlot, TLRPC.TL_messages_setDefaultHistoryTTL().apply { this.period = period })
                                ttl = period
                                error = null
                            } catch (c: CancellationException) { throw c }
                            catch (e: Exception) { error = formatExpressiveRpcError(e, "设置失败") }
                            finally { busy = false }
                        }
                    },
                    label = { Text(formatHistoryTtlChoice(period)) }
                )
            }
        }
        val settings = global
        SettingsSwitchRow(
            title = "自动归档并静音陌生人",
            subtitle = "非联系人发来的新会话自动移入归档并静音",
            checked = settings?.archive_and_mute_new_noncontact_peers == true,
            onCheckedChange = { enabled ->
                val current = settings ?: return@SettingsSwitchRow
                busy = true
                scope.launch {
                    try {
                        current.archive_and_mute_new_noncontact_peers = enabled
                        val res = sendExpressiveRpc(accountSlot, TL_account.setGlobalPrivacySettings().apply { this.settings = current })
                        global = (res as? TLRPC.GlobalPrivacySettings) ?: current
                        error = null
                    } catch (c: CancellationException) { throw c }
                    catch (e: Exception) {
                        current.archive_and_mute_new_noncontact_peers = !enabled
                        error = formatExpressiveRpcError(e, "设置失败")
                    }
                    finally { busy = false }
                }
            }
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

// ---------------------------------------------------------------------------------------------
// P2-B7: appearance — font scale, own-bubble colour and chat background
// ---------------------------------------------------------------------------------------------

internal const val EXPRESSIVE_PREF_FONT_SCALE = "expressive_font_scale"
internal const val EXPRESSIVE_PREF_BUBBLE_COLOR = "expressive_bubble_color"
internal const val EXPRESSIVE_PREF_CHAT_BACKGROUND = "expressive_chat_background"

internal val FONT_SCALE_CHOICES = listOf(0.9f, 1.0f, 1.1f, 1.2f, 1.3f)

internal enum class BubbleColorChoice(val label: String, val argb: Long) {
    Theme("跟随主题", 0),
    Blue("蓝", 0xFFD3E3FD),
    Green("绿", 0xFFD7F5DC),
    Purple("紫", 0xFFEADDFF),
    Orange("橙", 0xFFFFE0C2),
    Pink("粉", 0xFFFFD8E4)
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
internal fun ownBubbleColor(default: Color): Color {
    ExpressiveAppearanceStore.ensureLoaded()
    val choice = ExpressiveAppearanceStore.bubbleColor
    if (choice == BubbleColorChoice.Theme) return default
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val c = Color(choice.argb)
    // Dark themes use a deepened variant so text stays readable.
    return if (dark) Color(c.red * 0.35f, c.green * 0.35f, c.blue * 0.45f, 1f) else c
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
        ChatBackgroundChoice.Dots -> this.background(
            Brush.radialGradient(listOf(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f), base))
        )
    }
}

@Composable
internal fun AppearanceExtrasSection() {
    ExpressiveAppearanceStore.ensureLoaded()
    HorizontalDivider()
    Text(Ex.fontSize, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FONT_SCALE_CHOICES.forEach { s ->
            FilterChip(
                selected = ExpressiveAppearanceStore.fontScale == s,
                onClick = { ExpressiveAppearanceStore.fontScale = s; ExpressiveAppearanceStore.save() },
                label = { Text("${(s * 100).toInt()}%") }
            )
        }
    }
    Text(Ex.bubbleColor, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        BubbleColorChoice.entries.forEach { c ->
            FilterChip(
                selected = ExpressiveAppearanceStore.bubbleColor == c,
                onClick = { ExpressiveAppearanceStore.bubbleColor = c; ExpressiveAppearanceStore.save() },
                leadingIcon = if (c != BubbleColorChoice.Theme) ({
                    Box(Modifier.size(14.dp).background(Color(c.argb), shape = androidx.compose.foundation.shape.CircleShape))
                }) else null,
                label = { Text(c.label) }
            )
        }
    }
    Text(Ex.chatBackground, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        ChatBackgroundChoice.entries.forEach { b ->
            FilterChip(
                selected = ExpressiveAppearanceStore.chatBackground == b,
                onClick = { ExpressiveAppearanceStore.chatBackground = b; ExpressiveAppearanceStore.save() },
                label = { Text(b.label) }
            )
        }
    }
}
