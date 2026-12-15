package org.telegram.ui.expressive

import android.os.Looper
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.telegram.messenger.*
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_forum
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal enum class ManageRole(val label: String) {
    Owner("所有者"),
    Admin("管理员"),
    Member("普通成员")
}

internal data class ManagePermissions(
    val role: ManageRole = ManageRole.Member,
    val canBlockUsers: Boolean = false,
    val canAddUsers: Boolean = false,
    val canManageTopics: Boolean = false,
    val canPost: Boolean = false,
    val isForum: Boolean = false,
    val canChangeInfo: Boolean = false,
    val canAddAdmins: Boolean = false,
    val canCreateTopic: Boolean = false
)

/** P2-B4: page size used by channels.getParticipants; a full page means more may follow. */
internal const val MEMBER_PAGE_SIZE = 50

internal const val JOIN_REQUEST_PAGE_SIZE = 30

internal fun mergeMemberPage(current: List<ManagedMember>, page: List<ManagedMember>, offset: Int): List<ManagedMember> =
    if (offset <= 0) page.distinctBy { it.userId }
    else (current + page).distinctBy { it.userId }

internal enum class MemberFilter(val label: String) {
    All("全部"),
    Admins("管理员"),
    Restricted("受限成员"),
    /** P1-12: TL_channelParticipantsKicked — banned members that can be unbanned. */
    Kicked("已封禁")
}

internal data class ManagedMember(
    val userId: Long,
    val name: String,
    val subtitle: String = "",
    val role: ManageRole = ManageRole.Member,
    val restricted: Boolean = false,
    val avatarFile: File? = null,
    val kicked: Boolean = false,
    val adminRights: TLRPC.TL_chatAdminRights? = null,
    val adminRank: String = ""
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
    val closed: Boolean = false,
    val unreadCount: Int = 0
)

internal class GroupManagementProvider(
    val permissions: () -> ManagePermissions = { ManagePermissions() },
    val loadMembers: suspend (MemberFilter, String, Int) -> List<ManagedMember> = { _, _, _ -> emptyList() },
    /** (userId, untilDate, remove): remove bans the member; otherwise untilDate mutes (0 = forever) and -1 lifts every limit. */
    val editMemberRestriction: suspend (Long, Int, Boolean) -> Unit = { _, _, _ -> error("不支持管理成员") },
    /** P2-B4: pass the last loaded row to fetch the next page (offset_date + offset_user). */
    val loadJoinRequests: suspend (JoinRequestRow?) -> List<JoinRequestRow> = { emptyList() },
    val handleJoinRequest: suspend (Long, Boolean) -> Unit = { _, _ -> error("不支持审批申请") },
    val loadTopics: () -> List<ManagedTopic> = { emptyList() },
    val renameTopic: suspend (Long, String) -> Unit = { _, _ -> error("不支持重命名话题") },
    val toggleTopicClosed: suspend (Long, Boolean) -> Unit = { _, _ -> error("不支持开关话题") },
    val toggleTopicPinned: suspend (Long, Boolean) -> Unit = { _, _ -> error("不支持置顶话题") }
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

private suspend fun sendManageRequest(key: ChatKey, request: TLObject, timeoutMillis: Long = 20_000): TLObject =
    sendGuardedRpc(key.account.slot, request, "管理请求失败", "账号或锁定状态已变化，请重新打开管理页。", { permissionIdentityValid(key) }, timeoutMillis)

internal fun nativeGroupManagementProvider(selection: ChatSelection): GroupManagementProvider {
    val slot = selection.account.slot
    val controller = MessagesController.getInstance(slot)
    val key = ChatKey(selection.account, selection.dialogId)
    // Limits seen in the member lists, e.g. "cannot invite" set from another client. Muting adds to them.
    val knownLimits = HashMap<Long, TLRPC.TL_chatBannedRights?>()
    fun currentChat(): TLRPC.Chat? = if (selection.dialogId < 0) controller.getChat(-selection.dialogId) else null
    fun checkActiveWrite() {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(permissionIdentityValid(key)) { "账号或锁定状态已变化，请重新打开管理页。" }
        check(UserConfig.selectedAccount == slot) { "请先在 Telegram 主界面切换到此账号。" }
    }
    return GroupManagementProvider(
        permissions = {
            val chat = currentChat()
            if (chat == null) ManagePermissions()
            else ManagePermissions(
                role = when {
                    chat.creator -> ManageRole.Owner
                    chat.admin_rights != null -> ManageRole.Admin
                    else -> ManageRole.Member
                },
                canBlockUsers = ChatObject.canBlockUsers(chat),
                canAddUsers = ChatObject.canAddUsers(chat),
                canManageTopics = ChatObject.canManageTopics(chat),
                canPost = ChatObject.canPost(chat),
                isForum = ChatObject.isForum(chat) && !ChatObject.isMonoForum(chat),
                canChangeInfo = ChatObject.canChangeChatInfo(chat),
                canAddAdmins = ChatObject.canAddAdmins(chat),
                canCreateTopic = ChatObject.canCreateTopic(chat)
            )
        },
        loadMembers = { filter, query, pageOffset ->
            val chat = currentChat() ?: error("群组资料尚未加载。")
            if (ChatObject.isChannel(chat)) {
                val req = TLRPC.TL_channels_getParticipants().apply {
                    channel = controller.getInputChannel(chat.id)
                    this.filter = when {
                        query.isNotBlank() -> TLRPC.TL_channelParticipantsSearch().apply { q = query.trim() }
                        filter == MemberFilter.Admins -> TLRPC.TL_channelParticipantsAdmins()
                        filter == MemberFilter.Restricted -> TLRPC.TL_channelParticipantsBanned().apply { q = "" }
                        filter == MemberFilter.Kicked -> TLRPC.TL_channelParticipantsKicked().apply { q = "" }
                        else -> TLRPC.TL_channelParticipantsRecent()
                    }
                    offset = pageOffset
                    limit = MEMBER_PAGE_SIZE
                    hash = 0L
                }
                val res = try {
                    sendManageRequest(key, req) as? TLRPC.TL_channels_channelParticipants
                        ?: error("成员列表格式异常。")
                } catch (_: TimeoutCancellationException) {
                    error("成员列表加载超时，请重试。")
                } catch (c: CancellationException) { throw c }
                currentCoroutineContext().ensureActive()
                check(permissionIdentityValid(key)) { "账号或锁定状态已变化。" }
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
                    val admin = p as? TLRPC.TL_channelParticipantAdmin
                    val restricted = p is TLRPC.TL_channelParticipantBanned
                    val limits = (p as? TLRPC.TL_channelParticipantBanned)?.banned_rights
                    val kicked = limits?.view_messages == true
                    knownLimits[uid] = limits
                    if (filter == MemberFilter.Admins && role == ManageRole.Member) return@mapNotNull null
                    if (filter == MemberFilter.Restricted && (!restricted || kicked)) return@mapNotNull null
                    if (filter == MemberFilter.Kicked && !kicked) return@mapNotNull null
                    ManagedMember(
                        userId = uid,
                        name = DialogObject.getDialogTitle(user).ifBlank { "用户 $uid" },
                        subtitle = admin?.rank?.takeIf { it.isNotBlank() }
                            ?: user?.username?.takeIf { it.isNotBlank() }?.let { "@$it" }
                            ?: when { kicked -> "已封禁"; restricted -> "受限成员"; else -> role.label },
                        role = role,
                        restricted = restricted,
                        avatarFile = localAvatarFile(slot, user),
                        kicked = kicked,
                        adminRights = admin?.admin_rights,
                        adminRank = admin?.rank.orEmpty()
                    )
                }
            } else if (pageOffset > 0) {
                emptyList()
            } else {
                val full = controller.getChatFull(chat.id)
                val q = query.trim()
                full?.participants?.participants.orEmpty().mapNotNull { p ->
                    val user = controller.getUser(p.user_id)
                    val name = DialogObject.getDialogTitle(user).ifBlank { "用户 ${p.user_id}" }
                    if (q.isNotEmpty() && !name.contains(q, ignoreCase = true)) return@mapNotNull null
                    val role = when (p) {
                        is TLRPC.TL_chatParticipantCreator -> ManageRole.Owner
                        is TLRPC.TL_chatParticipantAdmin -> ManageRole.Admin
                        else -> ManageRole.Member
                    }
                    if (filter == MemberFilter.Admins && role == ManageRole.Member) return@mapNotNull null
                    if (filter == MemberFilter.Restricted || filter == MemberFilter.Kicked) return@mapNotNull null
                    ManagedMember(
                        userId = p.user_id,
                        name = name,
                        subtitle = role.label,
                        role = role,
                        avatarFile = localAvatarFile(slot, user)
                    )
                }
            }
        },
        editMemberRestriction = { userId, untilDate, remove ->
            checkActiveWrite()
            val chat = currentChat() ?: error("群组资料尚未加载。")
            check(ChatObject.canBlockUsers(chat)) { "当前没有管理成员限制的权限。" }
            val user = controller.getUser(userId) ?: error("目标用户资料未就绪。")
            if (!ChatObject.isChannel(chat)) {
                // P1-12: basic groups remove members with messages.deleteChatUser; per-user mute needs a supergroup.
                check(remove) { "普通基础群暂不支持单人禁言，升级为超级群后可使用完整权限管理。" }
                val kick = TLRPC.TL_messages_deleteChatUser().apply {
                    chat_id = chat.id
                    user_id = controller.getInputUser(user)
                }
                val kickUpdates = sendManageRequest(key, kick) as? TLRPC.Updates ?: error("移出结果异常。")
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
                sendManageRequest(key, req) as? TLRPC.Updates ?: error("权限更新结果异常。")
            } catch (_: TimeoutCancellationException) {
                error("网络超时，暂未确认是否生效，请刷新成员列表后再试。")
            }
            knownLimits[userId] = rights
            currentCoroutineContext().ensureActive()
            checkActiveWrite()
            controller.processUpdates(updates, false)
        },
        loadJoinRequests = { after ->
            val chat = currentChat() ?: error("群组资料尚未加载。")
            check(ChatObject.canAddUsers(chat)) { "当前没有审批加入申请的权限。" }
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
                    ?: error("加入申请列表格式异常。")
            } catch (_: TimeoutCancellationException) {
                error("加入申请加载超时，请重试。")
            } catch (c: CancellationException) { throw c }
            currentCoroutineContext().ensureActive()
            check(permissionIdentityValid(key)) { "账号或锁定状态已变化。" }
            controller.putUsers(res.users, false)
            res.importers.map { importer ->
                val user = controller.getUser(importer.user_id)
                JoinRequestRow(
                    userId = importer.user_id,
                    name = DialogObject.getDialogTitle(user).ifBlank { "用户 ${importer.user_id}" },
                    about = importer.about.orEmpty(),
                    date = importer.date,
                    avatarFile = localAvatarFile(slot, user)
                )
            }
        },
        handleJoinRequest = { userId, approve ->
            checkActiveWrite()
            val chat = currentChat() ?: error("群组资料尚未加载。")
            check(ChatObject.canAddUsers(chat)) { "当前没有审批加入申请的权限。" }
            val user = controller.getUser(userId) ?: error("申请人资料未就绪。")
            val req = TLRPC.TL_messages_hideChatJoinRequest().apply {
                peer = controller.getInputPeer(selection.dialogId)
                user_id = controller.getInputUser(user)
                approved = approve
            }
            val updates = sendManageRequest(key, req) as? TLRPC.Updates ?: error("审批结果异常。")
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
                    title = topic.title.orEmpty().ifBlank { "话题 #${topic.id}" },
                    pinned = topic.pinned,
                    closed = topic.closed,
                    unreadCount = topic.unread_count
                )
            }
        },
        renameTopic = { topicId, newTitle ->
            checkActiveWrite()
            val chat = currentChat() ?: error("群组资料尚未加载。")
            check(ChatObject.canManageTopics(chat)) { "当前没有管理话题的权限。" }
            val trimmed = newTitle.trim()
            check(trimmed.isNotEmpty() && trimmed.length <= 128) { "话题名称需为 1–128 个字符。" }
            val req = TL_forum.TL_messages_editForumTopic().apply {
                peer = controller.getInputPeer(selection.dialogId)
                topic_id = topicId.toInt()
                title = trimmed
                flags = flags or TLObject.FLAG_0
            }
            val updates = sendManageRequest(key, req) as? TLRPC.Updates ?: error("重命名话题结果异常。")
            currentCoroutineContext().ensureActive()
            checkActiveWrite()
            controller.processUpdates(updates, false)
            controller.topicsController.findTopic(chat.id, topicId)?.let { it.title = trimmed }
            NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.topicsDidLoaded, chat.id, true)
        },
        toggleTopicClosed = { topicId, closed ->
            checkActiveWrite()
            val chat = currentChat() ?: error("群组资料尚未加载。")
            check(ChatObject.canManageTopics(chat)) { "当前没有管理话题的权限。" }
            val req = TL_forum.TL_messages_editForumTopic().apply {
                peer = controller.getInputPeer(selection.dialogId)
                topic_id = topicId.toInt()
                this.closed = closed
                flags = flags or TLObject.FLAG_2
            }
            val updates = sendManageRequest(key, req) as? TLRPC.Updates ?: error("更新话题状态结果异常。")
            currentCoroutineContext().ensureActive()
            checkActiveWrite()
            controller.processUpdates(updates, false)
            controller.topicsController.findTopic(chat.id, topicId)?.let { it.closed = closed }
            NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.topicsDidLoaded, chat.id, true)
        },
        toggleTopicPinned = { topicId, pinned ->
            checkActiveWrite()
            val chat = currentChat() ?: error("群组资料尚未加载。")
            check(ChatObject.canManageTopics(chat)) { "当前没有管理话题的权限。" }
            val req = TL_forum.TL_messages_updatePinnedForumTopic().apply {
                peer = controller.getInputPeer(selection.dialogId)
                topic_id = topicId.toInt()
                this.pinned = pinned
            }
            val updates = sendManageRequest(key, req) as? TLRPC.Updates ?: error("置顶话题结果异常。")
            currentCoroutineContext().ensureActive()
            checkActiveWrite()
            controller.processUpdates(updates, false)
            controller.topicsController.findTopic(chat.id, topicId)?.let { it.pinned = pinned }
            NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.topicsDidLoaded, chat.id, true)
        }
    )
}

@Composable
internal fun GroupManagementScreen(
    selection: ChatSelection,
    provider: GroupManagementProvider,
    initialSection: ManageSection = ManageSection.Members,
    onChatDeleted: () -> Unit = {}
) {
    val perms = provider.permissions()
    val availableSections = remember(perms) {
        buildList {
            add(ManageSection.Members)
            add(ManageSection.Requests)
            if (perms.isForum) add(ManageSection.Topics)
            if (perms.role != ManageRole.Member) add(ManageSection.Settings)
            if (perms.canAddUsers) add(ManageSection.Invites)
        }
    }
    var section by remember(selection, initialSection) {
        mutableStateOf(if (initialSection in availableSections) initialSection else ManageSection.Members)
    }
    val scope = rememberCoroutineScope()
    var feedback by remember(selection) { mutableStateOf<String?>(null) }
    var error by remember(selection) { mutableStateOf<String?>(null) }
    var busy by remember(selection) { mutableStateOf(false) }

    // Members state
    var memberFilter by remember(selection) { mutableStateOf(MemberFilter.All) }
    var memberQuery by remember(selection) { mutableStateOf("") }
    var members by remember(selection) { mutableStateOf<List<ManagedMember>>(emptyList()) }
    var membersLoading by remember(selection) { mutableStateOf(false) }
    var membersError by remember(selection) { mutableStateOf<String?>(null) }
    var membersReload by remember(selection) { mutableIntStateOf(0) }
    var memberSheet by remember(selection) { mutableStateOf<ManagedMember?>(null) }
    var pendingMemberAction by remember(selection) { mutableStateOf<Triple<ManagedMember, String, Pair<Int, Boolean>>?>(null) }
    var membersHasMore by remember(selection) { mutableStateOf(false) }
    var membersLoadingMore by remember(selection) { mutableStateOf(false) }
    var promoteTarget by remember(selection) { mutableStateOf<ManagedMember?>(null) }
    var addMembersOpen by remember(selection) { mutableStateOf(false) }
    var createTopicOpen by remember(selection) { mutableStateOf(false) }

    // Join requests state
    var requests by remember(selection) { mutableStateOf<List<JoinRequestRow>>(emptyList()) }
    var requestsLoading by remember(selection) { mutableStateOf(false) }
    var requestsError by remember(selection) { mutableStateOf<String?>(null) }
    var requestsReload by remember(selection) { mutableIntStateOf(0) }
    var requestsHasMore by remember(selection) { mutableStateOf(false) }
    var requestsLoadingMore by remember(selection) { mutableStateOf(false) }

    // Topics state
    var topics by remember(selection) { mutableStateOf(provider.loadTopics()) }
    var renameTopicTarget by remember(selection) { mutableStateOf<ManagedTopic?>(null) }
    var renameTopicText by remember(selection) { mutableStateOf("") }

    LaunchedEffect(selection, section, memberFilter, memberQuery, membersReload, provider) {
        if (section != ManageSection.Members) return@LaunchedEffect
        // P2-A6: typing in the search box must not fire one participants request per key.
        if (memberQuery.isNotBlank()) kotlinx.coroutines.delay(300)
        membersLoading = true
        membersError = null
        try {
            val page = provider.loadMembers(memberFilter, memberQuery, 0)
            members = mergeMemberPage(emptyList(), page, 0)
            membersHasMore = page.size >= MEMBER_PAGE_SIZE
        } catch (c: CancellationException) { throw c }
        catch (e: Exception) { membersError = e.message ?: "成员加载失败，请重试。" }
        finally { membersLoading = false }
    }

    LaunchedEffect(selection, section, requestsReload, provider, perms.canAddUsers) {
        if (section != ManageSection.Requests || !perms.canAddUsers) return@LaunchedEffect
        requestsLoading = true
        requestsError = null
        try {
            val page = provider.loadJoinRequests(null)
            requests = page
            requestsHasMore = page.size >= JOIN_REQUEST_PAGE_SIZE
        } catch (c: CancellationException) { throw c }
        catch (e: Exception) { requestsError = e.message ?: "加入申请加载失败，请重试。" }
        finally { requestsLoading = false }
    }

    LaunchedEffect(selection, section, provider) {
        if (section == ManageSection.Topics) topics = provider.loadTopics()
    }

    memberSheet?.let { member ->
        AlertDialog(
            onDismissRequest = { if (!busy) memberSheet = null },
            shape = RoundedCornerShape(28.dp),
            title = { Text("管理成员：${member.name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("角色：${member.role.label}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (perms.canAddAdmins && !member.kicked && (member.role == ManageRole.Member || member.role == ManageRole.Admin)) {
                        Button(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            onClick = { memberSheet = null; promoteTarget = member }
                        ) { Text(if (member.role == ManageRole.Admin) "编辑或撤销管理员" else "设为管理员") }
                    }
                    if (perms.canBlockUsers && !member.kicked && member.role == ManageRole.Member) {
                        // Server time: with a wrong phone clock a short mute would end at once or never.
                        val nowSec = ConnectionsManager.getInstance(selection.account.slot).currentTime
                        FilledTonalButton(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            onClick = {
                                memberSheet = null
                                pendingMemberAction = Triple(member, "禁言 1 小时", (nowSec + 3600) to false)
                            }
                        ) { Text("禁言 1 小时") }
                        FilledTonalButton(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            onClick = {
                                memberSheet = null
                                pendingMemberAction = Triple(member, "禁言 24 小时", (nowSec + 86400) to false)
                            }
                        ) { Text("禁言 24 小时") }
                        FilledTonalButton(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            onClick = {
                                memberSheet = null
                                pendingMemberAction = Triple(member, "永久禁言", 0 to false)
                            }
                        ) { Text("永久禁言") }
                    }
                    if (perms.canBlockUsers && member.restricted && member.role == ManageRole.Member) {
                        val unbanLabel = if (member.kicked) "解除封禁" else "解除限制"
                        FilledTonalButton(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            onClick = {
                                memberSheet = null
                                pendingMemberAction = Triple(member, unbanLabel, -1 to false)
                            }
                        ) { Text(unbanLabel) }
                    }
                    if (perms.canBlockUsers && !member.kicked && member.role == ManageRole.Member) {
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            onClick = {
                                memberSheet = null
                                pendingMemberAction = Triple(member, "移出群组", 0 to true)
                            }
                        ) { Text("移出群组") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { memberSheet = null }) { Text(Ex.close) } }
        )
    }

    pendingMemberAction?.let { (member, label, spec) ->
        val (untilDate, remove) = spec
        AlertDialog(
            onDismissRequest = { if (!busy) pendingMemberAction = null },
            shape = RoundedCornerShape(28.dp),
            title = {
                Text(
                    "确认$label？",
                    color = if (remove) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                )
            },
            text = { Text("确定对成员「${member.name}」执行「$label」吗？") },
            confirmButton = {
                Button(
                    enabled = !busy,
                    colors = if (remove) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)
                    else ButtonDefaults.buttonColors(),
                    onClick = {
                        busy = true; error = null
                        scope.launch {
                            try {
                                provider.editMemberRestriction(member.userId, untilDate, remove)
                                feedback = "已对 ${member.name} 执行$label"
                                pendingMemberAction = null
                                membersReload++
                            } catch (c: CancellationException) { throw c }
                            catch (e: Exception) { error = e.message ?: "操作失败，请重试。"; pendingMemberAction = null }
                            finally { busy = false }
                        }
                    }
                ) { Text("确认执行") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { pendingMemberAction = null }) { Text(Ex.cancel) } }
        )
    }

    promoteTarget?.let { member ->
        PromoteAdminDialog(
            selection = selection,
            member = member,
            onDone = { msg -> feedback = msg; promoteTarget = null; membersReload++ },
            onDismiss = { promoteTarget = null }
        )
    }
    if (addMembersOpen) {
        AddMembersDialog(
            selection = selection,
            onDone = { msg -> feedback = msg; addMembersOpen = false; membersReload++ },
            onDismiss = { addMembersOpen = false }
        )
    }
    if (createTopicOpen) {
        CreateTopicDialog(
            selection = selection,
            onDone = { msg ->
                feedback = msg
                createTopicOpen = false
                scope.launch {
                    kotlinx.coroutines.delay(800)
                    topics = provider.loadTopics()
                }
            },
            onDismiss = { createTopicOpen = false }
        )
    }

    renameTopicTarget?.let { topic ->
        AlertDialog(
            onDismissRequest = { if (!busy) renameTopicTarget = null },
            shape = RoundedCornerShape(28.dp),
            title = { Text("重命名话题") },
            text = {
                OutlinedTextField(
                    value = renameTopicText,
                    onValueChange = { renameTopicText = it },
                    singleLine = true,
                    shape = RoundedCornerShape(18.dp),
                    placeholder = { Text("输入新话题名称") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = !busy && renameTopicText.trim().isNotEmpty(),
                    onClick = {
                        busy = true; error = null
                        scope.launch {
                            try {
                                provider.renameTopic(topic.id, renameTopicText.trim())
                                feedback = "话题已重命名为「${renameTopicText.trim()}」"
                                renameTopicTarget = null
                                topics = provider.loadTopics()
                            } catch (c: CancellationException) { throw c }
                            catch (e: Exception) { error = e.message ?: "重命名失败，请重试。"; renameTopicTarget = null }
                            finally { busy = false }
                        }
                    }
                ) { Text("确认保存") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { renameTopicTarget = null }) { Text(Ex.cancel) } }
        )
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Role & permission summary banner
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(ExpressiveIcons.Shield, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Text("${selection.name} · ${perms.role.label}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    PermissionBadge("封禁/禁言", perms.canBlockUsers)
                    PermissionBadge("审批申请", perms.canAddUsers)
                    if (perms.isForum) PermissionBadge("管理话题", perms.canManageTopics)
                    PermissionBadge("发布消息", perms.canPost)
                }
            }
        }

        // Section chips
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            availableSections.forEach { item ->
                FilterChip(
                    selected = section == item,
                    onClick = { section = item },
                    label = {
                        val suffix = if (item == ManageSection.Requests && requests.isNotEmpty()) " · ${requests.size}" else ""
                        Text("${item.label}$suffix")
                    },
                    shape = RoundedCornerShape(16.dp)
                )
            }
        }

        if (feedback != null || error != null) {
            val isErr = error != null
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (isErr) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
                contentColor = if (isErr) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(error ?: feedback.orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { feedback = null; error = null }) { Text(Ex.close) }
                }
            }
        }

        when (section) {
            ManageSection.Members -> {
                OutlinedTextField(
                    value = memberQuery,
                    onValueChange = { memberQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(24.dp),
                    leadingIcon = { Icon(ExpressiveIcons.Search, null, Modifier.size(18.dp)) },
                    placeholder = { Text("搜索成员姓名或用户名") }
                )
                if (perms.canAddUsers) {
                    FilledTonalButton(onClick = { addMembersOpen = true }) { Text("添加成员") }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MemberFilter.entries.forEach { f ->
                        FilterChip(
                            selected = memberFilter == f,
                            onClick = { memberFilter = f },
                            label = { Text(f.label) },
                            shape = RoundedCornerShape(14.dp)
                        )
                    }
                }
                if (membersLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                membersError?.let { err ->
                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(err, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
                            TextButton(onClick = { membersReload++ }) { Text(Ex.retry) }
                        }
                    }
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!membersLoading && members.isEmpty()) {
                        item("empty-members") {
                            Text("暂无匹配的群成员", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    items(members, key = { it.userId }) { member ->
                        val actionable = ((perms.canBlockUsers || perms.canAddAdmins) && member.role == ManageRole.Member) ||
                            (perms.canAddAdmins && member.role == ManageRole.Admin)
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth().then(
                                if (actionable) Modifier.clickable { memberSheet = member } else Modifier
                            )
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                ExpressiveAvatar(member.name, member.userId, PeerKind.User, member.avatarFile, size = 42.dp)
                                Column(Modifier.weight(1f)) {
                                    Text(member.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(member.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (actionable) {
                                    TextButton(onClick = { memberSheet = member }) { Text("管理") }
                                } else {
                                    Text(member.role.label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                    if (membersHasMore && !membersLoading) {
                        item("members-more") {
                            TextButton(
                                enabled = !membersLoadingMore,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    membersLoadingMore = true
                                    val offset = members.size
                                    scope.launch {
                                        try {
                                            val page = provider.loadMembers(memberFilter, memberQuery, offset)
                                            members = mergeMemberPage(members, page, offset)
                                            membersHasMore = page.size >= MEMBER_PAGE_SIZE
                                        } catch (c: CancellationException) { throw c }
                                        catch (e: Exception) { membersError = e.message ?: "成员加载失败，请重试。" }
                                        finally { membersLoadingMore = false }
                                    }
                                }
                            ) { Text(if (membersLoadingMore) "加载中…" else "加载更多成员") }
                        }
                    }
                }
            }

            ManageSection.Requests -> {
                if (!perms.canAddUsers) {
                    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                        Text("当前角色没有审批加入申请的权限。", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    if (requestsLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    requestsError?.let { err ->
                        Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(err, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
                                TextButton(onClick = { requestsReload++ }) { Text(Ex.retry) }
                            }
                        }
                    }
                    LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!requestsLoading && requests.isEmpty()) {
                            item("empty-requests") {
                                Text("暂无待审批的加入申请", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        items(requests, key = { it.userId }) { req ->
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        ExpressiveAvatar(req.name, req.userId, PeerKind.User, req.avatarFile, size = 40.dp)
                                        Column(Modifier.weight(1f)) {
                                            Text(req.name, style = MaterialTheme.typography.titleSmall)
                                            if (req.about.isNotBlank()) {
                                                Text(req.about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                            }
                                            if (req.date > 0) {
                                                Text("申请时间：${formatDialogTime(req.date)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                        }
                                    }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                                        OutlinedButton(
                                            enabled = !busy,
                                            onClick = {
                                                busy = true; error = null
                                                scope.launch {
                                                    try {
                                                        provider.handleJoinRequest(req.userId, false)
                                                        requests = requests.filterNot { it.userId == req.userId }
                                                        feedback = "已拒绝 ${req.name} 的加入申请"
                                                    } catch (c: CancellationException) { throw c }
                                                    catch (e: Exception) { error = e.message ?: "拒绝申请失败，已保留原记录。" }
                                                    finally { busy = false }
                                                }
                                            }
                                        ) { Text("拒绝") }
                                        Spacer(Modifier.width(8.dp))
                                        Button(
                                            enabled = !busy,
                                            onClick = {
                                                busy = true; error = null
                                                scope.launch {
                                                    try {
                                                        provider.handleJoinRequest(req.userId, true)
                                                        requests = requests.filterNot { it.userId == req.userId }
                                                        feedback = "已同意 ${req.name} 加入群组"
                                                    } catch (c: CancellationException) { throw c }
                                                    catch (e: Exception) { error = e.message ?: "同意申请失败，已保留原记录。" }
                                                    finally { busy = false }
                                                }
                                            }
                                        ) { Text("同意") }
                                    }
                                }
                            }
                        }
                        if (requestsHasMore && !requestsLoading) {
                            item("requests-more", contentType = "more") {
                                TextButton(
                                    enabled = !requestsLoadingMore,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        requestsLoadingMore = true
                                        scope.launch {
                                            try {
                                                val page = provider.loadJoinRequests(requests.lastOrNull())
                                                requests = (requests + page).distinctBy { it.userId }
                                                requestsHasMore = page.size >= JOIN_REQUEST_PAGE_SIZE
                                            } catch (c: CancellationException) { throw c }
                                            catch (e: Exception) { requestsError = e.message ?: "加入申请加载失败，请重试。" }
                                            finally { requestsLoadingMore = false }
                                        }
                                    }
                                ) { Text(if (requestsLoadingMore) "加载中…" else "加载更多申请") }
                            }
                        }
                    }
                }
            }

            ManageSection.Settings -> {
                GroupSettingsPanel(selection = selection, onDeleted = onChatDeleted, modifier = Modifier.weight(1f))
            }

            ManageSection.Invites -> {
                InviteLinksPanel(selection = selection, modifier = Modifier.weight(1f))
            }

            ManageSection.Topics -> {
                if (perms.canCreateTopic || perms.canManageTopics) {
                    FilledTonalButton(onClick = { createTopicOpen = true }) { Text("新建话题") }
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (topics.isEmpty()) {
                        item("empty-topics") {
                            Text("暂无已加载话题", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    items(topics, key = { it.id }) { topic ->
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(topic.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                                    if (topic.pinned) Text("置顶", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                    if (topic.closed) Text("已关闭", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                    if (topic.unreadCount > 0) Badge { Text(topic.unreadCount.toString()) }
                                }
                                if (perms.canManageTopics) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        TextButton(enabled = !busy, onClick = { renameTopicTarget = topic; renameTopicText = topic.title }) {
                                            Text("重命名")
                                        }
                                        TextButton(
                                            enabled = !busy,
                                            onClick = {
                                                busy = true; error = null
                                                scope.launch {
                                                    try {
                                                        provider.toggleTopicClosed(topic.id, !topic.closed)
                                                        topics = provider.loadTopics()
                                                        feedback = if (topic.closed) "已重新开放话题" else "已关闭话题"
                                                    } catch (c: CancellationException) { throw c }
                                                    catch (e: Exception) { error = e.message }
                                                    finally { busy = false }
                                                }
                                            }
                                        ) { Text(if (topic.closed) "重新开放" else "关闭话题") }
                                        TextButton(
                                            enabled = !busy,
                                            onClick = {
                                                busy = true; error = null
                                                scope.launch {
                                                    try {
                                                        provider.toggleTopicPinned(topic.id, !topic.pinned)
                                                        topics = provider.loadTopics()
                                                        feedback = if (topic.pinned) "已取消置顶话题" else "已置顶话题"
                                                    } catch (c: CancellationException) { throw c }
                                                    catch (e: Exception) { error = e.message }
                                                    finally { busy = false }
                                                }
                                            }
                                        ) { Text(if (topic.pinned) "取消置顶" else "置顶话题") }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionBadge(label: String, granted: Boolean) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (granted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Text(
            if (granted) "$label · 允许" else "$label · 仅只读",
            Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            color = if (granted) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
