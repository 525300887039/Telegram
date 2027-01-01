package org.telegram.ui.expressive

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

// What opens below the field, in the place of the keyboard.

private fun icon(name: String, path: String): ImageVector = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).addPath(
    addPathNodes(path), stroke = SolidColor(Color.Black), strokeLineWidth = 1.9f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
).build()

private val CameraIcon by lazy { icon("Camera", "M4 8h3.5L9 5.5h6L16.5 8H20v11H4z M12 16.2a3 3 0 1 0 0-6a3 3 0 1 0 0 6z") }
private val PollIcon by lazy { icon("Poll", "M5.5 19v-7 M12 19V5 M18.5 19v-4.5") }
internal val BackspaceIcon by lazy { icon("Backspace", "M9 5.5h11.5v13H9L3.5 12z M12 9.5l5 5 M17 9.5l-5 5") }
internal val BotKeysIcon by lazy { icon("BotKeys", "M3.5 6.5h17v11h-17z M7.5 10h.01 M12 10h.01 M16.5 10h.01 M8 14h8") }

/** The keyboard and the panels share one place. Whichever opens takes it from the one that was there. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OnePanelEffect(screen: ChatScreenState, field: InteractionSource) {
    val keyboard = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    val now = WindowInsets.ime
    val goal = WindowInsets.imeAnimationTarget
    LaunchedEffect(screen, screen.panel) { if (screen.panel != null) keyboard?.hide() }
    // The panel shrinks as the keyboard comes up, see panelHeight. One that floats takes no room, and is not waited for long.
    suspend fun giveWay() {
        val leaving = screen.panel ?: return
        withTimeoutOrNull(400) { snapshotFlow { now.getBottom(density) }.first { it > 0 && it == goal.getBottom(density) } }
        if (screen.panel == leaving) screen.panel = null
    }
    LaunchedEffect(screen, field) {
        field.interactions.collect { if (it is PressInteraction.Press || it is FocusInteraction.Focus) giveWay() }
    }
    val typing = WindowInsets.isImeVisible && field.collectIsFocusedAsState().value
    LaunchedEffect(screen, typing) { if (typing) giveWay() }
}

/**
 * No panel takes so much that no message can be seen any more. While the keyboard is still on its way out, the panel only takes what
 * that leaves of its place, so that the messages do not jump. With [typing], the keyboard is there for a field of the panel itself.
 */
@Composable
internal fun Modifier.panelHeight(typing: Boolean = false): Modifier {
    val window = LocalConfiguration.current.screenHeightDp.dp
    val ime = WindowInsets.ime.exclude(WindowInsets.navigationBars)
    return layout { measurable, constraints ->
        val keyboard = ime.getBottom(this)
        val most = (window.roundToPx() - if (typing) keyboard else 0) * 45 / 100
        val panel = measurable.measure(constraints.copy(minHeight = 0, maxHeight = minOf(310.dp.roundToPx(), most, constraints.maxHeight)))
        layout(panel.width, if (typing) panel.height else (panel.height - keyboard).coerceAtLeast(0)) { panel.place(0, 0) }
    }
}

/** Opens a panel, or closes it again. */
@Composable
internal fun PanelButton(screen: ChatScreenState, panel: ComposerPanel, enabled: Boolean, icon: ImageVector, open: String, close: String) {
    val shown = screen.panel == panel
    IconButton(onClick = { screen.panel = if (shown) null else panel }, Modifier.size(44.dp), enabled = enabled) {
        Icon(
            icon, contentDescription = if (shown) close else open, Modifier.size(22.dp),
            tint = if (shown) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** What can go out with the next message. Each leads straight to where it is picked or taken. */
@Composable
internal fun AttachPanel(picker: AttachmentPickerController, onPoll: (() -> Unit)?, onChosen: () -> Unit) {
    val ways = buildList<Triple<String, ImageVector, () -> Unit>> {
        if (picker.canPick) {
            add(Triple("照片和视频", ExpressiveIcons.Image, { picker.pick(MediaKind.Photo) }))
            add(Triple("文件", ExpressiveIcons.File, { picker.pick(MediaKind.Document) }))
        }
        picker.capture?.let { capture ->
            add(Triple("拍照", CameraIcon, { capture(false) }))
            add(Triple("录像", ExpressiveIcons.Video, { capture(true) }))
        }
        if (onPoll != null) add(Triple("投票", PollIcon, onPoll))
    }
    Row(Modifier.fillMaxWidth().panelHeight().padding(horizontal = 8.dp, vertical = 6.dp)) {
        ways.forEach { (label, icon, open) ->
            Column(
                Modifier.weight(1f, fill = false).widthIn(max = 96.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .clickable(enabled = !picker.selecting, role = Role.Button) { onChosen(); open() }
                    .padding(vertical = 8.dp).alpha(if (picker.selecting) .5f else 1f),
                Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally
            ) {
                Box(
                    Modifier.size(48.dp).background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(16.dp)),
                    Alignment.Center
                ) { Icon(icon, contentDescription = null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer) }
                Text(label, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
            }
        }
    }
}

/** The emoji and the keyboard of a bot. What can be attached stands in NativeChatActions, which does the picking. */
@Composable
internal fun ComposerPanels(
    key: ChatKey, screen: ChatScreenState, draft: () -> LocalChatDraft, business: ChatBusiness?, stickers: StickerPanelProvider?,
    keyboard: ActiveReplyKeyboard?, cursor: ComposerCursorState, confirmBeforeSend: Boolean, playing: Boolean,
    onDraft: (LocalChatDraft) -> Unit, onKeyboardText: (ActiveReplyKeyboard, String) -> Unit, onSent: () -> Unit
) {
    val waiting = draft().submission.isNotEmpty()
    /** Changes what is in the field right now: a second tap can come before the first one is on the screen. */
    fun put(edit: (String, TextRange) -> Pair<String, TextRange>) {
        if (screen.isEditing) {
            if (screen.editBusy) return
            val text = screen.editText
            val (next, caret) = edit(text, cursor.pendingSelection ?: cursor.selection)
            if (next == text) return
            val limit = composerTextLimit(key.account.slot, screen.editingHasMedia)
            screen.tooLong = next.length > limit
            if (screen.tooLong && next.length > text.length) return
            cursor.pendingSelection = caret
            screen.updateEditText(next)
            return
        }
        val now = draft()
        val text = now.composerText
        // Without a chat to send to, the field is a plain one, which does not tell where its cursor is.
        val (next, caret) = edit(text, if (business == null) TextRange(text.length) else cursor.pendingSelection ?: cursor.selection)
        if (next == text) return
        screen.tooLong = next.length > composerTextLimit(key.account.slot, now.hasAttachments && now.submission.isEmpty())
        if (screen.tooLong && next.length > text.length) return
        cursor.pendingSelection = caret
        screen.textEditRevision++
        onDraft(now.withComposerText(next))
    }
    if (screen.panel == ComposerPanel.Emoji && stickers != null) {
        CompositionLocalProvider(LocalChatMediaActive provides (LocalChatMediaActive.current && playing)) {
            ChatEmojiStickerPanel(
                provider = stickers,
                onInsertEmoji = { put { text, selection -> insertAtSelection(text, selection, it) } },
                onDelete = { put(::deleteBefore) },
                onSent = onSent,
                confirmBeforeSend = confirmBeforeSend,
                confirmationTarget = if (key.isCommentThread) business?.destination else null,
                replyToId = if (waiting) 0 else draft().replyId
            )
        }
    } else if (screen.panel == ComposerPanel.Bot && keyboard != null) {
        ReplyKeyboardPanel(keyboard, enabled = !waiting && !screen.keyboardSending) { button ->
            when {
                !button.isSupported -> screen.feedback = button.unsupportedHint ?: "暂不支持该快捷键盘按钮"
                business == null -> onDraft(draft().copy(text = button.text.take(4096), entitySpans = emptyList()))
                confirmBeforeSend -> screen.keyboardConfirm = keyboard to button.text
                else -> onKeyboardText(keyboard, button.text)
            }
        }
    }
}

/** The keyboard that a bot sends opens by itself, but once only, and not in the middle of a text or in the place of another panel. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReplyKeyboardEffect(screen: ChatScreenState, keyboard: ActiveReplyKeyboard?, writing: Boolean) {
    val typing by rememberUpdatedState(writing && WindowInsets.isImeVisible)
    LaunchedEffect(screen, keyboard?.messageId) {
        if (keyboard == null) {
            if (screen.panel == ComposerPanel.Bot) screen.panel = null
        } else if (keyboard.messageId != screen.offeredKeyboard && !keyboard.singleUse) {
            screen.offeredKeyboard = keyboard.messageId
            if (screen.panel == null && !typing) screen.panel = ComposerPanel.Bot
        }
    }
}
