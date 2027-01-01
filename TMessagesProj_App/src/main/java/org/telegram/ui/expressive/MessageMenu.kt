package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp

/** What can be done with something, in a window of its own that says so by itself. Where the window is too low for all of it, it scrolls. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ActionMenu(
    /** Only for those who have the screen read to them. */
    name: String,
    onDismiss: () -> Unit,
    error: String? = null,
    content: @Composable ColumnScope.() -> Unit
) = BasicAlertDialog(onDismiss) {
    Surface(Modifier.width(320.dp).semantics { paneTitle = name }, RoundedCornerShape(24.dp), MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
            content()
            if (error != null) Text(
                error, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

/** One thing in a menu that can be done. */
@Composable
internal fun ActionItem(icon: ImageVector, label: String, tint: Color = Color.Unspecified, enabled: Boolean = true, onClick: () -> Unit) {
    val ink = tint.takeOrElse { MaterialTheme.colorScheme.onSurface }.let { if (enabled) it else it.copy(alpha = 0.4f) }
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick).heightIn(min = 48.dp).padding(horizontal = 20.dp, vertical = 8.dp),
        Arrangement.spacedBy(16.dp), Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = ink)
        Text(label, style = MaterialTheme.typography.bodyLarge, color = ink)
    }
}

/** The buttons of the window do what the toolbar of the system would, which would cover the text, and copy what must not be copied. */
private object NoToolbar : TextToolbar {
    override val status = TextToolbarStatus.Hidden
    override fun hide() = Unit
    override fun showMenu(rect: Rect, onCopyRequested: (() -> Unit)?, onPasteRequested: (() -> Unit)?, onCutRequested: (() -> Unit)?, onSelectAllRequested: (() -> Unit)?) = Unit
}

/** A part of what a message says, to copy it or to answer it. Without [onCopy] or [onQuote] that is not possible. */
@Composable
internal fun SelectTextDialog(text: String, onCopy: ((String) -> Unit)?, onQuote: ((start: Int, end: Int) -> Unit)?, onDismiss: () -> Unit) {
    var value by remember(text) { mutableStateOf(TextFieldValue(text)) }
    val range = normalizeQuoteRange(text, value.selection.start, value.selection.end)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(ExChat.selectText) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CompositionLocalProvider(LocalTextToolbar provides NoToolbar) {
                    BasicTextField(
                        value = value,
                        onValueChange = { next -> value = value.copy(selection = next.selection) },
                        readOnly = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                    )
                }
                if (range == null) Text(ExChat.longPressTextToStartSelecting, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            if (onQuote != null) TextButton(enabled = range != null, onClick = { range?.let { onQuote(it.first, it.last + 1) } }) { Text(ExChat.quote) }
            if (onCopy != null) TextButton(enabled = range != null, onClick = { onCopy(text.substring(value.selection.min, value.selection.max)) }) { Text(ExChat.copy) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(Ex.cancel) } }
    )
}
