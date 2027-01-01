package org.telegram.ui.expressive

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.telegram.messenger.FileLoader
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

internal enum class PeerKind { User, Group, Channel, Self }

/** A count on a badge: there is no room for more than three digits. */
internal fun badgeCount(count: Int): String = if (count > 999) "999+" else count.toString()

internal val ExpressiveLightColors = lightColorScheme(
    primary = Color(0xFF6750A4),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFEADDFF),
    onPrimaryContainer = Color(0xFF21005D),
    secondary = Color(0xFF625B71),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE8DEF8),
    onSecondaryContainer = Color(0xFF1D192B),
    tertiary = Color(0xFF7D5260),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD8E4),
    onTertiaryContainer = Color(0xFF31111D),
    background = Color(0xFFFDF7FF),
    onBackground = Color(0xFF1D1B20),
    surface = Color(0xFFFDF7FF),
    onSurface = Color(0xFF1D1B20),
    surfaceVariant = Color(0xFFE7E0EC),
    onSurfaceVariant = Color(0xFF49454F),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F2FA),
    surfaceContainer = Color(0xFFF3EDF7),
    surfaceContainerHigh = Color(0xFFECE6F0),
    surfaceContainerHighest = Color(0xFFE6E0E9),
    outline = Color(0xFF79747E),
    outlineVariant = Color(0xFFCAC4D0),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B)
)

internal val ExpressiveDarkColors = darkColorScheme(
    primary = Color(0xFFD0BCFF),
    onPrimary = Color(0xFF381E72),
    primaryContainer = Color(0xFF4F378B),
    onPrimaryContainer = Color(0xFFEADDFF),
    secondary = Color(0xFFCCC2DC),
    onSecondary = Color(0xFF332D41),
    secondaryContainer = Color(0xFF4A4458),
    onSecondaryContainer = Color(0xFFE8DEF8),
    tertiary = Color(0xFFEFB8C8),
    onTertiary = Color(0xFF492532),
    tertiaryContainer = Color(0xFF633B48),
    onTertiaryContainer = Color(0xFFFFD8E4),
    background = Color(0xFF141218),
    onBackground = Color(0xFFE6E0E9),
    surface = Color(0xFF141218),
    onSurface = Color(0xFFE6E0E9),
    surfaceVariant = Color(0xFF49454F),
    onSurfaceVariant = Color(0xFFCAC4D0),
    surfaceContainerLowest = Color(0xFF0F0D13),
    surfaceContainerLow = Color(0xFF1D1B20),
    surfaceContainer = Color(0xFF211F26),
    surfaceContainerHigh = Color(0xFF2B2930),
    surfaceContainerHighest = Color(0xFF36343B),
    outline = Color(0xFF938F99),
    outlineVariant = Color(0xFF49454F),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF601410),
    onErrorContainer = Color(0xFFFFDAD6)
)

internal val ExpressiveShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

internal val ExpressiveTypography = Typography(
    headlineSmall = TextStyle(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
    titleLarge = TextStyle(fontSize = 21.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 24.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 21.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium)
)

/** Pale containers by day and deep ones at night, of the tones that the system mixes its colours from. */
@RequiresApi(Build.VERSION_CODES.S)
private fun usualContainers(context: Context, dark: Boolean): ColorScheme {
    fun tone(id: Int) = Color(context.getColor(id))
    return if (dark) ExpressiveDarkColors.copy(
        primaryContainer = tone(android.R.color.system_accent1_700), onPrimaryContainer = tone(android.R.color.system_accent1_100),
        secondaryContainer = tone(android.R.color.system_accent2_700), onSecondaryContainer = tone(android.R.color.system_accent2_100),
        tertiaryContainer = tone(android.R.color.system_accent3_700), onTertiaryContainer = tone(android.R.color.system_accent3_100)
    ) else ExpressiveLightColors.copy(
        primaryContainer = tone(android.R.color.system_accent1_100), onPrimaryContainer = tone(android.R.color.system_accent1_900),
        secondaryContainer = tone(android.R.color.system_accent2_100), onSecondaryContainer = tone(android.R.color.system_accent2_900),
        tertiaryContainer = tone(android.R.color.system_accent3_100), onTertiaryContainer = tone(android.R.color.system_accent3_900)
    )
}

/**
 * The accent stands on cards and bubbles as well as on pages. Some systems give containers of a middle tone, on which it cannot
 * be read. Then those of [usual] are taken.
 */
internal fun ColorScheme.withReadableContainers(usual: ColorScheme): ColorScheme =
    if (listOf(primaryContainer, secondaryContainer, tertiaryContainer, errorContainer).all { contrast(primary, it) >= READABLE }) this
    else copy(
        primaryContainer = usual.primaryContainer, onPrimaryContainer = usual.onPrimaryContainer,
        secondaryContainer = usual.secondaryContainer, onSecondaryContainer = usual.onSecondaryContainer,
        tertiaryContainer = usual.tertiaryContainer, onTertiaryContainer = usual.onTertiaryContainer,
        errorContainer = usual.errorContainer, onErrorContainer = usual.onErrorContainer
    )

/** What was chosen about the colours. All that a window shows goes by it: the page, the lines above it, and a call. */
@Stable
internal class ThemeChoice(private val prefs: SharedPreferences) {
    private var chosenMode by mutableStateOf(
        ExpressiveThemeMode.entries.firstOrNull { it.name == prefs.getString("theme_mode", null) } ?: when {
            !prefs.contains("dark") -> ExpressiveThemeMode.System
            prefs.getBoolean("dark", false) -> ExpressiveThemeMode.Dark
            else -> ExpressiveThemeMode.Light
        }
    )
    private var chosenDynamic by mutableStateOf(prefs.getBoolean("dynamic_color", true))

    var mode: ExpressiveThemeMode
        get() = chosenMode
        set(value) { chosenMode = value; prefs.edit().putString("theme_mode", value.name).apply() }
    var dynamicColor: Boolean
        get() = chosenDynamic
        set(value) { chosenDynamic = value; prefs.edit().putBoolean("dynamic_color", value).apply() }

    val dark: Boolean
        @Composable get() = when (mode) {
            ExpressiveThemeMode.System -> isSystemInDarkTheme()
            ExpressiveThemeMode.Light -> false
            ExpressiveThemeMode.Dark -> true
        }
}

@Composable
internal fun ExpressiveTheme(theme: ThemeChoice, content: @Composable () -> Unit) = ExpressiveTheme(theme.dark, theme.dynamicColor, content)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ExpressiveTheme(dark: Boolean, dynamicColor: Boolean = true, content: @Composable () -> Unit) {
    val context = LocalContext.current
    // ColorScheme has no equals(): a fresh dynamic scheme per recomposition would defeat skipping app-wide.
    // Wallpaper/palette changes arrive as configuration changes, which re-key the cached scheme.
    val configuration = LocalConfiguration.current
    val scheme = remember(dark, dynamicColor, context, configuration) {
        when {
            dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                (if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)).withReadableContainers(usualContainers(context, dark))
            dark -> ExpressiveDarkColors
            else -> ExpressiveLightColors
        }
    }
    MaterialExpressiveTheme(colorScheme = scheme, shapes = ExpressiveShapes, typography = ExpressiveTypography) {
        ExpressiveFontScaleProvider(content)
    }
}

internal fun localAvatarFile(account: Int, peer: TLObject?): File? {
    val small = when (peer) {
        is TLRPC.User -> peer.photo?.photo_small
        is TLRPC.Chat -> peer.photo?.photo_small
        else -> null
    } ?: return null
    val loader = FileLoader.getInstance(account)
    return runCatching { loader.getPathToAttach(small, true) }.getOrNull()?.takeIf { it.isFile && it.length() > 0 }
}

/** P2-A2: formatters are reused per thread instead of being created for every row / bubble. */
private val dialogTimeFormats = ThreadLocal<HashMap<String, SimpleDateFormat>>()

internal fun cachedDateFormat(pattern: String): SimpleDateFormat {
    val map = dialogTimeFormats.get() ?: HashMap<String, SimpleDateFormat>().also { dialogTimeFormats.set(it) }
    val locale = dateLocale()
    val key = "$pattern|$locale"
    return map.getOrPut(key) { SimpleDateFormat(pattern, locale) }
}

private val bubbleDateTimeFormat = ThreadLocal<Pair<Locale, java.text.DateFormat>>()

internal fun formatBubbleDateTime(epochSeconds: Int): String {
    val locale = dateLocale()
    val cached = bubbleDateTimeFormat.get()?.takeIf { it.first == locale }?.second
        ?: java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT, locale)
            .also { bubbleDateTimeFormat.set(locale to it) }
    return cached.format(Date(epochSeconds * 1000L))
}

/** The time of a message. The day stands above the first one of it. */
internal fun formatMessageTime(epochSeconds: Int): String = cachedDateFormat("HH:mm").format(Date(epochSeconds * 1000L))

internal fun formatDialogTime(epochSeconds: Int): String {
    if (epochSeconds <= 0) return ""
    val target = Calendar.getInstance().apply { timeInMillis = epochSeconds * 1000L }
    val now = Calendar.getInstance()
    val sameYear = target.get(Calendar.YEAR) == now.get(Calendar.YEAR)
    val sameDay = sameYear && target.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
    if (sameDay) return cachedDateFormat("HH:mm").format(Date(epochSeconds * 1000L))
    val yesterday = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
    if (target.get(Calendar.YEAR) == yesterday.get(Calendar.YEAR) &&
        target.get(Calendar.DAY_OF_YEAR) == yesterday.get(Calendar.DAY_OF_YEAR)) return Ex.yesterday
    return cachedDateFormat(if (sameYear) Ex.dateMonthDay else Ex.dateFull).format(Date(epochSeconds * 1000L))
}

/** The picture of a person or chat, loaded when it comes into view. Null until then, and for those without one. */
@Composable
private fun loadedAvatar(dialogId: Long, account: Int): File? {
    val peer: TLObject? = remember(dialogId, account) {
        if (dialogId == 0L || !UserConfig.isValidAccount(account) || !UserConfig.getInstance(account).isClientActivated) null
        else MessagesController.getInstance(account).getUserOrChat(dialogId)
    }
    val name = remember(peer) {
        when (peer) {
            is TLRPC.User -> peer.photo?.photo_small
            is TLRPC.Chat -> peer.photo?.photo_small
            else -> null
        }?.let { FileLoader.getAttachFileName(it) }
    } ?: return null
    val loaded = rememberNotificationRevision(account, NotificationCenter.fileLoaded) { _, args -> args.firstOrNull() == name }
    val file by produceState<File?>(null, name, loaded) {
        value = withContext(Dispatchers.IO) { localAvatarFile(account, peer) }
        if (value == null) ChatAutoDownloadCoordinator.requestAvatarAutoDownload(account, peer)
    }
    return file
}

@Composable
internal fun ExpressiveAvatar(
    name: String,
    dialogId: Long,
    kind: PeerKind = PeerKind.User,
    avatarFile: File? = null,
    size: Dp = 46.dp,
    account: Int = UserConfig.selectedAccount
) {
    // Whoever shows up here for the first time has no picture on this device yet.
    val avatarFile = avatarFile ?: if (kind == PeerKind.Self) null else loadedAvatar(dialogId, account)
    val shape = when (kind) {
        PeerKind.Channel -> RoundedCornerShape(topStart = 18.dp, topEnd = 10.dp, bottomEnd = 18.dp, bottomStart = 10.dp)
        PeerKind.Group -> RoundedCornerShape(16.dp)
        PeerKind.Self -> RoundedCornerShape(16.dp)
        PeerKind.User -> CircleShape
    }
    val colors = MaterialTheme.colorScheme
    val palettes = listOf(
        colors.primaryContainer to colors.onPrimaryContainer,
        colors.secondaryContainer to colors.onSecondaryContainer,
        colors.tertiaryContainer to colors.onTertiaryContainer
    )
    val (bg, fg) = if (kind == PeerKind.Self) colors.primaryContainer to colors.onPrimaryContainer
    else palettes[(abs(dialogId) % palettes.size).toInt()]
    val cached = remember(avatarFile) { ExpressiveBitmapCache.getCached(avatarFile?.absolutePath, 256) }
    val imageBitmap by produceState(cached, avatarFile) {
        if (avatarFile == null) {
            value = null
        } else {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ExpressiveBitmapCache.get(avatarFile, 256) }
                ?: ExpressiveBitmapCache.getOrDecode(avatarFile, 256)
        }
    }
    Box(Modifier.size(size).clip(shape).background(bg).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        if (imageBitmap != null) {
            Image(imageBitmap!!, contentDescription = null, modifier = Modifier.size(size), contentScale = ContentScale.Crop)
        } else when (kind) {
            PeerKind.Self -> Icon(ExpressiveIcons.Bookmark, contentDescription = null, tint = fg, modifier = Modifier.size(size * 0.48f))
            PeerKind.Channel -> Icon(ExpressiveIcons.Channel, contentDescription = null, tint = fg, modifier = Modifier.size(size * 0.48f))
            else -> {
                val glyph = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
                Text(glyph, color = fg, style = if (size >= 44.dp) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelLarge)
            }
        }
    }
}

internal object ExpressiveIcons {
    private fun stroke(name: String, mirrored: Boolean = false, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(name = name, defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f, autoMirror = mirrored)
            .apply(block).build()

    private fun ImageVector.Builder.linePath(vararg segments: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit) {
        segments.forEach { build ->
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathBuilder = build
            )
        }
    }

    val Chat: ImageVector by lazy {
        stroke("Chat") {
            linePath({
                moveTo(4f, 5f); lineTo(20f, 5f); lineTo(20f, 16f); lineTo(9f, 16f); lineTo(4f, 20f); close()
            })
        }
    }
    val Contacts: ImageVector by lazy {
        stroke("Contacts") {
            linePath(
                { moveTo(12f, 4f); arcTo(3.5f, 3.5f, 0f, true, true, 11.99f, 4f); close() },
                { moveTo(5f, 20f); curveTo(5f, 15.8f, 19f, 15.8f, 19f, 20f) }
            )
        }
    }
    val Settings: ImageVector by lazy {
        stroke("Settings") {
            linePath(
                { moveTo(4f, 7f); lineTo(20f, 7f) },
                { moveTo(4f, 17f); lineTo(20f, 17f) },
                { moveTo(9f, 4.5f); lineTo(9f, 9.5f) },
                { moveTo(15f, 14.5f); lineTo(15f, 19.5f) }
            )
        }
    }
    val Search: ImageVector by lazy {
        stroke("Search") {
            linePath(
                { moveTo(11f, 3.5f); arcTo(7.5f, 7.5f, 0f, true, true, 10.99f, 3.5f); close() },
                { moveTo(20.5f, 20.5f); lineTo(16.4f, 16.4f) }
            )
        }
    }
    val Back: ImageVector by lazy {
        stroke("Back", mirrored = true) {
            linePath(
                { moveTo(19f, 12f); lineTo(5f, 12f) },
                { moveTo(11f, 6f); lineTo(5f, 12f); lineTo(11f, 18f) }
            )
        }
    }
    val Close: ImageVector by lazy {
        stroke("Close") {
            linePath(
                { moveTo(6f, 6f); lineTo(18f, 18f) },
                { moveTo(18f, 6f); lineTo(6f, 18f) }
            )
        }
    }
    val SkipNext: ImageVector by lazy {
        stroke("SkipNext") {
            linePath(
                { moveTo(6f, 5.5f); lineTo(15.5f, 12f); lineTo(6f, 18.5f); close() },
                { moveTo(18.5f, 5.5f); lineTo(18.5f, 18.5f) }
            )
        }
    }
    val Check: ImageVector by lazy {
        stroke("Check") {
            linePath({ moveTo(5f, 12.5f); lineTo(9.5f, 17f); lineTo(19f, 7f) })
        }
    }
    val Send: ImageVector by lazy {
        stroke("Send") {
            linePath(
                { moveTo(4f, 4.5f); lineTo(20.5f, 12f); lineTo(4f, 19.5f); lineTo(7f, 12f); close() },
                { moveTo(7f, 12f); lineTo(14.5f, 12f) }
            )
        }
    }
    val Reply: ImageVector by lazy {
        stroke("Reply") {
            linePath(
                { moveTo(9f, 6f); lineTo(4f, 11f); lineTo(9f, 16f) },
                { moveTo(4f, 11f); lineTo(13.5f, 11f); curveTo(18f, 11f, 20f, 13.5f, 20f, 18f) }
            )
        }
    }
    val Image: ImageVector by lazy {
        stroke("Image") {
            linePath(
                { moveTo(4f, 5f); lineTo(20f, 5f); lineTo(20f, 19f); lineTo(4f, 19f); close() },
                { moveTo(4f, 16f); lineTo(9.5f, 11f); lineTo(14f, 15f); lineTo(17f, 12.5f); lineTo(20f, 15.5f) }
            )
        }
    }
    val Video: ImageVector by lazy {
        stroke("Video") {
            linePath(
                { moveTo(3.5f, 6.5f); lineTo(15.5f, 6.5f); lineTo(15.5f, 17.5f); lineTo(3.5f, 17.5f); close() },
                { moveTo(15.5f, 10.5f); lineTo(20.5f, 7.5f); lineTo(20.5f, 16.5f); lineTo(15.5f, 13.5f) }
            )
        }
    }
    val File: ImageVector by lazy {
        stroke("File") {
            linePath(
                { moveTo(6f, 3.5f); lineTo(14f, 3.5f); lineTo(18.5f, 8f); lineTo(18.5f, 20.5f); lineTo(6f, 20.5f); close() },
                { moveTo(14f, 3.5f); lineTo(14f, 8f); lineTo(18.5f, 8f) }
            )
        }
    }
    val Bookmark: ImageVector by lazy {
        stroke("Bookmark") {
            linePath({ moveTo(6f, 4f); lineTo(18f, 4f); lineTo(18f, 20f); lineTo(12f, 16f); lineTo(6f, 20f); close() })
        }
    }
    val Channel: ImageVector by lazy {
        stroke("Channel") {
            linePath(
                { moveTo(4f, 5f); lineTo(10.5f, 5f); lineTo(12f, 6.8f); lineTo(13.5f, 5f); lineTo(20f, 5f); lineTo(20f, 18.5f); lineTo(13.5f, 18.5f); lineTo(12f, 20f); lineTo(10.5f, 18.5f); lineTo(4f, 18.5f); close() },
                { moveTo(12f, 6.8f); lineTo(12f, 19.5f) }
            )
        }
    }
    val Pin: ImageVector by lazy {
        stroke("Pin") {
            linePath(
                { moveTo(8f, 4f); lineTo(16f, 4f); lineTo(15f, 11f); lineTo(18f, 14f); lineTo(6f, 14f); lineTo(9f, 11f); close() },
                { moveTo(12f, 14f); lineTo(12f, 20.5f) }
            )
        }
    }
    val Mute: ImageVector by lazy {
        stroke("Mute") {
            linePath(
                { moveTo(4f, 9.5f); lineTo(8f, 9.5f); lineTo(13f, 5.5f); lineTo(13f, 18.5f); lineTo(8f, 14.5f); lineTo(4f, 14.5f); close() },
                { moveTo(16.5f, 9.5f); lineTo(21f, 14f) },
                { moveTo(21f, 9.5f); lineTo(16.5f, 14f) }
            )
        }
    }
    val Refresh: ImageVector by lazy {
        stroke("Refresh") {
            linePath(
                { moveTo(19f, 12f); arcTo(7f, 7f, 0f, true, true, 17f, 7f) },
                { moveTo(17f, 3.5f); lineTo(17f, 7.5f); lineTo(13f, 7.5f) }
            )
        }
    }
    val Download: ImageVector by lazy {
        stroke("Download") {
            linePath(
                { moveTo(12f, 4f); lineTo(12f, 15f) },
                { moveTo(7.5f, 11f); lineTo(12f, 15.5f); lineTo(16.5f, 11f) },
                { moveTo(5f, 19.5f); lineTo(19f, 19.5f) }
            )
        }
    }
    val Play: ImageVector by lazy {
        stroke("Play") {
            linePath({ moveTo(7f, 5f); lineTo(19f, 12f); lineTo(7f, 19f); close() })
        }
    }
    val Pause: ImageVector by lazy {
        stroke("Pause") {
            linePath(
                { moveTo(7.5f, 5.5f); lineTo(7.5f, 18.5f) },
                { moveTo(16.5f, 5.5f); lineTo(16.5f, 18.5f) }
            )
        }
    }
    val Cloud: ImageVector by lazy {
        stroke("Cloud") {
            linePath(
                { moveTo(7f, 18f); lineTo(17.5f, 18f); curveTo(20f, 18f, 21f, 15.8f, 20.5f, 13.8f); curveTo(20f, 11.8f, 18.2f, 11f, 17f, 11f); curveTo(16.6f, 7.6f, 13.6f, 5.5f, 10.5f, 6.2f); curveTo(8.2f, 6.7f, 6.7f, 8.6f, 6.5f, 10.8f); curveTo(4.3f, 11.1f, 3f, 12.9f, 3.3f, 15f); curveTo(3.6f, 16.8f, 5.1f, 18f, 7f, 18f) },
                { moveTo(12f, 10.5f); lineTo(12f, 15.5f) },
                { moveTo(9.8f, 13.5f); lineTo(12f, 15.7f); lineTo(14.2f, 13.5f) }
            )
        }
    }
    val DoneAll: ImageVector by lazy {
        stroke("DoneAll") {
            linePath(
                { moveTo(3f, 12.5f); lineTo(7.2f, 16.7f); lineTo(15.5f, 7.5f) },
                { moveTo(9.5f, 16.7f); lineTo(11.2f, 16.7f); lineTo(20.5f, 7.5f) }
            )
        }
    }
    val MoreVert: ImageVector by lazy {
        stroke("MoreVert") {
            linePath(
                { moveTo(12f, 5.5f); lineTo(12f, 6.5f) },
                { moveTo(12f, 11.5f); lineTo(12f, 12.5f) },
                { moveTo(12f, 17.5f); lineTo(12f, 18.5f) }
            )
        }
    }
    val Copy: ImageVector by lazy {
        stroke("Copy") {
            linePath(
                { moveTo(9f, 9f); lineTo(19f, 9f); lineTo(19f, 20f); lineTo(9f, 20f); close() },
                { moveTo(15f, 9f); lineTo(15f, 5f); lineTo(5f, 5f); lineTo(5f, 16f); lineTo(9f, 16f) }
            )
        }
    }
    val SelectText: ImageVector by lazy {
        stroke("SelectText") {
            linePath(
                { moveTo(4f, 6f); lineTo(20f, 6f) },
                { moveTo(4f, 12f); lineTo(11f, 12f) },
                { moveTo(4f, 18f); lineTo(11f, 18f) },
                { moveTo(16.5f, 11f); lineTo(16.5f, 20f) },
                { moveTo(14.5f, 11f); lineTo(18.5f, 11f) },
                { moveTo(14.5f, 20f); lineTo(18.5f, 20f) }
            )
        }
    }
    val Edit: ImageVector by lazy {
        stroke("Edit") {
            linePath(
                { moveTo(4f, 20f); lineTo(8.5f, 19f); lineTo(19f, 8.5f); lineTo(15.5f, 5f); lineTo(5f, 15.5f); close() },
                { moveTo(13.5f, 7f); lineTo(17f, 10.5f) }
            )
        }
    }
    val Delete: ImageVector by lazy {
        stroke("Delete") {
            linePath(
                { moveTo(5f, 7f); lineTo(19f, 7f) },
                { moveTo(9f, 7f); lineTo(9.5f, 4.5f); lineTo(14.5f, 4.5f); lineTo(15f, 7f) },
                { moveTo(7f, 7f); lineTo(8f, 19.5f); lineTo(16f, 19.5f); lineTo(17f, 7f) },
                { moveTo(10.5f, 10.5f); lineTo(10.5f, 16f) },
                { moveTo(13.5f, 10.5f); lineTo(13.5f, 16f) }
            )
        }
    }
    val Forward: ImageVector by lazy {
        stroke("Forward") {
            linePath(
                { moveTo(15f, 6f); lineTo(20f, 11f); lineTo(15f, 16f) },
                { moveTo(20f, 11f); lineTo(10.5f, 11f); curveTo(6f, 11f, 4f, 13.5f, 4f, 18f) }
            )
        }
    }
    val Archive: ImageVector by lazy {
        stroke("Archive") {
            linePath(
                { moveTo(4f, 5f); lineTo(20f, 5f); lineTo(20f, 9f); lineTo(4f, 9f); close() },
                { moveTo(5.5f, 9f); lineTo(5.5f, 19.5f); lineTo(18.5f, 19.5f); lineTo(18.5f, 9f) },
                { moveTo(9.5f, 13f); lineTo(14.5f, 13f) }
            )
        }
    }
    val EditSquare: ImageVector by lazy {
        stroke("EditSquare") {
            linePath(
                { moveTo(11f, 5f); lineTo(5.5f, 5f); curveTo(4.7f, 5f, 4f, 5.7f, 4f, 6.5f); lineTo(4f, 18.5f); curveTo(4f, 19.3f, 4.7f, 20f, 5.5f, 20f); lineTo(17.5f, 20f); curveTo(18.3f, 20f, 19f, 19.3f, 19f, 18.5f); lineTo(19f, 13f) },
                { moveTo(18.5f, 3.8f); lineTo(20.2f, 5.5f); lineTo(11.5f, 14.2f); lineTo(9f, 15f); lineTo(9.8f, 12.5f); close() }
            )
        }
    }
    val Unpin: ImageVector by lazy {
        stroke("Unpin") {
            linePath(
                { moveTo(8f, 4f); lineTo(16f, 4f); lineTo(15f, 11f); lineTo(18f, 14f); lineTo(6f, 14f); lineTo(9f, 11f); close() },
                { moveTo(12f, 14f); lineTo(12f, 20.5f) },
                { moveTo(4f, 4f); lineTo(20f, 20f) }
            )
        }
    }
    val Unmute: ImageVector by lazy {
        stroke("Unmute") {
            linePath(
                { moveTo(4f, 9.5f); lineTo(8f, 9.5f); lineTo(13f, 5.5f); lineTo(13f, 18.5f); lineTo(8f, 14.5f); lineTo(4f, 14.5f); close() },
                { moveTo(16.5f, 9f); curveTo(18.2f, 10.5f, 18.2f, 13.5f, 16.5f, 15f) },
                { moveTo(19f, 6.8f); curveTo(21.5f, 9.5f, 21.5f, 14.5f, 19f, 17.2f) }
            )
        }
    }
    val MarkUnread: ImageVector by lazy {
        stroke("MarkUnread") {
            linePath(
                { moveTo(4f, 6f); lineTo(20f, 6f); lineTo(20f, 18f); lineTo(4f, 18f); close() },
                { moveTo(4f, 7f); lineTo(12f, 13f); lineTo(20f, 7f) }
            )
        }
    }
    val Clear: ImageVector by lazy {
        stroke("Clear") {
            linePath(
                { moveTo(4f, 7f); lineTo(20f, 7f) },
                { moveTo(7f, 12f); lineTo(17f, 12f) },
                { moveTo(10f, 17f); lineTo(14f, 17f) }
            )
        }
    }
    val Mic: ImageVector by lazy {
        stroke("Mic") {
            linePath(
                { moveTo(12f, 4f); curveTo(10.3f, 4f, 9f, 5.3f, 9f, 7f); lineTo(9f, 12f); curveTo(9f, 13.7f, 10.3f, 15f, 12f, 15f); curveTo(13.7f, 15f, 15f, 13.7f, 15f, 12f); lineTo(15f, 7f); curveTo(15f, 5.3f, 13.7f, 4f, 12f, 4f); close() },
                { moveTo(6.5f, 11.5f); curveTo(6.5f, 15f, 9f, 17.5f, 12f, 17.5f); curveTo(15f, 17.5f, 17.5f, 15f, 17.5f, 11.5f) },
                { moveTo(12f, 17.5f); lineTo(12f, 20.5f) },
                { moveTo(9f, 20.5f); lineTo(15f, 20.5f) }
            )
        }
    }
    val MicOff: ImageVector by lazy {
        stroke("MicOff") {
            linePath(
                { moveTo(9f, 9f); lineTo(9f, 12f); curveTo(9f, 13.7f, 10.3f, 15f, 12f, 15f); curveTo(12.9f, 15f, 13.7f, 14.6f, 14.3f, 14f) },
                { moveTo(9.3f, 5.7f); curveTo(9.8f, 4.7f, 10.8f, 4f, 12f, 4f); curveTo(13.7f, 4f, 15f, 5.3f, 15f, 7f); lineTo(15f, 11f) },
                { moveTo(6.5f, 11.5f); curveTo(6.5f, 15f, 9f, 17.5f, 12f, 17.5f); curveTo(13.5f, 17.5f, 14.9f, 16.9f, 15.9f, 15.9f) },
                { moveTo(12f, 17.5f); lineTo(12f, 20.5f) },
                { moveTo(4.5f, 4.5f); lineTo(19.5f, 19.5f) }
            )
        }
    }
    val VideoOff: ImageVector by lazy {
        stroke("VideoOff") {
            linePath(
                { moveTo(9f, 6.5f); lineTo(15.5f, 6.5f); lineTo(15.5f, 13f) },
                { moveTo(15f, 17.5f); lineTo(3.5f, 17.5f); lineTo(3.5f, 6.5f); lineTo(4.5f, 6.5f) },
                { moveTo(15.5f, 10.5f); lineTo(20.5f, 7.5f); lineTo(20.5f, 16.5f); lineTo(17.5f, 14.7f) },
                { moveTo(4f, 4f); lineTo(20f, 20f) }
            )
        }
    }
    val SwitchCamera: ImageVector by lazy {
        stroke("SwitchCamera") {
            linePath(
                { moveTo(5f, 10.5f); curveTo(6.5f, 6.3f, 12.5f, 4.6f, 17f, 8f) },
                { moveTo(17.5f, 4f); lineTo(17.5f, 8.5f); lineTo(13f, 8.5f) },
                { moveTo(19f, 13.5f); curveTo(17.5f, 17.7f, 11.5f, 19.4f, 7f, 16f) },
                { moveTo(6.5f, 20f); lineTo(6.5f, 15.5f); lineTo(11f, 15.5f) }
            )
        }
    }
    /** A receiver that lies down. */
    val HangUp: ImageVector by lazy {
        stroke("HangUp") {
            linePath({
                moveTo(3.4f, 13.4f); curveTo(8f, 8.6f, 16f, 8.6f, 20.6f, 13.4f); lineTo(18.4f, 16.6f); lineTo(14.9f, 15f); lineTo(14.9f, 12.6f)
                curveTo(13f, 12.1f, 11f, 12.1f, 9.1f, 12.6f); lineTo(9.1f, 15f); lineTo(5.6f, 16.6f); close()
            })
        }
    }
    val Emoji: ImageVector by lazy {
        stroke("Emoji") {
            linePath(
                { moveTo(12f, 3.5f); arcTo(8.5f, 8.5f, 0f, true, true, 11.99f, 3.5f); close() },
                { moveTo(9f, 10f); lineTo(9.05f, 10f) },
                { moveTo(15f, 10f); lineTo(15.05f, 10f) },
                { moveTo(8.5f, 14.5f); curveTo(9.8f, 16.5f, 14.2f, 16.5f, 15.5f, 14.5f) }
            )
        }
    }
    val ArrowUp: ImageVector by lazy {
        stroke("ArrowUp") {
            linePath(
                { moveTo(12f, 19f); lineTo(12f, 5f) },
                { moveTo(6f, 11f); lineTo(12f, 5f); lineTo(18f, 11f) }
            )
        }
    }
    val Share: ImageVector by lazy {
        stroke("Share") {
            linePath(
                { moveTo(12f, 15f); lineTo(12f, 4f) },
                { moveTo(8f, 7.5f); lineTo(12f, 4f); lineTo(16f, 7.5f) },
                { moveTo(8f, 11f); lineTo(5.5f, 11f); lineTo(5.5f, 20f); lineTo(18.5f, 20f); lineTo(18.5f, 11f); lineTo(16f, 11f) }
            )
        }
    }
    val ArrowDown: ImageVector by lazy {
        stroke("ArrowDown") {
            linePath(
                { moveTo(12f, 5f); lineTo(12f, 19f) },
                { moveTo(6f, 13f); lineTo(12f, 19f); lineTo(18f, 13f) }
            )
        }
    }
    val Trophy: ImageVector by lazy {
        stroke("Trophy") {
            linePath(
                { moveTo(7f, 4f); lineTo(17f, 4f); lineTo(16f, 11f); curveTo(15.5f, 13.5f, 14f, 15f, 12f, 15f); curveTo(10f, 15f, 8.5f, 13.5f, 8f, 11f); close() },
                { moveTo(7f, 6f); lineTo(4.5f, 6f); curveTo(4.5f, 9f, 5.5f, 10.5f, 7.8f, 10.5f) },
                { moveTo(17f, 6f); lineTo(19.5f, 6f); curveTo(19.5f, 9f, 18.5f, 10.5f, 16.2f, 10.5f) },
                { moveTo(12f, 15f); lineTo(12f, 19.5f) },
                { moveTo(8.5f, 19.5f); lineTo(15.5f, 19.5f) }
            )
        }
    }
    val SelectAll: ImageVector by lazy {
        stroke("SelectAll") {
            linePath(
                { moveTo(5f, 5f); lineTo(19f, 5f); lineTo(19f, 19f); lineTo(5f, 19f); close() },
                { moveTo(8.5f, 12f); lineTo(11f, 14.5f); lineTo(16f, 9.5f) }
            )
        }
    }
    val Phone: ImageVector by lazy {
        stroke("Phone") {
            linePath({
                moveTo(6.5f, 4f); lineTo(10f, 4f); lineTo(11f, 8.5f); lineTo(8.8f, 10.2f)
                curveTo(10f, 12.6f, 11.4f, 14f, 13.8f, 15.2f)
                lineTo(15.5f, 13f); lineTo(20f, 14f); lineTo(20f, 17.5f)
                curveTo(20f, 19f, 18.8f, 20f, 17.3f, 20f)
                curveTo(10.2f, 19.6f, 4.4f, 13.8f, 4f, 6.7f)
                curveTo(4f, 5.2f, 5f, 4f, 6.5f, 4f); close()
            })
        }
    }
    val Place: ImageVector by lazy {
        stroke("Place") {
            linePath(
                {
                    moveTo(12f, 20.5f)
                    curveTo(8f, 16f, 5.5f, 13f, 5.5f, 9.8f)
                    curveTo(5.5f, 6.2f, 8.4f, 3.5f, 12f, 3.5f)
                    curveTo(15.6f, 3.5f, 18.5f, 6.2f, 18.5f, 9.8f)
                    curveTo(18.5f, 13f, 16f, 16f, 12f, 20.5f); close()
                },
                { moveTo(12f, 7.4f); arcTo(2.3f, 2.3f, 0f, true, true, 11.99f, 7.4f); close() }
            )
        }
    }
    val Shield: ImageVector by lazy {
        stroke("Shield") {
            linePath({
                moveTo(12f, 3.5f); lineTo(19f, 6.2f); lineTo(19f, 12f)
                curveTo(19f, 16.3f, 15.8f, 19.2f, 12f, 20.5f)
                curveTo(8.2f, 19.2f, 5f, 16.3f, 5f, 12f); lineTo(5f, 6.2f); close()
            })
        }
    }
    val Eye: ImageVector by lazy {
        stroke("Eye") {
            linePath(
                { moveTo(2.5f, 12f); curveTo(6.5f, 4.8f, 17.5f, 4.8f, 21.5f, 12f); curveTo(17.5f, 19.2f, 6.5f, 19.2f, 2.5f, 12f); close() },
                { moveTo(12f, 9.2f); arcTo(2.8f, 2.8f, 0f, true, true, 11.99f, 9.2f); close() }
            )
        }
    }
    val Clock: ImageVector by lazy {
        stroke("Clock") {
            linePath(
                { moveTo(12f, 3.5f); arcTo(8.5f, 8.5f, 0f, true, true, 11.99f, 3.5f); close() },
                { moveTo(12f, 7.5f); lineTo(12f, 12.3f); lineTo(15.3f, 14.2f) }
            )
        }
    }
    val Comment: ImageVector by lazy {
        stroke("Comment") {
            linePath(
                { moveTo(4.5f, 5.5f); lineTo(19.5f, 5.5f); lineTo(19.5f, 16f); lineTo(9.5f, 16f); lineTo(5.5f, 19.5f); lineTo(5.5f, 16f); lineTo(4.5f, 16f); close() },
                { moveTo(8.5f, 9.5f); lineTo(15.5f, 9.5f) },
                { moveTo(8.5f, 12.5f); lineTo(13f, 12.5f) }
            )
        }
    }
    val Block: ImageVector by lazy {
        stroke("Block") {
            linePath(
                { moveTo(12f, 4f); arcTo(8f, 8f, 0f, true, true, 11.99f, 4f); close() },
                { moveTo(6.5f, 6.5f); lineTo(17.5f, 17.5f) }
            )
        }
    }
    val Add: ImageVector by lazy {
        stroke("Add") {
            linePath(
                { moveTo(12f, 5f); lineTo(12f, 19f) },
                { moveTo(5f, 12f); lineTo(19f, 12f) }
            )
        }
    }
    val Bell: ImageVector by lazy {
        stroke("Bell") {
            linePath(
                { moveTo(6f, 16.5f); lineTo(6f, 10.5f); curveTo(6f, 7f, 8.5f, 4.5f, 12f, 4.5f); curveTo(15.5f, 4.5f, 18f, 7f, 18f, 10.5f); lineTo(18f, 16.5f) },
                { moveTo(4f, 16.5f); lineTo(20f, 16.5f) },
                { moveTo(10f, 19.5f); curveTo(10.8f, 20.6f, 13.2f, 20.6f, 14f, 19.5f) }
            )
        }
    }
    val Folder: ImageVector by lazy {
        stroke("Folder") {
            linePath({ moveTo(3.5f, 5.5f); lineTo(9.5f, 5.5f); lineTo(11.5f, 8.5f); lineTo(20.5f, 8.5f); lineTo(20.5f, 18.5f); lineTo(3.5f, 18.5f); close() })
        }
    }
    val Storage: ImageVector by lazy {
        stroke("Storage") {
            linePath(
                { moveTo(4f, 4.5f); lineTo(20f, 4.5f); lineTo(20f, 10.5f); lineTo(4f, 10.5f); close() },
                { moveTo(4f, 13.5f); lineTo(20f, 13.5f); lineTo(20f, 19.5f); lineTo(4f, 19.5f); close() },
                { moveTo(7.5f, 7.5f); lineTo(7.55f, 7.5f) },
                { moveTo(7.5f, 16.5f); lineTo(7.55f, 16.5f) }
            )
        }
    }
    val Exchange: ImageVector by lazy {
        stroke("Exchange") {
            linePath(
                { moveTo(4f, 8f); lineTo(20f, 8f) },
                { moveTo(16f, 4f); lineTo(20f, 8f); lineTo(16f, 12f) },
                { moveTo(20f, 16f); lineTo(4f, 16f) },
                { moveTo(8f, 12f); lineTo(4f, 16f); lineTo(8f, 20f) }
            )
        }
    }
    val Globe: ImageVector by lazy {
        stroke("Globe") {
            linePath(
                { moveTo(12f, 3.5f); arcTo(8.5f, 8.5f, 0f, true, true, 11.99f, 3.5f); close() },
                { moveTo(3.5f, 12f); lineTo(20.5f, 12f) },
                { moveTo(12f, 3.5f); curveTo(7.2f, 8f, 7.2f, 16f, 12f, 20.5f); curveTo(16.8f, 16f, 16.8f, 8f, 12f, 3.5f) }
            )
        }
    }
    val Devices: ImageVector by lazy {
        stroke("Devices") {
            linePath(
                { moveTo(12f, 17f); lineTo(3.5f, 17f); lineTo(3.5f, 5f); lineTo(19.5f, 5f); lineTo(19.5f, 7.5f) },
                { moveTo(15f, 10.5f); lineTo(20.5f, 10.5f); lineTo(20.5f, 20f); lineTo(15f, 20f); close() },
                { moveTo(8f, 20f); lineTo(12f, 20f) }
            )
        }
    }
    val Info: ImageVector by lazy {
        stroke("Info") {
            linePath(
                { moveTo(12f, 3.5f); arcTo(8.5f, 8.5f, 0f, true, true, 11.99f, 3.5f); close() },
                { moveTo(12f, 11.2f); lineTo(12f, 16.5f) },
                { moveTo(12f, 7.6f); lineTo(12.05f, 7.6f) }
            )
        }
    }
    val Warning: ImageVector by lazy {
        stroke("Warning") {
            linePath(
                { moveTo(12f, 3.5f); lineTo(21f, 19.5f); lineTo(3f, 19.5f); close() },
                { moveTo(12f, 9.5f); lineTo(12f, 13.8f) },
                { moveTo(12f, 16.8f); lineTo(12.05f, 16.8f) }
            )
        }
    }
    val Replay10: ImageVector by lazy {
        stroke("Replay10") {
            linePath(
                { moveTo(12f, 5f); arcTo(7.5f, 7.5f, 0f, true, true, 5.2f, 9.2f) },
                { moveTo(12f, 2.5f); lineTo(9f, 5f); lineTo(12f, 7.5f) },
                { moveTo(9.5f, 11f); lineTo(9.5f, 15.5f) },
                { moveTo(12.3f, 11f); lineTo(15f, 11f); lineTo(15f, 15.5f); lineTo(12.3f, 15.5f); close() }
            )
        }
    }
    val Forward10: ImageVector by lazy {
        stroke("Forward10") {
            linePath(
                { moveTo(12f, 5f); arcTo(7.5f, 7.5f, 0f, true, false, 18.8f, 9.2f) },
                { moveTo(12f, 2.5f); lineTo(15f, 5f); lineTo(12f, 7.5f) },
                { moveTo(9.5f, 11f); lineTo(9.5f, 15.5f) },
                { moveTo(12.3f, 11f); lineTo(15f, 11f); lineTo(15f, 15.5f); lineTo(12.3f, 15.5f); close() }
            )
        }
    }
    val ScreenRotation: ImageVector by lazy {
        stroke("ScreenRotation") {
            linePath(
                { moveTo(10.2f, 5.8f); lineTo(18.2f, 13.8f); lineTo(13.8f, 18.2f); lineTo(5.8f, 10.2f); close() },
                { moveTo(14.5f, 3.8f); curveTo(17.8f, 4.6f, 20.1f, 7.2f, 20.4f, 10.5f) },
                { moveTo(18.4f, 9.2f); lineTo(20.4f, 10.8f); lineTo(21.4f, 8.5f) },
                { moveTo(9.5f, 20.2f); curveTo(6.2f, 19.4f, 3.9f, 16.8f, 3.6f, 13.5f) },
                { moveTo(5.6f, 14.8f); lineTo(3.6f, 13.2f); lineTo(2.6f, 15.5f) }
            )
        }
    }
}
