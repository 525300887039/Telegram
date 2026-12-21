package org.telegram.ui.expressive

import android.content.Context
import android.os.Looper
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
    /** False for a public chat that was only opened: there is nothing to leave or to remove from the list. */
    val canLeave: Boolean = true,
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
    val openUrl: (String) -> Unit = {},
    /** P1-12: common groups with a user (messages.getCommonChats). */
    val loadCommonChats: suspend () -> List<Pair<Long, String>> = { emptyList() },
    val openChat: (Long, String) -> Unit = { _, _ -> },
    /** P1-12: read-only member list for regular members. */
    val openMembers: (() -> Unit)? = null
)

internal data class ProfileLinkSpan(val start: Int, val end: Int, val target: String)

private val PROFILE_URL_REGEX = Regex("""(?i)\b(?:https?://|tg://)[^\s<>"]+|\b(?:t\.me|telegram\.me)/[A-Za-z0-9_+/?=&%-]+""")
private val PROFILE_MENTION_REGEX = Regex("""(?<![A-Za-z0-9_@])@([A-Za-z][A-Za-z0-9_]{3,31})""")

/** P1-12: clickable spans in a profile bio — URLs, t.me links and @mentions (→ https://t.me/name). */
internal fun extractProfileLinks(text: String): List<ProfileLinkSpan> {
    val spans = ArrayList<ProfileLinkSpan>()
    PROFILE_URL_REGEX.findAll(text).forEach { m ->
        val raw = m.value.trimEnd('.', ',', ')', '!', '?', '，', '。')
        val target = if (raw.startsWith("http", true) || raw.startsWith("tg://", true)) raw else "https://$raw"
        spans.add(ProfileLinkSpan(m.range.first, m.range.first + raw.length, target))
    }
    PROFILE_MENTION_REGEX.findAll(text).forEach { m ->
        if (spans.none { m.range.first < it.end && m.range.last >= it.start }) {
            spans.add(ProfileLinkSpan(m.range.first, m.range.last + 1, "https://t.me/${m.groupValues[1]}"))
        }
    }
    return spans.sortedBy { it.start }
}

/** updateInterfaces masks that change something shown on a profile. */
private val PROFILE_UPDATE_MASK: Int
    get() = PEER_INFO_UPDATE_MASK or MessagesController.UPDATE_MASK_STATUS or MessagesController.UPDATE_MASK_CHAT_MEMBERS or
        MessagesController.UPDATE_MASK_USER_PHONE or MessagesController.UPDATE_MASK_EMOJI_STATUS

/** P1-12: loads full user / chat info + big avatar on entry and refreshes when native data arrives. */
@Composable
internal fun ProfileLiveEffect(selection: ChatSelection, onChanged: () -> Unit) {
    // Typing pulses, read/new-message counters and send states do not change anything on the profile.
    val latest = rememberUpdatedState(onChanged)
    DisposableEffect(selection) {
        val slot = selection.account.slot
        if (!selection.account.isCurrent()) return@DisposableEffect onDispose {}
        val controller = MessagesController.getInstance(slot)
        val classGuid = org.telegram.tgnet.ConnectionsManager.generateClassGuid()
        runCatching {
            val targetUserId = if (isSecretDialog(selection.dialogId)) secretChatOf(slot, selection.dialogId)?.user_id ?: 0L else selection.dialogId
            if (targetUserId > 0) {
                controller.getUser(targetUserId)?.let { user ->
                    controller.loadUserInfo(user, true, classGuid)
                    user.photo?.photo_big?.let { FileLoader.getInstance(slot).loadFile(ImageLocation.getForUser(user, ImageLocation.TYPE_BIG), user, null, FileLoader.PRIORITY_NORMAL, 1) }
                }
            } else if (!isSecretDialog(selection.dialogId)) {
                val chatId = -selection.dialogId
                controller.loadFullChat(chatId, classGuid, true)
                controller.getChat(chatId)?.let { chat ->
                    chat.photo?.photo_big?.let { FileLoader.getInstance(slot).loadFile(ImageLocation.getForChat(chat, ImageLocation.TYPE_BIG), chat, null, FileLoader.PRIORITY_NORMAL, 1) }
                }
            }
        }
        val events = intArrayOf(
            NotificationCenter.userInfoDidLoad,
            NotificationCenter.chatInfoDidLoad,
            NotificationCenter.fileLoaded,
            NotificationCenter.blockedUsersDidLoad,
            NotificationCenter.updateInterfaces,
            NotificationCenter.encryptedChatUpdated
        )
        val center = NotificationCenter.getInstance(slot)
        val obs = NotificationCenter.NotificationCenterDelegate { id, _, args ->
            if (id != NotificationCenter.updateInterfaces || isInterfaceUpdate(id, args, PROFILE_UPDATE_MASK)) latest.value()
        }
        events.forEach { center.addObserver(obs, it) }
        onDispose { events.forEach { center.removeObserver(obs, it) } }
    }
}

@Composable
private fun ProfileAboutRow(about: String, onOpenUrl: (String) -> Unit) {
    val spans = remember(about) { extractProfileLinks(about) }
    val linkColor = MaterialTheme.colorScheme.primary
    val annotated = remember(about, spans, linkColor) {
        androidx.compose.ui.text.buildAnnotatedString {
            append(about)
            spans.forEach { span ->
                addLink(
                    androidx.compose.ui.text.LinkAnnotation.Clickable(
                        "profile:${span.start}",
                        androidx.compose.ui.text.TextLinkStyles(androidx.compose.ui.text.SpanStyle(color = linkColor))
                    ) { onOpenUrl(span.target) },
                    span.start,
                    span.end
                )
            }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("简介", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(annotated, style = MaterialTheme.typography.bodyMedium)
    }
}

internal fun readNativeProfileSnapshot(selection: ChatSelection): ProfileSnapshot {
    if (!selection.account.isCurrent()) return ProfileSnapshot(selection, statusText = "会话")
    val slot = selection.account.slot
    val controller = MessagesController.getInstance(slot)
    val isSecret = isSecretDialog(selection.dialogId)
    val encChat = if (isSecret) secretChatOf(slot, selection.dialogId) else null
    val peerUserId = if (isSecret) encChat?.user_id ?: 0L else selection.dialogId
    val muted = runCatching { controller.isDialogMuted(selection.dialogId, 0) }.getOrDefault(false)
    val blocked = if (peerUserId > 0) controller.blockePeers.indexOfKey(peerUserId) >= 0 else false
    if (isSecret || selection.dialogId > 0) {
        val user = if (peerUserId > 0) controller.getUser(peerUserId) else null
        val full = if (peerUserId > 0) controller.getUserFull(peerUserId) else null
        val status = when {
            isSecret -> when (secretChatState(encChat)) {
                SecretChatState.Ready -> user?.let { runCatching { LocaleController.formatUserStatus(slot, it) }.getOrNull() }.takeIf { !it.isNullOrBlank() } ?: "端到端加密"
                SecretChatState.Waiting -> "等待对方完成密钥交换"
                SecretChatState.Discarded -> "私密聊天已结束"
                SecretChatState.Missing -> "私密聊天"
            }
            selection.kind == PeerKind.Self -> "个人云端收藏"
            user?.bot == true -> "机器人"
            else -> user?.let { runCatching { LocaleController.formatUserStatus(slot, it) }.getOrNull() }.orEmpty().ifBlank { "私聊" }
        }
        val badge = when {
            isSecret -> "端到端加密"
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
            username = UserObject.getPublicUsername(user)?.let { "@$it" }.orEmpty(),
            about = full?.about.orEmpty(),
            phone = user?.phone?.takeIf { it.isNotBlank() }?.let { "+$it" }.orEmpty(),
            commonChatsCount = full?.common_chats_count ?: 0,
            muted = muted,
            blocked = blocked || full?.blocked == true,
            canCall = (!isSecret || secretChatState(encChat) == SecretChatState.Ready) &&
                selection.kind == PeerKind.User && user != null && !user.bot && !UserObject.isDeleted(user),
            canVideoCall = (!isSecret || secretChatState(encChat) == SecretChatState.Ready) &&
                selection.kind == PeerKind.User && full?.video_calls_available == true,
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
        val username = ChatObject.getPublicUsername(chat)
        val invite = full?.exported_invite?.link?.takeIf { it.isNotBlank() } ?: username?.let { "https://t.me/$it" }.orEmpty()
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
            username = username?.let { "@$it" }.orEmpty(),
            about = full?.about.orEmpty(),
            inviteLink = invite,
            linkedChatId = linkedId,
            linkedChatTitle = linkedTitle,
            muted = muted,
            blocked = blocked,
            canCall = false,
            canManageGroup = canManage,
            canLeave = !ChatObject.isNotInChat(chat) || controller.dialogs_dict.get(selection.dialogId) != null,
            isBroadcastChannel = isBroadcast,
            highResAvatarFile = avatarBig
        )
    }
}

internal fun nativeProfileActions(
    selection: ChatSelection,
    context: Context,
    onStartCall: (video: Boolean) -> Unit,
    onSearch: () -> Unit,
    onManageGroup: () -> Unit,
    onReactionRank: () -> Unit,
    onOpenLinked: (Long, String) -> Unit,
    onJumpToMessage: (Int) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenChat: (Long, String) -> Unit = onOpenLinked,
    onOpenMembers: (() -> Unit)? = null
): ProfileActions {
    val slot = selection.account.slot
    val controller = MessagesController.getInstance(slot)
    val notifications = NotificationsController.getInstance(slot)
    val key = ChatKey(selection.account, selection.dialogId)
    val loginGeneration = controller.permissionLoginGeneration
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
            val targetUserId = if (isSecretDialog(selection.dialogId)) {
                secretChatOf(slot, selection.dialogId)?.user_id ?: 0L
            } else selection.dialogId
            check(targetUserId > 0L) { "用户信息尚未加载。" }
            if (block) controller.blockPeer(targetUserId)
            else unblockAndVerifyPeer(PermissionTarget(ChatKey(selection.account, targetUserId), loginGeneration))
        },
        leaveOrDelete = {
            checkActive()
            leaveAndDeleteDialog(selection.account, selection.dialogId, revoke = isSecretDialog(selection.dialogId))
        },
        copyText = { text -> copyTextToClipboard(context, text) },
        startCall = { video ->
            if (!permissionIdentityValid(key) || UserConfig.selectedAccount != slot) return@ProfileActions
            onStartCall(video)
        },
        openSearch = onSearch,
        openGroupManagement = onManageGroup,
        openReactionRank = onReactionRank,
        openLinkedChat = onOpenLinked,
        jumpToMessage = onJumpToMessage,
        openUrl = onOpenUrl,
        openChat = onOpenChat,
        openMembers = onOpenMembers,
        loadCommonChats = {
            checkActive()
            val targetUserId = if (isSecretDialog(selection.dialogId)) {
                secretChatOf(slot, selection.dialogId)?.user_id ?: 0L
            } else selection.dialogId
            val user = controller.getUser(targetUserId) ?: error("用户资料尚未加载。")
            val res = sendExpressiveRpc(slot, TLRPC.TL_messages_getCommonChats().apply {
                user_id = controller.getInputUser(user)
                max_id = 0
                limit = 100
            }) as? TLRPC.messages_Chats ?: error("共同群组格式异常。")
            controller.putChats(res.chats, false)
            res.chats.filter { it !is TLRPC.TL_chatForbidden && it !is TLRPC.TL_channelForbidden }
                .map { -it.id to it.title.orEmpty().ifBlank { "群组" } }
        }
    )
}

@Composable
internal fun ExpressiveProfileScreen(
    snapshot: ProfileSnapshot,
    actions: ProfileActions,
    sharedMedia: SharedMediaRepository,
    onRefresh: () -> Unit = {},
    onLeftChat: () -> Unit = {},
    listState: LazyListState = rememberLazyListState()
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
    var commonChats by remember(snapshot.selection) { mutableStateOf<List<Pair<Long, String>>?>(null) }
    var commonChatsOpen by remember(snapshot.selection) { mutableStateOf(false) }
    if (commonChatsOpen) {
        LaunchedEffect(snapshot.selection) {
            if (commonChats == null) {
                commonChats = runCatching { actions.loadCommonChats() }
                    .onFailure { error = it.message ?: "共同群组加载失败" }
                    .getOrDefault(emptyList())
            }
        }
        AlertDialog(
            onDismissRequest = { commonChatsOpen = false },
            title = { Text("共同群组") },
            text = {
                val list = commonChats
                when {
                    list == null -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    list.isEmpty() -> Text("暂无可显示的共同群组")
                    else -> Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                        list.forEach { (id, title) ->
                            Text(
                                title,
                                Modifier.fillMaxWidth().clickable { commonChatsOpen = false; actions.openChat(id, title) }.padding(vertical = 10.dp),
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { commonChatsOpen = false }) { Text(Ex.close) } }
        )
    }

    // Shared media state
    var activeTab by remember(snapshot.selection) { mutableStateOf(SharedMediaTab.Media) }
    var counts by remember(snapshot.selection) { mutableStateOf<Map<SharedMediaTab, Int>>(emptyMap()) }
    var mediaItems by remember(snapshot.selection, activeTab) { mutableStateOf<List<SharedMediaItem>>(emptyList()) }
    var nextOffsetId by remember(snapshot.selection, activeTab) { mutableIntStateOf(0) }
    var reachedEnd by remember(snapshot.selection, activeTab) { mutableStateOf(true) }
    var mediaLoading by remember(snapshot.selection, activeTab) { mutableStateOf(false) }
    var mediaError by remember(snapshot.selection, activeTab) { mutableStateOf<String?>(null) }
    var loadingMore by remember(snapshot.selection, activeTab) { mutableStateOf(false) }
    var mediaReloadEpoch by remember(snapshot.selection) { mutableIntStateOf(0) }
    val downloadingIds = remember(snapshot.selection, activeTab) { mutableStateMapOf<Int, Boolean>() }
    val profileContext = androidx.compose.ui.platform.LocalContext.current
    val isSecretProfile = isSecretDialog(snapshot.selection.dialogId)
    val exportActions = remember(snapshot.selection) {
        if (!snapshot.selection.account.isCurrent()) null
        else nativeChatMessageActions(ChatKey(snapshot.selection.account, snapshot.selection.dialogId), profileContext)
    }

    LaunchedEffect(snapshot.selection, sharedMedia) {
        if (!isSecretProfile) runCatching { sharedMedia.loadCounts() }.onSuccess { counts = it }
    }
    LaunchedEffect(snapshot.selection, activeTab, sharedMedia, mediaReloadEpoch) {
        if (isSecretProfile) {
            mediaItems = emptyList()
            reachedEnd = true
            mediaLoading = false
            return@LaunchedEffect
        }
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
    DisposableEffect(snapshot.selection, activeTab) {
        if (isSecretProfile || !snapshot.selection.account.isCurrent()) return@DisposableEffect onDispose {}
        val slot = snapshot.selection.account.slot
        val center = NotificationCenter.getInstance(slot)
        val obs = NotificationCenter.NotificationCenterDelegate { id, _, _ ->
            if (downloadingIds.isEmpty()) return@NotificationCenterDelegate
            if (id == NotificationCenter.fileLoadFailed) {
                downloadingIds.keys.toList().forEach { mid -> downloadingIds[mid] = false }
            } else if (id == NotificationCenter.fileLoaded) {
                val pending = mediaItems.filter { it.cachedFile == null && downloadingIds[it.messageId] == true }
                if (pending.isNotEmpty()) {
                    scope.launch {
                        val updated = withContext(Dispatchers.IO) {
                            mediaItems.map { item ->
                                if (item.cachedFile != null) return@map item
                                val src = item.cachedMessage?.source ?: return@map item
                                val refreshedMedia = runCatching { cachedMedia(src, slot) }.getOrNull() ?: return@map item
                                if (refreshedMedia.file == null) item
                                else item.copy(
                                    cachedFile = refreshedMedia.file,
                                    thumbFile = refreshedMedia.image ?: item.thumbFile,
                                    cachedMessage = item.cachedMessage.copy(media = refreshedMedia)
                                )
                            }
                        }
                        mediaItems = updated
                        updated.filter { it.cachedFile != null }.forEach { downloadingIds.remove(it.messageId) }
                    }
                }
            }
        }
        center.addObserver(obs, NotificationCenter.fileLoaded)
        center.addObserver(obs, NotificationCenter.fileLoadFailed)
        onDispose {
            center.removeObserver(obs, NotificationCenter.fileLoaded)
            center.removeObserver(obs, NotificationCenter.fileLoadFailed)
        }
    }

    if (avatarPreviewOpen && snapshot.highResAvatarFile != null) {
        val avatarMsg = CachedMessage(
            id = 1,
            text = snapshot.selection.name,
            date = 0,
            mine = false,
            replyable = false,
            media = CachedMedia(MediaKind.Photo, snapshot.selection.name, "", snapshot.highResAvatarFile, snapshot.highResAvatarFile)
        )
        LocalMediaViewer(listOf(avatarMsg), 1, accountSlot = snapshot.selection.account.slot) { avatarPreviewOpen = false }
    }
    viewerItem?.cachedMessage?.let { msg ->
        val chatProtected = isSecretProfile || (snapshot.selection.dialogId < 0L && snapshot.selection.account.isCurrent() &&
            MessagesController.getInstance(snapshot.selection.account.slot).getChat(-snapshot.selection.dialogId)?.noforwards == true)
        LocalMediaViewer(
            messages = listOf(msg),
            selected = msg.id,
            protectedChat = chatProtected,
            accountSlot = snapshot.selection.account.slot,
            canExport = { m -> exportActions?.canExportMedia?.invoke(m) ?: false },
            onOpenExternal = exportActions?.openExternal,
            onSaveToLocal = exportActions?.saveMedia
        ) { viewerItem = null }
    }

    dangerConfirm?.let { mode ->
        val isLeave = mode == "leave"
        AlertDialog(
            onDismissRequest = { if (!busy) dangerConfirm = null },
            shape = RoundedCornerShape(28.dp),
            title = {
                Text(
                    when (mode) {
                        "leave" -> if (isSecretProfile) "结束私密聊天？" else if (snapshot.isBroadcastChannel) "取消订阅频道？" else "退出群组？"
                        "block" -> "屏蔽此用户？"
                        else -> "解除屏蔽？"
                    },
                    color = if (mode == "unblock") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                )
            },
            text = {
                Text(
                    when (mode) {
                        "leave" -> if (isSecretProfile) "确认结束与「${snapshot.selection.name}」的私密聊天并清除对话记录？"
                        else "确认退出「${snapshot.selection.name}」？退出后将从会话列表中移除。"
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
                ) { Text(if (isLeave) (if (isSecretProfile) "确认结束" else "确认退出") else if (mode == "block") "确认屏蔽" else "确认解除") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { dangerConfirm = null }) { Text(Ex.cancel) } }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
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
                            snapshot.highResAvatarFile ?: snapshot.selection.avatarFile,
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
                        val profileSel = snapshot.selection
                        val secretEligible = remember(profileSel) {
                            profileSel.dialogId > 0 && profileSel.dialogId != profileSel.account.userId && !isSecretDialog(profileSel.dialogId) &&
                                runCatching { MessagesController.getInstance(profileSel.account.slot).getUser(profileSel.dialogId) }.getOrNull()
                                    ?.let { !it.bot && !it.deleted && !it.self } == true
                        }
                        if (secretEligible) {
                            val profileContext = androidx.compose.ui.platform.LocalContext.current
                            val startSecret = rememberSecretChatStarter(profileSel.account.slot) { encDialogId ->
                                actions.openChat(encDialogId, secretChatTitle(profileSel.account.slot, encDialogId))
                            }
                            FilledTonalButton(
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = RoundedCornerShape(18.dp),
                                onClick = { startSecret(profileContext, profileSel.dialogId) }
                            ) {
                                Text("🔒 私密聊天")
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
                        TextButton(onClick = { feedback = null; error = null }) { Text(Ex.close) }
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
                        ProfileAboutRow(snapshot.about, actions.openUrl)
                    }
                    if (snapshot.inviteLink.isNotBlank()) {
                        ProfileInfoRow("链接", snapshot.inviteLink, onClick = {
                            runCatching { actions.copyText(snapshot.inviteLink) }
                                .onSuccess { feedback = "已复制链接" }
                        })
                    }
                    if (snapshot.commonChatsCount > 0) {
                        ProfileInfoRow("共同群组", "${snapshot.commonChatsCount} 个 · 点击查看", onClick = { commonChatsOpen = true })
                    }
                    if (!snapshot.canManageGroup && !snapshot.isBroadcastChannel && snapshot.selection.dialogId < 0) {
                        actions.openMembers?.let { open ->
                            ProfileInfoRow("成员", "查看成员列表（只读）", onClick = open)
                        }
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

        if (snapshot.selection.kind != PeerKind.Self && snapshot.canLeave) {
            item("danger-card") {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (isSecretProfile) {
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                onClick = { dangerConfirm = "leave" }
                            ) {
                                Icon(ExpressiveIcons.Delete, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("结束并删除私密聊天")
                            }
                        }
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
                        } else if (!isSecretProfile) {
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
                if (!isSecretProfile) {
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
        }

        if (isSecretProfile) {
            item("media-secret-notice") {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "端到端加密私密聊天不提供云端共享媒体索引，请在对话内查看媒体消息。",
                        Modifier.padding(18.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else if (mediaLoading) {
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
                        TextButton(onClick = { mediaReloadEpoch++ }) { Text(Ex.retry) }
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
        } else if (!isSecretProfile) {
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
                        SharedItemPicture(item, snapshot.selection.account.slot)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(item.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (item.subtitle.isNotBlank()) {
                                Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (item.tab == SharedMediaTab.Media && item.cachedFile == null) {
                                Text("未下载到本机，点击「下载」可直接获取", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (item.cachedFile != null && item.cachedMessage != null) {
                            TextButton(onClick = { viewerItem = item }) { Text(Ex.view) }
                        } else if (item.tab != SharedMediaTab.Links && item.cachedMessage != null) {
                            // P2-B7: download straight from the list.
                            val requested = downloadingIds[item.messageId] == true
                            TextButton(enabled = !requested, onClick = {
                                downloadingIds[item.messageId] = true
                                runCatching { startViewerDownload(snapshot.selection.account.slot, item.cachedMessage) }
                                    .onFailure { downloadingIds[item.messageId] = false }
                            }) { Text(if (requested) "下载中" else "下载") }
                        } else if (item.tab == SharedMediaTab.Links && item.url.isNotBlank()) {
                            TextButton(onClick = { actions.openUrl(item.url) }) { Text(Ex.open) }
                        }
                        TextButton(onClick = { actions.jumpToMessage(item.messageId) }) { Text(Ex.locate) }
                    }
                }
            }
            if (!reachedEnd && nextOffsetId > 0) {
                item("media-more") {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        FilledTonalButton(
                            enabled = !loadingMore,
                            onClick = {
                                if (loadingMore) return@FilledTonalButton
                                loadingMore = true
                                val tabAtStart = activeTab
                                scope.launch {
                                    try {
                                        val page = sharedMedia.loadPage(tabAtStart, nextOffsetId, 30)
                                        val merged = withContext(Dispatchers.Default) { (mediaItems + page.items).distinctBy { it.messageId } }
                                        if (tabAtStart == activeTab) {
                                            mediaItems = merged
                                            nextOffsetId = page.nextOffsetId
                                            reachedEnd = page.reachedEnd
                                        }
                                    } catch (c: CancellationException) { throw c }
                                    catch (e: Exception) { mediaError = e.message }
                                    finally { loadingMore = false }
                                }
                            },
                            shape = RoundedCornerShape(16.dp)
                        ) { Text(if (loadingMore) "加载中…" else "加载更多${activeTab.label}") }
                    }
                }
            }
        }
    }
}

/** What a shared photo, file or link looks like: first as it came with the message, then from a small copy that is loaded for this. */
@Composable
private fun SharedItemPicture(item: SharedMediaItem, slot: Int) {
    val message = item.cachedMessage
    val media = message?.media
    val covered = media == null || media.spoiler || media.secretTtlSeconds > 0
    val size = remember(message) { if (covered) null else thumbSize(message?.source?.media) }
    val name = remember(size) { size?.let { FileLoader.getAttachFileName(it) } }
    val loaded = rememberNotificationRevision(slot, NotificationCenter.fileLoaded) { _, args -> name != null && args.firstOrNull() == name }
    val file by produceState(item.thumbFile, item.thumbFile, size, loaded) {
        value = item.thumbFile ?: size?.let { withContext(Dispatchers.IO) { runCatching { localAttachment(slot, it, FileLoader.MEDIA_DIR_IMAGE) }.getOrNull() } }
        if (value == null && message != null) ChatAutoDownloadCoordinator.requestThumb(slot, message)
    }
    val picture = rememberPicture(file.takeIf { !covered }, 0L, 160).bitmap ?: rememberInlinePreview(media?.preview.takeIf { !covered })
    if (picture != null) {
        Image(picture, contentDescription = item.title, modifier = Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.Crop)
    } else {
        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                val icon = when (item.tab) {
                    SharedMediaTab.Media -> ExpressiveIcons.Image
                    SharedMediaTab.Files -> ExpressiveIcons.File
                    SharedMediaTab.Links -> ExpressiveIcons.Search
                    SharedMediaTab.Voice -> ExpressiveIcons.Mic
                    SharedMediaTab.Music -> ExpressiveIcons.Mic
                    SharedMediaTab.Gif -> ExpressiveIcons.Video
                }
                Icon(icon, null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(20.dp))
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
