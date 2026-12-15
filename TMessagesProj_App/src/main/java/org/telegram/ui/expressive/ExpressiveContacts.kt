package org.telegram.ui.expressive

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import kotlinx.coroutines.launch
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
    val onAddContact: () -> Unit = {},
    /** P2-B7: READ_CONTACTS + import of the device address book. */
    val onSyncContacts: (() -> Unit)? = null
)

/** P2-B7: split an edited display name into Telegram first / last name. */
internal fun splitContactName(first: String, last: String): Pair<String, String>? {
    val f = first.trim().take(64)
    val l = last.trim().take(64)
    if (f.isEmpty() && l.isEmpty()) return null
    return if (f.isEmpty()) l to "" else f to l
}

/** updateInterfaces masks that change a contact row: name, avatar, phone, last seen. */
private val CONTACT_ROW_UPDATE_MASK: Int
    get() = PEER_INFO_UPDATE_MASK or MessagesController.UPDATE_MASK_STATUS or MessagesController.UPDATE_MASK_USER_PHONE

@Composable
internal fun ExpressiveContactsTab(
    account: DialogAccount?,
    quickActions: ContactsQuickActions,
    onOpenContact: (DialogAccount, ContactRow) -> Unit,
    /** P2-B6: open a dialog by id (used for a newly created secret chat). */
    onOpenDialog: ((DialogAccount, Long, String, File?) -> Unit)? = null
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
    val notifyRevision = rememberNotificationRevision(
        account.slot, NotificationCenter.contactsDidLoad, NotificationCenter.updateInterfaces
    ) { id, args -> id != NotificationCenter.updateInterfaces || isInterfaceUpdate(id, args, CONTACT_ROW_UPDATE_MASK) }
    val contacts = remember(account, generation, notifyRevision) {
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
                    username = UserObject.getPublicUsername(user).orEmpty(),
                    phone = user.phone.orEmpty(),
                    statusText = statusText,
                    lastSeenOrder = order,
                    avatarFile = localAvatarFile(account.slot, user)
                )
            }
        }
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    val requestPermissions = LocalPermissionsRequester.current
    val scope = rememberCoroutineScope()
    var menuTarget by remember(account) { mutableStateOf<ContactRow?>(null) }
    var editTarget by remember(account) { mutableStateOf<ContactRow?>(null) }
    var deleteTarget by remember(account) { mutableStateOf<ContactRow?>(null) }
    var note by remember(account) { mutableStateOf<String?>(null) }
    var pendingSecretTarget by remember(account) { mutableStateOf<ContactRow?>(null) }
    val startSecretChat = rememberSecretChatStarter(account.slot) { dialogId ->
        val row = pendingSecretTarget
        pendingSecretTarget = null
        val fallbackAvatar = row?.avatarFile ?: secretChatUser(account.slot, dialogId)?.let { localAvatarFile(account.slot, it) }
        onOpenDialog?.invoke(account, dialogId, secretChatTitle(account.slot, dialogId), fallbackAvatar)
    }
    val syncAction: () -> Unit = {
        scope.launch {
            val granted = requestPermissions?.invoke(arrayOf(android.Manifest.permission.READ_CONTACTS)) ?: false
            if (!granted) {
                note = "未授予通讯录权限，无法同步。"
            } else {
                val cc = ContactsController.getInstance(account.slot)
                runCatching { cc.forceImportContacts() }
                note = "正在同步手机通讯录，完成后列表将自动刷新。"
            }
        }
    }
    note?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
    ExpressiveContactsBody(
        contacts = contacts,
        quickActions = ContactsQuickActions(quickActions.onNewGroup, quickActions.onNewChannel, quickActions.onAddContact, quickActions.onSyncContacts ?: syncAction),
        onOpenContact = { row -> onOpenContact(account, row) },
        onLongPressContact = { row -> menuTarget = row }
    )
    menuTarget?.let { row ->
        AlertDialog(
            onDismissRequest = { menuTarget = null },
            shape = RoundedCornerShape(24.dp),
            title = { Text(row.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (onOpenDialog != null) {
                        FilledTonalButton(modifier = Modifier.fillMaxWidth(), onClick = {
                            pendingSecretTarget = row
                            menuTarget = null
                            startSecretChat(context, row.userId)
                        }) { Text("🔒 发起私密加密聊天") }
                    }
                    FilledTonalButton(modifier = Modifier.fillMaxWidth(), onClick = { editTarget = row; menuTarget = null }) { Text("编辑联系人姓名") }
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        onClick = { deleteTarget = row; menuTarget = null }
                    ) { Text("删除联系人") }
                }
            },
            confirmButton = { TextButton(onClick = { menuTarget = null }) { Text(Ex.close) } }
        )
    }
    editTarget?.let { row ->
        val user = remember(row) { MessagesController.getInstance(account.slot).getUser(row.userId) }
        var first by remember(row) { mutableStateOf(user?.first_name.orEmpty()) }
        var last by remember(row) { mutableStateOf(user?.last_name.orEmpty()) }
        AlertDialog(
            onDismissRequest = { editTarget = null },
            shape = RoundedCornerShape(24.dp),
            title = { Text("编辑联系人") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(first, { first = it }, label = { Text("名") }, singleLine = true)
                    OutlinedTextField(last, { last = it }, label = { Text("姓（可选）") }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(enabled = user != null && splitContactName(first, last) != null, onClick = {
                    val (f, l) = splitContactName(first, last) ?: return@TextButton
                    val u = user ?: return@TextButton
                    u.first_name = f
                    u.last_name = l
                    ContactsController.getInstance(account.slot).addContact(u, false)
                    NotificationCenter.getInstance(account.slot).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_NAME)
                    note = "已更新联系人「$f $l」".replace("  ", " ")
                    editTarget = null
                    generation++
                }) { Text(Ex.save) }
            },
            dismissButton = { TextButton(onClick = { editTarget = null }) { Text(Ex.cancel) } }
        )
    }
    deleteTarget?.let { row ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            shape = RoundedCornerShape(24.dp),
            title = { Text("删除联系人？") },
            text = { Text("将从 Telegram 联系人中移除「${row.name}」，聊天记录不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    val user = MessagesController.getInstance(account.slot).getUser(row.userId)
                    if (user != null) ContactsController.getInstance(account.slot).deleteContact(arrayListOf(user), false)
                    note = "已删除联系人 ${row.name}"
                    deleteTarget = null
                    generation++
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text(Ex.cancel) } }
        )
    }
}

@Composable
internal fun ExpressiveContactsBody(
    contacts: List<ContactRow>,
    quickActions: ContactsQuickActions = ContactsQuickActions(),
    onOpenContact: (ContactRow) -> Unit = {},
    onLongPressContact: ((ContactRow) -> Unit)? = null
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

    val contactsFocusManager = androidx.compose.ui.platform.LocalFocusManager.current
    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            singleLine = true,
            shape = RoundedCornerShape(28.dp),
            leadingIcon = { Icon(ExpressiveIcons.Search, contentDescription = null, modifier = Modifier.size(20.dp)) },
            trailingIcon = if (query.isNotEmpty()) ({
                IconButton(onClick = { query = ""; contactsFocusManager.clearFocus() }) {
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
            quickActions.onSyncContacts?.let { sync ->
                FilledTonalButton(onClick = sync, shape = RoundedCornerShape(16.dp), modifier = Modifier.heightIn(min = 42.dp)) {
                    Text("同步通讯录")
                }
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
                    modifier = Modifier.fillMaxWidth().then(
                        if (onLongPressContact != null) {
                            @OptIn(ExperimentalFoundationApi::class)
                            Modifier.combinedClickable(onLongClickLabel = "联系人操作", onLongClick = { onLongPressContact(contact) }) { onOpenContact(contact) }
                        } else Modifier.clickable { onOpenContact(contact) }
                    )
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
