package org.telegram.ui.expressive

import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.BuildConfig
import org.telegram.messenger.MessagesController
import org.telegram.messenger.SharedConfig
import org.telegram.messenger.UserConfig

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun ExpressiveRootScreen(
    nav: ExpressiveNavState,
    chatDrafts: ChatDraftStore,
    launcherHome: Boolean,
    accountRevision: Int = 0,
    passcodeLocked: Boolean,
    onUnlocked: () -> Unit,
    onPasscodeLockedChanged: (Boolean) -> Unit,
    addAccountSlot: Int?,
    onAddAccountSlotChanged: (Int?) -> Unit,
    inChat: Boolean,
    onInChatChanged: (Boolean) -> Unit,
    pendingIncomingAction: ExpressiveIncomingAction?,
    onConsumeIncomingAction: (Long) -> Boolean,
    onRegisterChatBackHandler: ((() -> Boolean)?) -> Unit,
    onImeVisibleChanged: (Boolean) -> Unit,
    callbacks: ExpressiveHostCallbacks
) {
    val context = LocalContext.current
    val view = LocalView.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val prefs = remember(context) { context.getSharedPreferences(EXPRESSIVE_UI_PREFS_NAME, Context.MODE_PRIVATE) }

    fun hideKeyboardNow() {
        keyboardController?.hide()
        AndroidUtilities.hideKeyboard(view)
    }

    LaunchedEffect(launcherHome) {
        if (launcherHome) {
            delay(ExpressiveCrashGuard.HEALTHY_SURVIVAL_MS)
            callbacks.onMarkHealthy()
        }
    }

    val debugDemoAllowed = BuildConfig.DEBUG && !launcherHome
    val reducedMotion = remember(context) { isReducedMotionEnabled(context) }
    var themeMode by rememberSaveable {
        mutableStateOf(
            when (prefs.getString("theme_mode", null)) {
                ExpressiveThemeMode.Light.name -> ExpressiveThemeMode.Light
                ExpressiveThemeMode.Dark.name -> ExpressiveThemeMode.Dark
                ExpressiveThemeMode.System.name -> ExpressiveThemeMode.System
                else -> if (prefs.contains("dark")) {
                    if (prefs.getBoolean("dark", false)) ExpressiveThemeMode.Dark else ExpressiveThemeMode.Light
                } else ExpressiveThemeMode.System
            }
        )
    }
    var dynamicColor by rememberSaveable { mutableStateOf(prefs.getBoolean("dynamic_color", true)) }
    val systemDark = isSystemInDarkTheme()
    val dark = when (themeMode) {
        ExpressiveThemeMode.System -> systemDark
        ExpressiveThemeMode.Light -> false
        ExpressiveThemeMode.Dark -> true
    }
    LaunchedEffect(dark) {
        callbacks.onDarkThemeChanged(dark)
    }

    var settingsRevision by remember { mutableIntStateOf(0) }
    // Lives above the tab/sub-page branches: returning from e.g. 设备与登录会话 keeps the settings scroll position.
    val settingsListState = rememberLazyListState()
    var draft by rememberSaveable { mutableStateOf(prefs.getString("draft", "") ?: "") }
    var reply by rememberSaveable { mutableStateOf(prefs.getBoolean("reply", false)) }
    var sent by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var realDialogs by rememberSaveable { mutableStateOf(launcherHome || !debugDemoAllowed) }
    var unread by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var dialogMultiSelect by remember { mutableStateOf(false) }

    val listState = rememberLazyListState()
    val dialogListPositions = rememberDialogListPositions()
    val dialogListViews = rememberDialogListViews()
    val chatState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val destination = nav.current
    val inSubScreen = inChat || destination != ExpressiveDestination.Home
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    SideEffect { onImeVisibleChanged(keyboardVisible) }

    fun saveDraft(value: String) {
        draft = value
        prefs.edit().putString("draft", value).apply()
    }

    val activeAccount = remember(accountRevision, settingsRevision, destination, nav.homeTab) {
        val slot = UserConfig.selectedAccount
        val config = UserConfig.getInstance(slot)
        config.currentUser?.let { DialogAccount(slot, it.id, config.loginTime) }
    }

    var pendingInvitePreview by remember { mutableStateOf<ExpressiveInvitePreview?>(null) }
    var joiningInvite by remember { mutableStateOf(false) }
    var pendingProxyPreview by remember { mutableStateOf<SharedConfig.ProxyInfo?>(null) }
    var pendingStickerSet by remember { mutableStateOf<ExpressiveIncomingAction.OpenStickerSet?>(null) }
    var loginLinkNotice by remember { mutableStateOf(false) }
    var lastHandledActionToken by remember { mutableLongStateOf(0L) }

    val foreground = LocalChatMediaActive.current
    LaunchedEffect(pendingIncomingAction, passcodeLocked, activeAccount, foreground) {
        val pendingAction = pendingIncomingAction
        // Private calls keep their lock-screen controls. A group invitation requires an unlocked host.
        if (pendingAction is ExpressiveIncomingAction.VoipCall && pendingAction.token != lastHandledActionToken) {
            if (!foreground || (passcodeLocked && pendingAction.invite != null) || !onConsumeIncomingAction(pendingAction.token)) return@LaunchedEffect
            lastHandledActionToken = pendingAction.token
            if (pendingAction.callId != 0L) callbacks.onAnswerIncomingCall(pendingAction)
            return@LaunchedEffect
        }
        if (passcodeLocked || !foreground) return@LaunchedEffect
        val action = pendingIncomingAction ?: return@LaunchedEffect
        if (action.token == lastHandledActionToken) return@LaunchedEffect

        if (action is ExpressiveIncomingAction.OpenSettings && action.proxyUri != null) {
            lastHandledActionToken = action.token
            onConsumeIncomingAction(action.token)
            val parsed = parseExpressiveProxyUri(action.proxyUri)
            if (parsed != null) {
                pendingProxyPreview = parsed
                if (activeAccount != null) {
                    hideKeyboardNow()
                    onInChatChanged(false)
                    nav.resetToHome(HomeTab.Settings)
                    nav.push(ExpressiveDestination.SettingsSub(SettingsSubSection.Proxy))
                }
            } else {
                Toast.makeText(context, "代理链接格式无效", Toast.LENGTH_SHORT).show()
            }
            return@LaunchedEffect
        }

        if (action is ExpressiveIncomingAction.UnsupportedNotice) {
            lastHandledActionToken = action.token
            onConsumeIncomingAction(action.token)
            Toast.makeText(context, action.message, Toast.LENGTH_SHORT).show()
            return@LaunchedEffect
        }

        if (action is ExpressiveIncomingAction.AccountTarget) {
            val slot = action.accountSlot
            val config = if (UserConfig.isValidAccount(slot)) UserConfig.getInstance(slot) else null
            val target = config?.let { DialogAccount(slot, it.clientUserId, it.loginTime) }
            if (target == null || !action.matches(target)) {
                lastHandledActionToken = action.token
                onConsumeIncomingAction(action.token)
                Toast.makeText(context, "目标账号已退出或重新登录，请从会话列表打开。", Toast.LENGTH_SHORT).show()
                return@LaunchedEffect
            }
            if (target != activeAccount) {
                callbacks.onSwitchAccount(slot)
                nav.clearForAccountChange()
                return@LaunchedEffect
            }
            // Resolve inside this effect: pausing, relocking or a second tap cancels the old lookup.
            val sel = if (action is ExpressiveIncomingAction.OpenChatById) {
                resolveDialogSelectionById(target, action.dialogId, action.anchorMessageId, action.topicId)
            } else null
            coroutineContext.ensureActive()
            if (!target.isCurrent() || slot != UserConfig.selectedAccount || isExpressivePasscodeLocked()) return@LaunchedEffect
            if (!onConsumeIncomingAction(action.token)) return@LaunchedEffect
            lastHandledActionToken = action.token
            if (action is ExpressiveIncomingAction.OpenChatById && sel == null) {
                Toast.makeText(context, "未在本地缓存找到该会话", Toast.LENGTH_SHORT).show()
                return@LaunchedEffect
            }
            hideKeyboardNow()
            onInChatChanged(false)
            realDialogs = true
            if (sel == null) nav.resetToHome(HomeTab.Chats) else {
                nav.homeTab = HomeTab.Chats
                nav.popToChatOrOpen(sel, initialAnchorId = sel.initialAnchorId)
            }
            return@LaunchedEffect
        }

        lastHandledActionToken = action.token
        onConsumeIncomingAction(action.token)
        val acc = activeAccount
        if (acc == null) {
            Toast.makeText(context, "请先登录账号后再打开该内容", Toast.LENGTH_SHORT).show()
            return@LaunchedEffect
        }

        when (action) {
            is ExpressiveIncomingAction.OpenShare -> {
                hideKeyboardNow()
                onInChatChanged(false)
                realDialogs = true
                nav.homeTab = HomeTab.Chats
                if (nav.current is ExpressiveDestination.ShareSheet) {
                    nav.pop()
                }
                nav.push(ExpressiveDestination.ShareSheet(action.pending))
            }
            is ExpressiveIncomingAction.OpenSettings -> {
                hideKeyboardNow()
                onInChatChanged(false)
                nav.resetToHome(HomeTab.Settings)
                if (action.subSection != null) {
                    nav.push(ExpressiveDestination.SettingsSub(action.subSection))
                }
            }
            is ExpressiveIncomingAction.OpenContacts -> {
                hideKeyboardNow()
                onInChatChanged(false)
                nav.resetToHome(HomeTab.Contacts)
            }
            is ExpressiveIncomingAction.AccountTarget -> Unit
            is ExpressiveIncomingAction.OpenUsername -> scope.launch {
                runCatching { resolveUsernameSelection(acc, action.username) }
                    .onSuccess { sel ->
                        hideKeyboardNow()
                        onInChatChanged(false)
                        realDialogs = true
                        nav.homeTab = HomeTab.Chats
                        if (action.commentId > 0 && action.anchorMessageId > 0 && sel.kind == PeerKind.Channel) {
                            nav.popToChatOrOpen(sel, initialAnchorId = action.anchorMessageId)
                            nav.push(ExpressiveDestination.ChannelComments(sel, action.anchorMessageId, 0L, commentId = action.commentId))
                        } else {
                            nav.popToChatOrOpen(
                                sel.copy(botStartParam = action.botStartParam, initialTopicId = action.topicId),
                                initialAnchorId = action.anchorMessageId
                            )
                        }
                    }
                    .onFailure { err ->
                        Toast.makeText(context, formatExpressiveRpcError(err, "无法打开该用户名"), Toast.LENGTH_SHORT).show()
                    }
            }
            is ExpressiveIncomingAction.OpenPrivateChannelPost -> scope.launch {
                val sel = resolveDialogSelectionById(acc, -action.channelId, action.anchorMessageId, action.topicId)
                if (sel != null) {
                    hideKeyboardNow()
                    onInChatChanged(false)
                    realDialogs = true
                    nav.homeTab = HomeTab.Chats
                    nav.popToChatOrOpen(sel, initialAnchorId = action.anchorMessageId)
                    if (action.commentId > 0 && action.anchorMessageId > 0 && sel.kind == PeerKind.Channel) {
                        nav.push(ExpressiveDestination.ChannelComments(sel, action.anchorMessageId, 0L, commentId = action.commentId))
                    }
                } else {
                    Toast.makeText(context, "尚未加入该私有频道或群组", Toast.LENGTH_SHORT).show()
                }
            }
            is ExpressiveIncomingAction.JoinInviteHash -> scope.launch {
                runCatching { checkExpressiveInvite(acc, action.hash) }
                    .onSuccess { (alreadySel, preview) ->
                        if (alreadySel != null) {
                            hideKeyboardNow()
                            onInChatChanged(false)
                            realDialogs = true
                            nav.homeTab = HomeTab.Chats
                            nav.popToChatOrOpen(alreadySel)
                        } else if (preview != null) {
                            pendingInvitePreview = preview
                        }
                    }
                    .onFailure { err ->
                        Toast.makeText(context, formatExpressiveRpcError(err, "邀请链接无效或已过期"), Toast.LENGTH_SHORT).show()
                    }
            }
            is ExpressiveIncomingAction.ResolvePhone -> scope.launch {
                runCatching { resolvePhoneSelection(acc, action.phone) }
                    .onSuccess { sel ->
                        hideKeyboardNow()
                        onInChatChanged(false)
                        realDialogs = true
                        nav.homeTab = HomeTab.Chats
                        nav.popToChatOrOpen(sel)
                    }
                    .onFailure { err -> Toast.makeText(context, formatExpressiveRpcError(err, "无法解析该手机号链接"), Toast.LENGTH_SHORT).show() }
            }
            is ExpressiveIncomingAction.OpenStickerSet -> pendingStickerSet = action
            is ExpressiveIncomingAction.LoginLink -> loginLinkNotice = true
            is ExpressiveIncomingAction.VoipCall -> Unit
            is ExpressiveIncomingAction.UnsupportedNotice -> Unit
        }
    }

    fun openUsernameTarget(rawUsername: String) {
        val acc = activeAccount ?: return
        scope.launch {
            runCatching { resolveUsernameSelection(acc, rawUsername) }
                .onSuccess { sel ->
                    hideKeyboardNow()
                    nav.openChat(sel)
                }
                .onFailure { err ->
                    Toast.makeText(context, formatExpressiveRpcError(err, "无法打开该用户名"), Toast.LENGTH_SHORT).show()
                }
        }
    }

    /** The profile of a person, or another chat, at its message [messageId] if there is one. A chat named in itself ([from]) leads to its profile. */
    fun openPeer(dialogId: Long, messageId: Int, from: Long) {
        val acc = activeAccount ?: return
        scope.launch {
            val sel = resolveDialogSelectionById(acc, dialogId)
            if (sel == null) {
                Toast.makeText(context, if (dialogId > 0L) "找不到这个用户的资料" else "找不到这个会话", Toast.LENGTH_SHORT).show()
                return@launch
            }
            hideKeyboardNow()
            if (dialogId > 0L || dialogId == from) nav.push(ExpressiveDestination.Profile(sel)) else nav.openChat(sel, initialAnchorId = messageId)
        }
    }

    val savedMessagesSelected = (destination as? ExpressiveDestination.Chat)?.selection?.kind == PeerKind.Self
    val openSavedMessages: (() -> Unit)? = if (activeAccount != null && realDialogs) ({
        hideKeyboardNow()
        onInChatChanged(false)
        nav.openChat(ChatSelection(activeAccount, activeAccount.userId, "收藏消息", PeerKind.Self, null))
    }) else null

    ExpressiveTheme(dark = dark, dynamicColor = dynamicColor) {
        if (passcodeLocked) {
            ExpressivePasscodeGate(onUnlocked = onUnlocked)
            return@ExpressiveTheme
        }

        pendingProxyPreview?.let { proxyInfo ->
            val kindLabel = if (proxyInfo.secret.isNullOrEmpty()) "SOCKS5" else "MTProto"
            AlertDialog(
                onDismissRequest = { pendingProxyPreview = null },
                title = { Text("添加并启用代理？") },
                text = {
                    Text("类型：$kindLabel\n服务器：${proxyInfo.address}:${proxyInfo.port}")
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val added = SharedConfig.addProxy(proxyInfo)
                            val callsEnabled = MessagesController.getGlobalMainSettings()
                                .getBoolean("proxy_enabled_calls", false)
                            applyActiveProxyPrefs(added, enabled = true, callsEnabled = callsEnabled)
                            pendingProxyPreview = null
                            settingsRevision++
                            Toast.makeText(context, "代理已添加并启用", Toast.LENGTH_SHORT).show()
                        }
                    ) { Text("添加并连接") }
                },
                dismissButton = {
                    TextButton(onClick = { pendingProxyPreview = null }) { Text(Ex.cancel) }
                }
            )
        }

        pendingInvitePreview?.let { invite ->
            val kindText = when {
                invite.isChannel && invite.isBroadcast -> "频道"
                else -> "群组"
            }
            AlertDialog(
                onDismissRequest = { if (!joiningInvite) pendingInvitePreview = null },
                title = { Text(invite.title) },
                text = {
                    val info = buildString {
                        append("$kindText · ${invite.participantsCount} 位成员")
                        if (invite.about.isNotBlank()) {
                            append("\n\n").append(invite.about)
                        }
                        if (invite.requestNeeded) {
                            append("\n\n加入此${kindText}需要管理员审批。")
                        }
                    }
                    Text(info)
                },
                confirmButton = {
                    TextButton(
                        enabled = !joiningInvite,
                        onClick = {
                            val acc = activeAccount ?: run {
                                pendingInvitePreview = null
                                return@TextButton
                            }
                            joiningInvite = true
                            scope.launch {
                                runCatching { importExpressiveInvite(acc, invite.hash) }
                                    .onSuccess { sel ->
                                        pendingInvitePreview = null
                                        if (sel != null) {
                                            hideKeyboardNow()
                                            onInChatChanged(false)
                                            realDialogs = true
                                            nav.homeTab = HomeTab.Chats
                                            nav.popToChatOrOpen(sel)
                                        } else {
                                            Toast.makeText(context, "已提交加入申请", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                    .onFailure { err ->
                                        val msg = err.message.orEmpty()
                                        if (msg.contains("INVITE_REQUEST_SENT")) {
                                            pendingInvitePreview = null
                                            Toast.makeText(context, "已提交加入申请，等待管理员审批", Toast.LENGTH_SHORT).show()
                                        } else {
                                            Toast.makeText(context, formatExpressiveRpcError(err, "加入失败"), Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                joiningInvite = false
                            }
                        }
                    ) {
                        Text(
                            when {
                                joiningInvite -> "处理中…"
                                invite.requestNeeded -> "申请加入"
                                else -> "加入"
                            }
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !joiningInvite,
                        onClick = { pendingInvitePreview = null }
                    ) { Text(Ex.cancel) }
                }
            )
        }
        pendingStickerSet?.let { req ->
            activeAccount?.let { acc -> StickerSetLinkDialog(acc.slot, req.shortName, req.emoji, onDismiss = { pendingStickerSet = null }) }
        }
        if (loginLinkNotice) {
            AlertDialog(
                onDismissRequest = { loginLinkNotice = false },
                shape = RoundedCornerShape(24.dp),
                title = { Text("登录需要扫码确认") },
                text = {
                    Text(
                        "这个链接会让另一台设备登录你的 Telegram 账号，不能点开就确认。\n\n" +
                            "如果是你本人在电脑或网页上登录，请到「设置 › 设备与登录会话」扫描二维码。别人发来的这类链接请忽略。"
                    )
                },
                confirmButton = { TextButton(onClick = { loginLinkNotice = false }) { Text(Ex.gotIt) } }
            )
        }
        val currentAuthSlot = addAccountSlot ?: if (activeAccount == null && !debugDemoAllowed) findAvailableAuthSlot() else null
        if (currentAuthSlot != null) {
            ExpressiveAuthScreen(
                accountSlot = currentAuthSlot,
                canCancel = activeAccount != null,
                onCancel = { onAddAccountSlotChanged(null) },
                onAuthenticated = {
                    onAddAccountSlotChanged(null)
                    nav.clearForAccountChange()
                    settingsRevision++
                }
            )
            return@ExpressiveTheme
        }

        BoxWithConstraints(Modifier.fillMaxSize()) {
            val windowClass = expressiveWindowClass(maxWidth)
            val isExpanded = windowClass == ExpressiveWindowClass.Expanded
            val isCompact = windowClass == ExpressiveWindowClass.Compact
            CompositionLocalProvider(
                LocalExpressiveWindowClass provides windowClass,
                LocalReducedMotion provides reducedMotion
            ) {
                val detailTitleContent: @Composable () -> Unit = {
                    when (destination) {
                        is ExpressiveDestination.Chat -> {
                            val sel = destination.selection
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.clickable(onClickLabel = "查看资料") {
                                    hideKeyboardNow()
                                    nav.push(ExpressiveDestination.Profile(sel))
                                }
                            ) {
                                ExpressiveAvatar(sel.name, sel.dialogId, sel.kind, sel.avatarFile, size = 34.dp)
                                Column {
                                    Text(sel.name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    // P1-1: typing state of the forum topic currently opened inside this chat.
                                    val headerTopicId = nav.topicFor(sel)
                                    val liveHeader = rememberChatHeaderSubtitle(sel, headerTopicId)
                                    Text(
                                        liveHeader.text,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (liveHeader.highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        is ExpressiveDestination.Profile -> {
                            Column {
                                Text("资料", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(destination.selection.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        is ExpressiveDestination.GroupManagement -> {
                            Column {
                                Text("群组与话题管理", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(destination.selection.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        is ExpressiveDestination.ChannelComments -> {
                            Column {
                                Text("频道评论", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(destination.selection.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        is ExpressiveDestination.CreateGroup -> {
                            Text("新建群组", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        is ExpressiveDestination.CreateChannel -> {
                            Text("新建频道", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        is ExpressiveDestination.AddContact -> {
                            Text("添加联系人", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        is ExpressiveDestination.SettingsSub -> {
                            Column {
                                Text(destination.section.title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("Expressive 设置", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        is ExpressiveDestination.ReactionRank -> {
                            Column {
                                Text("Reaction 排行", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(destination.selection.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        is ExpressiveDestination.ShareSheet -> {
                            Column {
                                Text("分享到 Expressive", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("选择目标聊天", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        ExpressiveDestination.Home -> {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (inChat && debugDemoAllowed) {
                                    ExpressiveAvatar("林晓", 1L, PeerKind.User, size = 34.dp)
                                }
                                Column {
                                    Text(
                                        if (inChat && debugDemoAllowed) "林晓" else nav.homeTab.label,
                                        style = MaterialTheme.typography.titleLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val connection = if (activeAccount != null && realDialogs) rememberConnectionNote(activeAccount.slot) else null
                                    val subtitle = when {
                                        inChat && debugDemoAllowed -> "在线 · 本地演示"
                                        nav.homeTab != HomeTab.Chats -> ""
                                        connection != null -> connection
                                        realDialogs -> if (launcherHome) "" else "Expressive · 本机会话列表"
                                        debugDemoAllowed -> "Expressive · 交互演示"
                                        else -> ""
                                    }
                                    if (subtitle.isNotEmpty()) {
                                        Text(
                                            subtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Scaffold(
                    modifier = if (Build.VERSION.SDK_INT < 26) Modifier.background(Color.Black).windowInsetsPadding(
                        if (Build.VERSION.SDK_INT < 23) WindowInsets.systemBars else WindowInsets.navigationBars
                    ) else Modifier,
                    topBar = {
                        if (!isExpanded) TopAppBar(
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                                titleContentColor = MaterialTheme.colorScheme.onSurface
                            ),
                            title = { detailTitleContent() },
                            navigationIcon = {
                                if (inSubScreen || !launcherHome) {
                                    TextButton(onClick = {
                                        if (inChat) {
                                            hideKeyboardNow()
                                            onInChatChanged(false)
                                        } else if (nav.canPop) {
                                            hideKeyboardNow()
                                            nav.pop()
                                        } else {
                                            callbacks.onFinishHost()
                                        }
                                    }) {
                                        Text(if (inSubScreen) "返回" else "关闭")
                                    }
                                }
                            },
                            actions = {
                                if (isCompact && !inSubScreen && nav.homeTab == HomeTab.Chats && openSavedMessages != null) {
                                    IconButton(onClick = openSavedMessages) {
                                        Icon(ExpressiveIcons.Bookmark, contentDescription = "收藏消息", modifier = Modifier.size(22.dp))
                                    }
                                }
                                if (debugDemoAllowed) {
                                    TextButton(onClick = {
                                        val nextDark = !dark
                                        themeMode = if (nextDark) ExpressiveThemeMode.Dark else ExpressiveThemeMode.Light
                                        prefs.edit().putBoolean("dark", nextDark).putString("theme_mode", themeMode.name).apply()
                                    }) {
                                        Text(if (dark) "浅色" else "深色")
                                    }
                                }
                            }
                        )
                    },
                    bottomBar = {
                        if (isCompact && !inSubScreen) NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                            val navItems = listOf(
                                HomeTab.Chats to ExpressiveIcons.Chat,
                                HomeTab.Contacts to ExpressiveIcons.Contacts,
                                HomeTab.Settings to ExpressiveIcons.Settings
                            )
                            navItems.forEach { (tab, icon) ->
                                val selected = nav.homeTab == tab
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { nav.homeTab = tab },
                                    enabled = launcherHome || realDialogs || selected,
                                    icon = { Icon(icon, contentDescription = tab.label, modifier = Modifier.size(22.dp)) },
                                    label = { Text(tab.label) }
                                )
                            }
                        }
                    },
                    floatingActionButton = {
                        if (!inSubScreen && nav.homeTab == HomeTab.Chats && realDialogs && !dialogMultiSelect && launcherHome) {
                            FloatingActionButton(
                                onClick = { nav.homeTab = HomeTab.Contacts },
                                shape = RoundedCornerShape(18.dp),
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                            ) {
                                Icon(ExpressiveIcons.EditSquare, contentDescription = "新建聊天", modifier = Modifier.size(22.dp))
                            }
                        }
                    },
                    containerColor = MaterialTheme.colorScheme.background
                ) { padding ->
                    val listContent: @Composable () -> Unit = {
                        Column(Modifier.fillMaxSize()) {
                            if (isExpanded) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 56.dp)
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            nav.homeTab.label,
                                            style = MaterialTheme.typography.titleLarge,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        val connection = if (activeAccount != null && realDialogs) rememberConnectionNote(activeAccount.slot) else null
                                        if (connection != null && nav.homeTab == HomeTab.Chats) {
                                            Text(
                                                connection,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    if (debugDemoAllowed) {
                                        TextButton(onClick = {
                                            val nextDark = !dark
                                            themeMode = if (nextDark) ExpressiveThemeMode.Dark else ExpressiveThemeMode.Light
                                            prefs.edit().putBoolean("dark", nextDark).putString("theme_mode", themeMode.name).apply()
                                        }) {
                                            Text(if (dark) "浅色" else "深色")
                                        }
                                    }
                                }
                            }
                            if (!inSubScreen && debugDemoAllowed && nav.homeTab == HomeTab.Chats) {
                                Row(Modifier.padding(horizontal = 16.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilterChip(!realDialogs, { realDialogs = false }, label = { Text("演示") }, shape = RoundedCornerShape(16.dp))
                                    FilterChip(realDialogs, { realDialogs = true }, label = { Text("真实会话") }, shape = RoundedCornerShape(16.dp))
                                }
                            }
                            val showRealList = (isExpanded || !inSubScreen) && nav.homeTab == HomeTab.Chats && realDialogs
                            ReadOnlyDialogs(
                                visible = showRealList,
                                listPositions = dialogListPositions,
                                listViews = dialogListViews,
                                onViewChanged = { nav.dialogList = it },
                                drafts = chatDrafts,
                                activeDialogId = (destination as? ExpressiveDestination.Chat)?.selection?.dialogId
                                    ?: (destination as? ExpressiveDestination.ChannelComments)?.selection?.dialogId,
                                onMultiSelectChanged = { dialogMultiSelect = it },
                                onOpenWithAnchor = { account, row, anchorId ->
                                    hideKeyboardNow()
                                    nav.openChat(ChatSelection(account, row.id, row.name, row.kind, row.avatarFile), initialAnchorId = anchorId)
                                },
                                activeAccountSlot = activeAccount?.slot ?: UserConfig.selectedAccount,
                                onSwitchAccount = { slot ->
                                    hideKeyboardNow()
                                    callbacks.onSwitchAccount(slot)
                                    nav.clearForAccountChange()
                                }
                            ) { account, row ->
                                hideKeyboardNow()
                                nav.openChat(ChatSelection(account, row.id, row.name, row.kind, row.avatarFile))
                            }
                            if (!inChat && nav.homeTab == HomeTab.Contacts) {
                                ExpressiveContactsTab(
                                    account = activeAccount,
                                    quickActions = ContactsQuickActions(
                                        onNewGroup = {
                                            activeAccount?.let {
                                                hideKeyboardNow()
                                                nav.push(ExpressiveDestination.CreateGroup(it))
                                            }
                                        },
                                        onNewChannel = {
                                            activeAccount?.let {
                                                hideKeyboardNow()
                                                nav.push(ExpressiveDestination.CreateChannel(it))
                                            }
                                        },
                                        onAddContact = {
                                            activeAccount?.let {
                                                hideKeyboardNow()
                                                nav.push(ExpressiveDestination.AddContact(it))
                                            }
                                        }
                                    ),
                                    onOpenContact = { account, contact ->
                                        hideKeyboardNow()
                                        nav.openChat(ChatSelection(account, contact.userId, contact.name, PeerKind.User, contact.avatarFile))
                                    },
                                    onOpenDialog = { account, dialogId, title, avatar ->
                                        hideKeyboardNow()
                                        realDialogs = true
                                        nav.openChat(ChatSelection(account, dialogId, title, PeerKind.User, avatar))
                                    }
                                )
                            } else if (!inChat && nav.homeTab == HomeTab.Settings) {
                                val settingsState = remember(settingsRevision, themeMode, dynamicColor) {
                                    readNativeSettingsState(themeMode, dynamicColor)
                                }
                                ExpressiveSettingsScreen(
                                    state = settingsState,
                                    listState = settingsListState,
                                    callbacks = ExpressiveSettingsCallbacks(
                                        onSwitchAccount = { slot ->
                                            callbacks.onSwitchAccount(slot)
                                            nav.clearForAccountChange()
                                            settingsRevision++
                                        },
                                        onAddAccount = { findAvailableAuthSlot()?.let { onAddAccountSlotChanged(it) } },
                                        onSetThemeMode = { mode ->
                                            themeMode = mode
                                            prefs.edit().putString("theme_mode", mode.name).apply()
                                        },
                                        onSetDynamicColor = { enabled ->
                                            dynamicColor = enabled
                                            prefs.edit().putBoolean("dynamic_color", enabled).apply()
                                        },
                                        onSetAdFree = { enabled ->
                                            org.telegram.messenger.AdFreeController.setEnabled(enabled)
                                            settingsRevision++
                                        },
                                        onSetDownloadBoost = { mode ->
                                            org.telegram.messenger.SharedConfig.setDownloadSpeedBoostMode(mode)
                                            settingsRevision++
                                        },
                                        onSetAntiDelete = { enabled ->
                                            org.telegram.messenger.SharedConfig.setAntiDeleteEnabled(enabled)
                                            settingsRevision++
                                        },
                                        onSetKeepDeletedMedia = { enabled ->
                                            org.telegram.messenger.SharedConfig.setKeepDeletedMediaEnabled(enabled)
                                            settingsRevision++
                                        },
                                        onSetRepeatViewOnce = { enabled ->
                                            org.telegram.messenger.SharedConfig.setRepeatViewOnceEnabled(enabled)
                                            settingsRevision++
                                        },
                                        onSetProtectedCopySave = { enabled ->
                                            org.telegram.messenger.SharedConfig.setProtectedContentCopySaveEnabled(enabled)
                                            settingsRevision++
                                        },
                                        onSetProtectedSendCopy = { enabled ->
                                            org.telegram.messenger.SharedConfig.setProtectedContentSendCopyEnabled(enabled)
                                            settingsRevision++
                                        },
                                        onSetDisableFlagSecure = { enabled ->
                                            org.telegram.messenger.SharedConfig.setDisableFlagSecureEnabled(enabled)
                                            ExpressiveSecureState.bump()
                                            settingsRevision++
                                        },
                                        onSetArchiveRetentionDays = { days ->
                                            org.telegram.messenger.SharedConfig.setLocalArchiveRetentionDays(days)
                                            settingsRevision++
                                        },
                                        onSetConfirmBeforeSend = { enabled ->
                                            writeExpressiveConfirmBeforeSend(enabled)
                                            settingsRevision++
                                        },
                                        onSetAutoDownloadMedia = { enabled ->
                                            writeExpressiveAutoDownload(enabled)
                                            settingsRevision++
                                        },
                                        onSetAutoMarkRead = { enabled ->
                                            writeExpressiveAutoMarkRead(enabled)
                                            settingsRevision++
                                        },
                                        onOpenNativeSetting = { targetKey ->
                                            SettingsSubSection.fromKey(targetKey)?.let { section ->
                                                hideKeyboardNow()
                                                nav.push(ExpressiveDestination.SettingsSub(section))
                                            }
                                        },
                                        onEditProfile = {
                                            hideKeyboardNow()
                                            nav.push(ExpressiveDestination.SettingsSub(SettingsSubSection.EditProfile))
                                        },
                                        onLogoutAccount = { targetSlot ->
                                            hideKeyboardNow()
                                            performExpressiveLogout(targetSlot, chatDrafts) {
                                                onInChatChanged(false)
                                                nav.clearForAccountChange()
                                                settingsRevision++
                                                Toast.makeText(context, "已退出当前账号", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    )
                                )
                            } else if (!inChat && debugDemoAllowed && !realDialogs) {
                                OutlinedTextField(
                                    query, { query = it },
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                                    placeholder = { Text("搜索会话") },
                                    leadingIcon = { Icon(ExpressiveIcons.Search, null, Modifier.size(20.dp)) },
                                    singleLine = true,
                                    shape = RoundedCornerShape(28.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                    )
                                )
                                Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilterChip(!unread, { unread = false }, label = { Text("全部") }, shape = RoundedCornerShape(16.dp))
                                    FilterChip(unread, { unread = true }, label = { Text("未读") }, shape = RoundedCornerShape(16.dp))
                                }
                                LazyColumn(Modifier.weight(1f), state = listState, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    val people = listOf(
                                        Triple("林晓", "这个版本，我们一起试试？", 2),
                                        Triple("产品协作群", "陈越：双栏交互已经更新", 12),
                                        Triple("Android 开发", "折叠屏上的双栏阅读", 48),
                                        Triple("设计读书会", "动效与注意力 · 话题有新回复", 0),
                                        Triple("收藏消息", "已保存：设计评审清单", 0)
                                    ).filter { (!unread || it.third > 0) && (it.first.contains(query) || it.second.contains(query)) }
                                    if (people.isEmpty()) item { Text("没有匹配的会话", Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                    items(people, key = { it.first }) { (name, preview, count) ->
                                        val peerKind = when (name) {
                                            "收藏消息" -> PeerKind.Self
                                            "Android 开发" -> PeerKind.Channel
                                            "产品协作群", "设计读书会" -> PeerKind.Group
                                            else -> PeerKind.User
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(22.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                                            modifier = Modifier.fillMaxWidth().then(if (name == "林晓") Modifier.clickable { onInChatChanged(true) } else Modifier)
                                        ) {
                                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                                ExpressiveAvatar(name, name.hashCode().toLong(), peerKind, size = 48.dp)
                                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                                    Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    Text(preview, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                    Text("09:38", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    if (count > 0) Badge { Text("$count") }
                                                }
                                            }
                                        }
                                    }
                                    item { Text("本轮仅林晓会话可进入", Modifier.padding(16.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                }
                            }
                        }
                    }

                    val detailContent: @Composable () -> Unit = {
                        Column(Modifier.fillMaxSize()) {
                            if (isExpanded && inSubScreen) {
                                Surface(color = MaterialTheme.colorScheme.surface) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 56.dp)
                                            .padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        TextButton(onClick = {
                                            if (inChat) {
                                                hideKeyboardNow()
                                                onInChatChanged(false)
                                            } else if (nav.canPop) {
                                                hideKeyboardNow()
                                                nav.pop()
                                            }
                                        }) {
                                            Text(if (nav.backStack.size > 2) "返回" else "关闭")
                                        }
                                        Box(Modifier.weight(1f)) {
                                            detailTitleContent()
                                        }
                                    }
                                }
                                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            }
                            when (destination) {
                                is ExpressiveDestination.Chat -> {
                                    val reading = destination.selection
                                    var draftReloadNonce by remember(destination) { mutableIntStateOf(0) }
                                    key(destination) {
                                        CachedChat(
                                            selection = reading.copy(initialAnchorId = destination.initialAnchorId),
                                            nav = nav,
                                            visit = destination.visit,
                                            store = chatDrafts,
                                            autoOpenSearch = destination.autoOpenSearch,
                                            draftReloadNonce = draftReloadNonce,
                                            onOpenReactionRank = { loaded ->
                                                if (reading.dialogId < 0 && reading.account.isCurrent()) {
                                                    hideKeyboardNow()
                                                    nav.push(ExpressiveDestination.ReactionRank(reading, loaded))
                                                }
                                            },
                                            onOpenComments = { msg ->
                                                if (msg.commentsChannelId != 0L) {
                                                    hideKeyboardNow()
                                                    nav.push(
                                                        ExpressiveDestination.ChannelComments(
                                                            selection = reading,
                                                            channelMessageId = msg.id,
                                                            discussionDialogId = msg.commentsChannelId,
                                                            postPreview = msg.text
                                                        )
                                                    )
                                                }
                                            },
                                            onOpenUsername = { username -> openUsernameTarget(username) },
                                            onOpenUrl = callbacks.onOpenUrl,
                                            onOpenPeer = { dialogId, messageId -> openPeer(dialogId, messageId, from = reading.dialogId) },
                                            onOpenDialogWithDraft = { dialogId, topicId, text ->
                                                scope.launch {
                                                    val sel = resolveDialogSelectionById(reading.account, dialogId, 0, topicId)
                                                    if (sel == null) {
                                                        Toast.makeText(context, "目标会话不可用", Toast.LENGTH_SHORT).show()
                                                        return@launch
                                                    }
                                                    val draftKey = ChatKey(sel.account, sel.dialogId, topicId)
                                                    val existing = runCatching { chatDrafts.read(draftKey) }.getOrNull()
                                                    if (existing != null && existing.submission.isEmpty()) {
                                                        runCatching { chatDrafts.write(draftKey, existing.copy(text = text, entitySpans = emptyList())) }
                                                    }
                                                    if (sel.dialogId == reading.dialogId && sel.account == reading.account) {
                                                        draftReloadNonce++
                                                    }
                                                    hideKeyboardNow()
                                                    nav.openChat(sel.copy(initialTopicId = topicId))
                                                }
                                            },
                                            onRegisterBackHandler = onRegisterChatBackHandler,
                                            onAccountGone = {
                                                hideKeyboardNow()
                                                nav.clearForAccountChange()
                                            }
                                        )
                                    }
                                }
                                is ExpressiveDestination.Profile -> {
                                    val sel = destination.selection
                                    var profileGen by remember(sel) { mutableIntStateOf(0) }
                                    ProfileLiveEffect(sel) { profileGen++ }
                                    val snapshot = remember(sel, profileGen) { readNativeProfileSnapshot(sel) }
                                    val sharedRepo = remember(sel) { nativeSharedMediaRepository(sel.account, sel.dialogId) }
                                    val profileActions = remember(sel) {
                                        nativeProfileActions(
                                            selection = sel,
                                            context = context,
                                            onStartCall = { video -> callbacks.onStartCall(sel, video) },
                                            onSearch = { nav.popToChatOrOpen(sel, autoOpenSearch = true) },
                                            onManageGroup = { nav.push(ExpressiveDestination.GroupManagement(sel)) },
                                            onReactionRank = {
                                                if (sel.dialogId < 0 && sel.account.isCurrent()) {
                                                    hideKeyboardNow()
                                                    nav.push(ExpressiveDestination.ReactionRank(sel, emptyList()))
                                                }
                                            },
                                            onOpenLinked = { linkedId, linkedTitle ->
                                                nav.openChat(ChatSelection(sel.account, linkedId, linkedTitle, PeerKind.Group))
                                            },
                                            onJumpToMessage = { msgId ->
                                                nav.popToChatOrOpen(sel, initialAnchorId = msgId)
                                            },
                                            onOpenUrl = callbacks.onOpenUrl,
                                            onOpenChat = { chatDialogId, _ ->
                                                scope.launch {
                                                    val target = resolveDialogSelectionById(sel.account, chatDialogId)
                                                    if (target != null) {
                                                        hideKeyboardNow()
                                                        nav.openChat(target)
                                                    } else {
                                                        Toast.makeText(context, "该会话暂不可用", Toast.LENGTH_SHORT).show()
                                                    }
                                                }
                                            },
                                            onOpenMembers = { nav.push(ExpressiveDestination.GroupManagement(sel)) }
                                        )
                                    }
                                    ExpressiveProfileScreen(
                                        snapshot = snapshot,
                                        actions = profileActions,
                                        sharedMedia = sharedRepo,
                                        onRefresh = { profileGen++ },
                                        onLeftChat = { nav.resetToHome(HomeTab.Chats) }
                                    )
                                }
                                is ExpressiveDestination.GroupManagement -> {
                                    val sel = destination.selection
                                    val provider = remember(sel) { nativeGroupManagementProvider(sel) }
                                    GroupManagementScreen(
                                        selection = sel,
                                        provider = provider,
                                        initialSection = destination.initialSection,
                                        onChatDeleted = { nav.resetToHome(HomeTab.Chats) }
                                    )
                                }
                                is ExpressiveDestination.ChannelComments -> {
                                    ChannelCommentsScreen(
                                        destination = destination,
                                        store = chatDrafts,
                                        onOpenUsername = { username -> openUsernameTarget(username) },
                                        onOpenUrl = callbacks.onOpenUrl,
                                        onOpenPeer = { dialogId, messageId -> openPeer(dialogId, messageId, from = destination.selection.dialogId) },
                                        onRegisterBackHandler = onRegisterChatBackHandler,
                                        onAccountGone = { nav.clearForAccountChange() }
                                    )
                                }
                                is ExpressiveDestination.CreateGroup -> {
                                    ExpressiveCreateGroupScreen(
                                        account = destination.account,
                                        onCreated = { sel ->
                                            hideKeyboardNow()
                                            nav.pop()
                                            nav.openChat(sel)
                                        }
                                    )
                                }
                                is ExpressiveDestination.CreateChannel -> {
                                    ExpressiveCreateChannelScreen(
                                        account = destination.account,
                                        onCreated = { sel ->
                                            hideKeyboardNow()
                                            nav.pop()
                                            nav.openChat(sel)
                                        }
                                    )
                                }
                                is ExpressiveDestination.AddContact -> {
                                    ExpressiveAddContactScreen(
                                        account = destination.account,
                                        onOpenSelection = { sel ->
                                            hideKeyboardNow()
                                            nav.pop()
                                            nav.openChat(sel)
                                        }
                                    )
                                }
                                is ExpressiveDestination.SettingsSub -> {
                                    val slot = activeAccount?.slot ?: UserConfig.selectedAccount
                                    when (destination.section) {
                                        SettingsSubSection.Notifications -> ExpressiveNotificationsSettingsScreen(slot)
                                        SettingsSubSection.Privacy -> ExpressivePrivacySettingsScreen(
                                            accountSlot = slot,
                                            onPasscodeChanged = {
                                                onPasscodeLockedChanged(isExpressivePasscodeLocked())
                                                ExpressiveSecureState.bump()
                                                settingsRevision++
                                            }
                                        )
                                        SettingsSubSection.DataStorage -> ExpressiveDataStorageScreen(slot)
                                        SettingsSubSection.Sessions -> ExpressiveSessionsSettingsScreen(slot)
                                        SettingsSubSection.Proxy -> ExpressiveProxySettingsScreen(slot)
                                        SettingsSubSection.Folders -> ExpressiveFoldersSettingsScreen(slot)
                                        SettingsSubSection.EditProfile -> ExpressiveEditProfileScreen(
                                            accountSlot = slot,
                                            onProfileUpdated = { settingsRevision++ }
                                        )
                                        SettingsSubSection.Language -> ExpressiveLanguageSettingsScreen(
                                            accountSlot = slot,
                                            onLanguageApplied = { settingsRevision++ }
                                        )
                                    }
                                }
                                is ExpressiveDestination.ReactionRank -> {
                                    ExpressiveReactionRankScreen(
                                        selection = destination.selection,
                                        seedMessages = destination.seedMessages,
                                        onJumpToMessage = { msgId ->
                                            nav.popToChatOrOpen(destination.selection, initialAnchorId = msgId)
                                        }
                                    )
                                }
                                is ExpressiveDestination.ShareSheet -> {
                                    val shareAcc = activeAccount
                                    if (shareAcc == null) {
                                        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                            Text("尚未登录账号，无法发送分享内容。", style = MaterialTheme.typography.bodyLarge)
                                            Button(onClick = { nav.pop() }) { Text(Ex.back) }
                                        }
                                    } else {
                                        ExpressiveShareSheetScreen(
                                            account = shareAcc,
                                            pending = destination.pending,
                                            onSentAndOpen = { sel ->
                                                hideKeyboardNow()
                                                nav.popToChatOrOpen(sel)
                                            },
                                            onCancel = {
                                                hideKeyboardNow()
                                                nav.pop()
                                            }
                                        )
                                    }
                                }
                                ExpressiveDestination.Home -> if (inChat && debugDemoAllowed) {
                                    Surface(Modifier.weight(1f).fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainer) {
                                        LazyColumn(Modifier.fillMaxSize(), state = chatState, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                            item {
                                                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                                    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                                        Text("今天", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    }
                                                }
                                            }
                                            item { DemoBubble("把常用操作放近一点，交流会不会更轻松？", false) }
                                            item { DemoBubble("我想先试试聊天与输入。", true) }
                                            item { DemoBubble("这个版本，我们一起试试？", false) }
                                            item { TextButton(onClick = { reply = true; prefs.edit().putBoolean("reply", true).apply() }) { Text("回复这条消息") } }
                                            items(sent.size, key = { "sent$it" }) { i -> DemoBubble(sent[i], true) }
                                        }
                                    }
                                    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), tonalElevation = 2.dp) {
                                        Column(Modifier.fillMaxWidth()) {
                                            if (reply) Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(16.dp), modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp).fillMaxWidth()) {
                                                Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                                    Column(Modifier.weight(1f)) {
                                                        Text("回复林晓", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                                                        Text("这个版本，我们一起试试？", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                                                    }
                                                    TextButton(onClick = { reply = false; prefs.edit().putBoolean("reply", false).apply() }) { Text(Ex.cancel) }
                                                }
                                            }
                                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                OutlinedTextField(
                                                    draft, { saveDraft(it) },
                                                    Modifier.weight(1f),
                                                    placeholder = { Text("写点什么…") },
                                                    maxLines = 4,
                                                    shape = RoundedCornerShape(26.dp),
                                                    colors = OutlinedTextFieldDefaults.colors(
                                                        focusedContainerColor = MaterialTheme.colorScheme.surface,
                                                        unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                                                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                                    )
                                                )
                                                Button(
                                                    onClick = {
                                                        if (draft.isNotBlank() && sent.size < 100) {
                                                            sent = ArrayList(sent).apply { add((if (reply) "回复林晓：\n" else "") + draft.trim()) }
                                                            saveDraft(""); reply = false; prefs.edit().putBoolean("reply", false).apply()
                                                            scope.launch {
                                                                if (reducedMotion) chatState.scrollToItem(3 + sent.size)
                                                                else chatState.animateScrollToItem(3 + sent.size)
                                                            }
                                                        }
                                                    },
                                                    enabled = draft.isNotBlank() && sent.size < 100,
                                                    shape = RoundedCornerShape(20.dp),
                                                    modifier = Modifier.heightIn(min = 52.dp)
                                                ) { Text(Ex.send) }
                                            }
                                            if (sent.size >= 100) Text("本地样例已达 100 条，请重启样例", Modifier.padding(12.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
                        ExpressiveAdaptiveShell(
                            windowClass = windowClass,
                            homeTab = nav.homeTab,
                            onSelectTab = { tab ->
                                if (windowClass != ExpressiveWindowClass.Expanded) {
                                    nav.resetToHome(tab)
                                    onInChatChanged(false)
                                } else {
                                    nav.homeTab = tab
                                }
                            },
                            tabsEnabled = launcherHome || realDialogs,
                            hasDetail = inSubScreen,
                            onNewChat = if (launcherHome) ({
                                if (windowClass != ExpressiveWindowClass.Expanded) {
                                    nav.resetToHome(HomeTab.Contacts)
                                    onInChatChanged(false)
                                } else {
                                    nav.homeTab = HomeTab.Contacts
                                }
                            }) else null,
                            onOpenSavedMessages = openSavedMessages,
                            savedMessagesSelected = savedMessagesSelected,
                            railHeader = if (isExpanded && !launcherHome) ({
                                TextButton(
                                    onClick = callbacks.onFinishHost,
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                                ) {
                                    Text("关闭", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                                }
                            }) else null,
                            listPane = listContent,
                            detailPane = detailContent
                        )
                    }
                }
            }
        }
    }
}
