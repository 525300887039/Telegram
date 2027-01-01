package org.telegram.ui.expressive

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC

internal enum class MemberAction { Promote, Mute, Release, Demote, Remove }

/** What somebody with [perms] can do with [member]. */
internal fun memberActions(perms: ManagePermissions, member: ManagedMember): Set<MemberAction> = buildSet {
    if (perms.canAddAdmins && !member.kicked && member.role != ManageRole.Owner) add(MemberAction.Promote)
    if (perms.canAddAdmins && member.role == ManageRole.Admin) add(MemberAction.Demote)
    if (perms.canBlockUsers && member.role == ManageRole.Member) {
        if (member.restricted) add(MemberAction.Release)
        if (!member.kicked) { add(MemberAction.Mute); add(MemberAction.Remove) }
    }
}

/** Whether [member] belongs into the list that has this filter. */
internal fun MemberFilter.fits(member: ManagedMember): Boolean = when (this) {
    MemberFilter.All -> !member.kicked
    MemberFilter.Admins -> member.role != ManageRole.Member
    MemberFilter.Restricted -> member.restricted && !member.kicked
    MemberFilter.Kicked -> member.kicked
}

/** What somebody is there, unless they are like most. */
private fun memberTitle(member: ManagedMember, broadcast: Boolean): String = when (member.role) {
    ManageRole.Owner -> member.adminRank.ifBlank { if (broadcast) ExGroup.owner else ExGroup.owner2 }
    ManageRole.Admin -> member.adminRank.ifBlank { ExGroup.administrators }
    ManageRole.Member -> if (member.restricted && !member.kicked) ExGroup.restricted else ""
}

/** For how many seconds somebody can be muted. 0 is for good. */
private val MUTES = listOf(ExGroup.muteFor1Hour to 3_600, ExGroup.muteFor24Hours to 86_400, ExGroup.muteForever to 0)

/** What is asked before something is done to a member. */
private class MemberQuestion(val title: String, val action: String, val dangerous: Boolean, val onAction: () -> Unit)

/** Who is there. A tap leads to them; what can be done with them stands behind the button at the end of their line. */
@Composable
internal fun ColumnScope.MembersSection(
    slot: Int, perms: ManagePermissions, provider: GroupManagementProvider, visit: ManageVisit, task: PageTask, onOpenMember: (Long) -> Unit
) {
    var managed by remember { mutableStateOf<ManagedMember?>(null) }
    var question by remember { mutableStateOf<MemberQuestion?>(null) }
    var promoted by remember { mutableStateOf<ManagedMember?>(null) }
    var adding by remember { mutableStateOf(false) }
    val members = visit.members
    val query = visit.query.trim()
    RowListEffect(members, visit.memberPosition, visit.filter to query) { known ->
        // Not once for every letter.
        if (known.isEmpty() && query.isNotEmpty()) delay(300)
        provider.loadMembers(visit.filter, query, known.size)
    }
    // Only the line of the member changes. The others stay where they are.
    fun show(changed: ManagedMember) {
        members.rows = members.rows?.mapNotNull { if (it.userId != changed.userId) it else changed.takeIf(visit.filter::fits) }
    }
    fun change(member: ManagedMember, done: String? = null, work: suspend () -> Unit) = task.run(ExGroup.failed) {
        work()
        show(member)
        done
    }

    if (perms.canAddUsers) ChatBarTools { BarButton(ExpressiveIcons.Add, Ex.addMembers) { adding = true } }
    SearchField(visit.query, { visit.query = it }, Modifier.padding(horizontal = PAGE_EDGE, vertical = 4.dp), ExGroup.searchMembers)
    HideKeyboardWhileMoving(visit.memberPosition)
    val filters = rememberPulledRow(visit.memberPosition, held = visit.filter != MemberFilter.All)
    Box(Modifier.weight(1f)) {
        PulledRow(filters, row = { if (perms.role != ManageRole.Member) MemberFilters(visit.filter) { visit.filter = it } }) {
            LazyColumn(Modifier.fillMaxSize().nestedScroll(filters), visit.memberPosition, PaddingValues(horizontal = 6.dp, vertical = 4.dp)) {
                items(members.rows.orEmpty(), { it.userId }) { member ->
                    val title = memberTitle(member, perms.isBroadcast)
                    PeerRow(
                        member.name, member.userId, PeerKind.User, member.subtitle, { onOpenMember(member.userId) },
                        online = member.online, avatarFile = member.avatarFile,
                        end = {
                            if (title.isNotEmpty()) Text(
                                title, Modifier.widthIn(max = 96.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            if (memberActions(perms, member).isNotEmpty()) BarButton(ExpressiveIcons.MoreVert, ExGroup.manage, enabled = !task.busy) { managed = member }
                        }
                    )
                }
                rowListEnd(members, ExGroup.noMembersFound)
            }
        }
    }

    managed?.let { member ->
        val name = "「${member.name}」"
        MemberMenu(
            member, perms, onDismiss = { managed = null },
            onPromote = { promoted = member },
            onMute = { (label, seconds) ->
                question = MemberQuestion(ExGroup.str(name, label), ExGroup.mute, dangerous = false) {
                    change(member.copy(restricted = true), ExGroup.updated(name, label)) {
                        // The time of the server: with a wrong clock on the device a short mute would end at once or never.
                        val until = if (seconds == 0) 0 else ConnectionsManager.getInstance(slot).currentTime + seconds
                        provider.editMemberRestriction(member.userId, until, false)
                    }
                }
            },
            onRelease = { change(member.copy(restricted = false, kicked = false)) { provider.editMemberRestriction(member.userId, -1, false) } },
            onDemote = {
                question = MemberQuestion(ExGroup.dismissAsAdministrator(name), ExGroup.revoke2, dangerous = true) {
                    change(member.copy(role = ManageRole.Member, adminRights = null, adminRank = "")) { provider.setAdmin(member.userId, null, "") }
                }
            },
            onRemove = {
                question = MemberQuestion(ExGroup.removeFrom(name, if (perms.isBroadcast) ExSettings.channel else ExSettings.group), ExGroup.remove, dangerous = true) {
                    change(member.copy(restricted = true, kicked = true)) { provider.editMemberRestriction(member.userId, 0, true) }
                }
            }
        )
    }
    question?.let { asked ->
        AskDialog(asked.title, asked.action, onAction = { question = null; asked.onAction() }, onDismiss = { question = null }, dangerous = asked.dangerous)
    }
    promoted?.let { member ->
        AdminDialog(member, perms.isBroadcast, onSave = { rights, rank ->
            provider.setAdmin(member.userId, rights, rank)
            show(member.copy(role = ManageRole.Admin, restricted = false, adminRights = rights, adminRank = rank))
            promoted = null
        }) { promoted = null }
    }
    if (adding) AddMembersWindow(provider, onDone = { adding = false; task.say(it); members.again() }) { adding = false }
}

@Composable
private fun MemberFilters(chosen: MemberFilter, onChoose: (MemberFilter) -> Unit) = Row(
    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = PAGE_EDGE), Arrangement.spacedBy(8.dp)
) {
    MemberFilter.entries.forEach { filter ->
        FilterChip(chosen == filter, { onChoose(filter) }, { Text(filter.label) }, shape = RoundedCornerShape(14.dp))
    }
}

@Composable
private fun MemberMenu(
    member: ManagedMember, perms: ManagePermissions, onDismiss: () -> Unit,
    onPromote: () -> Unit, onMute: (Pair<String, Int>) -> Unit, onRelease: () -> Unit, onDemote: () -> Unit, onRemove: () -> Unit
) {
    val can = memberActions(perms, member)
    val red = MaterialTheme.colorScheme.error
    ActionMenu(member.name, onDismiss) {
        if (MemberAction.Promote in can) {
            ActionItem(ExpressiveIcons.Shield, if (member.role == ManageRole.Admin) ExGroup.editAdminRights else ExGroup.promoteToAdmin) { onDismiss(); onPromote() }
        }
        if (MemberAction.Mute in can) MUTES.forEach { mute -> ActionItem(ExpressiveIcons.Mute, mute.first) { onDismiss(); onMute(mute) } }
        if (MemberAction.Release in can) ActionItem(ExpressiveIcons.Check, if (member.kicked) ExGroup.unban else ExGroup.unrestrict) { onDismiss(); onRelease() }
        if (MemberAction.Demote in can) ActionItem(ExpressiveIcons.Close, ExGroup.dismissAdmin, red) { onDismiss(); onDemote() }
        if (MemberAction.Remove in can) ActionItem(ExpressiveIcons.Block, if (perms.isBroadcast) ExGroup.removeFromChannel else ExGroup.removeFromGroup, red) { onDismiss(); onRemove() }
    }
}

/** What an admin may do. The rights that are not listed here stay as they are. */
@Composable
private fun AdminDialog(
    member: ManagedMember, broadcast: Boolean, onSave: suspend (TLRPC.TL_chatAdminRights, String) -> Unit, onDismiss: () -> Unit
) {
    val task = rememberPageTask()
    val old = member.adminRights
    val initial = remember(member) {
        linkedMapOf(
            ExGroup.editGroupInfo to (old?.change_info ?: true),
            ExGroup.deleteMessages to (old?.delete_messages ?: true),
            ExGroup.banUsers to (old?.ban_users ?: true),
            ExGroup.inviteMembers to (old?.invite_users ?: true),
            ExGroup.pin to (old?.pin_messages ?: true),
            ExGroup.manageVoiceChats to (old?.manage_call ?: true),
            ExGroup.addAdministrator to (old?.add_admins ?: false),
            ExGroup.manageTopics to (old?.manage_topics ?: false),
            ExGroup.postMessagesChannel to (old?.post_messages ?: true),
            ExGroup.editMessagesChannel to (old?.edit_messages ?: true)
        )
    }
    val rights = remember(member) { mutableStateMapOf<String, Boolean>().apply { putAll(initial) } }
    var rank by remember(member) { mutableStateOf(member.adminRank) }
    val changed = rank != member.adminRank || initial.any { (right, given) -> rights[right] != given }
    val already = member.role == ManageRole.Admin
    AskDialog(
        title = if (already) ExGroup.adminRightsFor(member.name) else ExGroup.promoteToAdministrator(member.name),
        action = if (already) Ex.save else ExGroup.promoteToAdmin,
        onAction = {
            task.run(ExGroup.couldnTSaveSetting) {
                onSave(applyListedAdminRights(TLRPC.TL_chatAdminRights.clone(old) ?: TLRPC.TL_chatAdminRights(), broadcast) { rights[it] == true }, rank.trim())
                null
            }
        },
        onDismiss = askingToLeave(changed) { if (!task.busy) onDismiss() },
        enabled = !task.busy && (changed || !already)
    ) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            OutlinedTextField(rank, { rank = it.take(16) }, Modifier.fillMaxWidth(), label = { Text(ExGroup.customTitleOptional) }, singleLine = true, shape = RoundedCornerShape(16.dp))
            initial.keys.filter { broadcast || !it.endsWith(ExGroup.channel) }.forEach { right ->
                Row(
                    Modifier.fillMaxWidth().toggleable(rights[right] == true, role = Role.Checkbox) { rights[right] = it }.heightIn(min = 48.dp),
                    Arrangement.spacedBy(12.dp), Alignment.CenterVertically
                ) {
                    Checkbox(rights[right] == true, onCheckedChange = null)
                    Text(right)
                }
            }
            task.note?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/** Contacts to add. */
@Composable
private fun AddMembersWindow(provider: GroupManagementProvider, onDone: (String) -> Unit, onClose: () -> Unit) {
    val task = rememberPageTask()
    val contacts = provider.contacts()
    var query by rememberSaveable { mutableStateOf("") }
    var chosen by rememberSaveable { mutableStateOf(emptyList<Long>()) }
    val people = remember(contacts, chosen) { contacts.orEmpty().associateBy { it.userId }.let { known -> chosen.mapNotNull(known::get) } }
    val sorted = remember(contacts) { sortContacts(contacts.orEmpty(), ContactSort.Name) }
    val found = remember(sorted, query) { findContacts(sorted, query) }
    PickWindow(
        Ex.addMembers, askingToLeave(people.isNotEmpty(), onClose), busy = task.busy,
        bottom = {
            Column(Modifier.padding(vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
                if (people.isNotEmpty()) ChosenNames(people.map { it.name }, enabled = !task.busy) { chosen = chosen - people[it].userId }
                task.note?.let { Text(it, Modifier.padding(horizontal = PAGE_EDGE), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Button(
                    onClick = { task.run(ExGroup.couldnTAdd) { onDone(provider.addMembers(people.map { it.userId })); null } },
                    Modifier.fillMaxWidth().padding(horizontal = PAGE_EDGE).heightIn(min = 48.dp), enabled = !task.busy && people.isNotEmpty(), shape = RoundedCornerShape(16.dp)
                ) { Text(if (task.busy) ExGroup.adding else if (people.isEmpty()) Ex.add else ExGroup.add(people.size)) }
            }
        }
    ) {
        SearchField(query, { query = it }, Modifier.padding(horizontal = PAGE_EDGE), ExGroup.searchContacts)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), rememberFoundPosition(query), PaddingValues(horizontal = 6.dp, vertical = 6.dp)) {
            items(found, { it.userId }) { contact ->
                val picked = contact.userId in chosen
                PeerRow(
                    contact.name, contact.userId, PeerKind.User, contact.about, { chosen = if (picked) chosen - contact.userId else chosen + contact.userId },
                    chosen = picked, enabled = !task.busy, online = contact.online, avatarFile = contact.avatarFile
                )
            }
            when {
                contacts == null -> item("loading") { PageLoading() }
                found.isEmpty() -> item("none") { PageNote(if (contacts.isEmpty()) ExProfile.noContactsYet else ExGroup.noMatchingContacts) }
            }
        }
    }
}

/** Who asks to join. */
@Composable
internal fun ColumnScope.RequestsSection(provider: GroupManagementProvider, visit: ManageVisit, task: PageTask, onOpenMember: (Long) -> Unit) {
    val requests = visit.requests
    RowListEffect(requests, visit.requestPosition, Unit) { known -> provider.loadJoinRequests(known.lastOrNull()) }
    fun answer(request: JoinRequestRow, approve: Boolean) = task.run(if (approve) ExGroup.couldnTApprove else ExGroup.couldnTDecline) {
        provider.handleJoinRequest(request.userId, approve)
        requests.rows = requests.rows?.filter { it.userId != request.userId }
        null
    }
    LazyColumn(Modifier.weight(1f).fillMaxWidth(), visit.requestPosition, PaddingValues(horizontal = 6.dp, vertical = 4.dp)) {
        items(requests.rows.orEmpty(), { it.userId }) { request ->
            PeerRow(
                request.name, request.userId, PeerKind.User, listOf(request.about, formatDialogTime(request.date)).filter { it.isNotBlank() }.joinToString(" · "),
                { onOpenMember(request.userId) }, avatarFile = request.avatarFile,
                end = {
                    TextButton({ answer(request, approve = false) }, enabled = !task.busy) { Text(ExGroup.decline2) }
                    Button({ answer(request, approve = true) }, enabled = !task.busy, shape = RoundedCornerShape(16.dp)) { Text(ExGroup.approve) }
                }
            )
        }
        rowListEnd(requests, ExGroup.noJoinRequests)
    }
}
