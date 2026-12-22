package org.telegram.ui.expressive

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.telegram.messenger.DialogObject
import org.telegram.messenger.MessageObject

// Parts of CachedChatBody, which has to stay well below the 255 registers that D8 can handle (see ChatComposerParts.kt).

/** Calls [onRead] when there was enough time to read [text]. */
@Composable
internal fun ReadingTime(text: String, onRead: () -> Unit) {
    val accessibility = LocalAccessibilityManager.current
    val latestOnRead by rememberUpdatedState(onRead)
    LaunchedEffect(text) {
        val time = 4_000L + 80L * text.length
        delay(accessibility?.calculateRecommendedTimeoutMillis(time, containsText = true, containsControls = true) ?: time)
        latestOnRead()
    }
}

/** What came of an action, above the messages, for as long as it takes to read. */
@Composable
internal fun ChatNote(text: String, failed: Boolean, onClose: () -> Unit) {
    ReadingTime(text, onClose)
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

/** Someone that a message names: a person or a chat, and the post there that it is about. */
internal data class PeerLink(val dialogId: Long, val messageId: Int = 0)

internal val CachedMessage.writer: PeerLink? get() = if (senderId != 0L) PeerLink(senderId) else null

/** Where a forwarded message comes from. Who hides behind a mere name stays unknown. */
internal val CachedMessage.origin: PeerLink?
    get() {
        val header = source?.fwd_from ?: return null
        val peer = DialogObject.getPeerDialogId(header.from_id)
        return if (peer != 0L) PeerLink(peer, if (peer < 0) header.channel_post else 0) else null
    }

/** The message that this one, from the chat [dialogId], replies to. It can be in another chat. */
internal fun CachedMessage.replied(dialogId: Long): PeerLink? =
    if (replyToMsgId > 0) PeerLink(if (replyToDialogId != 0L) replyToDialogId else dialogId, replyToMsgId) else null

/** The name of someone, over a message. A tap leads there; held down, it is a part of the message like any other. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PeerName(text: String, onOpen: (() -> Unit)?, onLongPress: (() -> Unit)?, modifier: Modifier = Modifier) {
    Text(
        text,
        if (onOpen == null) modifier else modifier.combinedClickable(onClickLabel = "打开", onLongClick = onLongPress, onClick = onOpen),
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold
    )
}

/** What a message replies to. A tap leads there. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ReplyBar(text: String, onOpen: (() -> Unit)?, onLongPress: (() -> Unit)?) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.78f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().then(
            if (onOpen == null) Modifier
            else Modifier.combinedClickable(onClickLabel = "跳转到原消息", onLongClick = onLongPress, onClick = onOpen)
        )
    ) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(3.dp).height(24.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.primary))
            Spacer(Modifier.width(8.dp))
            Text("回复：$text", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** What stands below the content of a message: its reactions, when it was sent and read, and what can be done with it. */
@Composable
internal fun MessageFooter(
    message: CachedMessage,
    members: List<CachedMessage>,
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
    onRetry: ((CachedMessage) -> Unit)?
) {
    val wide = if (bare) Modifier else Modifier.fillMaxWidth()
    if (reactions.isNotEmpty()) MessageReactionRow(account, reactions, onReact, wide)
    FlowRow(
        wide.padding(top = 2.dp),
        horizontalArrangement = if (bare) Arrangement.spacedBy(6.dp) else Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.Center
    ) {
        FlowRow(verticalArrangement = Arrangement.Center, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!bare) {
                Text(
                    time +
                        (if (message.views > 0) " · ${shortCount(message.views)} 浏览" else "") +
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
                val failed = members.any { it.sendState == MessageObject.MESSAGE_SEND_STATE_SEND_ERROR }
                val offline = members.any { it.sendState == MessageObject.MESSAGE_SEND_STATE_SENDING } &&
                    rememberWaitingForNetwork(account.slot)
                Text(
                    outgoingLabel(members, secret, offline),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (failed) MaterialTheme.colorScheme.error else ink.copy(alpha = 0.72f),
                    fontWeight = if (failed) FontWeight.SemiBold else FontWeight.Medium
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
                    Text("回复", style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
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
    if (onRetry != null) members.forEachIndexed { index, member ->
        if (!member.isOutgoingSubmission(MessageObject.MESSAGE_SEND_STATE_SEND_ERROR)) return@forEachIndexed
        FilledTonalButton(
            enabled = retryEnabled,
            onClick = { onRetry(member) },
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer
            ),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
        ) { Text(if (members.size > 1) "单独重试第 ${index + 1} 项" else "重试原消息") }
    }
}
