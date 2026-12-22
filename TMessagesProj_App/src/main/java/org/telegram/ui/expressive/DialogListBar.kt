package org.telegram.ui.expressive

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The place for what the chat list puts into the bar above it. */
internal class ListBarSlot {
    /** Goes before the title. While there is something, the whole bar is the list's: for a search or for the chats that were chosen. */
    var leading by mutableStateOf<(@Composable () -> Unit)?>(null)
    /** In place of the name of the page. */
    var title by mutableStateOf<(@Composable () -> Unit)?>(null)
    var tools by mutableStateOf<(@Composable () -> Unit)?>(null)
}

internal val LocalListBar = staticCompositionLocalOf<ListBarSlot?> { null }

/** Puts these into the bar of the page. Where no bar has a place for them they stand above the list. */
@Composable
internal fun ListBar(leading: (@Composable () -> Unit)?, title: (@Composable () -> Unit)?, tools: (@Composable () -> Unit)?) {
    val slot = LocalListBar.current
    if (slot == null) {
        BarRow(leading, title, tools)
        return
    }
    SideEffect { slot.leading = leading; slot.title = title; slot.tools = tools }
    DisposableEffect(slot) { onDispose { slot.leading = null; slot.title = null; slot.tools = null } }
}

/** The bar above a page that has the window for itself. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PageBar(list: ListBarSlot, title: @Composable () -> Unit, leading: @Composable () -> Unit, tools: @Composable RowScope.() -> Unit) {
    val taken = list.leading != null
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
            titleContentColor = MaterialTheme.colorScheme.onSurface
        ),
        title = { if (taken) list.title?.invoke() else title() },
        navigationIcon = { list.leading.let { if (it != null) it() else leading() } },
        actions = {
            list.tools?.invoke()
            if (!taken) tools()
        }
    )
}

/** The bar above the pane of the list, where the open chat stands beside it. */
@Composable
internal fun PaneBar(list: ListBarSlot, title: @Composable () -> Unit, tools: @Composable () -> Unit) {
    val taken = list.leading != null
    BarRow(list.leading, if (taken) list.title else title) {
        list.tools?.invoke()
        if (!taken) tools()
    }
}

@Composable
private fun BarRow(leading: (@Composable () -> Unit)?, title: (@Composable () -> Unit)?, tools: (@Composable () -> Unit)?) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (leading != null) leading() else Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(1f)) { title?.invoke() }
        tools?.invoke()
    }
}

/** The name of a page of the home screen, or what the chat list has in its place, and a [note] under it. */
@Composable
internal fun HomeTitle(name: String, note: String?, instead: (@Composable () -> Unit)?) {
    Column {
        if (instead != null) instead()
        else Text(name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!note.isNullOrEmpty()) Text(
            note, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun BarButton(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) =
    IconButton(onClick = onClick, enabled = enabled) { Icon(icon, contentDescription = label, modifier = Modifier.size(22.dp)) }

/** What is searched for. The keyboard comes with an empty one only: on the way back from a chat its results are what counts. */
@Composable
internal fun BarSearchField(query: String, onChange: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { if (query.isEmpty()) focus.requestFocus() }
    val style = MaterialTheme.typography.bodyLarge
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(
            value = query,
            onValueChange = onChange,
            modifier = Modifier.weight(1f).focusRequester(focus),
            textStyle = style.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            decorationBox = { field ->
                Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) Text("搜索", style = style, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    field()
                }
            }
        )
        if (query.isNotEmpty()) BarButton(ExpressiveIcons.Close, "清除搜索") { onChange(""); focus.requestFocus() }
    }
}

/** The folders of somebody who has any stand where the name of the page would: that these are chats is plain to see. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FolderTabs(folders: List<DialogFolder>, selectedId: Int, onSelect: (Int) -> Unit) {
    // Low enough to leave room for a line under them. A finger is given more than that by itself.
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 40.dp) { Row(
        Modifier.horizontalScroll(rememberScrollState()).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        folders.forEach { folder ->
            val selected = folder.id == selectedId
            val place = remember { BringIntoViewRequester() }
            LaunchedEffect(selected) { if (selected) place.bringIntoView() }
            Surface(
                selected = selected,
                onClick = { onSelect(folder.id) },
                shape = CircleShape,
                color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                contentColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.bringIntoViewRequester(place)
            ) {
                Row(Modifier.heightIn(min = 36.dp).padding(horizontal = 12.dp), Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
                    Text(if (folder.locked) "🔒 ${folder.title}" else folder.title, Modifier.widthIn(max = 160.dp),
                        style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (folder.unreadCount > 0) Text(
                        folder.unreadCount.toString(), Modifier.semantics { contentDescription = "${folder.unreadCount} 个会话未读" },
                        style = MaterialTheme.typography.labelMedium, color = if (selected) LocalContentColor.current else MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    } }
}
