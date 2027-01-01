package org.telegram.ui.expressive

import android.os.Looper
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.telegram.messenger.*
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_forum
import java.io.File

internal enum class ManageRole { Owner, Admin, Member }

internal data class ManagePermissions(
    val role: ManageRole = ManageRole.Member,
    val canBlockUsers: Boolean = false,
    val canAddUsers: Boolean = false,
    val canManageTopics: Boolean = false,
    val isForum: Boolean = false,
    val canChangeInfo: Boolean = false,
    val canAddAdmins: Boolean = false,
    val canCreateTopic: Boolean = false,
    val isBroadcast: Boolean = false,
    /** How many ask to join, as far as that is known. */
    val pendingRequests: Int = 0
)

/** Whoever does not manage the group only sees who is there, and its topics if they may add one. */
internal fun manageSections(perms: ManagePermissions): List<ManageSection> = buildList {
    val manages = perms.role != ManageRole.Member
    add(ManageSection.Members)
    if (manages && perms.canAddUsers) add(ManageSection.Requests)
    if (perms.isForum && (manages || perms.canCreateTopic)) add(ManageSection.Topics)
    if (manages) add(ManageSection.Settings)
    if (manages && perms.canAddUsers) add(ManageSection.Invites)
}

/** How many are asked for at a time. */
private const val MEMBER_PAGE_SIZE = 50
private const val JOIN_REQUEST_PAGE_SIZE = 30

internal enum class MemberFilter(val label: String) {
    All(Ex.all),
    Admins(ExGroup.administrators),
    Restricted(ExGroup.restrictedMembers),
    /** P1-12: TL_channelParticipantsKicked — banned members that can be unbanned. */
    Kicked(ExGroup.banned)
}

internal data class ManagedMember(
    val userId: Long,
    val name: String,
    /** When they were last there. */
    val subtitle: String = "",
    val role: ManageRole = ManageRole.Member,
    val restricted: Boolean = false,
    val avatarFile: File? = null,
    val kicked: Boolean = false,
    val adminRights: TLRPC.TL_chatAdminRights? = null,
    val adminRank: String = "",
    val online: Boolean = false
)

internal data class JoinRequestRow(
    val userId: Long,
    val name: String,
    val about: String = "",
    val date: Int = 0,
    val avatarFile: File? = null
)

internal data class ManagedTopic(
    val id: Long,
    val title: String,
    val pinned: Boolean = false,
    val closed: Boolean = false
)

internal class GroupManagementProvider(
    val permissions: () -> ManagePermissions = { ManagePermissions() },
    val loadMembers: suspend (MemberFilter, String, Int) -> List<ManagedMember> = { _, _, _ -> emptyList() },
    /** (userId, untilDate, remove): remove bans the member; otherwise untilDate mutes (0 = forever) and -1 lifts every limit. */
    val editMemberRestriction: suspend (Long, Int, Boolean) -> Unit = { _, _, _ -> error(ExGroup.managingMembersNotSupported) },
    /** (userId, rights, title): without rights the member is no longer an admin. */
    val setAdmin: suspend (Long, TLRPC.TL_chatAdminRights?, String) -> Unit = { _, _, _ -> error(ExGroup.managingAdminsNotSupported) },
    /** Who can be added. Null until that is known. */
    val contacts: @Composable () -> List<ContactRow>? = { emptyList() },
    /** Adds them, and says how many that worked for. */
    val addMembers: suspend (List<Long>) -> String = { error(ExGroup.addingMembersNotSupported) },
    /** P2-B4: pass the last loaded row to fetch the next page (offset_date + offset_user). */
    val loadJoinRequests: suspend (JoinRequestRow?) -> List<JoinRequestRow> = { emptyList() },
    val handleJoinRequest: suspend (Long, Boolean) -> Unit = { _, _ -> error(ExGroup.joinRequestApprovalNotSupported) },
    /** The topics that are known so far. */
    val loadTopics: () -> List<ManagedTopic> = { emptyList() },
    val hasAllTopics: () -> Boolean = { true },
    val loadsTopics: () -> Boolean = { false },
    val requestTopics: () -> Unit = {},
    val createTopic: suspend (String) -> Unit = { error(ExGroup.creatingTopicsNotSupported) },
    val renameTopic: suspend (Long, String) -> Unit = { _, _ -> error(ExGroup.renamingTopicsNotSupported) },
    val toggleTopicClosed: suspend (Long, Boolean) -> Unit = { _, _ -> error(ExGroup.togglingTopicsNotSupported) },
    val toggleTopicPinned: suspend (Long, Boolean) -> Unit = { _, _ -> error(ExGroup.pinningTopicsNotSupported) }
)

/**
 * Switches off everything a muted member could post and keeps the other limits already set in [base]. The API has no
 * single "cannot send" right: TLRPC derives send_messages and send_media from the fields below, so setting only those
 * two reaches the server as an empty restriction, which lifts limits instead of adding one.
 */
internal fun muteRights(base: TLRPC.TL_chatBannedRights, untilDate: Int): TLRPC.TL_chatBannedRights = base.apply {
    view_messages = false
    send_messages = true
    send_media = true
    send_plain = true
    send_photos = true
    send_videos = true
    send_roundvideos = true
    send_audios = true
    send_voices = true
    send_docs = true
    send_stickers = true
    send_gifs = true
    send_games = true
    send_inline = true
    embed_links = true
    send_polls = true
    send_reactions = true
    until_date = untilDate
}

/** When [user] was last there, and whether that is now. */
private fun lastSeen(slot: Int, user: TLRPC.User?): Pair<String, Boolean> {
    if (user == null) return "" to false
    if (user.bot) return ExChat.bot to false
    val online = BooleanArray(1)
    return runCatching { LocaleController.formatUserStatus(slot, user, online) }.getOrNull().orEmpty() to online[0]
}

private suspend fun sendManageRequest(key: ChatKey, request: TLObject, timeoutMillis: Long = 20_000): TLObject =
    sendGuardedRpc(key.account.slot, request, ExGroup.managementRequestFailed, ExGroup.accountOrLockStateChangedPlease2, { permissionIdentityValid(key) }, timeoutMillis)

internal fun nativeGroupManagementProvider(selection: ChatSelection): GroupManagementProvider {
    val slot = selection.account.slot
    val controller = MessagesController.getInstance(slot)
    val key = ChatKey(selection.account, selection.dialogId)
    // Limits seen in the member lists, e.g. "cannot invite" set from another client. Muting adds to them.
    val knownLimits = HashMap<Long, TLRPC.TL_chatBannedRights?>()
    fun currentChat(): TLRPC.Chat? = if (selection.dialogId < 0) controller.getChat(-selection.dialogId) else null
    fun checkActiveWrite() {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(permissionIdentityValid(key)) { ExGroup.accountOrLockStateChangedPlease2 }
        check(UserConfig.selectedAccount == slot) { ExProfile.pleaseSwitchToThisAccountIn }
    }
    return GroupManagementProvider(
        permissions = {
            val chat = currentChat()
            if (chat == null) ManagePermissions()
            else ManagePermissions(
                role = when {
                    chat.creator -> ManageRole.Owner
                    ChatObject.hasAdminRights(chat) -> ManageRole.Admin
                    else -> ManageRole.Member
                },
                canBlockUsers = ChatObject.canBlockUsers(chat),
                canAddUsers = ChatObject.canAddUsers(chat),
                canManageTopics = ChatObject.canManageTopics(chat),
                isForum = ChatObject.isForum(chat) && !ChatObject.isMonoForum(chat),
                canChangeInfo = ChatObject.canChangeChatInfo(chat),
                canAddAdmins = ChatObject.canAddAdmins(chat),
                canCreateTopic = ChatObject.canCreateTopic(chat),
                isBroadcast = ChatObject.isChannelAndNotMegaGroup(chat),
                pendingRequests = controller.getChatFull(chat.id)?.requests_pending ?: 0
            )
        },
        loadMembers = { filter, query, pageOffset ->
            val chat = currentChat() ?: error(ExGroup.groupInfoIsNotLoadedYet)
            if (ChatObject.isChannel(chat)) {
                val req = TLRPC.TL_channels_getParticipants().apply {
                    channel = controller.getInputChannel(chat.id)
                    this.filter = when (filter) {
                        MemberFilter.Admins -> TLRPC.TL_channelParticipantsAdmins()
                        MemberFilter.Restricted -> TLRPC.TL_channelParticipantsBanned().apply { q = query }
                        MemberFilter.Kicked -> TLRPC.TL_channelParticipantsKicked().apply { q = query }
                        MemberFilter.All -> if (query.isEmpty()) TLRPC.TL_channelParticipantsRecent() else TLRPC.TL_channelParticipantsSearch().apply { q = query }
                    }
                    offset = pageOffset
                    limit = MEMBER_PAGE_SIZE
                    hash = 0L
                }
                val res = try {
                    sendManageRequest(key, req) as? TLRPC.TL_channels_channelParticipants
                        ?: error(ExGroup.invalidMembersListResponse)
                } catch (_: TimeoutCancellationException) {
                    error(ExGroup.loadingMembersTimedOutPleaseTry)
                } catch (c: CancellationException) { throw c }
                currentCoroutineContext().ensureActive()
                check(permissionIdentityValid(key)) { ExGroup.accountOrLockStateChanged }
                controller.putUsers(res.users, false)
                controller.putChats(ArrayList(res.chats.filter { it !is TLRPC.TL_community }), false)
                res.participants.mapNotNull { p ->
                    val uid = DialogObject.getPeerDialogId(p.peer).takeIf { it > 0 } ?: p.user_id
                    if (uid <= 0) return@mapNotNull null
                    val user = controller.getUser(uid)
                    val role = when (p) {
                        is TLRPC.TL_channelParticipantCreator -> ManageRole.Owner
                        is TLRPC.TL_channelParticipantAdmin -> ManageRole.Admin
                        else -> ManageRole.Member
                    }
                    val restricted = p is TLRPC.TL_channelParticipantBanned
                    val limits = (p as? TLRPC.TL_channelParticipantBanned)?.banned_rights
                    val kicked = limits?.view_messages == true
                    knownLimits[uid] = limits
                    val name = DialogObject.getDialogTitle(user).ifBlank { ExGroup.user(uid) }
                    // The server does not look for a name among the admins.
                    if (filter == MemberFilter.Admins && !name.contains(query, ignoreCase = true)) return@mapNotNull null
                    val (seen, online) = lastSeen(slot, user)
                    ManagedMember(
                        userId = uid,
                        name = name,
                        subtitle = seen,
                        role = role,
                        restricted = restricted,
                        avatarFile = localAvatarFile(slot, user),
                        kicked = kicked,
                        adminRights = (p as? TLRPC.TL_channelParticipantAdmin)?.admin_rights,
                        adminRank = p.rank.orEmpty(),
                        online = online
                    ).takeIf(filter::fits)
                }
            } else if (pageOffset > 0) {
                emptyList()
            } else {
                val full = controller.getChatFull(chat.id)
                full?.participants?.participants.orEmpty().mapNotNull { p ->
                    val user = controller.getUser(p.user_id)
                    val name = DialogObject.getDialogTitle(user).ifBlank { ExGroup.user(p.user_id) }
                    if (!name.contains(query, ignoreCase = true)) return@mapNotNull null
                    val role = when (p) {
                        is TLRPC.TL_chatParticipantCreator -> ManageRole.Owner
                        is TLRPC.TL_chatParticipantAdmin -> ManageRole.Admin
                        else -> ManageRole.Member
                    }
                    val (seen, online) = lastSeen(slot, user)
                    ManagedMember(p.user_id, name, seen, role, avatarFile = localAvatarFile(slot, user), online = online).takeIf(filter::fits)
                }
            }
        },
        editMemberRestriction = { userId, untilDate, remove ->
            checkActiveWrite()
            val chat = currentChat() ?: error(ExGroup.groupInfoIsNotLoadedYet)
            check(ChatObject.canBlockUsers(chat)) { ExGroup.youDonTHavePermissionTo4 }
            val user = controller.getUser(userId) ?: error(ExGroup.targetUserInfoIsNotReady)
            if (!ChatObject.isChannel(chat)) {
                // P1-12: basic groups remove members with messages.deleteChatUser; per-user mute needs a supergroup.
                check(remove) { ExGroup.basicGroupsDonTSupportMuting }
                val kick = TLRPC.TL_messages_deleteChatUser().apply {
                    chat_id = chat.id
                    user_id = controller.getInputUser(user)
                }
                val kickUpdates = sendManageRequest(key, kick) as? TLRPC.Updates ?: error(ExGroup.unexpectedRemovalResponse)
                currentCoroutineContext().ensureActive()
                checkActiveWrite()
                controller.processUpdates(kickUpdates, false)
                return@GroupManagementProvider
            }
            val rights = when {
                remove -> TLRPC.TL_chatBannedRights().apply { view_messages = true }
                untilDate >= 0 -> muteRights(TLRPC.TL_chatBannedRights.clone(knownLimits[userId]) ?: TLRPC.TL_chatBannedRights(), untilDate)
                else -> TLRPC.TL_chatBannedRights()
            }
            val req = TLRPC.TL_channels_editBanned().apply {
                channel = controller.getInputChannel(chat.id)
                participant = controller.getInputPeer(userId)
                banned_rights = rights
            }
            val updates = try {
                sendManageRequest(key, req) as? TLRPC.Updates ?: error(ExGroup.unexpectedPermissionUpdateResponse)
            } catch (_: TimeoutCancellationException) {
                error(ExGroup.networkTimedOutCouldnTConfirm)
            }
            knownLimits[userId] = rights
            currentCoroutineContext().ensureActive()
            checkActiveWrite()
            controller.processUpdates(updates, false)
        },
        setAdmin = { userId, rights, rank ->
            checkActiveWrite()
            val chat = currentChat() ?: error(ExGroup.groupInfoIsNotLoadedYet)
            val user = controller.getUser(userId) ?: error(ExGroup.targetUserInfoIsNotReady)
            if (ChatObject.isChannel(chat)) {
                adminRpc(slot, TLRPC.TL_channels_editAdmin().apply {
                    channel = controller.getInputChannel(chat.id)
                    user_id = controller.getInputUser(user)
                    admin_rights = rights ?: TLRPC.TL_chatAdminRights()
                    this.rank = rank
                    if (rank.isNotEmpty()) flags = flags or 1
                })
            } else {
                sendExpressiveRpc(slot, TLRPC.TL_messages_editChatAdmin().apply {
                    chat_id = chat.id
                    user_id = controller.getInputUser(user)
                    is_admin = rights != null
                })
            }
            refreshChat(slot, chat.id)
        },
        contacts = { rememberContacts(selection.account) },
        addMembers = { ids ->
            checkActiveWrite()
            val chat = currentChat() ?: error(ExGroup.groupInfoIsNotLoadedYet)
            var failed = 0
            var missing = 0
            var reason: Throwable? = null
            fun count(result: TLObject) { if (result is TLRPC.TL_messages_invitedUsers) missing += result.missing_invitees.size }
            if (ChatObject.isChannel(chat)) {
                runCatching {
                    count(adminRpc(slot, TLRPC.TL_channels_inviteToChannel().apply {
                        channel = controller.getInputChannel(chat.id)
                        ids.forEach { id -> controller.getUser(id)?.let { users.add(controller.getInputUser(it)) } }
                    }))
                }.onFailure { failed = ids.size; reason = it }
            } else ids.forEach { id ->
                val user = controller.getUser(id) ?: return@forEach
                runCatching {
                    count(adminRpc(slot, TLRPC.TL_messages_addChatUser().apply { chat_id = chat.id; user_id = controller.getInputUser(user); fwd_limit = 50 }))
                }.onFailure { failed++; reason = it }
            }
            refreshChat(slot, chat.id)
            val added = (ids.size - failed - missing).coerceAtLeast(0)
            when {
                failed > 0 -> error(failureText(reason ?: IllegalStateException(), ExGroup.membersCouldnTBeAdded(failed)))
                missing == 0 -> ExGroup.addedMembers(added)
                added > 0 -> ExGroup.addedMembersCouldnTBeInvited(added, missing)
                else -> error(ExGroup.selectedUsersPrivacySettingsPreventAdding)
            }
        },
        loadJoinRequests = { after ->
            val chat = currentChat() ?: error(ExGroup.groupInfoIsNotLoadedYet)
            check(ChatObject.canAddUsers(chat)) { ExGroup.youDonTHavePermissionTo2 }
            val req = TLRPC.TL_messages_getChatInviteImporters().apply {
                peer = controller.getInputPeer(selection.dialogId)
                requested = true
                limit = JOIN_REQUEST_PAGE_SIZE
                val afterUser = after?.let { controller.getUser(it.userId) }
                if (after != null && afterUser != null) {
                    offset_date = after.date
                    offset_user = controller.getInputUser(afterUser)
                } else {
                    offset_user = TLRPC.TL_inputUserEmpty()
                }
            }
            val res = try {
                sendManageRequest(key, req) as? TLRPC.TL_messages_chatInviteImporters
                    ?: error(ExGroup.invalidJoinRequestsResponse)
            } catch (_: TimeoutCancellationException) {
                error(ExGroup.loadingJoinRequestsTimedOutPlease)
            } catch (c: CancellationException) { throw c }
            currentCoroutineContext().ensureActive()
            check(permissionIdentityValid(key)) { ExGroup.accountOrLockStateChanged }
            controller.putUsers(res.users, false)
            res.importers.map { importer ->
                val user = controller.getUser(importer.user_id)
                JoinRequestRow(
                    userId = importer.user_id,
                    name = DialogObject.getDialogTitle(user).ifBlank { ExGroup.user(importer.user_id) },
                    about = importer.about.orEmpty(),
                    date = importer.date,
                    avatarFile = localAvatarFile(slot, user)
                )
            }
        },
        handleJoinRequest = { userId, approve ->
            checkActiveWrite()
            val chat = currentChat() ?: error(ExGroup.groupInfoIsNotLoadedYet)
            check(ChatObject.canAddUsers(chat)) { ExGroup.youDonTHavePermissionTo2 }
            val user = controller.getUser(userId) ?: error(ExGroup.applicantInfoIsnTReady)
            val req = TLRPC.TL_messages_hideChatJoinRequest().apply {
                peer = controller.getInputPeer(selection.dialogId)
                user_id = controller.getInputUser(user)
                approved = approve
            }
            val updates = sendManageRequest(key, req) as? TLRPC.Updates ?: error(ExGroup.unexpectedApprovalResponse)
            currentCoroutineContext().ensureActive()
            checkActiveWrite()
            controller.processUpdates(updates, false)
        },
        loadTopics = {
            val chat = currentChat() ?: return@GroupManagementProvider emptyList()
            if (!ChatObject.isForum(chat) || ChatObject.isMonoForum(chat)) return@GroupManagementProvider emptyList()
            controller.topicsController.getTopics(chat.id).orEmpty().map { topic ->
                ManagedTopic(
                    id = topic.id.toLong(),
                    title = topic.title.orEmpty().ifBlank { ExChat.topic(topic.id) },
                    pinned = topic.pinned,
                    closed = topic.closed
                )
            }
        },
        hasAllTopics = { controller.topicsController.endIsReached(-selection.dialogId) },
        loadsTopics = { controller.topicsController.isLoading(-selection.dialogId) },
        requestTopics = { controller.topicsController.loadTopics(-selection.dialogId) },
        createTopic = { title ->
            checkActiveWrite()
            adminRpc(slot, TL_forum.TL_messages_createForumTopic().apply {
                peer = controller.getInputPeer(selection.dialogId)
                this.title = title
                random_id = Utilities.random.nextLong()
            })
            controller.topicsController.loadTopics(-selection.dialogId)
        },
        renameTopic = { topicId, newTitle ->
            checkActiveWrite()
            val chat = currentChat() ?: error(ExGroup.groupInfoIsNotLoadedYet)
            check(ChatObject.canManageTopics(chat)) { ExGroup.youDonTHavePermissionTo }
            val trimmed = newTitle.trim()
            check(trimmed.isNotEmpty() && trimmed.length <= 128) { ExGroup.topicNameMustBe1128 }
            val req = TL_forum.TL_messages_editForumTopic().apply {
                peer = controller.getInputPeer(selection.dialogId)
                topic_id = topicId.toInt()
                title = trimmed
                flags = flags or TLObject.FLAG_0
            }
            val updates = sendManageRequest(key, req) as? TLRPC.Updates ?: error(ExGroup.unexpectedRenameTopicResponse)
            currentCoroutineContext().ensureActive()
            checkActiveWrite()
            controller.processUpdates(updates, false)
            controller.topicsController.findTopic(chat.id, topicId)?.let { it.title = trimmed }
            NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.topicsDidLoaded, chat.id, true)
        },
        toggleTopicClosed = { topicId, closed ->
            checkActiveWrite()
            val chat = currentChat() ?: error(ExGroup.groupInfoIsNotLoadedYet)
            check(ChatObject.canManageTopics(chat)) { ExGroup.youDonTHavePermissionTo }
            val req = TL_forum.TL_messages_editForumTopic().apply {
                peer = controller.getInputPeer(selection.dialogId)
                topic_id = topicId.toInt()
                this.closed = closed
                flags = flags or TLObject.FLAG_2
            }
            val updates = sendManageRequest(key, req) as? TLRPC.Updates ?: error(ExGroup.unexpectedTopicUpdateResponse)
            currentCoroutineContext().ensureActive()
            checkActiveWrite()
            controller.processUpdates(updates, false)
            controller.topicsController.findTopic(chat.id, topicId)?.let { it.closed = closed }
            NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.topicsDidLoaded, chat.id, true)
        },
        toggleTopicPinned = { topicId, pinned ->
            checkActiveWrite()
            val chat = currentChat() ?: error(ExGroup.groupInfoIsNotLoadedYet)
            check(ChatObject.canManageTopics(chat)) { ExGroup.youDonTHavePermissionTo }
            val req = TL_forum.TL_messages_updatePinnedForumTopic().apply {
                peer = controller.getInputPeer(selection.dialogId)
                topic_id = topicId.toInt()
                this.pinned = pinned
            }
            val updates = sendManageRequest(key, req) as? TLRPC.Updates ?: error(ExGroup.unexpectedPinTopicResponse)
            currentCoroutineContext().ensureActive()
            checkActiveWrite()
            controller.processUpdates(updates, false)
            controller.topicsController.findTopic(chat.id, topicId)?.let { it.pinned = pinned }
            NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.topicsDidLoaded, chat.id, true)
        }
    )
}

/** What the page is called: everybody else only sees who is there. */
internal fun manageTitle(selection: ChatSelection): String {
    val chat = MessagesController.getInstance(selection.account.slot).getChat(-selection.dialogId)
    return if (!ChatObject.hasAdminRights(chat)) ManageSection.Members.label else if (ChatObject.isChannelAndNotMegaGroup(chat)) ExProfile.channelManagement else ExProfile.groupManagement
}

/** What was open there and how far down it was read, for whoever comes back to it from a member. */
@Stable
internal class ManageVisit(section: ManageSection) {
    var section by mutableStateOf(section)
        private set
    var filter by mutableStateOf(MemberFilter.All)
    var query by mutableStateOf("")
    val members = RowList<ManagedMember> { it.userId }
    val memberPosition = LazyListState()
    val requests = RowList<JoinRequestRow> { it.userId }
    val requestPosition = LazyListState()

    /** Goes to [next]. Its lists are asked for afresh. */
    fun open(next: ManageSection) {
        section = next
        members.again()
        requests.again()
    }
}

@Composable
internal fun GroupManagementScreen(
    selection: ChatSelection,
    provider: GroupManagementProvider,
    initialSection: ManageSection = ManageSection.Members,
    onOpenMember: (Long) -> Unit = {},
    onOpenTopic: (Long) -> Unit = {},
    onChatDeleted: () -> Unit = {},
    visit: ManageVisit = rememberInPage("group") { ManageVisit(initialSection) }
) {
    // The rights are not Compose state, but this comes when they have changed.
    rememberNotificationRevision(selection.account.slot, NotificationCenter.chatInfoDidLoad)
    val perms = provider.permissions()
    val sections = manageSections(perms)
    val section = visit.section.takeIf { it in sections } ?: ManageSection.Members
    val task = rememberPageTask()
    val asking = visit.requests.rows
    val waiting = if (asking == null || visit.requests.more) maxOf(perms.pendingRequests, asking.orEmpty().size) else asking.size
    Column(Modifier.fillMaxSize()) {
        if (sections.size > 1) LazyRow(
            Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = PAGE_EDGE), horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(sections, { it }) { item ->
                val count = if (item == ManageSection.Requests && waiting > 0) " · ${waiting}" else ""
                FilterChip(section == item, { visit.open(item) }, { Text(item.label + count) }, shape = RoundedCornerShape(14.dp))
            }
        }
        when (section) {
            ManageSection.Members -> MembersSection(selection.account.slot, perms, provider, visit, task, onOpenMember)
            ManageSection.Requests -> RequestsSection(provider, visit, task, onOpenMember)
            ManageSection.Topics -> TopicsSection(selection.account.slot, perms, provider, task, onOpenTopic)
            ManageSection.Settings -> GroupSettingsPanel(selection, task, onChatDeleted, Modifier.weight(1f))
            ManageSection.Invites -> InvitesSection(selection, task)
        }
        PageTaskNote(task)
    }
}

/** The topics of a forum. A tap leads to one. */
@Composable
private fun ColumnScope.TopicsSection(slot: Int, perms: ManagePermissions, provider: GroupManagementProvider, task: PageTask, onOpenTopic: (Long) -> Unit) {
    var changes by remember { mutableIntStateOf(0) }
    val revision = rememberNotificationRevision(slot, NotificationCenter.topicsDidLoaded)
    val topics = remember(provider, revision, changes) { provider.loadTopics() }
    /** That they were refused is only told by none being on their way any more. */
    var asked by remember(provider) { mutableStateOf(false) }
    val loading = remember(provider, revision, changes, asked) { provider.loadsTopics() }
    val latest by rememberUpdatedState(topics)
    var managed by remember { mutableStateOf<ManagedTopic?>(null) }
    var renamed by remember { mutableStateOf<ManagedTopic?>(null) }
    var creating by remember { mutableStateOf(false) }
    val position = rememberLazyListState()
    LaunchedEffect(provider) {
        snapshotFlow {
            val layout = position.layoutInfo
            if ((layout.visibleItemsInfo.lastOrNull()?.index ?: 0) >= layout.totalItemsCount - 10) latest.size else -1
        }.collect { if (it >= 0 && !provider.hasAllTopics()) { provider.requestTopics(); asked = true } }
    }
    fun change(work: suspend () -> Unit) = task.run(ExGroup.failed) { work(); changes++; null }

    if (perms.canCreateTopic || perms.canManageTopics) ChatBarTools { BarButton(ExpressiveIcons.Add, Ex.newTopic) { creating = true } }
    LazyColumn(Modifier.weight(1f).fillMaxWidth(), position) {
        items(topics, { it.id }) { topic ->
            Row(
                Modifier.fillMaxWidth().clickable { onOpenTopic(topic.id) }.heightIn(min = 52.dp).padding(start = PAGE_EDGE, end = 4.dp),
                Arrangement.spacedBy(8.dp), Alignment.CenterVertically
            ) {
                Text(topic.title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (topic.pinned) Text(Ex.pin, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                if (topic.closed) Text(ExSettings.off, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (perms.canManageTopics) BarButton(ExpressiveIcons.MoreVert, ExGroup.manageTopic(topic.title), enabled = !task.busy) { managed = topic }
            }
        }
        if (topics.isEmpty()) item("none") {
            when {
                provider.hasAllTopics() -> PageNote(ExGroup.noTopics)
                asked && !loading -> PageNote(ExGroup.couldnTLoadTopics) { provider.requestTopics(); changes++ }
                else -> PageLoading()
            }
        }
    }

    managed?.let { topic ->
        ActionMenu(topic.title, { managed = null }) {
            ActionItem(ExpressiveIcons.Edit, ExGroup.rename) { managed = null; renamed = topic }
            ActionItem(if (topic.pinned) ExpressiveIcons.Unpin else ExpressiveIcons.Pin, if (topic.pinned) ExGroup.unpin else ExGroup.pinTopic) {
                managed = null
                change { provider.toggleTopicPinned(topic.id, !topic.pinned) }
            }
            ActionItem(if (topic.closed) ExpressiveIcons.Check else ExpressiveIcons.Block, if (topic.closed) ExGroup.reopen else ExGroup.closeTopic) {
                managed = null
                change { provider.toggleTopicClosed(topic.id, !topic.closed) }
            }
        }
    }
    renamed?.let { topic ->
        TopicNameDialog(topic.title, onSave = { provider.renameTopic(topic.id, it); changes++; renamed = null }) { renamed = null }
    }
    if (creating) TopicNameDialog("", onSave = { provider.createTopic(it); changes++; creating = false }) { creating = false }
}

/** Asks what a topic is to be called. A new one had no name [before]. */
@Composable
private fun TopicNameDialog(before: String, onSave: suspend (String) -> Unit, onDismiss: () -> Unit) {
    val task = rememberPageTask()
    var name by remember { mutableStateOf(before) }
    val changed = name.trim() != before
    AskDialog(
        title = if (before.isEmpty()) Ex.newTopic else ExGroup.renameTopic,
        action = if (before.isEmpty()) ExGroup.createNew else Ex.save,
        onAction = { task.run(if (before.isEmpty()) ExGroup.couldnTCreate else ExGroup.couldnTSave) { onSave(name.trim()); null } },
        onDismiss = askingToLeave(changed) { if (!task.busy) onDismiss() },
        enabled = !task.busy && changed && name.isNotBlank()
    ) {
        OutlinedTextField(
            name, { name = it.take(128) }, Modifier.fillMaxWidth(), label = { Text(ExGroup.topicName) }, singleLine = true, shape = RoundedCornerShape(16.dp),
            isError = task.note != null, supportingText = task.note?.let { { Text(it) } }
        )
    }
}
