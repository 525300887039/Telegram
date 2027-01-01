package org.telegram.ui.expressive

import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.drop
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
    theme: ThemeChoice,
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

    var settingsRevision by remember { mutableIntStateOf(0) }
    // Lives above the tab/sub-page branches: returning from a page of settings keeps the scroll position.
    val settingsListState = rememberLazyListState()
    var draft by rememberSaveable { mutableStateOf(prefs.getString("draft", "") ?: "") }
    var reply by rememberSaveable { mutableStateOf(prefs.getBoolean("reply", false)) }
    var sent by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var realDialogs by rememberSaveable { mutableStateOf(launcherHome || !debugDemoAllowed) }
    var unread by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }

    val listState = rememberLazyListState()
    val dialogListPositions = rememberDialogListPositions()
    val dialogListViews = rememberDialogListViews()
    val contactListViews = rememberContactListViews()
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
    var pendingProxyPreview by remember { mutableStateOf<SharedConfig.ProxyInfo?>(null) }
    var pendingStickerSet by remember { mutableStateOf<ExpressiveIncomingAction.OpenStickerSet?>(null) }
    var loginLinkNotice by remember { mutableStateOf(false) }
    var lastHandledActionToken by remember { mutableLongStateOf(0L) }
    val links = remember { LinkLookup(scope) { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() } }
    // Whoever goes to another page meanwhile is not taken away from there.
    LaunchedEffect(nav, activeAccount) {
        links.cancel()
        snapshotFlow { nav.current }.drop(1).collect { links.cancel() }
    }

    fun showChat(open: () -> Unit) {
        hideKeyboardNow()
        onInChatChanged(false)
        realDialogs = true
        nav.homeTab = HomeTab.Chats
        open()
    }
    fun openById(account: DialogAccount, dialogId: Long) = links.start(ExCommon.couldnTOpenThisChat, { resolveDialogSelectionById(account, dialogId) ?: error(ExCommon.couldnTOpenThisChatRight) }) {
        hideKeyboardNow()
        nav.openChat(it)
    }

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
            if (parsed != null) pendingProxyPreview = parsed
            else Toast.makeText(context, ExCommon.invalidProxyLinkFormat, Toast.LENGTH_SHORT).show()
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
                Toast.makeText(context, ExCommon.targetAccountLoggedOutOrRe, Toast.LENGTH_SHORT).show()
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
                Toast.makeText(context, ExCommon.chatNotFoundInLocalCache, Toast.LENGTH_SHORT).show()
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
            Toast.makeText(context, ExCommon.logInFirstToOpenThis, Toast.LENGTH_SHORT).show()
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
                nav.push(ExpressiveDestination.ShareSheet(action.pending, activeAccount))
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
            is ExpressiveIncomingAction.OpenUsername -> links.start(ExCommon.couldnTOpenThisLink, { resolveUsernameSelection(acc, action.username) }) { sel ->
                showChat {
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
            }
            is ExpressiveIncomingAction.OpenPrivateChannelPost -> links.start(ExCommon.couldnTOpenThisLink, {
                resolveDialogSelectionById(acc, -action.channelId, action.anchorMessageId, action.topicId) ?: error(ExCommon.youHavenTJoinedThisPrivate)
            }) { sel ->
                showChat {
                    nav.popToChatOrOpen(sel, initialAnchorId = action.anchorMessageId)
                    if (action.commentId > 0 && action.anchorMessageId > 0 && sel.kind == PeerKind.Channel) {
                        nav.push(ExpressiveDestination.ChannelComments(sel, action.anchorMessageId, 0L, commentId = action.commentId))
                    }
                }
            }
            is ExpressiveIncomingAction.JoinInviteHash -> links.start(ExCommon.inviteLinkIsInvalidOrExpired, { checkExpressiveInvite(acc, action.hash) }) { (known, preview) ->
                if (known != null) showChat { nav.popToChatOrOpen(known) } else pendingInvitePreview = preview
            }
            is ExpressiveIncomingAction.ResolvePhone -> links.start(ExCommon.couldnTOpenThisPhoneNumber, { resolvePhoneSelection(acc, action.phone) }) { sel ->
                showChat { nav.popToChatOrOpen(sel) }
            }
            is ExpressiveIncomingAction.OpenStickerSet -> pendingStickerSet = action
            is ExpressiveIncomingAction.LoginLink -> loginLinkNotice = true
            is ExpressiveIncomingAction.VoipCall -> Unit
            is ExpressiveIncomingAction.UnsupportedNotice -> Unit
        }
    }

    val origins = remember(destination, activeAccount, foreground, passcodeLocked) { ChatOriginNavigation(destination) }
    fun openChatUrl(url: String) = origins.openUrl(url, callbacks.onOpenUrl)
    val originRequest = origins.pending
    LaunchedEffect(originRequest) {
        val request = originRequest ?: return@LaunchedEffect
        val account = activeAccount ?: return@LaunchedEffect
        if (!foreground || passcodeLocked) return@LaunchedEffect
        fun current() = origins.current(request, nav.current, account) &&
            account.slot == UserConfig.selectedAccount && account.isCurrent() && !isExpressivePasscodeLocked()
        if (!current()) {
            if (origins.pending === request) origins.cancel()
            return@LaunchedEffect
        }
        var failure: String? = null
        val next = try {
            inTime(ExCommon.couldnTOpenThisLink) { request.resolve() }
        } catch (error: IllegalStateException) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            failure = error.message
            null
        }
        ensureActive()
        val deliver = current()
        if (origins.pending === request) origins.cancel()
        if (!deliver) return@LaunchedEffect
        if (next == null) {
            val message = failure ?: when {
                request.messageId > 0 -> ExCommon.originalMessageWasDeletedIsInaccessible
                (request.peer?.dialogId ?: 0L) > 0 -> ExCommon.userProfileNotFound
                else -> ExCommon.chatNotFoundPleaseTryAgain
            }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        } else {
            hideKeyboardNow()
            nav.push(next)
        }
    }

    val accounts = remember(settingsRevision, accountRevision) { readNativeSettingsAccounts() }
    fun switchAccount(slot: Int) = nav.leaving {
        hideKeyboardNow()
        callbacks.onSwitchAccount(slot)
        nav.clearForAccountChange()
        settingsRevision++
    }
    val savedMessagesSelected = (destination as? ExpressiveDestination.Chat)?.selection?.kind == PeerKind.Self
    val openSavedMessages: (() -> Unit)? = if (activeAccount != null && realDialogs) ({
        nav.leaving {
            hideKeyboardNow()
            onInChatChanged(false)
            nav.openFromList(ChatSelection(activeAccount, activeAccount.userId, Ex.savedMessages, PeerKind.Self, null))
        }
    }) else null
    // The same one that the list is shown with. The rail asks it for a search while another page is open.
    val listView = activeAccount?.let { account -> dialogListViews.getOrPut(account.key) { DialogListView() } }

    ExpressiveTheme(theme) {
        if (passcodeLocked) {
            ExpressivePasscodeGate(onUnlocked = onUnlocked)
            return@ExpressiveTheme
        }

        pendingProxyPreview?.let { proxy ->
            AskDialog(
                ExCommon.useThisProxy, ExCommon.use, onDismiss = { pendingProxyPreview = null },
                onAction = {
                    val added = SharedConfig.addProxy(proxy)
                    val callsEnabled = MessagesController.getGlobalMainSettings().getBoolean("proxy_enabled_calls", false)
                    applyActiveProxyPrefs(added, enabled = true, callsEnabled = callsEnabled)
                    pendingProxyPreview = null
                    settingsRevision++
                    Toast.makeText(context, ExCommon.proxyAddedAndEnabled, Toast.LENGTH_SHORT).show()
                }
            ) { Text("${if (proxy.secret.isNullOrEmpty()) "SOCKS5" else "MTProto"} · ${proxy.address}:${proxy.port}") }
        }

        pendingInvitePreview?.let { invite ->
            activeAccount?.let { account ->
                InviteDialog(account, invite, onDismiss = { pendingInvitePreview = null }, onJoined = { joined ->
                    pendingInvitePreview = null
                    if (joined != null) showChat { nav.popToChatOrOpen(joined) }
                    else Toast.makeText(context, ExCommon.joinRequestSentWaitingForAdmin, Toast.LENGTH_SHORT).show()
                })
            }
        }
        pendingStickerSet?.let { req ->
            activeAccount?.let { acc -> StickerSetLinkDialog(acc.slot, req.shortName, req.emoji, onDismiss = { pendingStickerSet = null }) }
        }
        if (loginLinkNotice) {
            AlertDialog(
                onDismissRequest = { loginLinkNotice = false },
                shape = RoundedCornerShape(24.dp),
                title = { Text(ExCommon.scanQrCodeToConfirmLogin) },
                text = {
                    Text(
                        ExCommon.thisLinkWillLogAnotherDevice +
                            ExCommon.ifYouAreLoggingInOn(SettingsSubSection.Sessions.title)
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
            val chatBar = remember(destination) { ChatBarSlot() }
            val listBar = remember { ListBarSlot() }
            fun goBack() {
                hideKeyboardNow()
                val within = chatBar.back.lastOrNull()
                if (within != null) within() else if (inChat) onInChatChanged(false) else nav.pop()
            }
            CompositionLocalProvider(
                LocalExpressiveWindowClass provides windowClass,
                LocalReducedMotion provides reducedMotion,
                LocalChatBar provides chatBar,
                LocalListBar provides listBar
            ) {
                val detailTitleContent: @Composable () -> Unit = {
                    val instead = chatBar.title
                    if (instead != null) instead() else when (destination) {
                        is ExpressiveDestination.Chat -> {
                            val sel = destination.selection
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.clickable(onClickLabel = ExMedia.viewProfile) {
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
                                    if (liveHeader.text.isNotEmpty()) Text(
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
                            Text(ExCommon.info, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        is ExpressiveDestination.GroupManagement -> {
                            Column {
                                Text(manageTitle(destination.selection), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(destination.selection.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        is ExpressiveDestination.ChannelComments -> {
                            Column {
                                Text(ExCommon.comments, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(destination.selection.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        is ExpressiveDestination.CreateGroup -> {
                            Text(ExGroup.newGroup, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        is ExpressiveDestination.CreateChannel -> {
                            Text(ExGroup.newChannel, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        is ExpressiveDestination.AddContact -> {
                            Text(ExProfile.addContact, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        is ExpressiveDestination.SettingsSub -> {
                            Text(destination.section.title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        is ExpressiveDestination.ReactionRank -> {
                            Column {
                                Text(ExProfile.reactionRanking, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(destination.selection.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        is ExpressiveDestination.ShareSheet -> {
                            Text(ExCommon.shareTo, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        ExpressiveDestination.Home -> {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (inChat && debugDemoAllowed) {
                                    ExpressiveAvatar(ExCommon.linXiao, 1L, PeerKind.User, size = 34.dp)
                                }
                                val connection = if (activeAccount != null && realDialogs) rememberConnectionNote(activeAccount.slot) else null
                                val subtitle = when {
                                    inChat && debugDemoAllowed -> ExCommon.onlineLocalDemo
                                    nav.homeTab != HomeTab.Chats -> ""
                                    connection != null -> connection
                                    realDialogs -> if (launcherHome) "" else ExCommon.expressiveLocalChatList
                                    debugDemoAllowed -> ExCommon.expressiveDemo
                                    else -> ""
                                }
                                HomeTitle(if (inChat && debugDemoAllowed) ExCommon.linXiao else nav.homeTab.label, subtitle, listBar.tabs)
                            }
                        }
                    }
                }

                // It belongs to the list, and makes way for a search and for what can be done with the chosen chats.
                val newChat: @Composable () -> Unit = {
                    val overChats = nav.homeTab == HomeTab.Chats && realDialogs && launcherHome && listBar.taken == null
                    if (activeAccount != null && (overChats || nav.homeTab == HomeTab.Contacts)) NewChatButton(
                        activeAccount, onPickContact = if (overChats) ({ nav.homeTab = HomeTab.Contacts }) else null
                    ) {
                        hideKeyboardNow()
                        nav.push(it)
                    }
                }
                val themeButton: @Composable () -> Unit = {
                    val dark = theme.dark
                    if (debugDemoAllowed) TextButton(onClick = { theme.mode = if (dark) ExpressiveThemeMode.Light else ExpressiveThemeMode.Dark }) {
                        Text(if (dark) ExSettings.light else ExSettings.dark)
                    }
                }
                val readable = if (windowClass == ExpressiveWindowClass.Medium) Modifier.widthIn(max = READABLE_WIDTH) else Modifier

                Scaffold(
                    modifier = if (Build.VERSION.SDK_INT < 26) Modifier.background(Color.Black).windowInsetsPadding(
                        if (Build.VERSION.SDK_INT < 23) WindowInsets.systemBars else WindowInsets.navigationBars
                    ) else Modifier,
                    topBar = {
                        // Beside a rail there is nothing for it to say.
                        if (isCompact) PageBar(
                            listBar,
                            title = { detailTitleContent() },
                            leading = {
                                if (inSubScreen) BarButton(ExpressiveIcons.Back, Ex.back, onClick = ::goBack)
                                else if (!launcherHome) TextButton(onClick = callbacks.onFinishHost) { Text(Ex.close) }
                                else AccountButton(accounts, ::switchAccount)
                            },
                            tools = {
                                chatBar.shownTools?.invoke()
                                if (!inSubScreen && nav.homeTab == HomeTab.Chats && openSavedMessages != null) {
                                    IconButton(onClick = openSavedMessages) {
                                        Icon(ExpressiveIcons.Bookmark, contentDescription = Ex.savedMessages, modifier = Modifier.size(22.dp))
                                    }
                                }
                                // The search of the chats has the contacts as well.
                                if (!inSubScreen && nav.homeTab == HomeTab.Contacts && listView != null) {
                                    BarButton(ExpressiveIcons.Search, Ex.search) { nav.searchChats(listView, beside = false) }
                                }
                                themeButton()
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
                    floatingActionButton = { if (isCompact && !inSubScreen) newChat() },
                    containerColor = MaterialTheme.colorScheme.background
                ) { padding ->
                    val listContent: @Composable () -> Unit = {
                        Column(Modifier.fillMaxSize()) {
                            if (!isCompact) PaneBar(listBar)
                            if (!inSubScreen && debugDemoAllowed && nav.homeTab == HomeTab.Chats) {
                                Row(Modifier.padding(horizontal = 16.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilterChip(!realDialogs, { realDialogs = false }, label = { Text(ExCommon.demo) }, shape = RoundedCornerShape(16.dp))
                                    FilterChip(realDialogs, { realDialogs = true }, label = { Text(ExCommon.liveChats) }, shape = RoundedCornerShape(16.dp))
                                    if (!isCompact) themeButton()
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
                                onOpenWithAnchor = { account, row, anchorId ->
                                    hideKeyboardNow()
                                    nav.openFromList(ChatSelection(account, row.id, row.name, row.kind, row.avatarFile), initialAnchorId = anchorId)
                                },
                                activeAccountSlot = activeAccount?.slot ?: UserConfig.selectedAccount
                                ) { account, row ->
                                hideKeyboardNow()
                                nav.openFromList(ChatSelection(account, row.id, row.name, row.kind, row.avatarFile))
                            }
                            if (!inChat && nav.homeTab == HomeTab.Contacts) {
                                ExpressiveContactsTab(
                                    account = activeAccount,
                                    views = contactListViews,
                                    onAddContact = {
                                        activeAccount?.let {
                                            hideKeyboardNow()
                                            nav.push(ExpressiveDestination.AddContact(it))
                                        }
                                    },
                                    onOpen = {
                                        hideKeyboardNow()
                                        realDialogs = true
                                        nav.openFromList(it)
                                    }
                                )
                            } else if (!inChat && nav.homeTab == HomeTab.Settings) {
                                ExpressiveSettingsScreen(
                                    accounts = accounts,
                                    onOpen = { section ->
                                        nav.leaving {
                                            hideKeyboardNow()
                                            nav.openFromList(ExpressiveDestination.SettingsSub(section))
                                        }
                                    },
                                    onSwitchAccount = ::switchAccount,
                                    onAddAccount = remember(settingsRevision, accountRevision) { findAvailableAuthSlot() }?.let { slot -> { onAddAccountSlotChanged(slot) } },
                                    onLogout = { slot ->
                                        hideKeyboardNow()
                                        performExpressiveLogout(slot, chatDrafts) {
                                            onInChatChanged(false)
                                            nav.clearForAccountChange()
                                            settingsRevision++
                                        }
                                    },
                                    listState = settingsListState
                                )
                            } else if (!inChat && debugDemoAllowed && !realDialogs) {
                                OutlinedTextField(
                                    query, { query = it },
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                                    placeholder = { Text(ExSettings.searchChats) },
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
                                    FilterChip(!unread, { unread = false }, label = { Text(Ex.all) }, shape = RoundedCornerShape(16.dp))
                                    FilterChip(unread, { unread = true }, label = { Text(ExCommon.unread) }, shape = RoundedCornerShape(16.dp))
                                }
                                LazyColumn(Modifier.weight(1f), state = listState, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    val people = listOf(
                                        Triple(ExCommon.linXiao, ExCommon.shallWeTryThisBuildTogether, 2),
                                        Triple(ExCommon.productTeam, ExCommon.chenYueTwoPaneInteractionUpdated, 12),
                                        Triple(ExCommon.androidDev, ExCommon.twoPaneReadingOnFoldables, 48),
                                        Triple(ExCommon.designBookClub, ExCommon.motionFocusNewTopicReplies, 0),
                                        Triple(Ex.savedMessages, ExCommon.savedDesignReviewChecklist, 0)
                                    ).filter { (!unread || it.third > 0) && (it.first.contains(query) || it.second.contains(query)) }
                                    if (people.isEmpty()) item { Text(ExCommon.noMatchingChats, Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                    items(people, key = { it.first }) { (name, preview, count) ->
                                        val peerKind = when (name) {
                                            Ex.savedMessages -> PeerKind.Self
                                            ExCommon.androidDev -> PeerKind.Channel
                                            ExCommon.productTeam, ExCommon.designBookClub -> PeerKind.Group
                                            else -> PeerKind.User
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(22.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                                            modifier = Modifier.fillMaxWidth().then(if (name == ExCommon.linXiao) Modifier.clickable { onInChatChanged(true) } else Modifier)
                                        ) {
                                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                                ExpressiveAvatar(name, name.hashCode().toLong(), peerKind, size = 48.dp)
                                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                                    Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    Text(preview, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                    Text("09:38", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    if (count > 0) Badge { Text("${count}") }
                                                }
                                            }
                                        }
                                    }
                                    item { Text(ExCommon.onlyLinXiaoSChatCan, Modifier.padding(16.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                }
                            }
                        }
                    }

                    val detailContent: @Composable () -> Unit = {
                        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                            if (!isCompact && inSubScreen) {
                                Surface(color = MaterialTheme.colorScheme.surface) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 56.dp)
                                            .padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        // Beside the list a page is closed. Where it covers the list, that is what is behind it.
                                        val deeper = !isExpanded || nav.backStack.size > 2 || chatBar.back.isNotEmpty()
                                        BarButton(if (deeper) ExpressiveIcons.Back else ExpressiveIcons.Close, if (deeper) Ex.back else Ex.close, onClick = ::goBack)
                                        Box(Modifier.weight(1f)) {
                                            detailTitleContent()
                                        }
                                        chatBar.shownTools?.invoke()
                                    }
                                }
                                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            }
                            Column(Modifier.weight(1f).then(readable).fillMaxWidth()) { OpenPage(nav, destination) { when (destination) {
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
                                            onOpenUsername = origins::openUsername,
                                            onOpenUrl = ::openChatUrl,
                                            onOpenPeer = origins::openPeer,
                                            onCancelPendingOrigin = origins::cancel,
                                            originPending = { origins.pending != null },
                                            onOpenDialogWithDraft = { sel ->
                                                if (sel.dialogId == reading.dialogId) draftReloadNonce++
                                                hideKeyboardNow()
                                                nav.openChat(sel)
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
                                    val sharedRepo = rememberInPage("shared media") { nativeSharedMediaRepository(sel.account, sel.dialogId) }
                                    val profileActions = remember(sel) {
                                        nativeProfileActions(
                                            selection = sel,
                                            // A group that was opened from its chat has the arrow for the way there. A person is there to be written to.
                                            onOpenThisChat = if (sel.dialogId < 0 && nav.cameFrom(sel)) null else ({ hideKeyboardNow(); nav.popToChatOrOpen(sel) }),
                                            onStartCall = { video -> callbacks.onStartCall(sel, video) },
                                            onSearch = { nav.popToChatOrOpen(sel, autoOpenSearch = true) },
                                            onManageGroup = { nav.push(ExpressiveDestination.GroupManagement(sel)) },
                                            onReactionRank = {
                                                if (sel.dialogId < 0 && sel.account.isCurrent()) {
                                                    hideKeyboardNow()
                                                    nav.push(ExpressiveDestination.ReactionRank(sel, emptyList()))
                                                }
                                            },
                                            onJumpToMessage = { msgId -> nav.openMessage(sel, msgId) },
                                            onOpenUrl = callbacks.onOpenUrl,
                                            onOpenChat = { chatDialogId, _ -> openById(sel.account, chatDialogId) }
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
                                        onOpenMember = { userId ->
                                            // Oneself is not the chat with the own notes.
                                            if (userId == sel.account.userId) nav.push(ExpressiveDestination.SettingsSub(SettingsSubSection.EditProfile)) else scope.launch {
                                                val member = resolveDialogSelectionById(sel.account, userId)
                                                if (member == null || nav.current !== destination) return@launch
                                                hideKeyboardNow()
                                                nav.push(ExpressiveDestination.Profile(member))
                                            }
                                        },
                                        onOpenTopic = { topicId -> hideKeyboardNow(); nav.openChat(sel.copy(initialTopicId = topicId)) },
                                        onChatDeleted = { nav.resetToHome(HomeTab.Chats) }
                                    )
                                }
                                is ExpressiveDestination.ChannelComments -> key(destination) {
                                    ChannelCommentsScreen(
                                        destination = destination,
                                        store = chatDrafts,
                                        onOpenUsername = origins::openUsername,
                                        onOpenUrl = ::openChatUrl,
                                        onOpenPeer = origins::openPeer,
                                        onCancelPendingOrigin = origins::cancel,
                                        originPending = { origins.pending != null },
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
                                            onOpenPeer = { nav.push(ExpressiveDestination.Profile(it)) },
                                            onPasscodeChanged = {
                                                onPasscodeLockedChanged(isExpressivePasscodeLocked())
                                                ExpressiveSecureState.bump()
                                                settingsRevision++
                                            }
                                        )
                                        SettingsSubSection.AdFilter -> ExpressiveAdFilterSettingsScreen(slot)
                                        SettingsSubSection.Chat -> ExpressiveChatSettingsScreen(
                                            accountSlot = slot,
                                            onOpenAdFilter = { nav.push(ExpressiveDestination.SettingsSub(SettingsSubSection.AdFilter)) },
                                            themeMode = theme.mode,
                                            onThemeMode = { theme.mode = it },
                                            dynamicColor = theme.dynamicColor,
                                            onDynamicColor = { theme.dynamicColor = it }
                                        )
                                        SettingsSubSection.DataStorage -> ExpressiveDataStorageScreen(slot, onOpenProxy = { nav.push(ExpressiveDestination.SettingsSub(SettingsSubSection.Proxy)) })
                                        SettingsSubSection.Sessions -> ExpressiveSessionsSettingsScreen(slot)
                                        SettingsSubSection.Proxy -> ExpressiveProxySettingsScreen(slot)
                                        SettingsSubSection.Folders -> ExpressiveFoldersSettingsScreen(slot)
                                        SettingsSubSection.EditProfile -> ExpressiveEditProfileScreen(
                                            accountSlot = slot,
                                            onProfileUpdated = { settingsRevision++ },
                                            onLeave = { nav.pop() }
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
                                        onJumpToMessage = { msgId -> nav.openMessage(destination.selection, msgId) }
                                    )
                                }
                                is ExpressiveDestination.ShareSheet -> {
                                    val shareAcc = activeAccount
                                    if (shareAcc == null) {
                                        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                            Text(ExCommon.notLoggedInCannotSendShared, style = MaterialTheme.typography.bodyLarge)
                                            Button(onClick = { nav.pop() }) { Text(Ex.back) }
                                        }
                                    } else {
                                        key(destination.pending.token) {
                                            ExpressiveShareSheetScreen(
                                                account = shareAcc,
                                                pending = destination.pending,
                                                session = destination.session,
                                                current = { nav.current === destination },
                                                onSentAndOpen = { sel ->
                                                    if (nav.finishShare(destination.pending.token, sel)) hideKeyboardNow()
                                                },
                                                onCancel = {
                                                    if (nav.finishShare(destination.pending.token)) hideKeyboardNow()
                                                }
                                            )
                                        }
                                    }
                                }
                                ExpressiveDestination.Home -> if (inChat && debugDemoAllowed) {
                                    Surface(Modifier.weight(1f).fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainer) {
                                        LazyColumn(Modifier.fillMaxSize(), state = chatState, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                            item {
                                                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                                    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                                        Text(ExChat.today, Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    }
                                                }
                                            }
                                            item { DemoBubble(ExCommon.wouldPuttingFrequentActionsCloserMake, false) }
                                            item { DemoBubble(ExCommon.iDLikeToTryChatting, true) }
                                            item { DemoBubble(ExCommon.shallWeTryThisBuildTogether, false) }
                                            item { TextButton(onClick = { reply = true; prefs.edit().putBoolean("reply", true).apply() }) { Text(ExCommon.replyToThisMessage) } }
                                            items(sent.size, key = { "sent${it}" }) { i -> DemoBubble(sent[i], true) }
                                        }
                                    }
                                    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp), tonalElevation = 2.dp) {
                                        Column(Modifier.fillMaxWidth()) {
                                            if (reply) Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(16.dp), modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp).fillMaxWidth()) {
                                                Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                                    Column(Modifier.weight(1f)) {
                                                        Text(ExCommon.replyToLinXiao, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
                                                        Text(ExCommon.shallWeTryThisBuildTogether, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                                                    }
                                                    TextButton(onClick = { reply = false; prefs.edit().putBoolean("reply", false).apply() }) { Text(Ex.cancel) }
                                                }
                                            }
                                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                OutlinedTextField(
                                                    draft, { saveDraft(it) },
                                                    Modifier.weight(1f),
                                                    placeholder = { Text(ExCommon.writeSomething) },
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
                                                            sent = ArrayList(sent).apply { add((if (reply) ExCommon.replyToLinXiao2 else "") + draft.trim()) }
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
                                            if (sent.size >= 100) Text(ExCommon.localDemoReached100MessagesPlease, Modifier.padding(12.dp))
                                        }
                                    }
                                }
                            } } }
                        }
                    }

                    // The rail goes up to the edge of the window, and the panes beside it leave the room above them free.
                    val top = if (isCompact) 0.dp else padding.calculateTopPadding()
                    val direction = LocalLayoutDirection.current
                    val around = PaddingValues(
                        padding.calculateStartPadding(direction), padding.calculateTopPadding() - top, padding.calculateEndPadding(direction), padding.calculateBottomPadding()
                    )
                    Box(Modifier.fillMaxSize().padding(around).consumeWindowInsets(padding).imePadding()) {
                        ExpressiveAdaptiveShell(
                            windowClass = windowClass,
                            hasDetail = inSubScreen,
                            top = top,
                            rail = {
                                val searching = listView?.searching == true && nav.homeTab == HomeTab.Chats && (isExpanded || !inSubScreen)
                                val inOpenChat = destination is ExpressiveDestination.Chat || destination is ExpressiveDestination.ChannelComments
                                ExpressiveNavRail(
                                    selected = nav.homeTab.takeIf { !savedMessagesSelected && !searching },
                                    onSelectTab = { tab ->
                                        nav.leaving {
                                            nav.selectTab(tab, listView, beside = isExpanded)
                                            if (!isExpanded) onInChatChanged(false)
                                        }
                                    },
                                    tabsEnabled = launcherHome || realDialogs,
                                    onSearch = if (listView != null && realDialogs) ({
                                        nav.leaving {
                                            nav.searchChats(listView, beside = isExpanded)
                                            if (!isExpanded) onInChatChanged(false)
                                        }
                                    }) else null,
                                    searching = searching,
                                    onOpenSavedMessages = openSavedMessages,
                                    savedMessagesSelected = savedMessagesSelected,
                                    // The bar of a chat says it as well.
                                    note = if (activeAccount != null && realDialogs && !inOpenChat) rememberConnectionNote(activeAccount.slot) else null,
                                    top = top,
                                    header = {
                                        if (launcherHome) AccountButton(accounts, ::switchAccount)
                                        else TextButton(onClick = callbacks.onFinishHost, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)) {
                                            Text(Ex.close, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                                        }
                                    }
                                )
                            },
                            listPane = {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                                    Box(readable.fillMaxSize().semantics { if (!isCompact) paneTitle = nav.homeTab.label }) {
                                        listContent()
                                        if (!isCompact) {
                                            Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) { newChat() }
                                            ChosenBar(listBar, Modifier.align(Alignment.BottomCenter))
                                        }
                                    }
                                }
                            },
                            detailPane = detailContent
                        )
                    }
                }
                BusyLine(links.busy || origins.pending != null, Modifier.align(Alignment.TopCenter).statusBarsPadding())
            }
        }
    }
}
