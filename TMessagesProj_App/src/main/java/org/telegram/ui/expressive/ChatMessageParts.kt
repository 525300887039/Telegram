package org.telegram.ui.expressive

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.telegram.messenger.DialogObject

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

/** What came of an action, above the messages, for as long as it takes to read. [action] is what can be done about it. */
@Composable
internal fun ChatNote(text: String, failed: Boolean, action: String? = null, onAction: () -> Unit = {}, onClose: () -> Unit) {
    ReadingTime(text, onClose)
    Surface(
        color = if (failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
        contentColor = if (failed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = if (action == null) onClose else onAction, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) { Text(action ?: Ex.gotIt) }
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
        if (onOpen == null) modifier else modifier.combinedClickable(onClickLabel = Ex.open, onLongClick = onLongPress, onClick = onOpen),
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

/** A line that says that something is on its way. What comes at once does without it. */
@Composable
internal fun BusyLine(busy: Boolean, modifier: Modifier = Modifier) {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(busy) { if (busy) delay(300); shown = busy }
    if (shown) LinearProgressIndicator(modifier.fillMaxWidth())
}

/** Stands where messages are missing that the server has. */
@Composable
internal fun MissingMessagesNote(enabled: Boolean, onLoad: (() -> Unit)?) {
    Box(Modifier.fillMaxWidth().padding(vertical = 2.dp), contentAlignment = Alignment.Center) {
        Text(
            if (onLoad == null) ExChat.someMessagesNotLoaded else ExChat.someMessagesNotLoadedTapTo,
            Modifier.clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .then(if (onLoad == null) Modifier else Modifier.clickable(enabled = enabled, onClick = onLoad))
                .padding(horizontal = 12.dp, vertical = 5.dp),
            color = if (onLoad == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelMedium
        )
    }
}
