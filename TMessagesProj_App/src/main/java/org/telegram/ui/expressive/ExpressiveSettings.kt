package org.telegram.ui.expressive

import android.app.UiModeManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.telegram.messenger.*
import java.io.File

internal enum class ExpressiveThemeMode(val label: String) {
    System(ExSettings.followSystem),
    Light(ExSettings.light),
    Dark(ExSettings.dark)
}

/** The system draws the first moment of the app and its windows for dates and times, and goes by what it is told here. It remembers it. */
internal fun tellSystemTheme(context: Context, mode: ExpressiveThemeMode) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    context.getSystemService(UiModeManager::class.java)?.setApplicationNightMode(
        when (mode) {
            ExpressiveThemeMode.System -> UiModeManager.MODE_NIGHT_AUTO
            ExpressiveThemeMode.Light -> UiModeManager.MODE_NIGHT_NO
            ExpressiveThemeMode.Dark -> UiModeManager.MODE_NIGHT_YES
        }
    )
}

internal data class SettingsAccountInfo(
    val slot: Int,
    val userId: Long,
    val name: String,
    val phone: String = "",
    val username: String = "",
    val avatarFile: File? = null,
    val active: Boolean = false
)

internal fun readNativeSettingsAccounts(): List<SettingsAccountInfo> {
    val activeSlot = UserConfig.selectedAccount
    return (0 until UserConfig.MAX_ACCOUNT_COUNT).mapNotNull { slot ->
        val config = UserConfig.getInstance(slot)
        val user = config.currentUser ?: return@mapNotNull null
        val username = UserObject.getPublicUsername(user)?.let { "@${it}" }.orEmpty()
        val displayName = ContactsController.formatName(user.first_name, user.last_name).trim()
            .ifBlank { username.ifEmpty { ExSettings.account(slot + 1) } }
        SettingsAccountInfo(
            slot = slot,
            userId = user.id,
            name = displayName,
            phone = user.phone?.takeIf { it.isNotBlank() }?.let { "+${it}" }.orEmpty(),
            username = username,
            avatarFile = localAvatarFile(slot, user),
            active = slot == activeSlot
        )
    }
}

/** A card of settings. It needs no title where what is in it says enough. */
@Composable
internal fun SettingsCard(title: String?, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

/** A choice between a few things: what it is about, and beside it the things. */
@Composable
internal fun SettingsChoices(label: String, choices: @Composable FlowRowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.widthIn(min = 60.dp, max = 96.dp), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), content = choices)
    }
}

@Composable
internal fun SettingsSwitchRow(
    title: String,
    subtitle: String = "",
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            if (subtitle.isNotBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** How far what a line says keeps from its ends, so that the light under a finger is wider than the words. */
internal val LINE_EDGE = 8.dp

/** Around the lines of a page of settings: what they say begins where it does on every page. */
internal val SETTINGS_PADDING = PaddingValues(horizontal = PAGE_EDGE - LINE_EDGE, vertical = 4.dp)

/** What came of something that was done, where the page itself does not show it. */
internal class ActionNote(val text: String, val failed: Boolean = false)

@Composable
internal fun ActionNoteLine(note: MutableState<ActionNote?>) {
    note.value?.let { ChatNote(it.text, it.failed) { note.value = null } }
}

/** A page of settings, one line below the other. What is said [above] them stays in view. */
@Composable
internal fun SettingsPage(above: @Composable () -> Unit = {}, content: @Composable ColumnScope.() -> Unit) = Column(Modifier.fillMaxSize()) {
    above()
    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(SETTINGS_PADDING), content = content)
}

/** Heads the lines that belong together. */
@Composable
internal fun SettingsHeading(text: String) = Text(
    text, Modifier.padding(start = LINE_EDGE, top = 14.dp, end = LINE_EDGE, bottom = 2.dp).semantics { heading() },
    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary
)

/** One line of a page of settings: what it is about, and at its end what holds now or what can be done. */
@Composable
internal fun SettingsLine(
    title: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    about: String = "",
    value: String = "",
    tint: Color = Color.Unspecified,
    enabled: Boolean = true,
    end: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier).then(modifier)
            .heightIn(min = 48.dp).padding(horizontal = LINE_EDGE, vertical = 6.dp).alpha(if (enabled) 1f else .5f),
        Arrangement.spacedBy(12.dp), Alignment.CenterVertically
    ) {
        // As wide as the picture of an account, so that all the names stand in one column.
        if (icon != null) Box(Modifier.width(48.dp), Alignment.Center) { Icon(icon, contentDescription = null, Modifier.size(24.dp), tint = colors.onSurfaceVariant) }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = tint.takeOrElse { colors.onSurface })
            if (about.isNotEmpty()) Text(about, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (value.isNotEmpty()) LineValue(value)
        end?.invoke()
    }
}

@Composable
private fun LineValue(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
internal fun SwitchLine(title: String, checked: Boolean, about: String = "", enabled: Boolean = true, onChange: (Boolean) -> Unit) = SettingsLine(
    title, Modifier.toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange), about = about, enabled = enabled,
    end = { Switch(checked, onCheckedChange = null) }
)

/** A choice out of a few. What holds now stands at the end of the line, and a tap shows the rest. While [chosen] is null it is not known yet. */
@Composable
internal fun <T : Any> MenuLine(title: String, choices: List<T>, chosen: T?, label: (T) -> String, busy: Boolean = false, onChoose: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    SettingsLine(
        title, enabled = !busy && chosen != null, onClick = { open = true },
        end = {
            Box(contentAlignment = Alignment.CenterEnd) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else if (chosen != null) LineValue(label(chosen))
                PageMenu(open, { open = false }) {
                    choices.forEach { choice ->
                        DropdownMenuItem(
                            text = { Text(label(choice)) },
                            trailingIcon = if (choice == chosen) ({ Icon(ExpressiveIcons.Check, contentDescription = ExSettings.currentSelection, Modifier.size(18.dp)) }) else null,
                            onClick = { open = false; if (choice != chosen) onChoose(choice) }
                        )
                    }
                }
            }
        }
    )
}

/** A choice between a few things that are all in view. In a small window they stand below the [title], or each would need a line. */
@Composable
internal fun ChoiceLine(title: String, choices: @Composable FlowRowScope.() -> Unit) = BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = LINE_EDGE)) {
    if (maxWidth < 320.dp) Column(Modifier.padding(top = 8.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), content = choices)
    } else Row(Modifier.heightIn(min = 48.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Text(title, Modifier.width(96.dp), style = MaterialTheme.typography.bodyLarge)
        FlowRow(Modifier.weight(1f), Arrangement.spacedBy(6.dp), content = choices)
    }
}

/** One of the things to choose from, with its colour if that is what it is about. */
@Composable
internal fun ChoiceChip(label: String, chosen: Boolean, enabled: Boolean = true, colour: Color? = null, onChoose: () -> Unit) = FilterChip(
    chosen, onChoose, { Text(label) }, enabled = enabled, shape = RoundedCornerShape(14.dp),
    leadingIcon = colour?.let { { Box(Modifier.size(14.dp).background(it, CircleShape)) } }
)
