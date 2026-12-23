package org.telegram.ui.expressive

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal enum class ExpressiveWindowClass {
    Compact,   // < 600.dp
    Medium,    // 600.dp .. 839.dp
    Expanded   // >= 840.dp
}

internal fun expressiveWindowClass(width: Dp): ExpressiveWindowClass = when {
    width >= 840.dp -> ExpressiveWindowClass.Expanded
    width >= 600.dp -> ExpressiveWindowClass.Medium
    else -> ExpressiveWindowClass.Compact
}

internal fun expressiveBubbleMaxWidth(windowClass: ExpressiveWindowClass): Dp = when (windowClass) {
    ExpressiveWindowClass.Compact -> 320.dp
    ExpressiveWindowClass.Medium -> 440.dp
    ExpressiveWindowClass.Expanded -> 520.dp
}

internal val LocalExpressiveWindowClass = staticCompositionLocalOf { ExpressiveWindowClass.Compact }
internal val LocalReducedMotion = staticCompositionLocalOf { false }

internal fun isReducedMotionEnabled(context: Context): Boolean = runCatching {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
}.getOrDefault(false)

/** 45 % of what the rail and the dividers leave. From inside of BoxWithConstraints, the panes could not be moved. */
private fun Modifier.listPaneWidth(): Modifier = layout { measurable, constraints ->
    val width = ((constraints.maxWidth - 1.dp.roundToPx()) * 0.45f).roundToInt().coerceIn(140.dp.roundToPx(), 340.dp.roundToPx())
    val pane = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
    layout(pane.width, pane.height) { pane.place(0, 0) }
}

/** Lines of a page are not to be longer than this, however wide its pane is. */
internal val READABLE_WIDTH = 680.dp

/**
 * Adaptive 3-tier shell driven solely by real-time BoxWithConstraints maxWidth:
 * - Compact (<600dp): single-pane stack (bottom NavigationBar owned by host Scaffold)
 * - Medium (600..839dp): the [rail] and one pane
 * - Expanded (>=840dp): the [rail], the list (45 %, 340dp at most) and beside it the open page
 *
 * Beside a rail no bar goes across the window: the rail reaches up to its edge, and the panes begin [top] below it.
 */
@Composable
internal fun ExpressiveAdaptiveShell(
    windowClass: ExpressiveWindowClass,
    hasDetail: Boolean,
    top: Dp = 0.dp,
    rail: @Composable () -> Unit,
    listPane: @Composable () -> Unit,
    detailPane: @Composable () -> Unit
) {
    // When the device is turned, the panes move with all that they remember: an open picture, a video that plays, what is
    // being recorded. Composed anew, they would lose it.
    val list = remember { movableContentOf<@Composable () -> Unit> { pane -> pane() } }
    val detail = remember { movableContentOf<@Composable () -> Unit> { pane -> pane() } }
    when (windowClass) {
        ExpressiveWindowClass.Compact -> {
            Box(Modifier.fillMaxSize()) {
                if (hasDetail) detail(detailPane) else list(listPane)
            }
        }
        ExpressiveWindowClass.Medium -> {
            Row(Modifier.fillMaxSize()) {
                rail()
                VerticalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Box(Modifier.weight(1f).fillMaxHeight().padding(top = top)) {
                    if (hasDetail) detail(detailPane) else list(listPane)
                }
            }
        }
        ExpressiveWindowClass.Expanded -> {
            Row(Modifier.fillMaxSize()) {
                rail()
                VerticalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Box(Modifier.listPaneWidth().fillMaxHeight().padding(top = top)) {
                    list(listPane)
                }
                VerticalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Box(Modifier.weight(1f).fillMaxHeight().padding(top = top)) {
                    if (hasDetail) {
                        detail(detailPane)
                    } else {
                        Text(
                            "选择一个会话",
                            Modifier.align(Alignment.Center),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

/** Where the app can go from every page. [selected] is null while the search or the saved messages are what is open. */
@Composable
internal fun ExpressiveNavRail(
    selected: HomeTab?,
    onSelectTab: (HomeTab) -> Unit,
    tabsEnabled: Boolean,
    onSearch: (() -> Unit)? = null,
    searching: Boolean = false,
    onOpenSavedMessages: (() -> Unit)? = null,
    savedMessagesSelected: Boolean = false,
    /** What there is to say about the connection. */
    note: String? = null,
    top: Dp = 0.dp,
    header: (@Composable () -> Unit)? = null
) {
    @Composable
    fun item(on: Boolean, icon: ImageVector, label: String, about: String = label, enabled: Boolean = true, onClick: () -> Unit) = NavigationRailItem(
        selected = on,
        onClick = onClick,
        enabled = enabled,
        icon = { Icon(icon, contentDescription = about, modifier = Modifier.size(22.dp)) },
        label = { Text(label, maxLines = 1) }
    )
    NavigationRail(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        // The page has taken the insets already, for the panes. What is above the rail is still its own colour.
        windowInsets = WindowInsets(0),
        modifier = Modifier.width(72.dp).fillMaxHeight()
    ) {
        Spacer(Modifier.height(top))
        header?.invoke()
        // A phone that lies on its side has less height than the items take.
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), Arrangement.spacedBy(4.dp), Alignment.CenterHorizontally) {
            if (onSearch != null) item(searching, ExpressiveIcons.Search, "搜索", onClick = onSearch)
            item(selected == HomeTab.Chats, ExpressiveIcons.Chat, HomeTab.Chats.label, enabled = tabsEnabled || selected == HomeTab.Chats) { onSelectTab(HomeTab.Chats) }
            item(selected == HomeTab.Contacts, ExpressiveIcons.Contacts, HomeTab.Contacts.label, enabled = tabsEnabled || selected == HomeTab.Contacts) { onSelectTab(HomeTab.Contacts) }
            item(selected == HomeTab.Settings, ExpressiveIcons.Settings, HomeTab.Settings.label, enabled = tabsEnabled || selected == HomeTab.Settings) { onSelectTab(HomeTab.Settings) }
            if (onOpenSavedMessages != null) {
                HorizontalDivider(Modifier.padding(vertical = 6.dp).width(36.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                item(savedMessagesSelected, ExpressiveIcons.Bookmark, "收藏", about = "收藏消息", onClick = onOpenSavedMessages)
            }
        }
        if (note != null) Text(
            note, Modifier.padding(horizontal = 4.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center
        )
    }
}
