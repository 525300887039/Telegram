package org.telegram.ui.expressive

import android.app.Activity
import android.content.Context
import android.os.Looper
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.Components.voip.VoIPHelper
import java.io.File

internal data class ProfileSnapshot(
    val selection: ChatSelection,
    val statusText: String = "",
    val badge: String = "",
    val username: String = "",
    val about: String = "",
    val phone: String = "",
    val commonChatsCount: Int = 0,
    val inviteLink: String = "",
    val linkedChatId: Long = 0L,
    val linkedChatTitle: String = "",
    val muted: Boolean = false,
    val blocked: Boolean = false,
    val canCall: Boolean = false,
    val canVideoCall: Boolean = false,
    val canManageGroup: Boolean = false,
    val isBroadcastChannel: Boolean = false,
    val highResAvatarFile: File? = null
)

internal class ProfileActions(
    val toggleMute: suspend (Boolean) -> Unit = {},
    val toggleBlock: suspend (Boolean) -> Unit = {},
    val leaveOrDelete: suspend () -> Unit = {},
    val copyText: (String) -> Unit = {},
    val startCall: (Boolean) -> Unit = {},
    val openSearch: () -> Unit = {},
    val openGroupManagement: () -> Unit = {},
    val openReactionRank: () -> Unit = {},
    val openLinkedChat: (Long, String) -> Unit = { _, _ -> },
    val jumpToMessage: (Int) -> Unit = {},
    val openUrl: (String) -> Unit = {}
)

internal fun readNativeProfileSnapshot(selection: ChatSelection): ProfileSnapshot {
    if (!selection.account.isCurrent()) return ProfileSnapshot(selection, statusText = "会话")
    val slot = selection.account.slot
    val controller = MessagesController.getInstance(slot)
    val muted = runCatching { controller.isDialogMuted(selection.dialogId, 0) }.getOrDefault(false)
    val blocked = controller.blockePeers.indexOfKey(selection.dialogId) >= 0
    if (selection.dialogId > 0) {
        val user = controller.getUser(selection.dialogId)
        val full = controller.getUserFull(selection.dialogId)
        val status = if (selection.kind == PeerKind.Self) "个人云端收藏"
        else if (user?.bot == true) "机器人"
        else user?.let { runCatching { LocaleController.formatUserStatus(slot, it) }.getOrNull() }.orEmpty().ifBlank { "私聊" }
        val badge = when {
            selection.kind == PeerKind.Self -> "收藏"
            user?.verified == true -> "已认证"
            user?.bot == true -> "机器人"
            else -> ""
        }
        val avatarBig = user?.photo?.photo_big?.let { loc ->
            runCatching { FileLoader.getInstance(slot).getPathToAttach(loc, true) }.getOrNull()?.takeIf { it.isFile && it.length() > 0 }
        } ?: selection.avatarFile
        return ProfileSnapshot(
            selection = selection,
            statusText = status,
            badge = badge,
            username = user?.username?.takeIf { it.isNotBlank() }?.let { "@$it" }.orEmpty(),
            about = full?.about.orEmpty(),
            phone = user?.phone?.takeIf { it.isNotBlank() }?.let { "+$it" }.orEmpty(),
            commonChatsCount = full?.common_chats_count ?: 0,
            muted = muted,
            blocked = blocked || full?.blocked == true,
            canCall = selection.kind == PeerKind.User && user != null && !user.bot && !UserObject.isDeleted(user),
            canVideoCall = selection.kind == PeerKind.User && full?.video_calls_available == true,
            highResAvatarFile = avatarBig
        )
    } else {
        val chat = controller.getChat(-selection.dialogId)
        val full = chat?.let { controller.getChatFull(it.id) }
        val isBroadcast = chat != null && ChatObject.isChannelAndNotMegaGroup(chat)
        val isForum = chat != null && ChatObject.isForum(chat) && !ChatObject.isMonoForum(chat)
        val members = full?.participants_count?.takeIf { it > 0 } ?: chat?.participants_count ?: 0
        val online = full?.online_count ?: 0
        val status = formatChatHeaderSubtitle(
            kind = selection.kind,
            membersCount = members,
            onlineCount = online
        ).text
        val badge = when {
            chat?.verified == true -> "已认证"
            isForum -> "话题群"
            isBroadcast -> "频道"
            else -> "群组"
        }
        val linkedId = full?.linked_chat_id?.takeIf { it != 0L }?.let { -it } ?: 0L
        val linkedTitle = if (linkedId != 0L) {
            DialogObject.getDialogTitle(controller.getChat(-linkedId)).ifBlank { "关联讨论群" }
        } else ""
        val invite = full?.exported_invite?.link?.takeIf { it.isNotBlank() }
            ?: chat?.username?.takeIf { it.isNotBlank() }?.let { "https://t.me/$it" }.orEmpty()
        val canManage = chat != null && (
            chat.creator ||
                chat.admin_rights != null ||
                ChatObject.canBlockUsers(chat) ||
                ChatObject.canAddUsers(chat) ||
                ChatObject.canManageTopics(chat)
            )
        val avatarBig = chat?.photo?.photo_big?.let { loc ->
            runCatching { FileLoader.getInstance(slot).getPathToAttach(loc, true) }.getOrNull()?.takeIf { it.isFile && it.length() > 0 }
        } ?: selection.avatarFile
        return ProfileSnapshot(
            selection = selection,
            statusText = status,
            badge = badge,
            username = chat?.username?.takeIf { it.isNotBlank() }?.let { "@$it" }.orEmpty(),
            about = full?.about.orEmpty(),
            inviteLink = invite,
            linkedChatId = linkedId,
            linkedChatTitle = linkedTitle,
            muted = muted,
            blocked = blocked,
            canCall = chat != null && !isBroadcast && ChatObject.canManageCalls(chat),
            canManageGroup = canManage,
            isBroadcastChannel = isBroadcast,
            highResAvatarFile = avatarBig
        )
    }
}

internal fun nativeProfileActions(
    selection: ChatSelection,
    context: Context,
    activityProvider: () -> Activity?,
    fragment: BaseFragment,
    onSearch: () -> Unit,
    onManageGroup: () -> Unit,
    onReactionRank: () -> Unit,
    onOpenLinked: (Long, String) -> Unit,
    onJumpToMessage: (Int) -> Unit,
    onOpenUrl: (String) -> Unit
): ProfileActions {
    val slot = selection.account.slot
    val controller = MessagesController.getInstance(slot)
    val notifications = NotificationsController.getInstance(slot)
    val key = ChatKey(selection.account, selection.dialogId)
    fun checkActive() {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(permissionIdentityValid(key)) { "账号或锁定状态已变化，请重新打开资料页。" }
        check(UserConfig.selectedAccount == slot) { "请先在 Telegram 主界面切换到此账号。" }
    }
    return ProfileActions(
        toggleMute = { mute ->
            checkActive()
            notifications.muteDialog(selection.dialogId, 0, mute)
        },
        toggleBlock = { block ->
            checkActive()
            if (block) controller.blockPeer(selection.dialogId) else controller.unblockPeer(selection.dialogId)
        },
        leaveOrDelete = {
            checkActive()
            controller.deleteDialog(selection.dialogId, 0, false)
        },
        copyText = { text -> copyTextToClipboard(context, text) },
        startCall = { video ->
            val act = activityProvider() ?: return@ProfileActions
            if (!permissionIdentityValid(key) || UserConfig.selectedAccount != slot) return@ProfileActions
            if (selection.dialogId > 0) {
                val user = controller.getUser(selection.dialogId) ?: return@ProfileActions
                val full = controller.getUserFull(selection.dialogId)
                VoIPHelper.startCall(user, video, full?.video_calls_available == true, act, full, AccountInstance.getInstance(slot))
            } else {
                val chat = controller.getChat(-selection.dialogId) ?: return@ProfileActions
                VoIPHelper.startCall(chat, null, null, true, act, fragment, AccountInstance.getInstance(slot))
            }
        },
        openSearch = onSearch,
        openGroupManagement = onManageGroup,
        openReactionRank = onReactionRank,
        openLinkedChat = onOpenLinked,
        jumpToMessage = onJumpToMessage,
        openUrl = onOpenUrl
    )
}

@Composable
internal fun ExpressiveProfileScreen(
    snapshot: ProfileSnapshot,
    actions: ProfileActions,
    sharedMedia: SharedMediaRepository,
    onRefresh: () -> Unit = {},
    onLeftChat: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    var muted by remember(snapshot.selection, snapshot.muted) { mutableStateOf(snapshot.muted) }
    var blocked by remember(snapshot.selection, snapshot.blocked) { mutableStateOf(snapshot.blocked) }
    var feedback by remember(snapshot.selection) { mutableStateOf<String?>(null) }
    var error by remember(snapshot.selection) { mutableStateOf<String?>(null) }
    var busy by remember(snapshot.selection) { mutableStateOf(false) }
    var avatarPreviewOpen by remember(snapshot.selection) { mutableStateOf(false) }
    var dangerConfirm by remember(snapshot.selection) { mutableStateOf<String?>(null) }
    var viewerItem by remember(snapshot.selection) { mutableStateOf<SharedMediaItem?>(null) }

    // Shared media state
    var activeTab by remember(snapshot.selection) { mutableStateOf(SharedMediaTab.Media) }
    var counts by remember(snapshot.selection) { mutableStateOf<Map<SharedMediaTab, Int>>(emptyMap()) }
    var mediaItems by remember(snapshot.selection, activeTab) { mutableStateOf<List<SharedMediaItem>>(emptyList()) }
    var nextOffsetId by remember(snapshot.selection, activeTab) { mutableIntStateOf(0) }
    var reachedEnd by remember(snapshot.selection, activeTab) { mutableStateOf(true) }
    var mediaLoading by remember(snapshot.selection, activeTab) { mutableStateOf(false) }
    var mediaError by remember(snapshot.selection, activeTab) { mutableStateOf<String?>(null) }
    var mediaReloadEpoch by remember(snapshot.selection) { mutableIntStateOf(0) }

    LaunchedEffect(snapshot.selection, sharedMedia) {
        runCatching { sharedMedia.loadCounts() }.onSuccess { counts = it }
    }
    LaunchedEffect(snapshot.selection, activeTab, sharedMedia, mediaReloadEpoch) {
        mediaLoading = true
        mediaError = null
        try {
            val page = sharedMedia.loadPage(activeTab, 0, 30)
            mediaItems = page.items
            nextOffsetId = page.nextOffsetId
            reachedEnd = page.reachedEnd
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            mediaError = e.message ?: "共享媒体加载失败，请重试。"
        } finally {
            mediaLoading = false
        }
    }

    if (avatarPreviewOpen && snapshot.highResAvatarFile != null) {
        val avatarMsg = CachedMessage(
            id = 1,
            text = snapshot.selection.name,
            date = 0,
            mine = false,
            replyable = false,
            media = CachedMedia("图片", snapshot.selection.name, "", snapshot.highResAvatarFile, snapshot.highResAvatarFile)
        )
        LocalMediaViewer(listOf(avatarMsg), 1) { avatarPreviewOpen = false }
    }
    viewerItem?.cachedMessage?.let { msg ->
        LocalMediaViewer(listOf(msg), msg.id) { viewerItem = null }
    }

    dangerConfirm?.let { mode ->
        val isLeave = mode == "leave"
        AlertDialog(
            onDismissRequest = { if (!busy) dangerConfirm = null },
            shape = RoundedCornerShape(28.dp),
            title = {
                Text(
                    when (mode) {
                        "leave" -> if (snapshot.isBroadcastChannel) "取消订阅频道？" else "退出群组？"
                        "block" -> "屏蔽此用户？"
                        else -> "解除屏蔽？"
                    },
                    color = if (mode == "unblock") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                )
            },
            text = {
                Text(
                    when (mode) {
                        "leave" -> "确认退出「${snapshot.selection.name}」？退出后将从会话列表中移除。"
                        "block" -> "屏蔽后对方将无法向你发送消息。"
                        else -> "解除屏蔽后对方可恢复与你联系。"
                    }
                )
            },
            confirmButton = {
                Button(
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (mode == "unblock") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        contentColor = if (mode == "unblock") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onError
                    ),
                    onClick = {
                        busy = true; error = null
                        scope.launch {
                            try {
                                if (isLeave) {
                                    actions.leaveOrDelete()
                                    dangerConfirm = null
                                    onLeftChat()
                                } else {
                                    val nextBlock = mode == "block"
                                    actions.toggleBlock(nextBlock)
                                    blocked = nextBlock
                                    feedback = if (nextBlock) "已屏蔽该用户" else "已解除屏蔽"
                                    dangerConfirm = null
                                    onRefresh()
                                }
                            } catch (c: CancellationException) { throw c }
                            catch (e: Exception) { error = e.message; dangerConfirm = null }
                            finally { busy = false }
                        }
                    }
                ) { Text(if (isLeave) "确认退出" else if (mode == "block") "确认屏蔽" else "确认解除") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { dangerConfirm = null }) { Text("取消") } }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item("hero") {
            Surface(
                shape = RoundedCornerShape(26.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        Modifier.then(
                            if (snapshot.highResAvatarFile != null) Modifier.clickable(onClickLabel = "查看大图头像") { avatarPreviewOpen = true }
                            else Modifier
                        )
                    ) {
                        ExpressiveAvatar(
                            snapshot.selection.name,
                            snapshot.selection.dialogId,
                            snapshot.selection.kind,
                            snapshot.selection.avatarFile,
                            size = 76.dp
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            snapshot.selection.name,
                            style = MaterialTheme.typography.headlineSmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (snapshot.badge.isNotBlank()) {
                            Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                                Text(
                                    snapshot.badge,
                                    Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        }
                    }
                    if (snapshot.statusText.isNotBlank()) {
                        Text(snapshot.statusText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    FlowRow(
                        Modifier.fillMaxWidth().padding(top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(
                            enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp),
                            shape = RoundedCornerShape(18.dp),
                            onClick = {
                                busy = true; error = null
                                scope.launch {
                                    try {
                                        val nextMuted = !muted
                                        actions.toggleMute(nextMuted)
                                        muted = nextMuted
                                        feedback = if (nextMuted) "已静音通知" else "已开启通知"
                                        onRefresh()
                                    } catch (c: CancellationException) { throw c }
                                    catch (e: Exception) { error = e.message }
                                    finally { busy = false }
                                }
                            }
                        ) {
                            Icon(if (muted) ExpressiveIcons.Unmute else ExpressiveIcons.Mute, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (muted) "取消静音" else "静音")
                        }
                        FilledTonalButton(
                            modifier = Modifier.heightIn(min = 48.dp),
                            shape = RoundedCornerShape(18.dp),
                            onClick = actions.openSearch
                        ) {
                            Icon(ExpressiveIcons.Search, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("搜索消息")
                        }
                        if (snapshot.canCall) {
                            FilledTonalButton(
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = RoundedCornerShape(18.dp),
                                onClick = { actions.startCall(false) }
                            ) {
                                Icon(ExpressiveIcons.Phone, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("语音通话")
                            }
                        }
                        if (snapshot.canVideoCall) {
                            FilledTonalButton(
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = RoundedCornerShape(18.dp),
                                onClick = { actions.startCall(true) }
                            ) {
                                Icon(ExpressiveIcons.Video, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("视频通话")
                            }
                        }
                        if (snapshot.canManageGroup) {
                            FilledTonalButton(
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = RoundedCornerShape(18.dp),
                                onClick = actions.openGroupManagement
                            ) {
                                Icon(ExpressiveIcons.Shield, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("群管理")
                            }
                        }
                        if (snapshot.isBroadcastChannel) {
                            FilledTonalButton(
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = RoundedCornerShape(18.dp),
                                onClick = actions.openReactionRank
                            ) {
                                Icon(ExpressiveIcons.Trophy, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Reaction 排行")
                            }
                        }
                    }
                }
            }
        }

        if (feedback != null || error != null) {
            item("status-banner") {
                val isErr = error != null
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (isErr) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = if (isErr) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(error ?: feedback.orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { feedback = null; error = null }) { Text("关闭") }
                    }
                }
            }
        }

        item("info-card") {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("基础资料", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    if (snapshot.username.isNotBlank()) {
                        ProfileInfoRow("用户名", snapshot.username, onClick = {
                            runCatching { actions.copyText(snapshot.username) }
                                .onSuccess { feedback = "已复制 ${snapshot.username}" }
                        })
                    }
                    if (snapshot.phone.isNotBlank()) {
                        ProfileInfoRow("手机号", snapshot.phone, onClick = {
                            runCatching { actions.copyText(snapshot.phone) }
                                .onSuccess { feedback = "已复制手机号" }
                        })
                    }
                    if (snapshot.about.isNotBlank()) {
                        ProfileInfoRow("简介", snapshot.about)
                    }
                    if (snapshot.inviteLink.isNotBlank()) {
                        ProfileInfoRow("链接", snapshot.inviteLink, onClick = {
                            runCatching { actions.copyText(snapshot.inviteLink) }
                                .onSuccess { feedback = "已复制链接" }
                        })
                    }
                    if (snapshot.commonChatsCount > 0) {
                        ProfileInfoRow("共同群组", "${snapshot.commonChatsCount} 个")
                    }
                    if (snapshot.linkedChatId != 0L) {
                        FilledTonalButton(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = RoundedCornerShape(16.dp),
                            onClick = { actions.openLinkedChat(snapshot.linkedChatId, snapshot.linkedChatTitle) }
                        ) {
                            Icon(ExpressiveIcons.Comment, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("进入关联讨论群：${snapshot.linkedChatTitle}")
                        }
                    }
                    if (snapshot.username.isBlank() && snapshot.phone.isBlank() && snapshot.about.isBlank() &&
                        snapshot.inviteLink.isBlank() && snapshot.commonChatsCount == 0 && snapshot.linkedChatId == 0L) {
                        Text("暂无更多公开资料", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        if (snapshot.selection.kind != PeerKind.Self) {
            item("danger-card") {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (snapshot.selection.kind == PeerKind.User) {
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = if (blocked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                                ),
                                onClick = { dangerConfirm = if (blocked) "unblock" else "block" }
                            ) {
                                Icon(ExpressiveIcons.Block, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (blocked) "解除屏蔽" else "屏蔽用户")
                            }
                        } else {
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                onClick = { dangerConfirm = "leave" }
                            ) {
                                Icon(ExpressiveIcons.Delete, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (snapshot.isBroadcastChannel) "取消订阅频道" else "退出群组")
                            }
                        }
                    }
                }
            }
        }

        item("shared-media-header") {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("共享媒体", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SharedMediaTab.entries.forEach { tab ->
                        val c = counts[tab]
                        val label = if (c != null && c > 0) "${tab.label} · $c" else tab.label
                        FilterChip(
                            selected = activeTab == tab,
                            onClick = { activeTab = tab },
                            label = { Text(label) },
                            shape = RoundedCornerShape(14.dp)
                        )
                    }
                }
            }
        }

        if (mediaLoading) {
            item("media-loading") {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("正在加载${activeTab.label}…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        } else if (mediaError != null) {
            item("media-error") {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(mediaError.orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { mediaReloadEpoch++ }) { Text("重试") }
                    }
                }
            }
        } else if (mediaItems.isEmpty()) {
            item("media-empty") {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "暂无共享${activeTab.label}",
                        Modifier.padding(18.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(mediaItems, key = { "${it.tab}:${it.messageId}" }) { item ->
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val thumbBitmap by produceState<android.graphics.Bitmap?>(null, item.thumbFile) {
                            value = item.thumbFile?.let { file ->
                                withContext(Dispatchers.IO) { runCatching { decodeCachedImage(file, 160) }.getOrNull() }
                            }
                        }
                        if (thumbBitmap != null) {
                            Image(
                                thumbBitmap!!.asImageBitmap(),
                                contentDescription = item.title,
                                modifier = Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)),
                                contentScale = ContentScale.Crop
                            )
                        } else {
                            Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                                    val icon = when (item.tab) {
                                        SharedMediaTab.Media -> ExpressiveIcons.Image
                                        SharedMediaTab.Files -> ExpressiveIcons.File
                                        SharedMediaTab.Links -> ExpressiveIcons.Search
                                        SharedMediaTab.Voice -> ExpressiveIcons.Mic
                                    }
                                    Icon(icon, null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(20.dp))
                                }
                            }
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(item.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (item.subtitle.isNotBlank()) {
                                Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (item.tab == SharedMediaTab.Media && item.cachedFile == null) {
                                Text("未下载到本机（定位原消息后可手动下载）", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (item.cachedFile != null && item.cachedMessage != null) {
                            TextButton(onClick = { viewerItem = item }) { Text("查看") }
                        } else if (item.tab == SharedMediaTab.Links && item.url.isNotBlank()) {
                            TextButton(onClick = { actions.openUrl(item.url) }) { Text("打开") }
                        }
                        TextButton(onClick = { actions.jumpToMessage(item.messageId) }) { Text("定位") }
                    }
                }
            }
            if (!reachedEnd && nextOffsetId > 0) {
                item("media-more") {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        FilledTonalButton(
                            onClick = {
                                scope.launch {
                                    try {
                                        val page = sharedMedia.loadPage(activeTab, nextOffsetId, 30)
                                        mediaItems = (mediaItems + page.items).distinctBy { it.messageId }
                                        nextOffsetId = page.nextOffsetId
                                        reachedEnd = page.reachedEnd
                                    } catch (c: CancellationException) { throw c }
                                    catch (e: Exception) { mediaError = e.message }
                                }
                            },
                            shape = RoundedCornerShape(16.dp)
                        ) { Text("加载更多${activeTab.label}") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileInfoRow(label: String, value: String, onClick: (() -> Unit)? = null) {
    Column(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
