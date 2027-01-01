package org.telegram.ui.expressive

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import java.io.File

// What more than one page needs, so that the same thing looks the same and works the same wherever it is.

/** How far what stands on a page keeps from its sides. */
internal val PAGE_EDGE = 14.dp

/**
 * Asks before something is done. The button at the right says what that is, in red if it cannot be taken back. The one at the
 * left leaves everything as it is. With [typing] there is a field in it, and it keeps clear of the keyboard, which would cover
 * the buttons otherwise.
 */
@Composable
internal fun AskDialog(
    title: String,
    action: String,
    onAction: () -> Unit,
    onDismiss: () -> Unit,
    dangerous: Boolean = false,
    enabled: Boolean = true,
    typing: Boolean = false,
    content: (@Composable () -> Unit)? = null
) {
    val leave by rememberUpdatedState(onDismiss)
    // The system does not always move a small window out of the way. One that fills the screen knows where the keyboard is.
    val place = if (!typing) Modifier else Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { leave() } }
        .safeDrawingPadding().padding(horizontal = 24.dp, vertical = 16.dp).wrapContentSize().pointerInput(Unit) { detectTapGestures {} }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = place,
        properties = if (typing) DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false) else DialogProperties(),
        title = { if (typing) ClearSystemBars(); Text(title) },
        text = content,
        confirmButton = {
            TextButton(
                onClick = onAction, enabled = enabled,
                colors = if (dangerous) ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error) else ButtonDefaults.textButtonColors()
            ) { Text(action) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(Ex.cancel) } }
    )
}

/** What a button of a page opens. A chat has the colour that menus have elsewhere, so these are of the next one. */
@Composable
internal fun PageMenu(open: Boolean, onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) =
    DropdownMenu(open, onClose, containerColor = MaterialTheme.colorScheme.surfaceContainerHigh, content = content)

/**
 * What closes a window in which something can be changed: at once as long as nothing was [changed], otherwise after a question.
 * A finger beside the window must not take away what was typed.
 */
@Composable
internal fun askingToLeave(changed: Boolean, onLeave: () -> Unit): () -> Unit {
    val ask = askingFirst(changed)
    return { ask(onLeave) }
}

/** Does what it is given at once as long as nothing was [changed], otherwise after a question. */
@Composable
internal fun askingFirst(changed: Boolean): (go: () -> Unit) -> Unit {
    var going by remember { mutableStateOf<(() -> Unit)?>(null) }
    going?.let { go -> AskDialog(ExCommon.discardChanges, ExCommon.discard, onAction = { going = null; go() }, onDismiss = { going = null }, dangerous = true) }
    return { go -> if (changed) going = go else go() }
}

/** The page, or a part of it, is on its way. */
@Composable
internal fun PageLoading(modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth().padding(vertical = 24.dp), Alignment.Center) {
    CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = ExCommon.loading }, strokeWidth = 2.5.dp)
}

/** There is nothing to show, and [text] says why. If it did not load, [onRetry] tries again. */
@Composable
internal fun PageNote(text: String, modifier: Modifier = Modifier, onRetry: (() -> Unit)? = null) = Column(
    modifier.fillMaxWidth().padding(horizontal = PAGE_EDGE, vertical = 24.dp).semantics { liveRegion = LiveRegionMode.Polite },
    Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally
) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    if (onRetry != null) TextButton(onClick = onRetry) { Text(Ex.retry) }
}

/** Where a list is that [query] narrows down. What another one finds is read from the top. */
@Composable
internal fun rememberFoundPosition(query: String): LazyListState = remember(query.trim()) { LazyListState() }.also { HideKeyboardWhileMoving(it) }

/** A finger that moves what was found wants to see more of it than a keyboard leaves: on a device on its side that is two rows. */
@Composable
internal fun HideKeyboardWhileMoving(list: LazyListState) {
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(list, keyboard) { list.interactionSource.interactions.collect { if (it is DragInteraction.Start) keyboard?.hide() } }
}

/** What is typed to search with, without anything around it. Typing goes on behind the words that are there. */
@Composable
internal fun BareSearchField(query: String, onChange: (String) -> Unit, modifier: Modifier = Modifier, hint: String = Ex.search) {
    val keyboard = LocalSoftwareKeyboardController.current
    val style = MaterialTheme.typography.bodyLarge
    var typed by remember { mutableStateOf(TextFieldValue(query, TextRange(query.length))) }
    // Other words can come from elsewhere, or be made of what was typed.
    val shown = if (typed.text == query) typed else TextFieldValue(query, TextRange(query.length))
    SideEffect { typed = shown }
    BasicTextField(
        value = shown,
        onValueChange = { next ->
            val same = next.text == typed.text
            typed = next
            if (!same) onChange(next.text)
        },
        modifier = modifier,
        textStyle = style.copy(color = MaterialTheme.colorScheme.onSurface),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
        decorationBox = { field ->
            Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) Text(hint, style = style, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                field()
            }
        }
    )
}

/** Narrows down what stands below it. The cross only empties it. */
@Composable
internal fun SearchField(query: String, onChange: (String) -> Unit, modifier: Modifier = Modifier, hint: String = Ex.search) = Surface(
    modifier.fillMaxWidth(), RoundedCornerShape(16.dp), MaterialTheme.colorScheme.surfaceContainerHigh
) {
    Row(Modifier.heightIn(min = 48.dp).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(ExpressiveIcons.Search, contentDescription = null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        BareSearchField(query, onChange, Modifier.weight(1f), hint)
        if (query.isNotEmpty()) BarButton(ExpressiveIcons.Close, ExDialogs.clearSearch) { onChange("") } else Spacer(Modifier.width(14.dp))
    }
}

/**
 * A person or a chat in any list but the chat list, which has more to say about each. [about] stands under the name, or nothing.
 * [chosen] is null where a tap leads somewhere, and says whether it is chosen where a tap chooses. [end] is for what can be done with it.
 */
@Composable
internal fun PeerRow(
    name: String,
    dialogId: Long,
    kind: PeerKind,
    about: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    chosen: Boolean? = null,
    enabled: Boolean = true,
    online: Boolean = false,
    avatarFile: File? = null,
    end: (@Composable () -> Unit)? = null
) = ChatRow(
    name = name,
    time = "",
    modifier = modifier.then(
        if (chosen == null) Modifier.clickable(enabled = enabled, onClick = onClick)
        else Modifier.toggleable(chosen, enabled = enabled, role = Role.Checkbox) { onClick() }
    ).alpha(if (enabled) 1f else .5f),
    avatar = { RowAvatar(name, dialogId, kind, avatarFile, chosen == true, online) },
    end = end,
    second = if (about.isEmpty()) null else ({
        Text(
            about, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    })
)

/** Says that something was copied, but only where the system does not show that itself. */
internal fun copiedNote(text: String = ExCommon.copied): String? = text.takeIf { Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU }

/** For how many seconds the server wants to be left alone, if that is what [rpcText] says. */
internal fun waitAskedFor(rpcText: String): Int? = Regex("WAIT_(\\d+)").find(rpcText)?.groupValues?.get(1)?.toIntOrNull()

/** A time to wait for, in the unit that fits its length. */
internal fun waitText(seconds: Int): String = when {
    seconds < 100 -> ExCommon.s(seconds)
    seconds < 100 * 60 -> ExSettings.min((seconds + 59) / 60)
    seconds < 48 * 3600 -> ExSettings.hr((seconds + 3599) / 3600)
    else -> ExSettings.days((seconds + 86399) / 86400)
}

internal fun tooOftenText(seconds: Int): String = ExCommon.tooManyRequestsPleaseTryAgain(waitText(seconds))
