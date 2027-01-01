package org.telegram.ui.expressive

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.telegram.PhoneFormat.PhoneFormat
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class ExpressiveRpcException(val code: Int, val rpcText: String) : Exception(rpcText)

internal suspend fun sendExpressiveRpc(
    accountSlot: Int,
    request: TLObject,
    flags: Int = ConnectionsManager.RequestFlagFailOnServerErrors
): TLObject = suspendCancellableCoroutine { cont ->
    val manager = ConnectionsManager.getInstance(accountSlot)
    val reqId = manager.sendRequest(request, { response, error ->
        AndroidUtilities.runOnUIThread {
            if (!cont.isActive) return@runOnUIThread
            if (error != null) {
                cont.resumeWithException(ExpressiveRpcException(error.code, error.text.orEmpty()))
            } else if (response == null) {
                cont.resumeWithException(ExpressiveRpcException(-1, "EMPTY_RESPONSE"))
            } else {
                cont.resume(response)
            }
        }
    }, flags)
    cont.invokeOnCancellation { manager.cancelRequest(reqId, true) }
}

/**
 * [sendExpressiveRpc] with a time limit that surfaces as an ordinary error. The exception of withTimeout is a
 * CancellationException, which every caller rethrows, so the user would see nothing.
 */
internal suspend fun sendTimedExpressiveRpc(
    accountSlot: Int,
    request: TLObject,
    timeoutMessage: String,
    timeoutMillis: Long = 20_000
): TLObject = withTimeoutOrNull(timeoutMillis) { sendExpressiveRpc(accountSlot, request) } ?: error(timeoutMessage)

/**
 * RPC bridge for screens bound to one account identity: fails fast with [staleMessage] when [isValid] is false,
 * cancels silently if it turns false while waiting, and reports failures as "[failLabel]（ERROR），请重试。".
 */
internal suspend fun sendGuardedRpc(
    slot: Int,
    request: TLObject,
    failLabel: String,
    staleMessage: String,
    isValid: () -> Boolean,
    timeoutMillis: Long = 20_000
): TLObject {
    check(isValid()) { staleMessage }
    return withTimeout(timeoutMillis) {
        suspendCancellableCoroutine { continuation ->
            if (!isValid()) {
                continuation.cancel()
                return@suspendCancellableCoroutine
            }
            val manager = ConnectionsManager.getInstance(slot)
            val reqId = manager.sendRequest(request, { response, error ->
                AndroidUtilities.runOnUIThread {
                    if (continuation.isActive) {
                        if (!isValid()) {
                            continuation.cancel()
                        } else if (error != null || response == null) {
                            val detail = error?.text?.takeIf { it.isNotBlank() }?.let { "（${it}）" }.orEmpty()
                            continuation.resumeWithException(IllegalStateException(ExGroup.pleaseTryAgain(failLabel, detail)))
                        } else {
                            continuation.resume(response)
                        }
                    }
                }
            })
            continuation.invokeOnCancellation { manager.cancelRequest(reqId, true) }
        }
    }
}

/** The server's reason in words. Whoever catches just any error asks [failureText]. */
internal fun formatExpressiveRpcError(error: ExpressiveRpcException, fallback: String): String {
    val raw = error.rpcText
    return when {
        raw.contains("USERNAME_NOT_OCCUPIED") -> ExGroup.noUserGroupOrChannelFound
        raw.contains("USERNAME_OCCUPIED") -> ExGroup.thisUsernameIsAlreadyTaken
        raw.contains("USERNAME_PURCHASE_AVAILABLE") -> ExGroup.thisUsernameMustBePurchasedTo
        raw.contains("USERNAME_INVALID") -> ExGroup.thisUsernameIsInvalid
        raw.contains("FIRSTNAME_INVALID") -> ExGroup.thisNameCannotBeUsed
        raw.contains("ABOUT_TOO_LONG") -> ExGroup.bioIsTooLong
        raw.contains("CHANNELS_TOO_MUCH") -> ExGroup.youHaveReachedTheMaximumNumber
        raw.contains("CHAT_TITLE_EMPTY") -> ExGroup.nameCannotBeEmpty
        raw.contains("USER_PRIVACY_RESTRICTED") -> ExGroup.restrictedByTheUserSPrivacy
        raw.contains("FRESH_RESET_AUTHORISATION_FORBIDDEN") -> ExGroup.thisDeviceHasBeenLoggedIn
        waitAskedFor(raw) != null -> tooOftenText(waitAskedFor(raw)!!)
        raw.isNotBlank() -> "${fallback}（${raw}）"
        else -> fallback
    }
}

internal suspend fun resolveUsernameSelection(account: DialogAccount, rawUsername: String): ChatSelection {
    check(account.isCurrent()) { ExSettings.activeAccountSwitchedPleaseTryAgain }
    val clean = rawUsername.trim().removePrefix("@").trim()
    require(clean.isNotEmpty()) { ExGroup.enterAValidUsername }
    val req = TLRPC.TL_contacts_resolveUsername().apply { username = clean }
    val res = sendExpressiveRpc(account.slot, req) as? TLRPC.TL_contacts_resolvedPeer
        ?: error(ExGroup.failedToResolveUsernamePleaseTry)
    val controller = MessagesController.getInstance(account.slot)
    controller.putUsers(res.users, false)
    controller.putChats(res.chats, false)
    val dialogId = DialogObject.getPeerDialogId(res.peer)
    check(dialogId != 0L) { ExGroup.matchingChatTargetNotFound }
    val user = if (dialogId > 0) controller.getUser(dialogId) else null
    val chat = if (dialogId < 0) controller.getChat(-dialogId) else null
    val peerObj: TLObject? = user ?: chat
    val kind = when {
        dialogId == account.userId -> PeerKind.Self
        dialogId > 0 -> PeerKind.User
        chat != null && ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
        else -> PeerKind.Group
    }
    val title = if (kind == PeerKind.Self) Ex.savedMessages
    else DialogObject.getDialogTitle(peerObj).ifBlank { "@${clean}" }
    val avatar = if (kind == PeerKind.Self) null else localAvatarFile(account.slot, peerObj)
    return ChatSelection(account, dialogId, title, kind, avatar)
}

/** The button that finishes a page, at the end of the bar above it. While that takes its time, this shows it, and nothing can be pressed twice. */
@Composable
internal fun FinishButton(busy: Boolean, button: @Composable () -> Unit) = ChatBarTools {
    if (busy) Box(Modifier.size(48.dp), Alignment.Center) {
        CircularProgressIndicator(Modifier.size(22.dp).semantics { contentDescription = ExGroup.processing }, strokeWidth = 2.5.dp)
    } else button()
}

/** One thing to fill in on a page. [note] stands under it, in red if what was typed is [wrong]. */
@Composable
internal fun FormField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    lines: Int = 1,
    prefix: String? = null,
    note: String? = null,
    wrong: Boolean = false,
    keyboard: KeyboardOptions = KeyboardOptions.Default,
    onDone: (() -> Unit)? = null
) = OutlinedTextField(
    value, onChange, modifier.fillMaxWidth(), enabled = enabled, label = { Text(label) },
    prefix = prefix?.let { { Text(it) } }, supportingText = note?.let { { Text(it) } }, isError = wrong,
    keyboardOptions = keyboard, keyboardActions = KeyboardActions(onDone = onDone?.let { run -> { run() } }),
    singleLine = lines == 1, maxLines = lines, shape = RoundedCornerShape(16.dp)
)

/** For the field that a page begins with: it can be typed in at once. That is so once, not whenever the field is scrolled back into view. */
@Composable
private fun readyToType(): Modifier {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var asked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (asked) return@LaunchedEffect
        asked = true
        focus.requestFocus()
        keyboard?.show()
    }
    return Modifier.focusRequester(focus)
}

/** The way to something new, from the chats and from the contacts. [onPickContact] is there where the contacts are not in view. */
@Composable
internal fun NewChatButton(account: DialogAccount, onPickContact: (() -> Unit)?, onNew: (ExpressiveDestination) -> Unit) {
    var open by remember { mutableStateOf(false) }
    @Composable
    fun item(label: String, icon: ImageVector, run: () -> Unit) = DropdownMenuItem(
        text = { Text(label) },
        leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp)) },
        onClick = { open = false; run() }
    )
    Box {
        FloatingActionButton(
            onClick = { open = true },
            shape = RoundedCornerShape(18.dp),
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        ) {
            Icon(ExpressiveIcons.EditSquare, contentDescription = ExGroup.newChat, modifier = Modifier.size(22.dp))
        }
        PageMenu(open, { open = false }) {
            if (onPickContact != null) item(ExGroup.selectContacts, ExpressiveIcons.Contacts, onPickContact)
            item(ExGroup.newGroup, ExpressiveIcons.Chat) { onNew(ExpressiveDestination.CreateGroup(account)) }
            item(ExGroup.newChannel, ExpressiveIcons.Channel) { onNew(ExpressiveDestination.CreateChannel(account)) }
            item(ExProfile.addContact, ExpressiveIcons.Add) { onNew(ExpressiveDestination.AddContact(account)) }
        }
    }
}

private fun checkSameAccount(account: DialogAccount) = check(account.isCurrent()) { ExGroup.accountStateChangedPleaseGoBack }

private suspend fun createChannel(account: DialogAccount, name: String, about: String, broadcast: Boolean): ChatSelection {
    checkSameAccount(account)
    val controller = MessagesController.getInstance(account.slot)
    val updates = sendExpressiveRpc(account.slot, TLRPC.TL_channels_createChannel().apply {
        title = name
        this.about = about
        this.broadcast = broadcast
        megagroup = !broadcast
    }) as TLRPC.Updates
    controller.processUpdates(updates, false)
    controller.putUsers(updates.users, false)
    controller.putChats(updates.chats, false)
    val chat = checkNotNull(updates.chats.firstOrNull()) { ExGroup.didnTReceiveNewChatInfo }
    return ChatSelection(account, -chat.id, chat.title?.takeIf { it.isNotBlank() } ?: name, if (broadcast) PeerKind.Channel else PeerKind.Group)
}

/** Always a group that can grow: the other kind has neither a description nor a public link, topics or finer rights. */
private suspend fun createGroup(account: DialogAccount, name: String, about: String, members: List<Long>): ChatSelection {
    val group = createChannel(account, name, about, broadcast = false)
    // The group is there now, whether they could be added or not. The page is left, so this is said over the next one.
    if (members.isNotEmpty()) inviteMembers(account.slot, -group.dialogId, members)?.let {
        Toast.makeText(ApplicationLoader.applicationContext, it, Toast.LENGTH_LONG).show()
    }
    return group
}

/** Says who could not be added to a new group, or null if everybody was. */
private suspend fun inviteMembers(slot: Int, chatId: Long, members: List<Long>): String? = try {
    val controller = MessagesController.getInstance(slot)
    val request = TLRPC.TL_channels_inviteToChannel().apply {
        channel = controller.getInputChannel(chatId)
        members.forEach { id -> controller.getUser(id)?.let { users.add(controller.getInputUser(it)) } }
    }
    val answer = if (request.users.isEmpty()) null else sendExpressiveRpc(slot, request)
    val updates = (answer as? TLRPC.TL_messages_invitedUsers)?.updates ?: answer as? TLRPC.Updates
    updates?.let { controller.processUpdates(it, false) }
    val missing = (answer as? TLRPC.TL_messages_invitedUsers)?.missing_invitees?.size ?: 0
    if (missing > 0) ExGroup.groupCreatedMembersCouldnTBe(missing) else null
} catch (e: Exception) {
    ExGroup.groupCreatedButSomeMembersCouldn + failureText(e, ExGroup.inviteFailed)
}

@Composable
internal fun ExpressiveCreateGroupScreen(account: DialogAccount, onCreated: (ChatSelection) -> Unit) = CreateGroupPage(
    contacts = rememberContacts(account)?.let { known -> remember(known) { sortContacts(known, ContactSort.Name) } },
    create = { name, about, members -> createGroup(account, name, about, members) },
    onCreated = onCreated
)

@Composable
internal fun ExpressiveCreateChannelScreen(account: DialogAccount, onCreated: (ChatSelection) -> Unit) =
    CreateChannelPage({ name, about -> createChannel(account, name, about, broadcast = true) }, onCreated)

/** What a group and a channel have in common. */
@Composable
private fun NameAndAbout(name: String, onName: (String) -> Unit, about: String, onAbout: (String) -> Unit, enabled: Boolean) =
    Column(Modifier.padding(horizontal = PAGE_EDGE), Arrangement.spacedBy(8.dp)) {
        FormField(ExGroup.name, name, { onName(it.take(128)) }, readyToType(), enabled, keyboard = KeyboardOptions(imeAction = ImeAction.Next))
        FormField(ExGroup.bioOptional, about, { onAbout(it.take(255)) }, enabled = enabled, lines = 3)
    }

/** Without [contacts] they are still on their way. The group can be made without them. */
@Composable
internal fun CreateGroupPage(
    contacts: List<ContactRow>?,
    create: suspend (name: String, about: String, members: List<Long>) -> ChatSelection,
    onCreated: (ChatSelection) -> Unit
) {
    var name by rememberSaveable { mutableStateOf("") }
    var about by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var chosen by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    val task = rememberPageTask()
    val people = remember(contacts, chosen) { contacts.orEmpty().associateBy { it.userId }.let { known -> chosen.mapNotNull(known::get) } }
    val found = remember(contacts, query) { findContacts(contacts.orEmpty(), query) }
    FinishButton(task.busy) {
        TextButton({ task.run(ExGroup.failedToCreateGroup) { onCreated(create(name.trim(), about.trim(), people.map { it.userId })); null } }, enabled = name.isNotBlank()) { Text(Ex.create) }
    }
    PageTaskNote(task)
    val position = rememberLazyListState()
    HideKeyboardWhileMoving(position)
    LazyColumn(Modifier.fillMaxSize(), position, contentPadding = PaddingValues(vertical = 8.dp)) {
        item("group") { NameAndAbout(name, { name = it }, about, { about = it }, enabled = !task.busy) }
        when {
            contacts == null -> item("loading") { PageLoading() }
            contacts.isEmpty() -> item("none") { PageNote(ExGroup.noContactsYetYouCanInvite) }
            else -> {
                item("members") {
                    Column(Modifier.padding(top = 12.dp, bottom = 6.dp), Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.padding(horizontal = PAGE_EDGE), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                            Text(ExProfile.members, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                            if (people.isNotEmpty()) Text(ExGroup.selected(people.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (people.isNotEmpty()) ChosenNames(people.map { it.name }, enabled = !task.busy) { chosen = chosen - people[it].userId }
                        SearchField(query, { query = it }, Modifier.padding(horizontal = PAGE_EDGE))
                    }
                }
                if (found.isEmpty()) item("nobody") { PageNote(ExGroup.noMatchingContacts) }
                items(found, key = { it.userId }) { contact ->
                    val picked = contact.userId in chosen
                    Box(Modifier.padding(horizontal = 6.dp)) {
                        PeerRow(
                            contact.name, contact.userId, PeerKind.User, contact.about, { chosen = if (picked) chosen - contact.userId else chosen + contact.userId },
                            chosen = picked, enabled = !task.busy, online = contact.online, avatarFile = contact.avatarFile
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun CreateChannelPage(create: suspend (name: String, about: String) -> ChatSelection, onCreated: (ChatSelection) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var about by rememberSaveable { mutableStateOf("") }
    val task = rememberPageTask()
    FinishButton(task.busy) {
        TextButton({ task.run(ExGroup.failedToCreateChannel) { onCreated(create(name.trim(), about.trim())); null } }, enabled = name.isNotBlank()) { Text(Ex.create) }
    }
    PageTaskNote(task)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
        NameAndAbout(name, { name = it }, about, { about = it }, enabled = !task.busy)
    }
}

/**
 * A number the way the server wants it: all of its digits, with the code of the country and without anything before that. A whole
 * number can have been pasted behind the code that was there already, and one without any code is of the same country as [code].
 */
internal fun fullPhoneNumber(typed: String, code: String): String {
    val digits = typed.substringAfterLast('+').filter(Char::isDigit)
    return when {
        '+' in typed -> digits
        digits.startsWith("00") -> digits.drop(2)
        else -> code + digits
    }
}

/** The code of the country of the own number: most of those one adds are there as well. */
private fun ownCountryCode(account: DialogAccount): String {
    val phones = PhoneFormat.getInstance()
    val own = UserConfig.getInstance(account.slot).currentUser?.phone.orEmpty()
    return phones.findCallingCodeInfo(own)?.callingCode ?: phones.defaultCallingCode() ?: "86"
}

private suspend fun addByNumber(account: DialogAccount, number: String, first: String, last: String): ChatSelection {
    checkSameAccount(account)
    val answer = sendExpressiveRpc(account.slot, TLRPC.TL_contacts_importContacts().apply {
        contacts.add(TLRPC.TL_inputPhoneContact().apply { client_id = System.currentTimeMillis(); phone = "+${number}"; first_name = first; last_name = last })
    }) as TLRPC.TL_contacts_importedContacts
    val user = checkNotNull(answer.users.firstOrNull()) { ExGroup.thisNumberIsnTRegisteredOn }
    MessagesController.getInstance(account.slot).putUsers(answer.users, false)
    ContactsController.getInstance(account.slot).loadContacts(false, 0)
    val name = ContactsController.formatName(user.first_name, user.last_name).trim().ifBlank { first }
    return ChatSelection(account, user.id, name, if (user.id == account.userId) PeerKind.Self else PeerKind.User, localAvatarFile(account.slot, user))
}

/** Somebody becomes a contact. A group or a channel, which can have a username as well, is only opened. */
private suspend fun addByUsername(account: DialogAccount, username: String): ChatSelection {
    val found = resolveUsernameSelection(account, username)
    if (found.kind == PeerKind.User) MessagesController.getInstance(account.slot).getUser(found.dialogId)?.let {
        ContactsController.getInstance(account.slot).addContact(it, false)
    }
    return found
}

private enum class AddContactBy(val label: String) {
    Number(ExGroup.phoneNumber),
    Username(ExProfile.username)
}

@Composable
internal fun ExpressiveAddContactScreen(account: DialogAccount, onOpenSelection: (ChatSelection) -> Unit) = AddContactPage(
    code = remember(account) { ownCountryCode(account) },
    byNumber = { number, first, last -> addByNumber(account, number, first, last) },
    byUsername = { addByUsername(account, it) },
    onOpen = onOpenSelection
)

@Composable
internal fun AddContactPage(
    code: String,
    byNumber: suspend (number: String, first: String, last: String) -> ChatSelection,
    byUsername: suspend (String) -> ChatSelection,
    onOpen: (ChatSelection) -> Unit
) {
    var way by rememberSaveable { mutableStateOf(AddContactBy.Number) }
    var phone by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf("+${code} ".let { TextFieldValue(it, TextRange(it.length)) }) }
    var first by rememberSaveable { mutableStateOf("") }
    var last by rememberSaveable { mutableStateOf("") }
    var username by rememberSaveable { mutableStateOf("") }
    val task = rememberPageTask()
    val number = fullPhoneNumber(phone.text, code)
    val ready = if (way == AddContactBy.Number) number.length >= 6 && first.isNotBlank() else username.isNotEmpty()
    fun add() {
        if (ready) task.run(ExGroup.failedToAddContact) { onOpen(if (way == AddContactBy.Number) byNumber(number, first.trim(), last.trim()) else byUsername(username)); null }
    }
    FinishButton(task.busy) { TextButton(::add, enabled = ready) { Text(Ex.add) } }
    PageTaskNote(task)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = PAGE_EDGE, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AddContactBy.entries.forEach {
                FilterChip(way == it, { way = it }, label = { Text(it.label) }, enabled = !task.busy, shape = RoundedCornerShape(16.dp))
            }
        }
        if (way == AddContactBy.Number) {
            OutlinedTextField(
                phone, { next -> phone = next.copy(text = next.text.filter { it.isDigit() || it in "+-() " }.take(24)) }, readyToType().fillMaxWidth(),
                enabled = !task.busy, label = { Text(ExGroup.phoneNumber) }, singleLine = true, shape = RoundedCornerShape(16.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Next)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FormField(ExProfile.firstName, first, { first = it.take(64) }, Modifier.weight(1f), !task.busy, keyboard = KeyboardOptions(imeAction = ImeAction.Next))
                FormField(ExProfile.lastNameOptional, last, { last = it.take(64) }, Modifier.weight(1f), !task.busy, keyboard = KeyboardOptions(imeAction = ImeAction.Done), onDone = ::add)
            }
        } else FormField(
            ExProfile.username, username, { username = it.trim().removePrefix("@").take(32) }, readyToType(), !task.busy, prefix = "@",
            keyboard = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done), onDone = ::add
        )
    }
}
