package org.telegram.ui.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC

internal fun allocateNextDialogFilterId(existingIds: Collection<Int>): Int {
    val used = existingIds.toHashSet()
    for (candidate in 2..254) {
        if (candidate !in used) return candidate
    }
    return ((existingIds.maxOrNull() ?: 1) + 1).coerceAtLeast(2)
}

internal fun validateDialogFolderTitle(rawTitle: String): String? {
    val clean = rawTitle.trim()
    return when {
        clean.isEmpty() -> ExSettings.folderNameCannotBeEmpty
        clean.length > 12 -> ExSettings.folderNameCanBeAtMost
        else -> null
    }
}

private const val TL_FILTER_FLAG_EMOTICON = 1 shl 25
private const val TL_FILTER_FLAG_COLOR = 1 shl 27

/**
 * P0-3: maps MessagesController.DIALOG_FILTER_FLAG_* (internal masks, EXCLUDE_* = 0x20/0x40/0x80) onto the
 * TL boolean members. TL_dialogFilter.serializeToStream() recomputes FLAG_0..4 / FLAG_11..13 from those
 * booleans, so the internal integer must never be copied into tlFilter.flags.
 * Remote-only attributes (emoticon, title entities, title_noanimate, colour, chatlist structure) are kept.
 */
internal fun buildTlDialogFilterFromInternalFlags(
    id: Int,
    title: String,
    internalFlags: Int,
    pinned: List<TLRPC.InputPeer>,
    include: List<TLRPC.InputPeer>,
    exclude: List<TLRPC.InputPeer>,
    existingColor: Int = -1,
    remote: TLRPC.DialogFilter? = null,
    existingTitleEntities: List<TLRPC.MessageEntity>? = null,
    existingTitle: String? = null
): TLRPC.DialogFilter {
    val isChatlist = remote is TLRPC.TL_dialogFilterChatlist ||
        (internalFlags and MessagesController.DIALOG_FILTER_FLAG_CHATLIST) != 0
    val filter: TLRPC.DialogFilter = if (isChatlist) TLRPC.TL_dialogFilterChatlist().apply {
        has_my_invites = (remote as? TLRPC.TL_dialogFilterChatlist)?.has_my_invites
            ?: ((internalFlags and MessagesController.DIALOG_FILTER_FLAG_CHATLIST_ADMIN) != 0)
    } else TLRPC.TL_dialogFilter().apply {
        contacts = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_CONTACTS) != 0
        non_contacts = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_NON_CONTACTS) != 0
        groups = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_GROUPS) != 0
        broadcasts = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_CHANNELS) != 0
        bots = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_BOTS) != 0
        exclude_muted = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_MUTED) != 0
        exclude_read = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_READ) != 0
        exclude_archived = (internalFlags and MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED) != 0
        exclude_peers.addAll(exclude)
    }
    filter.id = id
    filter.flags = 0
    filter.title = TLRPC.TL_textWithEntities().apply {
        text = title
        val keepEntities = when {
            remote?.title != null && remote.title.text == title -> remote.title.entities
            existingTitle != null && existingTitle == title -> existingTitleEntities
            else -> null
        }
        keepEntities?.let { entities.addAll(it) }
    }
    filter.title_noanimate = remote?.title_noanimate ?: false
    val emoticon = remote?.emoticon
    if (!emoticon.isNullOrEmpty()) {
        filter.emoticon = emoticon
        filter.flags = filter.flags or TL_FILTER_FLAG_EMOTICON
    }
    val color = if (remote != null && (remote.flags and TL_FILTER_FLAG_COLOR) != 0) remote.color else existingColor
    if (color >= 0) {
        filter.color = color
        filter.flags = filter.flags or TL_FILTER_FLAG_COLOR
    }
    filter.pinned_peers.addAll(pinned)
    filter.include_peers.addAll(include)
    return filter
}

/**
 * TL_messages_updateDialogFilter.filter is typed as TL_dialogFilter in this TL schema snapshot; a shared
 * chatlist folder (TL_dialogFilterChatlist) is sent through this envelope so it is not downgraded.
 */
internal class DialogFilterEnvelope(val inner: TLRPC.DialogFilter) : TLRPC.TL_dialogFilter() {
    init { id = inner.id }
    override fun serializeToStream(stream: org.telegram.tgnet.OutputSerializedData) = inner.serializeToStream(stream)
}

internal fun asUpdatableDialogFilter(filter: TLRPC.DialogFilter): TLRPC.TL_dialogFilter =
    filter as? TLRPC.TL_dialogFilter ?: DialogFilterEnvelope(filter)

/** P0-3: the server order must contain the default "All chats" folder (id 0) at its current position. */
internal fun buildFolderOrderWithDefault(fullOrder: List<Int>, reorderedCustom: List<Int>): List<Int> {
    val iterator = reorderedCustom.iterator()
    val out = fullOrder.map { id -> if (id == 0) 0 else if (iterator.hasNext()) iterator.next() else id }.toMutableList()
    iterator.forEachRemaining { out.add(it) }
    if (0 !in out) out.add(0, 0)
    return out.distinct()
}

private data class FolderFlagOption(val flag: Int, val label: String)

private val FOLDER_INCLUDE_OPTIONS = listOf(
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_CONTACTS, Ex.tabContacts),
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_NON_CONTACTS, ExSettings.nonContacts),
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_GROUPS, ExSettings.group),
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_CHANNELS, ExSettings.channel),
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_BOTS, ExChat.bot)
)

private val FOLDER_EXCLUDE_OPTIONS = listOf(
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_MUTED, ExSettings.muted),
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_READ, ExSettings.read),
    FolderFlagOption(MessagesController.DIALOG_FILTER_FLAG_EXCLUDE_ARCHIVED, ExSettings.archived)
)

private data class FolderEditDraft(
    val existing: MessagesController.DialogFilter?,
    val id: Int,
    val title: String,
    val flags: Int,
    val includes: Set<Long>,
    val excludes: Set<Long>
)

/** What a folder takes in and what it leaves out, in short. */
private fun describeFolder(filter: MessagesController.DialogFilter): String = (
    FOLDER_INCLUDE_OPTIONS.filter { (filter.flags and it.flag) != 0 }.map { it.label } +
        FOLDER_EXCLUDE_OPTIONS.filter { (filter.flags and it.flag) != 0 }.map { ExSettings.exclude2(it.label) } +
        listOfNotNull(
            ExSettings.chats(filter.alwaysShow.size).takeIf { filter.alwaysShow.isNotEmpty() },
            ExSettings.excludeChats(filter.neverShow.size).takeIf { filter.neverShow.isNotEmpty() }
        )
).joinToString(" · ")

internal fun buildInputPeersFromIds(
    controller: MessagesController,
    ids: Collection<Long>
): ArrayList<TLRPC.InputPeer> {
    val out = ArrayList<TLRPC.InputPeer>(ids.size)
    ids.forEach { did ->
        val peer = controller.inputPeerOrNull(did)
        if (peer != null) {
            out.add(peer)
        }
    }
    return out
}

/** Somebody or a chat by its number, as far as this account knows it. */
internal fun peerSelection(account: DialogAccount, dialogId: Long): ChatSelection {
    val controller = MessagesController.getInstance(account.slot)
    val chat = if (dialogId < 0) controller.getChat(-dialogId) else null
    val kind = when {
        dialogId == account.userId -> PeerKind.Self
        dialogId > 0 -> PeerKind.User
        chat != null && ChatObject.isChannelAndNotMegaGroup(chat) -> PeerKind.Channel
        else -> PeerKind.Group
    }
    val name = if (kind == PeerKind.Self) Ex.savedMessages
    else DialogObject.getDialogTitle(chat ?: controller.getUser(dialogId)).ifBlank { if (dialogId > 0) ExGroup.user(dialogId) else ExCommon.chat(dialogId) }
    return ChatSelection(account, dialogId, name, kind)
}

@Composable
internal fun ExpressiveFoldersSettingsScreen(accountSlot: Int) {
    val scope = rememberCoroutineScope()
    val controller = remember(accountSlot) { MessagesController.getInstance(accountSlot) }
    var revision by remember(accountSlot) { mutableIntStateOf(0) }
    var busy by remember(accountSlot) { mutableStateOf(false) }
    val note = remember(accountSlot) { mutableStateOf<ActionNote?>(null) }
    var editing by remember(accountSlot) { mutableStateOf<FolderEditDraft?>(null) }
    var editFailure by remember(accountSlot) { mutableStateOf<String?>(null) }
    var deleting by remember(accountSlot) { mutableStateOf<MessagesController.DialogFilter?>(null) }

    DisposableEffect(accountSlot) {
        controller.loadRemoteFilters(false)
        val nc = NotificationCenter.getInstance(accountSlot)
        val obs = NotificationCenter.NotificationCenterDelegate { _, _, _ -> revision++ }
        nc.addObserver(obs, NotificationCenter.dialogFiltersUpdated)
        onDispose { nc.removeObserver(obs, NotificationCenter.dialogFiltersUpdated) }
    }

    val customFilters = remember(accountSlot, revision) { controller.dialogFilters.filter { !it.isDefault() }.sortedBy { it.order } }

    /** Changes the folders on the server, and says with [onFailure] why that did not work. */
    fun act(failure: String, onFailure: (String) -> Unit, change: suspend () -> Unit) {
        busy = true
        note.value = null
        scope.launch {
            try {
                check(UserConfig.selectedAccount == accountSlot) { ExSettings.activeAccountSwitchedPleaseTryAgain }
                change()
                controller.loadRemoteFilters(true)
                revision++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onFailure(failureText(error, failure))
            } finally {
                busy = false
            }
        }
    }

    fun move(index: Int, delta: Int) {
        val target = index + delta
        if (busy || target !in customFilters.indices) return
        val reordered = customFilters.toMutableList().apply { add(target, removeAt(index)) }
        act(ExSettings.failedToReorder, { note.value = ActionNote(it, failed = true) }) {
            val fullOrder = controller.dialogFilters.map { it.id }
            sendExpressiveRpc(accountSlot, TLRPC.TL_messages_updateDialogFiltersOrder().apply {
                order.addAll(buildFolderOrderWithDefault(fullOrder, reordered.map { it.id }))
            })
            reordered.forEachIndexed { index, folder -> folder.order = index }
        }
    }

    fun save(draft: FolderEditDraft) {
        editFailure = null
        act(ExSettings.couldnTSaveFolder, { editFailure = it }) {
            val pinnedIds = draft.existing?.pinnedDialogs?.let { sp ->
                (0 until sp.size()).map { sp.keyAt(it) to sp.valueAt(it) }.sortedBy { it.second }.map { it.first }
            }.orEmpty()
            // Fetch the server copy so emoticon / title entities / chatlist structure survive the edit.
            val remote = if (draft.existing != null) runCatching {
                (sendExpressiveRpc(accountSlot, TLRPC.TL_messages_getDialogFilters()) as? TLRPC.TL_messages_dialogFilters)
                    ?.filters?.firstOrNull { it.id == draft.id && it !is TLRPC.TL_dialogFilterDefault }
            }.getOrNull() else null
            val effectiveFlags = if (draft.existing != null) {
                draft.flags or (draft.existing.flags and (MessagesController.DIALOG_FILTER_FLAG_CHATLIST or MessagesController.DIALOG_FILTER_FLAG_CHATLIST_ADMIN))
            } else draft.flags
            val tlFilter = buildTlDialogFilterFromInternalFlags(
                id = draft.id,
                title = draft.title.trim(),
                internalFlags = effectiveFlags,
                pinned = buildInputPeersFromIds(controller, pinnedIds),
                include = buildInputPeersFromIds(controller, draft.includes),
                exclude = buildInputPeersFromIds(controller, draft.excludes),
                existingColor = draft.existing?.color ?: -1,
                remote = remote,
                existingTitleEntities = draft.existing?.entities,
                existingTitle = draft.existing?.name
            )
            sendExpressiveRpc(accountSlot, TLRPC.TL_messages_updateDialogFilter().apply {
                flags = 1
                id = draft.id
                filter = asUpdatableDialogFilter(tlFilter)
            })
            editing = null
        }
    }

    SettingsPage({ ActionNoteLine(note) }) {
        customFilters.forEachIndexed { index, folder ->
            key(folder.id) {
                SettingsLine(
                    folder.name.orEmpty().ifBlank { ExSettings.untitledFolder }, about = describeFolder(folder),
                    onClick = {
                        editFailure = null
                        editing = FolderEditDraft(folder, folder.id, folder.name.orEmpty(), folder.flags, folder.alwaysShow.toSet(), folder.neverShow.toSet())
                    },
                    end = if (customFilters.size < 2) null else ({
                        Row {
                            BarButton(ExpressiveIcons.ArrowUp, ExSettings.moveUp, enabled = index > 0 && !busy) { move(index, -1) }
                            BarButton(ExpressiveIcons.ArrowDown, ExSettings.moveDown, enabled = index < customFilters.lastIndex && !busy) { move(index, 1) }
                        }
                    })
                )
            }
        }
        SettingsLine(ExSettings.createFolder, tint = MaterialTheme.colorScheme.primary) {
            editFailure = null
            editing = FolderEditDraft(
                null, allocateNextDialogFilterId(customFilters.map { it.id }), "",
                MessagesController.DIALOG_FILTER_FLAG_CONTACTS or MessagesController.DIALOG_FILTER_FLAG_GROUPS, emptySet(), emptySet()
            )
        }
    }

    editing?.let { draft ->
        FolderEditor(draft, accountSlot, busy, editFailure, onDismiss = { editing = null }, onDelete = { deleting = draft.existing }, onSave = ::save)
    }
    deleting?.let { folder ->
        AskDialog(ExSettings.deleteFolder2(folder.name.orEmpty()), Ex.delete, onAction = {
            deleting = null
            act(ExSettings.failedToDeleteFolder, { editFailure = it }) {
                sendExpressiveRpc(accountSlot, TLRPC.TL_messages_updateDialogFilter().apply {
                    flags = 0
                    id = folder.id
                    filter = null
                })
                editing = null
            }
        }, onDismiss = { deleting = null }, dangerous = true) { Text(ExSettings.chatsInsideWonTBeDeleted) }
    }
}

/** The name of a folder and which chats it shows. */
@Composable
private fun FolderEditor(
    draft: FolderEditDraft, accountSlot: Int, busy: Boolean, failure: String?,
    onDismiss: () -> Unit, onDelete: () -> Unit, onSave: (FolderEditDraft) -> Unit
) {
    var title by remember(draft) { mutableStateOf(draft.title) }
    var flags by remember(draft) { mutableIntStateOf(draft.flags) }
    var includes by remember(draft) { mutableStateOf(draft.includes) }
    var excludes by remember(draft) { mutableStateOf(draft.excludes) }
    var problem by remember(draft) { mutableStateOf<String?>(null) }
    /** Whether chats that are always shown are being picked, or those that never are. */
    var pickingShown by remember(draft) { mutableStateOf<Boolean?>(null) }
    val next = draft.copy(title = title, flags = flags, includes = includes, excludes = excludes)
    val leave = askingToLeave(next != draft, onDismiss)

    fun save() {
        problem = validateDialogFolderTitle(title)
            ?: ExSettings.selectAtLeastOneChatType.takeIf { (flags and MessagesController.DIALOG_FILTER_FLAG_ALL_CHATS) == 0 && includes.isEmpty() }
        if (problem == null) onSave(next)
    }

    AlertDialog(
        onDismissRequest = { if (!busy) leave() },
        title = { Text(if (draft.existing == null) ExSettings.createFolder else ExSettings.editFolder) },
        text = {
            // A new one has no name yet. An existing one is mostly opened for its chats.
            val nameField = if (draft.existing == null) Modifier.focusRequester(rememberTypingFocus()) else Modifier
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedTextField(
                    title, { title = it.take(12); problem = null }, nameField.fillMaxWidth(), label = { Text(ExSettings.nameMax12Chars) },
                    singleLine = true, shape = RoundedCornerShape(16.dp), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done)
                )
                FolderKinds(ExSettings.include, FOLDER_INCLUDE_OPTIONS, flags) { flags = it; problem = null }
                FolderKinds(ExSettings.exclude, FOLDER_EXCLUDE_OPTIONS, flags) { flags = it }
                SettingsLine(ExSettings.alwaysInclude, value = pickedChats(includes)) { pickingShown = true }
                SettingsLine(ExSettings.alwaysExclude, value = pickedChats(excludes)) { pickingShown = false }
                if (draft.existing != null) TextButton(onDelete, enabled = !busy) { Text(ExSettings.deleteFolder, color = MaterialTheme.colorScheme.error) }
                (problem ?: failure)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(::save, enabled = !busy) { Text(if (busy) ExMedia.saving else Ex.save) } },
        dismissButton = { TextButton(leave, enabled = !busy) { Text(Ex.cancel) } }
    )
    pickingShown?.let { shown ->
        FolderChatPicker(if (shown) ExSettings.alwaysInclude else ExSettings.alwaysExclude, accountSlot, if (shown) includes else excludes, onClose = { pickingShown = null }) { picked ->
            pickingShown = null
            problem = null
            // A chat is either always shown or never.
            if (shown) { includes = picked; excludes = excludes - picked } else { excludes = picked; includes = includes - picked }
        }
    }
}

private fun pickedChats(chats: Set<Long>): String = if (chats.isEmpty()) ExSettings.select else ExSettings.chats(chats.size)

/** Kinds of chats that a folder takes in or leaves out, more than one at a time. */
@Composable
private fun FolderKinds(title: String, options: List<FolderFlagOption>, flags: Int, onChange: (Int) -> Unit) = ChoiceLine(title) {
    options.forEach { option ->
        val on = (flags and option.flag) != 0
        ChoiceChip(option.label, on) { onChange(if (on) flags and option.flag.inv() else flags or option.flag) }
    }
}

/** The chats that a folder always shows, or never. Those that were [chosen] come first, so that they can be taken out again. */
@Composable
private fun FolderChatPicker(title: String, accountSlot: Int, chosen: Set<Long>, onClose: () -> Unit, onDone: (Set<Long>) -> Unit) {
    var picked by remember { mutableStateOf(chosen) }
    var query by remember { mutableStateOf("") }
    val chats = remember(accountSlot) {
        val controller = MessagesController.getInstance(accountSlot)
        val dialogs = (controller.getDialogs(0).orEmpty() + controller.getDialogs(1).orEmpty()).map { it.id }.filter { DialogObject.isUserDialog(it) || DialogObject.isChatDialog(it) }
        val account = DialogAccount.of(accountSlot)
        (chosen + dialogs).map { peerSelection(account, it) }
    }
    val shown = remember(chats, query) { chats.filter { it.name.contains(query.trim(), ignoreCase = true) } }
    PickWindow(title, askingToLeave(picked != chosen, onClose), bottom = {
        Button(
            { onDone(picked) }, Modifier.fillMaxWidth().padding(horizontal = PAGE_EDGE, vertical = 8.dp).heightIn(min = 48.dp), shape = RoundedCornerShape(16.dp)
        ) { Text(if (picked.isEmpty()) Ex.done else "${Ex.done}（${picked.size}）") }
    }) {
        SearchField(query, { query = it }, Modifier.padding(horizontal = PAGE_EDGE), ExSettings.searchChats)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), rememberFoundPosition(query), PaddingValues(horizontal = 6.dp, vertical = 6.dp)) {
            items(shown, key = { it.dialogId }) { chat ->
                val on = chat.dialogId in picked
                PeerRow(chat.name, chat.dialogId, chat.kind, "", { picked = if (on) picked - chat.dialogId else picked + chat.dialogId }, chosen = on)
            }
            if (shown.isEmpty()) item("none") { PageNote(ExSettings.noChatsFound) }
        }
    }
}
