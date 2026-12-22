package org.telegram.ui.expressive

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** The place for the tools of the open chat in the bar that has its name. */
internal class ChatBarSlot {
    var tools by mutableStateOf<(@Composable () -> Unit)?>(null)
}

internal val LocalChatBar = staticCompositionLocalOf<ChatBarSlot?> { null }

/** Puts [tools] beside the name of the chat. Where no bar has a place for them they stand above the messages. */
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
    searchOpen: Boolean,
    onSearch: (() -> Unit)?,
    scheduled: Int,
    onScheduled: () -> Unit,
    unread: Int,
    onMarkRead: (() -> Unit)?,
    onPins: (() -> Unit)?,
    onReactions: (() -> Unit)?,
    onSecretInfo: (() -> Unit)?,
    onReload: (() -> Unit)?
) {
    if (scheduled > 0) IconButton(onClick = onScheduled) {
        BadgedBox({ Badge { Text("$scheduled") } }) { Icon(ExpressiveIcons.Clock, contentDescription = "定时消息，$scheduled 条", modifier = Modifier.size(22.dp)) }
    }
    if (onSearch != null) IconButton(onClick = onSearch) {
        Icon(if (searchOpen) ExpressiveIcons.Close else ExpressiveIcons.Search, contentDescription = if (searchOpen) "收起搜索" else "搜索", modifier = Modifier.size(22.dp))
    }
    var open by remember { mutableStateOf(false) }
    val actions = listOfNotNull(
        onMarkRead?.let { Triple(if (unread > 0) "标为已读 ($unread)" else "标为已读", ExpressiveIcons.DoneAll, it) },
        onPins?.let { Triple("全部置顶消息", ExpressiveIcons.Pin, it) },
        onReactions?.let { Triple("回应排行", ExpressiveIcons.Trophy, it) },
        onSecretInfo?.let { Triple("加密信息", ExpressiveIcons.Shield, it) },
        onReload?.let { Triple("重新加载", ExpressiveIcons.Refresh, it) }
    )
    Box {
        IconButton(onClick = { open = true }) { Icon(ExpressiveIcons.MoreVert, contentDescription = "更多会话操作") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            actions.forEach { (label, icon, run) ->
                DropdownMenuItem(text = { Text(label) }, leadingIcon = { Icon(icon, null, Modifier.size(20.dp)) }, onClick = { open = false; run() })
            }
        }
    }
}
