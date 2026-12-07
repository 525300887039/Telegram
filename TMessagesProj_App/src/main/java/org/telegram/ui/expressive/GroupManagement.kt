package org.telegram.ui.expressive

import android.os.Looper
import androidx.compose.foundation.clickable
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
    val isForum: Boolean = false
)

internal enum class MemberFilter(val label: String) {
    All("全部"),
    Admins("管理员"),
    Restricted("受限成员")
}

internal data class ManagedMember(
    val userId: Long,
    val name: String,
    val subtitle: String = "",
    val role: ManageRole = ManageRole.Member,
    val restricted: Boolean = false,
    val avatarFile: File? = null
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
    val loadMembers: suspend (MemberFilter, String) -> List<ManagedMember> = { _, _ -> emptyList() },
    val editMemberRestriction: suspend (Long, Int, Boolean) -> Unit = { _, _, _ -> error("不支持管理成员") }, // untilDate (0 = unban/forever per remove), remove = view_messages
    val loadJoinRequests: suspend () -> List<JoinRequestRow> = { emptyList() },
    val handleJoinRequest: suspend (Long, Boolean) -> Unit = { _, _ -> error("不支持审批申请") },
    val loadTopics: () -> List<ManagedTopic> = { emptyList() },
    val renameTopic: suspend (Long, String) -> Unit = { _, _ -> error("不支持重命名话题") },
    val toggleTopicClosed: suspend (Long, Boolean) -> Unit = { _, _ -> error("不支持开关话题") },
    val toggleTopicPinned: suspend (Long, Boolean) -> Unit = { _, _ -> error("不支持置顶话题") }
)

private suspend fun sendManageRequest(key: ChatKey, request: TLObject, timeoutMillis: Long = 20_000): TLObject {
    check(permissionIdentityValid(key)) { "账号或锁定状态已变化，请重新打开管理页。" }
    return withTimeout(timeoutMillis) {
        suspendCancellableCoroutine { continuation ->
            if (!permissionIdentityValid(key)) {
                continuation.cancel()
                return@suspendCancellableCoroutine
            }
            val manager = ConnectionsManager.getInstance(key.account.slot)
            val reqId = manager.sendRequest(request, { response, error ->
                AndroidUtilities.runOnUIThread {
                    if (continuation.isActive) {
                        if (!permissionIdentityValid(key)) {
                            continuation.cancel()
                        } else if (error != null || response == null) {
                            val detail = error?.text?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                            continuation.resumeWithException(IllegalStateException("管理请求失败$detail，请重试。"))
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

internal fun nativeGroupManagementProvider(selection: ChatSelection): GroupManagementProvider {
    val slot = selection.account.slot
    val controller = MessagesController.getInstance(slot)
    val key = ChatKey(selection.account, selection.dialogId)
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
                isForum = ChatObject.isForum(chat) && !ChatObject.isMonoForum(chat)
            )
        },
        loadMembers = { filter, query ->
            val chat = currentChat() ?: error("群组资料尚未加载。")
            if (ChatObject.isChannel(chat)) {
                val req = TLRPC.TL_channels_getParticipants().apply {
                    channel = controller.getInputChannel(chat.id)
                    this.filter = when {
                        query.isNotBlank() -> TLRPC.TL_channelParticipantsSearch().apply { q = query.trim() }
                        filter == MemberFilter.Admins -> TLRPC.TL_channelParticipantsAdmins()
                        filter == MemberFilter.Restricted -> TLRPC.TL_channelParticipantsBanned().apply { q = "" }
                        else -> TLRPC.TL_channelParticipantsRecent()
                    }
                    offset = 0
                    limit = 50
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
                    val restricted = p is TLRPC.TL_channelParticipantBanned
                    if (filter == MemberFilter.Admins && role == ManageRole.Member) return@mapNotNull null
                    if (filter == MemberFilter.Restricted && !restricted) return@mapNotNull null
                    ManagedMember(
                        userId = uid,
                        name = DialogObject.getDialogTitle(user).ifBlank { "用户 $uid" },
                        subtitle = user?.username?.takeIf { it.isNotBlank() }?.let { "@$it" }
                            ?: if (restricted) "受限成员" else role.label,
                        role = role,
                        restricted = restricted,
                        avatarFile = localAvatarFile(slot, user)
                    )
                }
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
                    if (filter == MemberFilter.Restricted) return@mapNotNull null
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
            check(ChatObject.isChannel(chat)) { "普通基础群暂不支持单人禁言，升级为超级群后可使用完整权限管理。" }
            val user = controller.getUser(userId) ?: error("目标用户资料未就绪。")
            val rights = TLRPC.TL_chatBannedRights().apply {
                if (remove) {
                    view_messages = true
                } else if (untilDate >= 0) {
                    send_messages = true
                    until_date = untilDate
                }
            }
            val req = TLRPC.TL_channels_editBanned().apply {
                channel = controller.getInputChannel(chat.id)
                participant = controller.getInputPeer(userId)
                banned_rights = rights
            }
            val updates = sendManageRequest(key, req) as? TLRPC.Updates ?: error("权限更新结果异常。")
            currentCoroutineContext().ensureActive()
            checkActiveWrite()
            controller.processUpdates(updates, false)
        },
        loadJoinRequests = {
            val chat = currentChat() ?: error("群组资料尚未加载。")
            check(ChatObject.canAddUsers(chat)) { "当前没有审批加入申请的权限。" }
            val req = TLRPC.TL_messages_getChatInviteImporters().apply {
                peer = controller.getInputPeer(selection.dialogId)
                requested = true
                limit = 30
                offset_user = TLRPC.TL_inputUserEmpty()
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
    initialSection: ManageSection = ManageSection.Members
) {
    val perms = provider.permissions()
    val availableSections = remember(perms.isForum) {
        buildList {
            add(ManageSection.Members)
            add(ManageSection.Requests)
            if (perms.isForum) add(ManageSection.Topics)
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

    // Join requests state
    var requests by remember(selection) { mutableStateOf<List<JoinRequestRow>>(emptyList()) }
    var requestsLoading by remember(selection) { mutableStateOf(false) }
    var requestsError by remember(selection) { mutableStateOf<String?>(null) }
    var requestsReload by remember(selection) { mutableIntStateOf(0) }

    // Topics state
    var topics by remember(selection) { mutableStateOf(provider.loadTopics()) }
    var renameTopicTarget by remember(selection) { mutableStateOf<ManagedTopic?>(null) }
    var renameTopicText by remember(selection) { mutableStateOf("") }

    LaunchedEffect(selection, section, memberFilter, memberQuery, membersReload, provider) {
        if (section != ManageSection.Members) return@LaunchedEffect
        membersLoading = true
        membersError = null
        try {
            members = provider.loadMembers(memberFilter, memberQuery)
        } catch (c: CancellationException) { throw c }
        catch (e: Exception) { membersError = e.message ?: "成员加载失败，请重试。" }
        finally { membersLoading = false }
    }

    LaunchedEffect(selection, section, requestsReload, provider, perms.canAddUsers) {
        if (section != ManageSection.Requests || !perms.canAddUsers) return@LaunchedEffect
        requestsLoading = true
        requestsError = null
        try {
            requests = provider.loadJoinRequests()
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
                    val nowSec = (System.currentTimeMillis() / 1000L).toInt()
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
                    if (member.restricted) {
                        FilledTonalButton(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            onClick = {
                                memberSheet = null
                                pendingMemberAction = Triple(member, "解除限制", -1 to false)
                            }
                        ) { Text("解除限制") }
                    }
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        onClick = {
                            memberSheet = null
                            pendingMemberAction = Triple(member, "移出群组", 0 to true)
                        }
                    ) { Text("移出群组") }
                }
            },
            confirmButton = { TextButton(onClick = { memberSheet = null }) { Text("关闭") } }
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
            dismissButton = { TextButton(enabled = !busy, onClick = { pendingMemberAction = null }) { Text("取消") } }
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
            dismissButton = { TextButton(enabled = !busy, onClick = { renameTopicTarget = null }) { Text("取消") } }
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
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                    TextButton(onClick = { feedback = null; error = null }) { Text("关闭") }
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
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                            TextButton(onClick = { membersReload++ }) { Text("重试") }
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
                        val actionable = perms.canBlockUsers && member.role == ManageRole.Member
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
                                TextButton(onClick = { requestsReload++ }) { Text("重试") }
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
                    }
                }
            }

            ManageSection.Topics -> {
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
