package org.telegram.ui.expressive

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first

/**
 * For the field that a page or a window is there for: whoever opens it can type at once, and again whenever one of [again] changes.
 * In a window it has to be called from within that.
 */
@Composable
internal fun rememberTypingFocus(vararg again: Any?): FocusRequester {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val window = LocalWindowInfo.current
    LaunchedEffect(*again) {
        // The keyboard only comes to a window that is in front.
        snapshotFlow { window.isWindowFocused }.first { it }
        focus.requestFocus()
        keyboard?.show()
    }
    return focus
}

/** A field for what nobody is to read over the shoulder. With [onDone] it is the last one, and the key of the keyboard does what the button does. */
@Composable
internal fun SecretField(
    value: String, onChange: (String) -> Unit, label: String, modifier: Modifier = Modifier, digits: Boolean = false, enabled: Boolean = true, onDone: (() -> Unit)? = null
) = OutlinedTextField(
    value, onChange, modifier.fillMaxWidth(), enabled = enabled, label = { Text(label) }, singleLine = true,
    visualTransformation = PasswordVisualTransformation(), shape = RoundedCornerShape(16.dp),
    keyboardOptions = KeyboardOptions(keyboardType = if (digits) KeyboardType.NumberPassword else KeyboardType.Password, imeAction = if (onDone != null) ImeAction.Done else ImeAction.Next),
    keyboardActions = KeyboardActions(onDone = { onDone?.invoke() })
)
