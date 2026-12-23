package org.telegram.ui.expressive

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Whose chats these are, where there is more than one account. The others are one tap further. */
@Composable
internal fun AccountButton(accounts: List<SettingsAccountInfo>, onSwitch: (Int) -> Unit) {
    val current = accounts.firstOrNull { it.active } ?: return
    if (accounts.size < 2) return
    var open by remember { mutableStateOf(false) }
    @Composable
    fun face(account: SettingsAccountInfo) = ExpressiveAvatar(account.name, account.userId, PeerKind.User, account.avatarFile, size = 32.dp)
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.semantics { contentDescription = "切换账号，现在是「${current.name}」" }) { face(current) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            accounts.forEach { account ->
                DropdownMenuItem(
                    text = { Text(account.name, Modifier.widthIn(max = 220.dp), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { face(account) },
                    trailingIcon = if (account.active) ({ Icon(ExpressiveIcons.Check, contentDescription = "现在的账号", modifier = Modifier.size(18.dp)) }) else null,
                    onClick = { open = false; if (!account.active) onSwitch(account.slot) }
                )
            }
        }
    }
}
