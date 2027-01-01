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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
    /** Whether there is a chat with them in which something can be written or read. */
    val canOpenChat: Boolean = true,
    val canStartSecretChat: Boolean = false,
    val canManageGroup: Boolean = false,
    /** Who is there, for those who do not manage it. */
    val canSeeMembers: Boolean = false,
    /** False for a public chat that was only opened: there is nothing to leave or to remove from the list. */
    val canLeave: Boolean = true,
    val isBroadcastChannel: Boolean = false,
    /** What is shared there must not leave the app. */
    val protectedContent: Boolean = false,
    val highResAvatarFile: File? = null
)

internal class ProfileActions(
    /** Goes to the chat with whoever this is about. Null where the page was opened from there. */
    val openThisChat: (() -> Unit)? = null,
    val toggleMute: suspend (Boolean) -> Unit = {},
    val toggleBlock: suspend (Boolean) -> Unit = {},
    val leaveOrDelete: suspend () -> Unit = {},
    val startCall: (Boolean) -> Unit = {},
    val openSearch: () -> Unit = {},
    val openGroupManagement: () -> Unit = {},
    val openReactionRank: () -> Unit = {},
    val jumpToMessage: (Int) -> Unit = {},
    val openUrl: (String) -> Unit = {},
    /** P1-12: common groups with a user (messages.getCommonChats). */
    val loadCommonChats: suspend () -> List<Pair<Long, String>> = { emptyList() },
    val openChat: (Long, String) -> Unit = { _, _ -> }
)

internal data class ProfileLinkSpan(val start: Int, val end: Int, val target: String)

private val PROFILE_URL_REGEX = Regex("""(?i)\b(?:https?://|tg://)[^\s<>"]+|\b(?:t\.me|telegram\.me)/[A-Za-z0-9_+/?=&%-]+""")
private val PROFILE_MENTION_REGEX = Regex("""(?<![A-Za-z0-9_@])@([A-Za-z][A-Za-z0-9_]{3,31})""")

/** P1-12: clickable spans in a profile bio — URLs, t.me links and @mentions (→ https://t.me/name). */
internal fun extractProfileLinks(text: String): List<ProfileLinkSpan> {
    val spans = ArrayList<ProfileLinkSpan>()
    PROFILE_URL_REGEX.findAll(text).forEach { m ->
        val raw = m.value.trimEnd('.', ',', ')', '!', '?', '，', '。')
        val target = if (raw.startsWith("http", true) || raw.startsWith("tg://", true)) raw else "https://${raw}"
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
    val latest = rememberUpdatedState(onChanged)
    DisposableEffect(selection) {
        val slot = selection.account.slot
        if (!selection.account.isCurrent()) return@DisposableEffect onDispose {}
        val controller = MessagesController.getInstance(slot)
        val classGuid = org.telegram.tgnet.ConnectionsManager.generateClassGuid()
        val peerId = if (isSecretDialog(selection.dialogId)) secretChatOf(slot, selection.dialogId)?.user_id ?: 0L else selection.dialogId
        fun user() = if (peerId > 0) controller.getUser(peerId) else null
        fun chat() = if (peerId < 0) controller.getChat(-peerId) else null
        runCatching {
            user()?.let { user ->
                controller.loadUserInfo(user, true, classGuid)
                user.photo?.photo_big?.let { FileLoader.getInstance(slot).loadFile(ImageLocation.getForUser(user, ImageLocation.TYPE_BIG), user, null, FileLoader.PRIORITY_NORMAL, 1) }
            }
            if (peerId < 0) controller.loadFullChat(-peerId, classGuid, true)
            chat()?.let { chat ->
                chat.photo?.photo_big?.let { FileLoader.getInstance(slot).loadFile(ImageLocation.getForChat(chat, ImageLocation.TYPE_BIG), chat, null, FileLoader.PRIORITY_NORMAL, 1) }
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
            val matters = when (id) {
                // Typing pulses, read/new-message counters and send states do not change anything on the profile.
                NotificationCenter.updateInterfaces -> isInterfaceUpdate(id, args, PROFILE_UPDATE_MASK)
                // The pictures below load by themselves.
                NotificationCenter.fileLoaded -> (user()?.photo?.photo_big ?: chat()?.photo?.photo_big)?.let { FileLoader.getAttachFileName(it) == args.firstOrNull() } == true
                else -> true
            }
            if (matters) latest.value()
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
        buildAnnotatedString {
            append(about)
            spans.forEach { span ->
                addLink(
                    LinkAnnotation.Clickable(
                        "profile:${span.start}",
                        TextLinkStyles(SpanStyle(color = linkColor))
                    ) { onOpenUrl(span.target) },
                    span.start,
                    span.end
                )
            }
        }
    }
    Text(annotated, Modifier.fillMaxWidth().padding(vertical = 6.dp), style = MaterialTheme.typography.bodyMedium)
}

internal fun readNativeProfileSnapshot(selection: ChatSelection): ProfileSnapshot {
    if (!selection.account.isCurrent()) return ProfileSnapshot(selection, statusText = ExProfile.chat)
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
                SecretChatState.Ready -> user?.let { runCatching { LocaleController.formatUserStatus(slot, it) }.getOrNull() }.takeIf { !it.isNullOrBlank() } ?: ExProfile.endToEndEncrypted
                SecretChatState.Waiting -> ExProfile.waitingForKeyExchange
                SecretChatState.Discarded -> ExProfile.secretChatEnded
                SecretChatState.Missing -> Ex.secretChat
            }
            selection.kind == PeerKind.Self -> ""
            user?.bot == true -> ExChat.bot
            else -> user?.let { runCatching { LocaleController.formatUserStatus(slot, it) }.getOrNull() }.orEmpty()
        }
        val badge = when {
            isSecret -> ExProfile.endToEndEncrypted
            user?.verified == true -> ExProfile.verified
            else -> ""
        }
        // A service only tells something, and nobody reads an answer.
        val person = selection.kind == PeerKind.User && !UserObject.isDeleted(user) && !UserObject.isService(peerUserId) && !UserObject.isReplyUser(peerUserId)
        val avatarBig = user?.photo?.photo_big?.let { loc ->
            runCatching { FileLoader.getInstance(slot).getPathToAttach(loc, true) }.getOrNull()?.takeIf { it.isFile && it.length() > 0 }
        } ?: selection.avatarFile
        return ProfileSnapshot(
            selection = selection,
            statusText = status,
            badge = badge,
            username = UserObject.getPublicUsername(user)?.let { "@${it}" }.orEmpty(),
            about = full?.about.orEmpty(),
            phone = user?.phone?.takeIf { it.isNotBlank() }?.let { "+${it}" }.orEmpty(),
            commonChatsCount = full?.common_chats_count ?: 0,
            muted = muted,
            blocked = blocked || full?.blocked == true,
            canCall = (!isSecret || secretChatState(encChat) == SecretChatState.Ready) &&
                selection.kind == PeerKind.User && user != null && !user.bot && !UserObject.isDeleted(user),
            canVideoCall = (!isSecret || secretChatState(encChat) == SecretChatState.Ready) &&
                selection.kind == PeerKind.User && full?.video_calls_available == true,
            canOpenChat = person && (!isSecret || secretChatState(encChat) != SecretChatState.Discarded),
            canStartSecretChat = person && !isSecret && user?.bot == false && !user.self,
            protectedContent = isSecret,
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
            chat?.verified == true -> ExProfile.verified
            isForum -> ExProfile.forum
            else -> ""
        }
        val linkedId = full?.linked_chat_id?.takeIf { it != 0L }?.let { -it } ?: 0L
        val linkedTitle = if (linkedId != 0L) {
            DialogObject.getDialogTitle(controller.getChat(-linkedId)).ifBlank { ExProfile.linkedDiscussionGroup }
        } else ""
        val username = ChatObject.getPublicUsername(chat)
        val invite = username?.let { "https://t.me/${it}" } ?: full?.exported_invite?.link.orEmpty()
        val avatarBig = chat?.photo?.photo_big?.let { loc ->
            runCatching { FileLoader.getInstance(slot).getPathToAttach(loc, true) }.getOrNull()?.takeIf { it.isFile && it.length() > 0 }
        } ?: selection.avatarFile
        return ProfileSnapshot(
            selection = selection,
            statusText = status,
            badge = badge,
            username = username?.let { "@${it}" }.orEmpty(),
            about = full?.about.orEmpty(),
            inviteLink = invite,
            linkedChatId = linkedId,
            linkedChatTitle = linkedTitle,
            muted = muted,
            blocked = blocked,
            canCall = false,
            canOpenChat = !ChatObject.isKickedFromChat(chat),
            canManageGroup = ChatObject.hasAdminRights(chat),
            canSeeMembers = chat != null && !isBroadcast && full?.participants_hidden != true,
            canLeave = !ChatObject.isNotInChat(chat) || controller.dialogs_dict.get(selection.dialogId) != null,
            isBroadcastChannel = isBroadcast,
            protectedContent = chat?.noforwards == true,
            highResAvatarFile = avatarBig
        )
    }
}

internal fun nativeProfileActions(
    selection: ChatSelection,
    onOpenThisChat: (() -> Unit)?,
    onStartCall: (video: Boolean) -> Unit,
    onSearch: () -> Unit,
    onManageGroup: () -> Unit,
    onReactionRank: () -> Unit,
    onJumpToMessage: (Int) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenChat: (Long, String) -> Unit
): ProfileActions {
    val slot = selection.account.slot
    val controller = MessagesController.getInstance(slot)
    val notifications = NotificationsController.getInstance(slot)
    val key = ChatKey(selection.account, selection.dialogId)
    val loginGeneration = controller.permissionLoginGeneration
    fun checkActive() {
        check(Looper.myLooper() == Looper.getMainLooper())
        check(permissionIdentityValid(key)) { ExProfile.accountOrLockStateChangedPlease }
        check(UserConfig.selectedAccount == slot) { ExProfile.pleaseSwitchToThisAccountIn }
    }
    return ProfileActions(
        openThisChat = onOpenThisChat,
        toggleMute = { mute ->
            checkActive()
            notifications.muteDialog(selection.dialogId, 0, mute)
        },
        toggleBlock = { block ->
            checkActive()
            val targetUserId = if (isSecretDialog(selection.dialogId)) {
                secretChatOf(slot, selection.dialogId)?.user_id ?: 0L
            } else selection.dialogId
            check(targetUserId > 0L) { ExProfile.userInfoIsnTLoadedYet }
            if (block) controller.blockPeer(targetUserId)
            else unblockAndVerifyPeer(PermissionTarget(ChatKey(selection.account, targetUserId), loginGeneration))
        },
        leaveOrDelete = {
            checkActive()
            leaveAndDeleteDialog(selection.account, selection.dialogId, revoke = isSecretDialog(selection.dialogId))
        },
        startCall = { video ->
            if (!permissionIdentityValid(key) || UserConfig.selectedAccount != slot) return@ProfileActions
            onStartCall(video)
        },
        openSearch = onSearch,
        openGroupManagement = onManageGroup,
        openReactionRank = onReactionRank,
        jumpToMessage = onJumpToMessage,
        openUrl = onOpenUrl,
        openChat = onOpenChat,
        loadCommonChats = {
            checkActive()
            val targetUserId = if (isSecretDialog(selection.dialogId)) {
                secretChatOf(slot, selection.dialogId)?.user_id ?: 0L
            } else selection.dialogId
            val user = controller.getUser(targetUserId) ?: error(ExProfile.userInfoIsNotLoadedYet)
            val res = sendExpressiveRpc(slot, TLRPC.TL_messages_getCommonChats().apply {
                user_id = controller.getInputUser(user)
                max_id = 0
                limit = 100
            }) as? TLRPC.messages_Chats ?: error(ExProfile.invalidGroupsInCommonResponse)
            controller.putChats(res.chats, false)
            res.chats.filter { it !is TLRPC.TL_chatForbidden && it !is TLRPC.TL_channelForbidden }
                .map { -it.id to it.title.orEmpty().ifBlank { ExSettings.group } }
        }
    )
}

/** What is asked about before it is done. */
private enum class ProfileQuestion { Leave, Block }

@Composable
internal fun ExpressiveProfileScreen(
    snapshot: ProfileSnapshot,
    actions: ProfileActions,
    sharedMedia: SharedMediaRepository,
    onRefresh: () -> Unit = {},
    onLeftChat: () -> Unit = {},
    visit: ProfileVisit = rememberInPage("profile") { ProfileVisit() }
) {
    val selection = snapshot.selection
    val slot = selection.account.slot
    val secret = isSecretDialog(selection.dialogId)
    val context = LocalContext.current
    val task = rememberPageTask()
    var question by remember { mutableStateOf<ProfileQuestion?>(null) }
    var avatarOpen by remember { mutableStateOf(false) }
    var commonChatsOpen by remember { mutableStateOf(false) }
    // What is changed here shows at once.
    var muted by remember(snapshot.muted) { mutableStateOf(snapshot.muted) }
    var blocked by remember(snapshot.blocked) { mutableStateOf(snapshot.blocked) }
    fun block(next: Boolean) = task.run(if (next) ExProfile.couldnTBlock else ExSettings.couldnTUnblock) {
        actions.toggleBlock(next)
        blocked = next
        onRefresh()
        null
    }
    val startSecret = if (!snapshot.canStartSecretChat) null else rememberSecretChatStarter(slot) { id -> actions.openChat(id, secretChatTitle(slot, id)) }

    Column(Modifier.fillMaxSize()) {
        ProfileMenu(
            snapshot, blocked, enabled = !task.busy,
            onSecretChat = startSecret?.let { start -> { start(context, selection.dialogId) } },
            onBlock = { if (blocked) block(false) else question = ProfileQuestion.Block },
            onLeave = { question = ProfileQuestion.Leave }
        )
        SharedMediaPane(
            selection, sharedMedia.takeIf { !secret }, visit, snapshot.protectedContent, task,
            onShowInChat = actions.jumpToMessage, onOpenUrl = actions.openUrl, modifier = Modifier.weight(1f)
        ) {
            Column(Modifier.padding(horizontal = PAGE_EDGE, vertical = 8.dp), Arrangement.spacedBy(12.dp)) {
                ProfileName(snapshot, if (blocked) ExProfile.blocked else snapshot.statusText) { avatarOpen = true }
                ProfileButtons(snapshot, actions, muted, enabled = !task.busy) {
                    val next = !muted
                    task.run(if (next) ExProfile.couldnTMute else ExProfile.couldnTUnmute) {
                        actions.toggleMute(next)
                        muted = next
                        onRefresh()
                        null
                    }
                }
                ProfileFacts(snapshot, actions, onCopy = { task.copy(context, it) }, onCommonChats = { commonChatsOpen = true })
            }
        }
        PageTaskNote(task)
    }

    if (commonChatsOpen) CommonChatsWindow(actions) { commonChatsOpen = false }
    if (avatarOpen && snapshot.highResAvatarFile != null) {
        val picture = CachedMedia(MediaKind.Photo, selection.name, "", snapshot.highResAvatarFile, snapshot.highResAvatarFile)
        LocalMediaViewer(listOf(CachedMessage(id = 1, text = selection.name, date = 0, mine = false, replyable = false, media = picture)), 1, accountSlot = slot) { avatarOpen = false }
    }
    when (question) {
        ProfileQuestion.Leave -> AskDialog(
            title = if (secret) ExProfile.endSecretChatWith(selection.name) else ExProfile.leave2(selection.name),
            action = if (secret) ExProfile.endDelete else ExProfile.leave,
            onAction = {
                question = null
                task.run(if (secret) ExProfile.couldnTEndChat else ExProfile.couldnTLeave) { actions.leaveOrDelete(); onLeftChat(); null }
            },
            onDismiss = { question = null },
            dangerous = true
        ) { Text(if (secret) ExProfile.chatHistoryWillAlsoBeDeleted else ExProfile.itWillBeRemovedFromYour) }
        ProfileQuestion.Block -> AskDialog(
            title = ExProfile.block2(selection.name),
            action = ExProfile.block,
            onAction = { question = null; block(true) },
            onDismiss = { question = null },
            dangerous = true
        ) { Text(ExProfile.thisUserWillNoLongerBe) }
        null -> Unit
    }
}

/** What is done with a chat only now and then. */
@Composable
private fun ProfileMenu(snapshot: ProfileSnapshot, blocked: Boolean, enabled: Boolean, onSecretChat: (() -> Unit)?, onBlock: () -> Unit, onLeave: () -> Unit) {
    val secret = isSecretDialog(snapshot.selection.dialogId)
    val person = snapshot.selection.kind == PeerKind.User
    val leave = when {
        secret -> ExProfile.endDeleteSecretChat
        person || snapshot.selection.kind == PeerKind.Self || !snapshot.canLeave -> null
        else -> if (snapshot.isBroadcastChannel) ExProfile.leaveChannel else ExProfile.leaveGroup
    }
    if (!person && leave == null) return
    var open by remember { mutableStateOf(false) }
    @Composable
    fun Entry(icon: ImageVector, label: String, danger: Boolean = false, onClick: () -> Unit) {
        val red = MaterialTheme.colorScheme.error
        DropdownMenuItem(
            text = { Text(label) }, leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp)) },
            onClick = { open = false; onClick() }, enabled = enabled,
            colors = if (danger) MenuDefaults.itemColors(textColor = red, leadingIconColor = red) else MenuDefaults.itemColors()
        )
    }
    ChatBarTools {
        Box {
            BarButton(ExpressiveIcons.MoreVert, ExProfile.moreActions) { open = true }
            PageMenu(open, { open = false }) {
                if (onSecretChat != null) Entry(ExpressiveIcons.Shield, Ex.secretChat, onClick = onSecretChat)
                if (person) Entry(ExpressiveIcons.Block, if (blocked) ExSettings.unblock else ExProfile.blockUser, danger = !blocked, onClick = onBlock)
                if (leave != null) Entry(ExpressiveIcons.Delete, leave, danger = true, onClick = onLeave)
            }
        }
    }
}

@Composable
private fun ProfileName(snapshot: ProfileSnapshot, status: String, onAvatar: () -> Unit) = Row(
    Modifier.fillMaxWidth(), Arrangement.spacedBy(14.dp), Alignment.CenterVertically
) {
    val selection = snapshot.selection
    Box(if (snapshot.highResAvatarFile == null) Modifier else Modifier.clickable(onClickLabel = ExProfile.viewFullProfilePhoto, onClick = onAvatar)) {
        ExpressiveAvatar(selection.name, selection.dialogId, selection.kind, snapshot.highResAvatarFile ?: selection.avatarFile, size = 64.dp)
    }
    Column(Modifier.weight(1f)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(selection.name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (snapshot.badge.isNotBlank()) Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                Text(snapshot.badge, Modifier.padding(horizontal = 8.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall)
            }
        }
        if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** What a profile is mostly opened for, in one line. */
@Composable
private fun ProfileButtons(snapshot: ProfileSnapshot, actions: ProfileActions, muted: Boolean, enabled: Boolean, onMute: () -> Unit) = Row(
    Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)
) {
    val open = actions.openThisChat.takeIf { snapshot.canOpenChat }
    if (open != null) ProfileButton(ExpressiveIcons.Chat, if (snapshot.selection.kind == PeerKind.User) ExProfile.message else Ex.open, first = true, onClick = open)
    if (snapshot.selection.kind != PeerKind.Self) {
        ProfileButton(if (muted) ExpressiveIcons.Unmute else ExpressiveIcons.Mute, if (muted) ExProfile.unmute else ExProfile.mute, enabled = enabled, onClick = onMute)
    }
    ProfileButton(ExpressiveIcons.Search, Ex.search, onClick = actions.openSearch)
    if (snapshot.canCall) ProfileButton(ExpressiveIcons.Phone, ExProfile.voiceCall) { actions.startCall(false) }
    if (snapshot.canVideoCall) ProfileButton(ExpressiveIcons.Video, ExProfile.videoCall) { actions.startCall(true) }
    if (snapshot.isBroadcastChannel) ProfileButton(ExpressiveIcons.Trophy, ExProfile.reactionRanking, onClick = actions.openReactionRank)
    if (snapshot.canManageGroup) ProfileButton(ExpressiveIcons.Shield, if (snapshot.isBroadcastChannel) ExProfile.channelManagement else ExProfile.groupManagement, onClick = actions.openGroupManagement)
    else if (snapshot.canSeeMembers) ProfileButton(ExpressiveIcons.Contacts, ExProfile.members, onClick = actions.openGroupManagement)
}

/** They share the line evenly, as long as there are enough of them to fill it. */
@Composable
private fun RowScope.ProfileButton(icon: ImageVector, label: String, first: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) = Surface(
    onClick, Modifier.weight(1f, fill = false).widthIn(max = 112.dp).fillMaxWidth(), enabled, RoundedCornerShape(16.dp),
    if (first) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer
) {
    Column(Modifier.heightIn(min = 56.dp).padding(horizontal = 2.dp, vertical = 8.dp), Arrangement.spacedBy(2.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ProfileFacts(snapshot: ProfileSnapshot, actions: ProfileActions, onCopy: (String) -> Unit, onCommonChats: () -> Unit) {
    val link = snapshot.inviteLink.substringAfter("://")
    // The link of a public chat has its name in it.
    val username = snapshot.username.takeIf { it.isNotEmpty() && !link.endsWith("/" + it.removePrefix("@")) }
    if (username == null && link.isEmpty() && snapshot.about.isBlank() && snapshot.phone.isEmpty() && snapshot.commonChatsCount == 0 && snapshot.linkedChatId == 0L) return
    Surface(Modifier.fillMaxWidth(), RoundedCornerShape(20.dp), MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
            if (snapshot.about.isNotBlank()) ProfileAboutRow(snapshot.about, actions.openUrl)
            if (username != null) ProfileFact(ExProfile.username, username) { onCopy(username) }
            if (snapshot.phone.isNotEmpty()) ProfileFact(ExGroup.phoneNumber, snapshot.phone) { onCopy(snapshot.phone) }
            if (link.isNotEmpty()) ProfileFact(ExChat.link, link) { onCopy(snapshot.inviteLink) }
            if (snapshot.commonChatsCount > 0) ProfileFact(ExProfile.groupsInCommon, ExProfile.items(snapshot.commonChatsCount), onCommonChats)
            if (snapshot.linkedChatId != 0L) ProfileFact(if (snapshot.isBroadcastChannel) ExProfile.discussionGroup else ExProfile.linkedChannel, snapshot.linkedChatTitle) {
                actions.openChat(snapshot.linkedChatId, snapshot.linkedChatTitle)
            }
        }
    }
}

@Composable
private fun ProfileFact(label: String, value: String, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 40.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically
) {
    Text(label, Modifier.widthIn(min = 56.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun CommonChatsWindow(actions: ProfileActions, onClose: () -> Unit) {
    val chats = rememberPageData(actions, actions.loadCommonChats)
    PickWindow(ExProfile.groupsInCommon, onClose) {
        PageContent(chats) { known ->
            if (known.isEmpty()) PageNote(ExProfile.noGroupsInCommon)
            else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)) {
                items(known, { it.first }) { (id, title) -> PeerRow(title, id, PeerKind.Group, "", onClick = { onClose(); actions.openChat(id, title) }) }
            }
        }
    }
}
