package org.telegram.ui.expressive

import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** The place for what the open page has to say and to offer in the bar above it. Every page has one of its own. */
internal class ChatBarSlot {
    var tools by mutableStateOf<(@Composable () -> Unit)?>(null)
    /** What has the bar for itself, instead of the name and the tools of the page: the last of these. */
    val taken = mutableStateListOf<TakenBar>()
    /** What the arrow does instead of leaving the page: the last of these. */
    val back = mutableStateListOf<() -> Unit>()

    val title: (@Composable () -> Unit)? get() = taken.lastOrNull()?.title
    val shownTools: (@Composable () -> Unit)? get() = if (taken.isEmpty()) tools else taken.last().tools
}

/** The field of a search, or the name of a page within the page, and what can be done there. */
internal class TakenBar(val title: @Composable () -> Unit, val tools: @Composable () -> Unit)

internal val LocalChatBar = compositionLocalOf<ChatBarSlot?> { null }

/** What the back key and the arrow in the bar do instead of leaving the page, for as long as this is called and [enabled]. */
@Composable
internal fun OnBack(enabled: Boolean = true, run: () -> Unit) {
    val latest by rememberUpdatedState(run)
    val slot = LocalChatBar.current
    val activity = LocalContext.current as? ComponentActivity
    DisposableEffect(slot, activity, enabled) {
        if (!enabled) return@DisposableEffect onDispose {}
        val back = { latest() }
        val key = object : OnBackPressedCallback(true) { override fun handleOnBackPressed() = back() }
        activity?.onBackPressedDispatcher?.addCallback(key)
        slot?.back?.add(back)
        onDispose { key.remove(); slot?.back?.remove(back) }
    }
}

/**
 * Has the bar for itself for as long as this is called: for a search, or for a page within the page. The arrow and the back key
 * call [onBack]. Where there is no bar, it stands above what follows.
 *
 * The bar is composed apart from the page. So what a field in it shows has to be read from its state within [title]: a value that the
 * page hands in comes too late, and with every letter the caret goes back to the front.
 */
@Composable
internal fun TakeBar(onBack: () -> Unit, tools: @Composable () -> Unit = {}, title: @Composable () -> Unit) {
    OnBack(run = onBack)
    val slot = LocalChatBar.current
    if (slot == null) {
        BarRow({ BarButton(ExpressiveIcons.Back, Ex.back, onClick = onBack) }, title, tools)
        return
    }
    val latestTitle by rememberUpdatedState(title)
    val latestTools by rememberUpdatedState(tools)
    DisposableEffect(slot) {
        val bar = TakenBar({ latestTitle() }, { latestTools() })
        slot.taken.add(bar)
        onDispose { slot.taken.remove(bar) }
    }
}

/** Puts [tools] beside the name of the page. Where no bar has a place for them they stand above it. */
@Composable
internal fun ChatBarTools(tools: @Composable () -> Unit) {
    val slot = LocalChatBar.current
    if (slot == null) {
        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow), Arrangement.End, Alignment.CenterVertically) { tools() }
        return
    }
    val latest by rememberUpdatedState(tools)
    DisposableEffect(slot) {
        val shown: @Composable () -> Unit = { latest() }
        slot.tools = shown
        // The next chat can be there before this one is gone.
        onDispose { if (slot.tools === shown) slot.tools = null }
    }
}

/** What can be done with a whole chat. Only the search has a button of its own, and what waits to be sent later while there is any. */
@Composable
internal fun ChatTools(
    onSearch: (() -> Unit)?,
    scheduled: Int,
    onScheduled: () -> Unit,
    unread: Int,
    onMarkRead: (() -> Unit)?,
    onPins: (() -> Unit)?,
    onReactions: (() -> Unit)?,
    onSecretInfo: (() -> Unit)?,
    /** Whether something was written here that did not go out. Asked when the menu opens. */
    unsent: () -> Boolean,
    onUnsent: () -> Unit,
    onReload: (() -> Unit)?
) {
    if (scheduled > 0) IconButton(onClick = onScheduled) {
        BadgedBox({ Badge { Text("${scheduled}") } }) { Icon(ExpressiveIcons.Clock, contentDescription = ExChat.scheduledMessagesItems(scheduled), modifier = Modifier.size(22.dp)) }
    }
    if (onSearch != null) IconButton(onClick = onSearch) {
        Icon(ExpressiveIcons.Search, contentDescription = Ex.search, modifier = Modifier.size(22.dp))
    }
    var open by remember { mutableStateOf(false) }
    var left by remember { mutableStateOf(false) }
    val actions = listOfNotNull(
        onMarkRead?.let { Triple(if (unread > 0) ExChat.markAsRead(unread) else ExDialogs.markAsRead, ExpressiveIcons.DoneAll, it) },
        onPins?.let { Triple(ExChat.allPinnedMessages, ExpressiveIcons.Pin, it) },
        onReactions?.let { Triple(ExProfile.reactionRanking, ExpressiveIcons.Trophy, it) },
        onSecretInfo?.let { Triple(Ex.encryptionInfo, ExpressiveIcons.Shield, it) },
        if (left) Triple(ExChat.unsentItems, ExpressiveIcons.Edit, onUnsent) else null,
        onReload?.let { Triple(ExChat.reload, ExpressiveIcons.Refresh, it) }
    )
    Box {
        IconButton(onClick = { left = unsent(); open = true }) { Icon(ExpressiveIcons.MoreVert, contentDescription = ExChat.moreChatActions) }
        PageMenu(open, { open = false }) {
            actions.forEach { (label, icon, run) ->
                DropdownMenuItem(text = { Text(label) }, leadingIcon = { Icon(icon, null, Modifier.size(20.dp)) }, onClick = { open = false; run() })
            }
        }
    }
}
