package org.telegram.ui.expressive

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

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

/**
 * Adaptive 3-tier shell driven solely by real-time BoxWithConstraints maxWidth:
 * - Compact (<600dp): single-pane stack (bottom NavigationBar owned by host Scaffold)
 * - Medium (600..839dp): left 72dp NavigationRail + centered single pane (<= 680dp)
 * - Expanded (>=840dp): left 72dp NavigationRail + 340dp left list pane + 1dp divider + weight(1f) detail pane
 */
@Composable
internal fun ExpressiveAdaptiveShell(
    windowClass: ExpressiveWindowClass,
    homeTab: HomeTab,
    onSelectTab: (HomeTab) -> Unit,
    tabsEnabled: Boolean,
    hasDetail: Boolean,
    onNewChat: (() -> Unit)? = null,
    railHeader: (@Composable () -> Unit)? = null,
    listPane: @Composable () -> Unit,
    detailPane: @Composable () -> Unit
) {
    when (windowClass) {
        ExpressiveWindowClass.Compact -> {
            Box(Modifier.fillMaxSize()) {
                if (hasDetail) detailPane() else listPane()
            }
        }
        ExpressiveWindowClass.Medium -> {
            Row(Modifier.fillMaxSize()) {
                ExpressiveNavRail(homeTab, onSelectTab, tabsEnabled, railHeader)
                VerticalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                    Box(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
                        if (hasDetail) detailPane() else listPane()
                    }
                }
            }
        }
        ExpressiveWindowClass.Expanded -> {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val listWidth = ((maxWidth - 74.dp) * 0.45f).coerceIn(140.dp, 340.dp)
                Row(Modifier.fillMaxSize()) {
                    ExpressiveNavRail(homeTab, onSelectTab, tabsEnabled, railHeader)
                    VerticalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Box(Modifier.width(listWidth).fillMaxHeight()) {
                        listPane()
                    }
                    VerticalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        if (hasDetail) {
                            detailPane()
                        } else {
                            ExpandedEmptyDetailCard(onNewChat)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExpressiveNavRail(
    selectedTab: HomeTab,
    onSelectTab: (HomeTab) -> Unit,
    tabsEnabled: Boolean,
    railHeader: (@Composable () -> Unit)? = null
) {
    NavigationRail(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        windowInsets = WindowInsets(0),
        header = railHeader?.let { header -> { header() } },
        modifier = Modifier.width(72.dp).fillMaxHeight()
    ) {
        Spacer(Modifier.height(if (railHeader != null) 4.dp else 12.dp))
        listOf(
            HomeTab.Chats to ExpressiveIcons.Chat,
            HomeTab.Contacts to ExpressiveIcons.Contacts,
            HomeTab.Settings to ExpressiveIcons.Settings
        ).forEach { (tab, icon) ->
            val selected = selectedTab == tab
            NavigationRailItem(
                selected = selected,
                onClick = { onSelectTab(tab) },
                enabled = tabsEnabled || selected,
                icon = { Icon(icon, contentDescription = tab.label, modifier = Modifier.size(22.dp)) },
                label = { Text(tab.label, maxLines = 1) }
            )
        }
    }
}

@Composable
internal fun ExpandedEmptyDetailCard(onNewChat: (() -> Unit)? = null) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.widthIn(max = 380.dp)
        ) {
            Column(
                Modifier.padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                    Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                        Icon(ExpressiveIcons.Chat, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(28.dp))
                    }
                }
                Text("选择一个会话开始交流", style = MaterialTheme.typography.titleMedium)
                Text(
                    "在左侧列表中点选任意会话、联系人或搜索结果，此处将保持草稿与阅读进度连续展示。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (onNewChat != null) {
                    FilledTonalButton(
                        onClick = onNewChat,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Icon(ExpressiveIcons.EditSquare, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("新建聊天")
                    }
                }
            }
        }
    }
}
