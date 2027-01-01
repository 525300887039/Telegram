package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat

/**
 * A window to choose chats or people in: a page of its own on a phone, and as high as the screen on a tablet, so that the [list]
 * has the room. What is done with the choice stands below it and stays there. A finger beside the window does not close it.
 */
@Composable
internal fun PickWindow(
    title: String,
    onClose: () -> Unit,
    busy: Boolean = false,
    tools: @Composable RowScope.() -> Unit = {},
    bottom: @Composable ColumnScope.() -> Unit = {},
    list: @Composable ColumnScope.() -> Unit
) = Dialog({ if (!busy) onClose() }, DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
    BoxWithConstraints(Modifier.fillMaxSize(), Alignment.Center) {
        val page = maxWidth < 600.dp
        ClearSystemBars()
        Surface(
            if (page) Modifier.fillMaxSize() else Modifier.safeDrawingPadding().padding(vertical = 16.dp).width(520.dp).fillMaxHeight(),
            if (page) RectangleShape else RoundedCornerShape(28.dp), MaterialTheme.colorScheme.surface
        ) {
            Column(if (page) Modifier.safeDrawingPadding() else Modifier) {
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    BarButton(ExpressiveIcons.Close, Ex.cancel, enabled = !busy, onClick = onClose)
                    Text(title, Modifier.weight(1f).padding(horizontal = 6.dp), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    tools()
                }
                list()
                bottom()
            }
        }
    }
}

/** For a dialog whose window goes up to the edges of the screen, which it does not know by itself. */
@Composable
internal fun ClearSystemBars() {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window ?: return
    val light = MaterialTheme.colorScheme.surface.luminance() > 0.5f
    SideEffect {
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.Transparent.toArgb()
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.Transparent.toArgb()
        WindowCompat.getInsetsController(window, view).run { isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light }
    }
}

/** Who was chosen, in one line that goes on to the side. A tap on a name takes it out again. */
@Composable
internal fun ChosenNames(names: List<String>, modifier: Modifier = Modifier, enabled: Boolean = true, onRemove: (Int) -> Unit) = LazyRow(
    modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = PAGE_EDGE), horizontalArrangement = Arrangement.spacedBy(6.dp)
) {
    itemsIndexed(names) { index, name ->
        InputChip(
            selected = true, onClick = { onRemove(index) }, enabled = enabled, shape = RoundedCornerShape(12.dp),
            label = { Text(name, Modifier.widthIn(max = 160.dp), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            trailingIcon = { Icon(ExpressiveIcons.Close, contentDescription = ExMedia.remove(name), modifier = Modifier.size(16.dp)) }
        )
    }
}
