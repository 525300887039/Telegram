package org.telegram.ui.expressive

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.telegram.messenger.UserConfig
import java.io.File

private val AVATAR = 48.dp

/** One line of any list of people or chats. [behind] is its colour if it has one of its own. */
@Composable
internal fun ChatRow(
    name: String,
    time: String,
    modifier: Modifier = Modifier,
    behind: Color = Color.Unspecified,
    avatar: @Composable BoxScope.() -> Unit,
    afterName: @Composable () -> Unit = {},
    beforeTime: @Composable () -> Unit = {},
    end: (@Composable () -> Unit)? = null,
    second: (@Composable RowScope.() -> Unit)?
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(behind.takeOrElse { Color.Transparent }).then(modifier).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(content = avatar)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    afterName()
                }
                beforeTime()
                if (time.isNotEmpty()) Text(time, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            if (second != null) Row(Modifier.heightIn(min = 20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp), content = second)
        }
        end?.invoke()
    }
}

/** The picture of somebody in a list, with a mark on it if they are [chosen] or [online]. */
@Composable
internal fun BoxScope.RowAvatar(
    name: String,
    dialogId: Long,
    kind: PeerKind,
    file: File?,
    chosen: Boolean = false,
    online: Boolean = false,
    behind: Color = Color.Unspecified,
    account: Int = UserConfig.selectedAccount,
    autoLoadAvatar: Boolean = true
) {
    val colors = MaterialTheme.colorScheme
    ExpressiveAvatar(name, dialogId, kind, file, size = AVATAR, account = account, autoLoadAvatar = autoLoadAvatar)
    val edge = BorderStroke(2.dp, behind.takeOrElse { colors.background })
    if (chosen) Surface(Modifier.size(20.dp).align(Alignment.BottomEnd), CircleShape, colors.primary, border = edge) {
        Icon(ExpressiveIcons.Check, contentDescription = "已选中", Modifier.padding(4.dp), tint = colors.onPrimary)
    } else if (online) Surface(
        Modifier.size(13.dp).align(Alignment.BottomEnd).semantics { contentDescription = "在线" }, CircleShape, Color(0xFF34C759), border = edge
    ) {}
}

/** A chat in the list. What waits to be read stands at the end of its second line, so that the times are in one column. */
@Composable
internal fun DialogListRow(
    row: DialogRow,
    selected: Boolean,
    open: Boolean,
    modifier: Modifier = Modifier,
    account: Int = UserConfig.selectedAccount,
    autoLoadAvatar: Boolean = true
) {
    val colors = MaterialTheme.colorScheme
    // A surface, so that every colour in the row can be read on it with any palette of the system.
    val behind = if (selected || open) colors.surfaceContainerHighest else Color.Unspecified
    ChatRow(
        name = row.name,
        time = row.time,
        modifier = modifier,
        behind = behind,
        avatar = { RowAvatar(row.name, row.id, row.kind, row.avatarFile, selected, row.online, behind, account = account, autoLoadAvatar = autoLoadAvatar) },
        afterName = { if (row.muted) RowMark(ExpressiveIcons.Mute, "已静音") },
        beforeTime = {
            when (row.outState) {
                DialogOutState.Read -> RowMark(ExpressiveIcons.DoneAll, "已读", 15.dp, colors.primary)
                DialogOutState.Sent -> RowMark(ExpressiveIcons.Check, "已发送", 13.dp)
                DialogOutState.Sending -> RowMark(ExpressiveIcons.Clock, "发送中", 13.dp)
                DialogOutState.Failed -> RowBadge("!", "发送失败", colors.error, colors.onError)
                DialogOutState.None -> Unit
            }
        }
    ) {
        val subtitle = buildDialogSubtitle(row)
        Text(
            buildAnnotatedString {
                if (subtitle.prefix.isNotEmpty()) withStyle(SpanStyle(color = if (subtitle.prefix == Ex.draftPrefix) colors.error else colors.onSurface)) { append(subtitle.prefix) }
                append(subtitle.text)
            },
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = if (subtitle.highlight) colors.primary else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (row.unreadReactions > 0) RowBadge("❤", row.reactionBadgeDescription, colors.errorContainer, colors.onErrorContainer)
        if (row.mentions > 0) RowBadge("@", row.mentionBadgeDescription, colors.primary, colors.onPrimary)
        val container = if (row.muted) colors.outlineVariant else colors.primary
        when {
            // How many it is of a large forum is known only once all of its topics are here.
            row.pendingForum && row.count > 0 -> RowBadge(null, row.unreadBadgeDescription, container)
            row.count > 0 -> RowBadge(row.count.toString(), row.unreadBadgeDescription, container, if (row.muted) colors.onSurfaceVariant else colors.onPrimary)
            row.marked -> RowBadge(null, "已标为未读", container)
            row.pinned && !row.hasUnread -> RowMark(ExpressiveIcons.Pin, "已置顶")
        }
    }
}

/** A chat or a message that the server found. What was searched for stands out in the [snippet]. */
@Composable
internal fun FoundRow(name: String, time: String, snippet: Snippet, dialogId: Long, kind: PeerKind, avatar: File?, lines: Int = 1, onOpen: () -> Unit) = ChatRow(
    name, time, Modifier.clickable(onClick = onOpen), avatar = { RowAvatar(name, dialogId, kind, avatar) }
) {
    val mark = SpanStyle(color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
    Text(
        buildAnnotatedString {
            append(snippet.text)
            snippet.marks.forEach { addStyle(mark, it.first, it.last + 1) }
        },
        Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = lines, overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun RowMark(icon: ImageVector, label: String, size: Dp = 14.dp, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant) =
    Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(size))

/** Without a [text] it is a dot. */
@Composable
private fun RowBadge(text: String?, label: String, container: Color, content: Color = Color.Unspecified) = Badge(
    Modifier.semantics { contentDescription = label }, container, content,
    text?.let { { Text(it, fontWeight = FontWeight.SemiBold) } }
)
