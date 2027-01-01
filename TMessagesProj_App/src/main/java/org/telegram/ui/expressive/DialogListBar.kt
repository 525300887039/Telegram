package org.telegram.ui.expressive

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** What a whole bar says and offers. */
internal data class BarContent(val leading: @Composable () -> Unit, val title: @Composable () -> Unit, val tools: (@Composable () -> Unit)? = null)

/** The place for what the chat list has to say and to offer around itself. */
internal class ListBarSlot {
    /** The folders. They stand where the name of the page would. */
    var tabs by mutableStateOf<(@Composable () -> Unit)?>(null)
    /** While something is searched for. */
    var search by mutableStateOf<BarContent?>(null)
    /** While chats are chosen: what can be done with them. */
    var chosen by mutableStateOf<BarContent?>(null)
    /** Opens the search. */
    var onSearch by mutableStateOf<(() -> Unit)?>(null)
    /** Toggles the filter strip below the bar. */
    var onFilter by mutableStateOf<(() -> Unit)?>(null)
    /** Whether the filter strip is currently expanded. */
    var filterOpen by mutableStateOf(false)
    /** Whether any dialog filter (unread or archive) is active. */
    var filterActive by mutableStateOf(false)
    /** The list is there for one thing now, and nothing else is offered beside it. */
    val taken: BarContent? get() = chosen ?: search
}

internal val LocalListBar = staticCompositionLocalOf<ListBarSlot?> { null }

/** Hands these to the page around the list. Where there is none they stand above the list. */
@Composable
internal fun ListBar(
    tabs: (@Composable () -> Unit)?,
    search: BarContent?,
    chosen: BarContent?,
    onSearch: () -> Unit,
    onFilter: (() -> Unit)? = null,
    filterOpen: Boolean = false,
    filterActive: Boolean = false
) {
    val slot = LocalListBar.current
    if (slot == null) {
        val taken = chosen ?: search
        BarRow(taken?.leading, taken?.title ?: tabs, if (taken != null) taken.tools else ({
            if (onFilter != null) FilterButton(filterOpen, filterActive, onFilter)
            SearchButton(onSearch)
        }))
        return
    }
    SideEffect {
        slot.tabs = tabs
        slot.search = search
        slot.chosen = chosen
        slot.onSearch = onSearch
        slot.onFilter = onFilter
        slot.filterOpen = filterOpen
        slot.filterActive = filterActive
    }
    DisposableEffect(slot) {
        onDispose {
            slot.tabs = null
            slot.search = null
            slot.chosen = null
            slot.onSearch = null
            slot.onFilter = null
            slot.filterOpen = false
            slot.filterActive = false
        }
    }
}

@Composable
private fun SearchButton(onSearch: () -> Unit) = BarButton(ExpressiveIcons.Search, "搜索", onClick = onSearch)

/** Toggles the filter strip and highlights whenever the strip is expanded or a filter is active. */
@Composable
internal fun FilterButton(open: Boolean, active: Boolean, onClick: () -> Unit) {
    val highlighted = open || active
    IconButton(
        onClick = onClick,
        modifier = Modifier.semantics {
            stateDescription = when {
                active -> "已启用"
                open -> "已展开"
                else -> "已收起"
            }
        },
        colors = if (highlighted) IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        ) else IconButtonDefaults.iconButtonColors()
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(ExpressiveIcons.Filter, contentDescription = "筛选", modifier = Modifier.size(22.dp))
            if (active) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 2.dp, y = (-2).dp)
                        .size(8.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape)
                )
            }
        }
    }
}

/** The bar above a page that has the window for itself. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PageBar(list: ListBarSlot, title: @Composable () -> Unit, leading: @Composable () -> Unit, tools: @Composable RowScope.() -> Unit) {
    val taken = list.taken
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
            titleContentColor = MaterialTheme.colorScheme.onSurface
        ),
        title = { if (taken != null) taken.title() else title() },
        navigationIcon = { if (taken != null) taken.leading() else leading() },
        actions = {
            if (taken != null) taken.tools?.invoke() else {
                list.onFilter?.let { FilterButton(list.filterOpen, list.filterActive, it) }
                list.onSearch?.let { SearchButton(it) }
                tools()
            }
        }
    )
}

/** Beside a rail, which says what page it is and has the search, a bar hosts folders, search, and the filter toggle. */
@Composable
internal fun PaneBar(list: ListBarSlot) {
    val search = list.search
    val tabs = list.tabs
    val onFilter = list.onFilter
    when {
        search != null -> BarRow(search.leading, search.title, search.tools)
        tabs != null || onFilter != null -> BarRow(null, tabs, onFilter?.let { { FilterButton(list.filterOpen, list.filterActive, it) } })
    }
}

/** What can be done with the chosen chats, beside a rail. It is over the end of the list, which would have to move for a bar. */
@Composable
internal fun ChosenBar(list: ListBarSlot, modifier: Modifier = Modifier) = AnimatedVisibility(
    list.chosen != null, modifier, enter = slideInVertically { it } + fadeIn(), exit = ExitTransition.None
) {
    val chosen = list.chosen ?: return@AnimatedVisibility
    Surface(
        Modifier.padding(horizontal = 8.dp, vertical = 16.dp), CircleShape,
        MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.colorScheme.onSurface, shadowElevation = 6.dp
    ) {
        Row(Modifier.heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            chosen.leading()
            // Beside an open chat there is just enough room for it.
            Box(Modifier.weight(1f, fill = false)) { chosen.title() }
            chosen.tools?.invoke()
        }
    }
}

@Composable
internal fun BarRow(leading: (@Composable () -> Unit)?, title: (@Composable () -> Unit)?, tools: (@Composable () -> Unit)?) {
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

/**
 * What is searched for. The keyboard comes with an empty one only: on the way back from a chat its results are what counts.
 * Whoever [asked] for the search again wants to type.
 */
@Composable
internal fun BarSearchField(query: String, asked: Int, onChange: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val before = remember { asked }
    LaunchedEffect(asked) {
        if (query.isNotEmpty() && asked == before) return@LaunchedEffect
        focus.requestFocus()
        keyboard?.show()
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        BareSearchField(query, onChange, Modifier.weight(1f).focusRequester(focus))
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
