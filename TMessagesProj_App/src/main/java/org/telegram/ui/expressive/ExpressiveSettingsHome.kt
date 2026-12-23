package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.telegram.messenger.BuildVars

private val SETTINGS_PAGES = listOf(
    SettingsSubSection.Notifications to ExpressiveIcons.Bell,
    SettingsSubSection.Privacy to ExpressiveIcons.Shield,
    SettingsSubSection.Chat to ExpressiveIcons.Chat,
    SettingsSubSection.Folders to ExpressiveIcons.Folder,
    SettingsSubSection.DataStorage to ExpressiveIcons.Storage,
    SettingsSubSection.Proxy to ExpressiveIcons.Exchange,
    SettingsSubSection.Language to ExpressiveIcons.Globe,
    SettingsSubSection.Sessions to ExpressiveIcons.Devices
)

/** Whose settings these are, and the way to each of them. */
@Composable
internal fun ExpressiveSettingsScreen(
    accounts: List<SettingsAccountInfo>,
    onOpen: (SettingsSubSection) -> Unit,
    onSwitchAccount: (Int) -> Unit,
    /** Null while there is no room for another account. */
    onAddAccount: (() -> Unit)?,
    onLogout: (Int) -> Unit,
    /** Hoisted by the caller so that the place in the list survives a visit to one of the pages. */
    listState: LazyListState = rememberLazyListState()
) {
    val current = accounts.firstOrNull { it.active } ?: accounts.firstOrNull()
    var leaving by remember { mutableStateOf<SettingsAccountInfo?>(null) }
    LazyColumn(Modifier.fillMaxSize(), listState, SETTINGS_PADDING) {
        if (current != null) item("account") {
            AccountRow(current, end = { AccountMenu(onAddAccount) { leaving = current } }) { onOpen(SettingsSubSection.EditProfile) }
        } else if (onAddAccount != null) item("sign-in") {
            SettingsLine("登录", icon = ExpressiveIcons.Contacts, onClick = onAddAccount)
        }
        items(accounts.filter { it !== current }, key = { "account-${it.slot}" }) { account -> AccountRow(account) { onSwitchAccount(account.slot) } }
        item("accounts-end") { HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)) }
        items(SETTINGS_PAGES, key = { (page, _) -> page.name }) { (page, icon) -> SettingsLine(page.title, icon = icon) { onOpen(page) } }
        item("about") { SettingsLine("关于", icon = ExpressiveIcons.Info, value = BuildVars.BUILD_VERSION_STRING) }
    }
    leaving?.let { account ->
        AskDialog("退出 ${account.name}？", "退出登录", onAction = { leaving = null; onLogout(account.slot) }, onDismiss = { leaving = null }, dangerous = true) {
            Text("本机的草稿和私密聊天会永久删除，云端消息不受影响。开了两步验证的话，再登录时要输入那个密码。")
        }
    }
}

@Composable
private fun AccountRow(account: SettingsAccountInfo, end: (@Composable () -> Unit)? = null, onClick: () -> Unit) = PeerRow(
    account.name, account.userId, PeerKind.User, account.phone.ifEmpty { account.username }, onClick, avatarFile = account.avatarFile, end = end
)

@Composable
private fun AccountMenu(onAddAccount: (() -> Unit)?, onLogout: () -> Unit) = Box {
    var open by remember { mutableStateOf(false) }
    BarButton(ExpressiveIcons.MoreVert, "账号操作") { open = true }
    DropdownMenu(open, { open = false }) {
        if (onAddAccount != null) DropdownMenuItem({ Text("添加账号") }, { open = false; onAddAccount() })
        DropdownMenuItem({ Text("退出登录", color = MaterialTheme.colorScheme.error) }, { open = false; onLogout() })
    }
}
