package org.telegram.ui.expressive

import android.Manifest
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import java.io.File
import java.text.Collator
import java.util.Locale

internal enum class ContactSort(val label: String) {
    LastSeen(ExProfile.lastSeen),
    Name(ExProfile.name)
}

/** [status] says in words when they were here last, and [lastSeen] as a number to compare. */
@Immutable
internal data class ContactRow(
    val userId: Long,
    val name: String,
    val username: String = "",
    val phone: String = "",
    val status: String = "",
    val lastSeen: Int = 0,
    val online: Boolean = false,
    val first: String = name,
    val last: String = "",
    val avatarFile: File? = null
) {
    val about: String get() = if (lastSeen == 0 && username.isNotEmpty()) "@${username}" else status

    /** As one of those that a search of the chats finds. */
    fun found() = GlobalSearchPeer(userId, name, about, PeerKind.User, avatarFile)
}

/**
 * The higher, the later somebody was here. Many do not let others know the time: the server says "recently", "within a week" or
 * "within a month" then, which the core turns into numbers below zero. They come after every known time, and after them, with zero,
 * those of whom nothing is known.
 */
internal fun lastSeenOrder(expires: Int, online: Boolean): Int = when {
    online -> Int.MAX_VALUE
    expires == -100 || expires == -1000 -> 3
    expires == -101 || expires == -1001 -> 2
    expires == -102 || expires == -1002 -> 1
    else -> expires.coerceAtLeast(0)
}

internal fun sortContacts(contacts: List<ContactRow>, by: ContactSort): List<ContactRow> {
    // By pinyin, whatever the language of the system, and without a difference between capital and small letters.
    val collator = Collator.getInstance(Locale.CHINA).apply { strength = Collator.SECONDARY }
    val byName = contacts.map { it to collator.getCollationKey(it.name) }.sortedBy { it.second }.map { it.first }
    return if (by == ContactSort.Name) byName else byName.sortedByDescending { it.lastSeen }
}

/** Those whose name, username or number has [query] in it. */
internal fun findContacts(contacts: List<ContactRow>, query: String): List<ContactRow> {
    val text = query.trim().removePrefix("@")
    if (text.isEmpty()) return contacts
    // A number can be typed the way it is written down.
    val digits = if (text.all { it.isDigit() || it in "+-() " }) text.filter(Char::isDigit) else ""
    return contacts.filter {
        it.name.contains(text, ignoreCase = true) || it.username.contains(text, ignoreCase = true) || digits.isNotEmpty() && it.phone.contains(digits)
    }
}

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

private fun readContacts(account: DialogAccount, contacts: List<TLRPC.TL_contact>): List<ContactRow> {
    val controller = MessagesController.getInstance(account.slot)
    return contacts.mapNotNull { contact ->
        val user = controller.getUser(contact.user_id) ?: return@mapNotNull null
        if (user.id == account.userId || UserObject.isDeleted(user)) return@mapNotNull null
        val online = BooleanArray(1)
        // First of all, because it is what turns "recently" into a number.
        val status = LocaleController.formatUserStatus(account.slot, user, online)
        ContactRow(
            user.id, DialogObject.getDialogTitle(user).ifBlank { ExProfile.noName }, UserObject.getPublicUsername(user).orEmpty(), user.phone.orEmpty(),
            status, lastSeenOrder(user.status?.expires ?: 0, online[0]), online[0], user.first_name.orEmpty(), user.last_name.orEmpty(), localAvatarFile(account.slot, user)
        )
    }
}

/** The contacts of [account] as they are now, in no order. Until they were read these are [before], or null. */
@Composable
internal fun rememberContacts(account: DialogAccount, before: List<ContactRow>? = null): List<ContactRow>? {
    LaunchedEffect(account.key) {
        val controller = ContactsController.getInstance(account.slot)
        if (account.isCurrent() && !controller.contactsLoaded && controller.contacts.isNullOrEmpty()) controller.loadContacts(true, 0)
    }
    val revision = rememberNotificationRevision(account.slot, NotificationCenter.contactsDidLoad, NotificationCenter.updateInterfaces) { id, args ->
        id != NotificationCenter.updateInterfaces || isInterfaceUpdate(id, args, CONTACT_ROW_UPDATE_MASK)
    }
    return produceState(before, account.key, revision) {
        val controller = ContactsController.getInstance(account.slot)
        // Copied here, since this is the thread on which the core changes its list.
        val contacts = if (account.isCurrent()) ArrayList(controller.contacts.orEmpty()) else ArrayList()
        val complete = controller.doneLoadingContacts
        val rows = withContext(Dispatchers.IO) { readContacts(account, contacts) }
        if (rows.isNotEmpty() || complete) value = rows
    }.value
}

/** The order of the contacts of one account, and how far they were scrolled. It outlives the list, which makes way for a chat on a phone. */
@Stable
internal class ContactListView(sort: ContactSort = ContactSort.LastSeen, val position: LazyListState = LazyListState()) {
    var sort by mutableStateOf(sort)
    /** As they were last seen here: the way back from a chat begins with them, and not with an empty page. */
    var known: List<ContactRow>? = null
}

internal val contactListViewsSaver = listSaver<MutableMap<String, ContactListView>, Any>(
    save = { views ->
        views.flatMap { (account, view) ->
            listOf<Any>(account, view.sort.ordinal, view.position.firstVisibleItemIndex, view.position.firstVisibleItemScrollOffset)
        }
    },
    restore = { saved ->
        saved.chunked(4).associateTo(HashMap()) {
            it[0] as String to ContactListView(ContactSort.entries[it[1] as Int], LazyListState(it[2] as Int, it[3] as Int))
        }
    }
)

/** The same for every account, by its key. */
@Composable
internal fun rememberContactListViews(): MutableMap<String, ContactListView> = rememberSaveable(saver = contactListViewsSaver) { HashMap() }

/** What can be done with a contact besides writing to them. */
internal class ContactActions(
    val secretChat: (ContactRow) -> Unit = {},
    val rename: (ContactRow, first: String, last: String) -> Unit = { _, _, _ -> },
    val delete: (ContactRow) -> Unit = {}
)

@Composable
internal fun ExpressiveContactsTab(
    account: DialogAccount?,
    views: MutableMap<String, ContactListView>,
    onAddContact: () -> Unit,
    onOpen: (ChatSelection) -> Unit
) {
    if (account == null) PageNote(ExProfile.yourContactsWillAppearHereAfter)
    else key(account.key) { AccountContacts(account, views.getOrPut(account.key) { ContactListView() }, onAddContact, onOpen) }
}

@Composable
private fun AccountContacts(account: DialogAccount, view: ContactListView, onAddContact: () -> Unit, onOpen: (ChatSelection) -> Unit) {
    val slot = account.slot
    val context = LocalContext.current
    val requestPermissions = LocalPermissionsRequester.current
    val scope = rememberCoroutineScope()
    /** Whether the address book is being read, or may not be. */
    var syncing by remember { mutableStateOf<Boolean?>(null) }
    fun user(contact: ContactRow): TLRPC.User? = MessagesController.getInstance(slot).getUser(contact.userId)
    fun open(dialogId: Long, name: String, picture: File?) = onOpen(ChatSelection(account, dialogId, name, PeerKind.User, picture))
    val startSecretChat = rememberSecretChatStarter(slot) { open(it, secretChatTitle(slot, it), localAvatarFile(slot, secretChatUser(slot, it))) }
    val contacts = rememberContacts(account, view.known)
    SideEffect { view.known = contacts }

    syncing?.let { ChatNote(if (it) ExProfile.syncingContacts else ExProfile.contactsPermissionDeniedCannotSync, failed = !it) { syncing = null } }
    ExpressiveContactsBody(
        contacts = contacts,
        view = view,
        actions = ContactActions(
            secretChat = { startSecretChat(context, it.userId) },
            rename = { contact, first, last ->
                user(contact)?.let {
                    it.first_name = first
                    it.last_name = last
                    ContactsController.getInstance(slot).addContact(it, false)
                    NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.updateInterfaces, MessagesController.UPDATE_MASK_NAME)
                }
            },
            delete = { contact -> user(contact)?.let { ContactsController.getInstance(slot).deleteContact(arrayListOf(it), false) } }
        ),
        onSync = {
            scope.launch {
                val allowed = requestPermissions?.invoke(arrayOf(Manifest.permission.READ_CONTACTS)) == true
                if (allowed) ContactsController.getInstance(slot).forceImportContacts()
                syncing = allowed
            }
        },
        onAddContact = onAddContact,
        onOpen = { open(it.userId, it.name, it.avatarFile) }
    )
}

/** Without [contacts] they are still on their way. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ExpressiveContactsBody(
    contacts: List<ContactRow>?,
    view: ContactListView = remember { ContactListView() },
    actions: ContactActions = ContactActions(),
    onSync: () -> Unit = {},
    onAddContact: () -> Unit = {},
    onOpen: (ContactRow) -> Unit = {}
) {
    if (contacts == null) {
        // Not in the list, which would lose its place as long as there is nothing in it.
        PageLoading()
        return
    }
    // Not the row itself: it is another one as soon as they come online.
    var heldId by rememberSaveable { mutableStateOf<Long?>(null) }
    val sorted = remember(contacts, view.sort) { sortContacts(contacts, view.sort) }
    val position = view.position
    // Whoever comes online moves up. LazyColumn keeps the first row in place then, which would leave them out of view above it.
    DisposableEffect(position, sorted) {
        val atTop = position.firstVisibleItemIndex == 0 && position.firstVisibleItemScrollOffset == 0
        if (atTop && !position.isScrollInProgress) position.requestScrollToItem(0)
        onDispose { }
    }
    val order = rememberPulledRow(position, held = false)
    PulledRow(order, row = { ContactOrder(view.sort, { view.sort = it }, onSync) }) {
        LazyColumn(
            Modifier.fillMaxSize().nestedScroll(order), position,
            // The last contact can be scrolled out from under the button for a new chat.
            contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 88.dp)
        ) {
            if (sorted.isEmpty()) item("none") {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                    PageNote(ExProfile.noContactsYet)
                    FilledTonalButton(onAddContact, shape = RoundedCornerShape(16.dp)) { Text(ExProfile.addContact) }
                }
            }
            items(sorted, key = { it.userId }) { contact ->
                ContactLine(contact, Modifier.combinedClickable(onLongClickLabel = ExProfile.contactActions, onLongClick = { heldId = contact.userId }) { onOpen(contact) })
            }
        }
    }
    contacts.firstOrNull { it.userId == heldId }?.let { HeldContact(it, actions) { heldId = null } }
}

/** What is asked for now and then: another order, and those who are in the address book of the device. */
@Composable
private fun ContactOrder(sort: ContactSort, onSort: (ContactSort) -> Unit, onSync: () -> Unit) =
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        ContactSort.entries.forEach { FilterChip(sort == it, { onSort(it) }, label = { Text(it.label, maxLines = 1) }, shape = RoundedCornerShape(16.dp)) }
        Spacer(Modifier.weight(1f))
        TextButton(onSync) { Text(Ex.syncContacts, maxLines = 1) }
    }

/** Looks like a [PeerRow], and can be held down besides. */
@Composable
private fun ContactLine(contact: ContactRow, press: Modifier) = ChatRow(
    contact.name, time = "", press, avatar = { RowAvatar(contact.name, contact.userId, PeerKind.User, contact.avatarFile, online = contact.online) }
) {
    Text(
        contact.about, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1, overflow = TextOverflow.Ellipsis
    )
}

private enum class HeldStep { Menu, Edit, Delete }

/** What can be done with the contact that was held down, and what has to be asked or typed for it. */
@Composable
private fun HeldContact(contact: ContactRow, actions: ContactActions, onClose: () -> Unit) {
    var step by rememberSaveable { mutableStateOf(HeldStep.Menu) }
    when (step) {
        HeldStep.Menu -> ActionMenu(contact.name, onClose) {
            ActionItem(ExpressiveIcons.Shield, ExProfile.startSecretChat) { onClose(); actions.secretChat(contact) }
            ActionItem(ExpressiveIcons.Edit, Ex.edit) { step = HeldStep.Edit }
            ActionItem(ExpressiveIcons.Delete, Ex.delete, MaterialTheme.colorScheme.error) { step = HeldStep.Delete }
        }
        HeldStep.Edit -> {
            var first by rememberSaveable { mutableStateOf(contact.first) }
            var last by rememberSaveable { mutableStateOf(contact.last) }
            val name = splitContactName(first, last)
            val changed = first != contact.first || last != contact.last
            AskDialog(
                ExProfile.editContact, Ex.save, enabled = changed && name != null, onDismiss = askingToLeave(changed, onClose),
                onAction = { name?.let { actions.rename(contact, it.first, it.second) }; onClose() }
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FormField(ExProfile.firstName, first, { first = it.take(64) })
                    FormField(ExProfile.lastNameOptional, last, { last = it.take(64) })
                }
            }
        }
        HeldStep.Delete -> AskDialog(
            ExProfile.delete(contact.name), Ex.delete, onAction = { onClose(); actions.delete(contact) }, onDismiss = onClose, dangerous = true
        ) { Text(ExProfile.chatHistoryWillBeKept) }
    }
}
