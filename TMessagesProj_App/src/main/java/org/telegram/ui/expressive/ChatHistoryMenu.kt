package org.telegram.ui.expressive

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Keep cache diagnostics available without taking space from the conversation. */
@Composable
internal fun ChatHistoryMenu(
    count: Int, loading: Boolean, refresh: () -> Unit, pull: (() -> Unit)?,
    reactions: (() -> Unit)?, secretInfo: (() -> Unit)?, pins: (() -> Unit)?
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(ExpressiveIcons.MoreVert, contentDescription = "更多会话操作")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (secretInfo != null) DropdownMenuItem(
                text = { Text("加密信息") }, onClick = { expanded = false; secretInfo() }
            )
            if (pins != null) DropdownMenuItem(
                text = { Text("全部置顶消息") }, leadingIcon = { Icon(ExpressiveIcons.Pin, null) },
                onClick = { expanded = false; pins() }
            )
            if (reactions != null) DropdownMenuItem(
                text = { Text("回应排行") }, leadingIcon = { Icon(ExpressiveIcons.Trophy, null) },
                onClick = { expanded = false; reactions() }
            )
            if (pull != null) DropdownMenuItem(
                text = { Text("拉取云端") }, leadingIcon = { Icon(ExpressiveIcons.Cloud, null) },
                enabled = !loading, onClick = { expanded = false; pull() }
            )
            DropdownMenuItem(
                text = { Text("刷新缓存") }, leadingIcon = { Icon(ExpressiveIcons.Refresh, null) },
                onClick = { expanded = false; refresh() }
            )
            Text("已加载 $count 条", Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
