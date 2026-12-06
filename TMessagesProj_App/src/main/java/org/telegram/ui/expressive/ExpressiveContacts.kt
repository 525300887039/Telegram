package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.telegram.messenger.*
import java.io.File

internal enum class ContactSort(val label: String) {
    LastSeen("按最近上线"),
    Name("按姓名首字母")
}

internal data class ContactRow(
    val userId: Long,
    val name: String,
    val username: String = "",
    val phone: String = "",
    val statusText: String = "",
    val lastSeenOrder: Int = 0,
    val avatarFile: File? = null
)

internal class ContactsQuickActions(
    val onNewGroup: () -> Unit = {},
    val onNewChannel: () -> Unit = {},
    val onAddContact: () -> Unit = {}
)

@Composable
internal fun ExpressiveContactsTab(
    account: DialogAccount?,
    quickActions: ContactsQuickActions,
    onOpenContact: (DialogAccount, ContactRow) -> Unit
) {
    if (account == null) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                    Icon(ExpressiveIcons.Contacts, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                }
            }
            Text("尚未登录账号，无法显示联系人", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    var generation by remember(account) { mutableIntStateOf(0) }
    LaunchedEffect(account.key) {
        if (account.isCurrent()) {
            val cc = ContactsController.getInstance(account.slot)
            if (!cc.contactsLoaded && cc.contacts.isNullOrEmpty()) {
                cc.loadContacts(true, 0)
            }
        }
    }
    DisposableEffect(account) {
        val center = NotificationCenter.getInstance(account.slot)
        val events = intArrayOf(NotificationCenter.contactsDidLoad, NotificationCenter.updateInterfaces)
        val observer = NotificationCenter.NotificationCenterDelegate { _, _, _ -> generation++ }
        events.forEach { center.addObserver(observer, it) }
        onDispose { events.forEach { center.removeObserver(observer, it) } }
    }
    val contacts = remember(account, generation) {
        if (!account.isCurrent()) emptyList()
        else {
            val controller = MessagesController.getInstance(account.slot)
            val list = ContactsController.getInstance(account.slot).contacts.orEmpty()
            list.mapNotNull { contact ->
                val user = controller.getUser(contact.user_id) ?: return@mapNotNull null
                if (user.id == account.userId || UserObject.isDeleted(user)) return@mapNotNull null
                val name = DialogObject.getDialogTitle(user).ifBlank { "用户 ${user.id}" }
                val statusText = runCatching { LocaleController.formatUserStatus(account.slot, user) }.getOrDefault("")
                val order = user.status?.expires ?: 0
                ContactRow(
                    userId = user.id,
                    name = name,
                    username = user.username.orEmpty(),
                    phone = user.phone.orEmpty(),
                    statusText = statusText,
                    lastSeenOrder = order,
                    avatarFile = localAvatarFile(account.slot, user)
                )
            }
        }
    }
    ExpressiveContactsBody(
        contacts = contacts,
        quickActions = quickActions,
        onOpenContact = { row -> onOpenContact(account, row) }
    )
}

@Composable
internal fun ExpressiveContactsBody(
    contacts: List<ContactRow>,
    quickActions: ContactsQuickActions = ContactsQuickActions(),
    onOpenContact: (ContactRow) -> Unit = {}
) {
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf(ContactSort.LastSeen) }

    val filtered = remember(contacts, query, sort) {
        val needle = query.trim()
        val matching = if (needle.isEmpty()) contacts else contacts.filter { c ->
            c.name.contains(needle, ignoreCase = true) ||
                c.username.contains(needle, ignoreCase = true) ||
                c.phone.contains(needle, ignoreCase = true)
        }
        when (sort) {
            ContactSort.LastSeen -> matching.sortedWith(compareByDescending<ContactRow> { it.lastSeenOrder }.thenBy { it.name.lowercase() })
            ContactSort.Name -> matching.sortedBy { it.name.lowercase() }
        }
    }

    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            leadingIcon = { Icon(ExpressiveIcons.Search, contentDescription = null, modifier = Modifier.size(20.dp)) },
            trailingIcon = if (query.isNotEmpty()) ({
                IconButton(onClick = { query = "" }) {
                    Icon(ExpressiveIcons.Close, contentDescription = "清除搜索", modifier = Modifier.size(18.dp))
                }
            }) else null,
            placeholder = { Text("搜索联系人姓名、用户名或手机号", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            )
        )
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ContactSort.entries.forEach { mode ->
                FilterChip(
                    selected = sort == mode,
                    onClick = { sort = mode },
                    label = { Text(mode.label) },
                    leadingIcon = if (sort == mode) ({ Icon(ExpressiveIcons.Check, null, Modifier.size(16.dp)) }) else null,
                    shape = RoundedCornerShape(16.dp)
                )
            }
            Spacer(Modifier.width(8.dp))
            Text("联系人 · ${filtered.size}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilledTonalButton(onClick = quickActions.onNewGroup, shape = RoundedCornerShape(16.dp), modifier = Modifier.heightIn(min = 42.dp)) {
                Icon(ExpressiveIcons.Add, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("新建群组")
            }
            FilledTonalButton(onClick = quickActions.onNewChannel, shape = RoundedCornerShape(16.dp), modifier = Modifier.heightIn(min = 42.dp)) {
                Icon(ExpressiveIcons.Channel, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("新建频道")
            }
            FilledTonalButton(onClick = quickActions.onAddContact, shape = RoundedCornerShape(16.dp), modifier = Modifier.heightIn(min = 42.dp)) {
                Icon(ExpressiveIcons.Contacts, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("添加联系人")
            }
        }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (filtered.isEmpty()) {
                item("contacts-empty") {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(ExpressiveIcons.Contacts, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(36.dp))
                        Text(
                            if (contacts.isEmpty()) "尚无已同步联系人" else "没有匹配的联系人",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (contacts.isEmpty()) {
                            FilledTonalButton(onClick = quickActions.onAddContact, shape = RoundedCornerShape(16.dp)) {
                                Text("添加联系人")
                            }
                        }
                    }
                }
            }
            items(filtered, key = { it.userId }) { contact ->
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().clickable { onOpenContact(contact) }
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        ExpressiveAvatar(contact.name, contact.userId, PeerKind.User, contact.avatarFile, size = 44.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(contact.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val sub = listOfNotNull(
                                contact.statusText.takeIf { it.isNotBlank() },
                                contact.username.takeIf { it.isNotBlank() }?.let { "@$it" }
                            ).joinToString(" · ")
                            if (sub.isNotBlank()) {
                                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}
