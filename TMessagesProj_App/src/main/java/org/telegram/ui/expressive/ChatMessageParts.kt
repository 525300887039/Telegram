package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.telegram.messenger.MessageObject

// Parts of CachedChatBody, which has to stay well below the 255 registers that D8 can handle (see ChatComposerParts.kt).

/** What came of an action, above the messages, for as long as it takes to read. */
@Composable
internal fun ChatNote(text: String, failed: Boolean, onClose: () -> Unit) {
    val accessibility = LocalAccessibilityManager.current
    val latestOnClose by rememberUpdatedState(onClose)
    LaunchedEffect(text) {
        val time = 4_000L + 80L * text.length
        delay(accessibility?.calculateRecommendedTimeoutMillis(time, containsText = true, containsControls = true) ?: time)
        latestOnClose()
    }
    Surface(
        color = if (failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
        contentColor = if (failed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onClose, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) { Text(Ex.gotIt) }
        }
    }
}

/** What stands below the content of a message: its reactions, when it was sent and read, and what can be done with it. */
@Composable
internal fun MessageFooter(
    message: CachedMessage,
    account: DialogAccount,
    reactions: List<MessageReactionChip>,
    time: String,
    ink: Color,
    /** A sticker has no bubble to fill, and its time is on the picture. */
    bare: Boolean,
    secret: Boolean,
    replyEnabled: Boolean,
    retryEnabled: Boolean,
    onReact: ((ReactionOption) -> Unit)?,
    onReply: () -> Unit,
    onActions: (() -> Unit)?,
    onComments: (() -> Unit)?,
    onRetry: (() -> Unit)?
) {
    val wide = if (bare) Modifier else Modifier.fillMaxWidth()
    if (reactions.isNotEmpty()) MessageReactionRow(account, reactions, onReact, wide)
    FlowRow(
        wide.padding(top = 2.dp),
        horizontalArrangement = if (bare) Arrangement.spacedBy(6.dp) else Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!bare) {
                Text(
                    time +
                        (if (message.edited) " · 已编辑" else "") +
                        (if (message.antiDeleted) " · 已防撤回" else "") +
                        (if (message.autoDeleteSeconds > 0) " · 自动删除 ${formatTtlDuration(message.autoDeleteSeconds)}" else "") +
                        (if (message.secretMediaTtlSeconds > 0) " · 限时媒体" else ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = ink.copy(alpha = 0.68f),
                    maxLines = 1
                )
            }
            if (message.mine) {
                val failed = message.sendState == MessageObject.MESSAGE_SEND_STATE_SEND_ERROR
                Text(
                    formatOutgoingStatus(message.sendState, message.id, message.unread, encrypted = secret),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (failed) MaterialTheme.colorScheme.error else ink.copy(alpha = 0.72f),
                    fontWeight = if (failed) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            if (message.replyable) {
                TextButton(
                    enabled = replyEnabled,
                    onClick = onReply,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.minimumInteractiveComponentSize().heightIn(min = 36.dp)
                ) {
                    Icon(ExpressiveIcons.Reply, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(3.dp))
                    Text("回复到草稿", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                }
            }
            if (onActions != null) {
                TextButton(
                    onClick = onActions,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.minimumInteractiveComponentSize().heightIn(min = 36.dp)
                ) {
                    Icon(ExpressiveIcons.MoreVert, contentDescription = null, modifier = Modifier.size(14.dp))
                    Text("操作", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                }
            }
        }
    }
    if (onComments != null) {
        FilledTonalButton(
            onClick = onComments,
            shape = RoundedCornerShape(14.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            modifier = Modifier.padding(top = 2.dp)
        ) {
            Icon(ExpressiveIcons.Comment, contentDescription = null, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(5.dp))
            Text(
                if (message.commentsCount > 0) "评论 · ${message.commentsCount}" else "查看评论",
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
    if (onRetry != null) {
        FilledTonalButton(
            enabled = retryEnabled,
            onClick = onRetry,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer
            ),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
        ) { Text(if (message.source?.grouped_id != 0L) "仅重试此项" else "重试原消息") }
    }
}
