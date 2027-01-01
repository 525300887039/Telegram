package org.telegram.ui.expressive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.telegram.messenger.MessagesController
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC

private const val DAY = 86_400

/** The links of this account that lead into the group, and below them those that do so no more. */
private suspend fun loadInvites(selection: ChatSelection): List<TLRPC.TL_chatInviteExported> = coroutineScope {
    val slot = selection.account.slot
    val controller = MessagesController.getInstance(slot)
    val me = UserConfig.getInstance(slot).currentUser ?: error(ExGroup.accountIsnTReady)
    suspend fun ask(revoked: Boolean) = sendExpressiveRpc(slot, TLRPC.TL_messages_getExportedChatInvites().apply {
        peer = controller.getInputPeer(selection.dialogId)
        admin_id = controller.getInputUser(me)
        this.revoked = revoked
        limit = 50
    }) as? TLRPC.TL_messages_exportedChatInvites
    val revoked = async { runCatching { ask(revoked = true) }.getOrNull() }
    val active = ask(revoked = false) ?: error(ExGroup.invalidInviteLinkResponse)
    listOfNotNull(active, revoked.await()).flatMap { answer ->
        controller.putUsers(answer.users, false)
        answer.invites.filterIsInstance<TLRPC.TL_chatInviteExported>()
    }.distinctBy { it.link }
}

/** For whom and for how long a link is good. */
internal class InviteTerms(
    val title: String,
    /** 0 is for good, and null leaves it as it is. */
    val days: Int?,
    /** 0 is any number. */
    val limit: Int,
    val approval: Boolean
) {
    fun expiry(slot: Int): Int = if (days == null || days == 0) 0 else ConnectionsManager.getInstance(slot).currentTime + days * DAY
}

private suspend fun createInvite(selection: ChatSelection, terms: InviteTerms) {
    val slot = selection.account.slot
    sendExpressiveRpc(slot, TLRPC.TL_messages_exportChatInvite().apply {
        peer = MessagesController.getInstance(slot).getInputPeer(selection.dialogId)
        request_needed = terms.approval
        expire_date = terms.expiry(slot)
        if (expire_date > 0) flags = flags or 1
        if (terms.limit > 0 && !terms.approval) { usage_limit = terms.limit; flags = flags or 2 }
        if (terms.title.isNotEmpty()) { title = terms.title; flags = flags or 16 }
    })
}

private suspend fun editInvite(selection: ChatSelection, link: String, terms: InviteTerms) {
    val slot = selection.account.slot
    sendExpressiveRpc(slot, TLRPC.TL_messages_editExportedChatInvite().apply {
        peer = MessagesController.getInstance(slot).getInputPeer(selection.dialogId)
        this.link = link
        title = terms.title
        request_needed = terms.approval
        flags = flags or 16 or 8
        if (terms.days != null) { expire_date = terms.expiry(slot); flags = flags or 1 }
        if (!terms.approval) { usage_limit = terms.limit; flags = flags or 2 }
    })
}

private suspend fun revokeInvite(selection: ChatSelection, link: String) {
    val slot = selection.account.slot
    sendExpressiveRpc(slot, TLRPC.TL_messages_editExportedChatInvite().apply {
        peer = MessagesController.getInstance(slot).getInputPeer(selection.dialogId)
        this.link = link
        revoked = true
    })
}

private suspend fun deleteInvite(selection: ChatSelection, link: String) {
    val slot = selection.account.slot
    sendExpressiveRpc(slot, TLRPC.TL_messages_deleteExportedChatInvite().apply {
        peer = MessagesController.getInstance(slot).getInputPeer(selection.dialogId)
        this.link = link
    })
}

@Composable
internal fun ColumnScope.InvitesSection(selection: ChatSelection, task: PageTask) {
    val links = rememberPageData(selection) { loadInvites(selection) }
    var creating by remember { mutableStateOf(false) }
    ChatBarTools { BarButton(ExpressiveIcons.Add, ExGroup.newLink) { creating = true } }
    Box(Modifier.weight(1f)) {
        PageContent(links) { known ->
            InviteRows(known, task, onEdit = { link, terms -> editInvite(selection, link, terms); links.again() }, onRevoke = { link ->
                task.run(ExGroup.couldnTRevoke) { revokeInvite(selection, link); links.again(); null }
            }, onDelete = { link ->
                task.run(ExChat.couldnTDelete) { deleteInvite(selection, link); links.again(); null }
            })
        }
    }
    if (creating) InviteDialog(null, onSave = { createInvite(selection, it); creating = false; links.again() }) { creating = false }
}

/** A tap copies a link that still leads into the group. */
@Composable
internal fun InviteRows(
    links: List<TLRPC.TL_chatInviteExported>, task: PageTask, onEdit: suspend (String, InviteTerms) -> Unit, onRevoke: (String) -> Unit, onDelete: (String) -> Unit
) {
    val context = LocalContext.current
    var managed by remember { mutableStateOf<TLRPC.TL_chatInviteExported?>(null) }
    var edited by remember { mutableStateOf<TLRPC.TL_chatInviteExported?>(null) }
    var revoked by remember { mutableStateOf<TLRPC.TL_chatInviteExported?>(null) }
    if (links.isEmpty()) PageNote(ExGroup.noInviteLinks)
    LazyColumn(Modifier.fillMaxSize()) {
        items(links, { it.link }) { invite ->
            val facts = inviteFacts(invite)
            Row(
                Modifier.fillMaxWidth().clickable(onClickLabel = if (invite.revoked) ExGroup.manage else ExGroup.copyLink) { if (invite.revoked) managed = invite else task.copy(context, invite.link) }
                    .heightIn(min = 56.dp).padding(start = PAGE_EDGE, top = 6.dp, end = 4.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(invite.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (facts.isNotEmpty()) Text(facts, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!invite.revoked) BarButton(ExpressiveIcons.Copy, ExGroup.copyLink) { task.copy(context, invite.link) }
                BarButton(ExpressiveIcons.MoreVert, ExGroup.manageLink(invite.name), enabled = !task.busy) { managed = invite }
            }
        }
    }
    managed?.let { invite ->
        val red = MaterialTheme.colorScheme.error
        ActionMenu(invite.name, { managed = null }) {
            if (!invite.revoked && !invite.permanent) ActionItem(ExpressiveIcons.Edit, Ex.edit) { managed = null; edited = invite }
            if (invite.revoked) ActionItem(ExpressiveIcons.Delete, Ex.delete, red) { managed = null; onDelete(invite.link) }
            else ActionItem(ExpressiveIcons.Block, ExGroup.revoke, red) { managed = null; revoked = invite }
        }
    }
    edited?.let { invite ->
        InviteDialog(invite, onSave = { onEdit(invite.link, it); edited = null }) { edited = null }
    }
    revoked?.let { invite ->
        AskDialog(ExGroup.revokeThisLink, ExGroup.revoke, onAction = { revoked = null; onRevoke(invite.link) }, onDismiss = { revoked = null }, dangerous = true) {
            Text(ExGroup.othersCanNoLongerJoinUsing(if (invite.permanent) ExGroup.aNewPrimaryLinkWillBe else ""))
        }
    }
}

private val TLRPC.TL_chatInviteExported.name: String get() = title?.takeIf { it.isNotBlank() } ?: link.substringAfter("://")

private fun inviteFacts(invite: TLRPC.TL_chatInviteExported): String = listOfNotNull(
    ExGroup.primaryLink.takeIf { invite.permanent },
    ExGroup.revoked.takeIf { invite.revoked },
    ExGroup.approvalRequired.takeIf { invite.request_needed },
    if (invite.usage_limit > 0) ExGroup.used2(invite.usage, invite.usage_limit) else if (invite.usage > 0) ExGroup.used(invite.usage) else null,
    if (invite.expire_date > 0) ExGroup.expires(formatDialogTime(invite.expire_date)) else null
).joinToString(" · ")

/** What is to be true of a link: of [known], or of a new one. */
@Composable
private fun InviteDialog(known: TLRPC.TL_chatInviteExported?, onSave: suspend (InviteTerms) -> Unit, onDismiss: () -> Unit) {
    val task = rememberPageTask()
    val name = known?.title.orEmpty()
    val most = known?.usage_limit?.takeIf { it > 0 }?.toString().orEmpty()
    val asks = known?.request_needed == true
    // Of a link that is there already it stays the same, unless something else is chosen.
    val validity = listOfNotNull((null to ExGroup.keepUnchanged).takeIf { known != null }, 0 to ExSettings.forever, 1 to ExGroup.n1Day, 7 to ExGroup.n7Days, 30 to ExGroup.n30Days)
    var title by remember { mutableStateOf(name) }
    var days by remember { mutableStateOf(validity.first().first) }
    var limit by remember { mutableStateOf(most) }
    var approval by remember { mutableStateOf(asks) }
    val changed = title != name || days != validity.first().first || limit != most || approval != asks
    AskDialog(
        title = if (known == null) ExGroup.createInviteLink else ExGroup.editInviteLink,
        action = if (known == null) ExGroup.createNew else Ex.save,
        onAction = {
            task.run(if (known == null) ExGroup.couldnTCreate else ExGroup.couldnTSave) { onSave(InviteTerms(title.trim(), days, limit.toIntOrNull() ?: 0, approval)); null }
        },
        onDismiss = askingToLeave(changed) { if (!task.busy) onDismiss() },
        enabled = !task.busy && (changed || known == null)
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(title, { title = it.take(32) }, Modifier.fillMaxWidth(), label = { Text(ExGroup.nameOptional) }, singleLine = true, shape = RoundedCornerShape(16.dp))
            SettingsChoices(ExGroup.expiration) {
                validity.forEach { (choice, label) -> FilterChip(days == choice, { days = choice }, { Text(label) }, shape = RoundedCornerShape(14.dp)) }
            }
            OutlinedTextField(
                limit, { limit = it.filter(Char::isDigit).take(5) }, Modifier.fillMaxWidth(), label = { Text(ExGroup.memberLimitLeaveEmptyForUnlimited) }, singleLine = true,
                enabled = !approval, shape = RoundedCornerShape(16.dp), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
            )
            SettingsSwitchRow(ExGroup.adminApprovalRequired, checked = approval, onCheckedChange = { approval = it })
            task.note?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
