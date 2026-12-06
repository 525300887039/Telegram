package org.telegram.ui.expressive

import android.content.Context
import android.os.Build
import android.view.View
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.EdgeToEdgeSupportMode
import org.telegram.ui.ActionBar.Theme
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.telegram.messenger.LocaleController

/** Debug-only study with an isolated local chat demo and a read-only controller view. */
class ExpressiveHomeFragment @JvmOverloads constructor(internal val launcherHome: Boolean = false) : BaseFragment() {
    private val prefs by lazy { parentActivity.getSharedPreferences("expressive_debug_study", Context.MODE_PRIVATE) }
    private var inChat by mutableStateOf(false)
    internal val nav = ExpressiveNavState()
    private val activeChatSelection: ChatSelection?
        get() = when (val dest = nav.current) {
            is ExpressiveDestination.Chat -> dest.selection
            is ExpressiveDestination.ChannelComments -> dest.selection
            else -> null
        }
    private val chatDrafts by lazy { ChatDraftStore(parentActivity.getSharedPreferences("expressive_chat_drafts", Context.MODE_PRIVATE), java.io.File(parentActivity.filesDir, "expressive-attachments")) }
    private var imeVisible = false
    private var mediaActive by mutableStateOf(false)
    private var studyDark = Theme.isCurrentThemeDark()
    override fun isLightStatusBar(): Boolean = !studyDark
    override fun getEdgeToEdgeSupportMode() = EdgeToEdgeSupportMode.FULL
    override fun getNavigationBarColor(): Int = if (Build.VERSION.SDK_INT < 26) android.graphics.Color.BLACK else super.getNavigationBarColor()
    private var compose: ComposeView? = null
    private var attachmentResult: kotlinx.coroutines.CancellableContinuation<List<android.net.Uri>>? = null
    private var attachmentRequestCode = 7340
    private var audioPermissionResult: kotlinx.coroutines.CancellableContinuation<Boolean>? = null
    private var audioPermissionRequestCode = 7440
    private data class ExternalChatRoute(val selection: ChatSelection, val anchorMessageId: Int, val token: Long)

    private var chatBackHandler: (() -> Boolean)? = null
    private var dialogMultiSelect by mutableStateOf(false)
    private var pendingExternalRoute by mutableStateOf<ExternalChatRoute?>(null)
    private var passcodeLocked by mutableStateOf(false)
    private var addAccountSlot by mutableStateOf<Int?>(null)

    internal fun openExternalChat(selection: ChatSelection, anchorMessageId: Int = 0) {
        pendingExternalRoute = ExternalChatRoute(selection, anchorMessageId, System.nanoTime())
    }

    private suspend fun pickAttachments(kind: String): List<android.net.Uri> {
        val selection = activeChatSelection ?: error("请先选择会话。")
        val identity = selection.account
        check(identity.isCurrent() && !org.telegram.messenger.SharedConfig.appLocked && !org.telegram.messenger.SharedConfig.isWaitingForPasscodeEnter)
        val uris = kotlinx.coroutines.suspendCancellableCoroutine<List<android.net.Uri>> { continuation ->
            check(attachmentResult == null) { "文件选择器已打开。" }
            attachmentResult = continuation
            continuation.invokeOnCancellation { if (attachmentResult === continuation) attachmentResult = null }
            try { startActivityForResult(attachmentIntent(kind), ++attachmentRequestCode) }
            catch (error: Exception) { attachmentResult = null; continuation.resumeWith(Result.failure(error)) }
        }
        check(activeChatSelection == selection && identity.isCurrent() && !org.telegram.messenger.SharedConfig.appLocked && !org.telegram.messenger.SharedConfig.isWaitingForPasscodeEnter) { "账号已变化，请重新选择。" }
        return uris
    }

    private suspend fun pickAttachment(kind: String): android.net.Uri? = pickAttachments(kind).firstOrNull()

    private suspend fun requestAudioPermission(): Boolean {
        val activity = parentActivity ?: return false
        if (hasRecordAudioPermission(activity)) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            if (audioPermissionResult != null) {
                continuation.resumeWith(Result.success(false))
                return@suspendCancellableCoroutine
            }
            audioPermissionResult = continuation
            continuation.invokeOnCancellation { if (audioPermissionResult === continuation) audioPermissionResult = null }
            try {
                activity.requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), ++audioPermissionRequestCode)
            } catch (_: Exception) {
                audioPermissionResult = null
                if (continuation.isActive) continuation.resumeWith(Result.success(false))
            }
        }
    }

    override fun onRequestPermissionsResultFragment(requestCode: Int, permissions: Array<out String>?, grantResults: IntArray?) {
        super.onRequestPermissionsResultFragment(requestCode, permissions, grantResults)
        if (requestCode == audioPermissionRequestCode) {
            val continuation = audioPermissionResult; audioPermissionResult = null
            val granted = grantResults != null && grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (continuation?.isActive == true) continuation.resumeWith(Result.success(granted))
        }
    }

    override fun onActivityResultFragment(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResultFragment(requestCode, resultCode, data)
        if (requestCode == attachmentRequestCode) {
            val continuation = attachmentResult; attachmentResult = null
            val uris = if (resultCode == android.app.Activity.RESULT_OK && data != null) {
                val clip = data.clipData
                if (clip != null && clip.itemCount > 0) {
                    (0 until minOf(clip.itemCount, MAX_DRAFT_ATTACHMENTS)).mapNotNull { clip.getItemAt(it)?.uri }
                } else {
                    listOfNotNull(data.data)
                }
            } else emptyList()
            if (continuation?.isActive == true) continuation.resumeWith(Result.success(uris))
        }
    }
    override fun createView(context: Context): View {
        actionBar.setAddToContainer(false)
        return ComposeView(context).also {
            compose = it
            fragmentView = it
            it.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            it.setContent {
                CompositionLocalProvider(
                    LocalLayoutDirection provides if (LocaleController.isRTL) LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalChatMediaActive provides mediaActive,
                    LocalAttachmentPicker provides ::pickAttachment,
                    LocalMultiAttachmentPicker provides ::pickAttachments,
                    LocalAudioPermissionRequester provides ::requestAudioPermission
                ) {
                    Study()
                }
            }
        }
    }
    override fun onBackPressed(invoked: Boolean): Boolean {
        if (passcodeLocked) {
            if (invoked) parentActivity?.moveTaskToBack(true)
            return false
        }
        if (addAccountSlot != null) {
            if (invoked) {
                org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
                addAccountSlot = null
            }
            return false
        }
        if (imeVisible) {
            if (invoked) org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
            return false
        }
        val inner = chatBackHandler
        if (activeChatSelection != null && inner != null) {
            if (!invoked) return false
            if (inner()) return false
        }
        if (inChat) {
            if (invoked) inChat = false
            return false
        }
        if (nav.canPop || nav.homeTab != HomeTab.Chats) {
            if (invoked) {
                org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
                nav.pop()
            }
            return false
        }
        if (launcherHome) {
            if (invoked) parentActivity?.moveTaskToBack(true)
            return false
        }
        return true
    }
    override fun onResume() {
        super.onResume()
        mediaActive = true
        passcodeLocked = isExpressivePasscodeLocked()
    }
    override fun onPause() {
        mediaActive = false
        chatDrafts.flush()
        super.onPause()
    }
    override fun onLowMemory() {
        ExpressiveBitmapCache.evictAll()
        super.onLowMemory()
    }
    override fun onFragmentDestroy() {
        attachmentResult?.cancel(); attachmentResult = null
        audioPermissionResult?.cancel(); audioPermissionResult = null
        chatBackHandler = null
        chatDrafts.flush()
        compose?.disposeComposition()
        compose = null
        super.onFragmentDestroy()
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
    @Composable private fun Study() {
        val context = androidx.compose.ui.platform.LocalContext.current
        LaunchedEffect(launcherHome) {
            if (launcherHome) {
                kotlinx.coroutines.delay(ExpressiveCrashGuard.HEALTHY_SURVIVAL_MS)
                ExpressiveLauncher.guardFor(context).markHealthy()
            }
        }
        val debugDemoAllowed = org.telegram.messenger.BuildConfig.DEBUG && !launcherHome
        val reducedMotion = remember(context) { isReducedMotionEnabled(context) }
        var themeMode by rememberSaveable {
            mutableStateOf(
                when (prefs.getString("theme_mode", null)) {
                    ExpressiveThemeMode.Light.name -> ExpressiveThemeMode.Light
                    ExpressiveThemeMode.Dark.name -> ExpressiveThemeMode.Dark
                    ExpressiveThemeMode.System.name -> ExpressiveThemeMode.System
                    else -> if (prefs.contains("dark")) {
                        if (prefs.getBoolean("dark", Theme.isCurrentThemeDark())) ExpressiveThemeMode.Dark else ExpressiveThemeMode.Light
                    } else ExpressiveThemeMode.System
                }
            )
        }
        var dynamicColor by rememberSaveable { mutableStateOf(prefs.getBoolean("dynamic_color", true)) }
        val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
        val dark = when (themeMode) {
            ExpressiveThemeMode.System -> systemDark || Theme.isCurrentThemeDark()
            ExpressiveThemeMode.Light -> false
            ExpressiveThemeMode.Dark -> true
        }
        LaunchedEffect(dark) {
            studyDark = dark
            checkSystemBarColors()
        }
        var settingsRevision by remember { mutableIntStateOf(0) }
        var draft by rememberSaveable { mutableStateOf(prefs.getString("draft", "") ?: "") }
        var reply by rememberSaveable { mutableStateOf(prefs.getBoolean("reply", false)) }
        // ponytail: bounded local study history; real integration must use Telegram message storage.
        var sent by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
        var realDialogs by rememberSaveable { mutableStateOf(launcherHome || !debugDemoAllowed) }
        var unread by rememberSaveable { mutableStateOf(false) }
        var query by rememberSaveable { mutableStateOf("") }
        val listState = rememberLazyListState()
        val dialogsListState = rememberLazyListState()
        val chatState = rememberLazyListState()
        val scope = rememberCoroutineScope()
        val destination = nav.current
        val inSubScreen = inChat || destination != ExpressiveDestination.Home
        val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        SideEffect { imeVisible = keyboardVisible }
        fun saveDraft(value: String) { draft = value; prefs.edit().putString("draft", value).apply() }

        val activeAccount = remember(settingsRevision, destination, nav.homeTab) {
            val slot = org.telegram.messenger.UserConfig.selectedAccount
            val config = org.telegram.messenger.UserConfig.getInstance(slot)
            config.currentUser?.let { DialogAccount(slot, it.id, config.loginTime) }
        }
        LaunchedEffect(pendingExternalRoute) {
            val route = pendingExternalRoute ?: return@LaunchedEffect
            org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
            inChat = false
            realDialogs = true
            nav.homeTab = HomeTab.Chats
            nav.popToChatOrOpen(route.selection, initialAnchorId = route.anchorMessageId)
            pendingExternalRoute = null
        }
        val savedMessagesSelected = (destination as? ExpressiveDestination.Chat)?.selection?.kind == PeerKind.Self
        val openSavedMessages: (() -> Unit)? = if (activeAccount != null && realDialogs) ({
            org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
            inChat = false
            nav.openChat(ChatSelection(activeAccount, activeAccount.userId, "收藏消息", PeerKind.Self, null))
        }) else null

        ExpressiveTheme(dark = dark, dynamicColor = dynamicColor) {
            if (passcodeLocked) {
                ExpressivePasscodeGate(onUnlocked = { passcodeLocked = false })
                return@ExpressiveTheme
            }
            val currentAuthSlot = addAccountSlot ?: if (activeAccount == null && !debugDemoAllowed) findAvailableAuthSlot() else null
            if (currentAuthSlot != null) {
                ExpressiveAuthScreen(
                    accountSlot = currentAuthSlot,
                    canCancel = activeAccount != null,
                    onCancel = { addAccountSlot = null },
                    onAuthenticated = {
                        addAccountSlot = null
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
                                org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
                                nav.push(ExpressiveDestination.Profile(sel))
                            }
                        ) {
                            ExpressiveAvatar(sel.name, sel.dialogId, sel.kind, sel.avatarFile, size = 34.dp)
                            Column {
                                Text(sel.name, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val liveHeader = rememberChatHeaderSubtitle(sel)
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
                                val subtitle = when {
                                    inChat && debugDemoAllowed -> "在线 · 本地演示"
                                    nav.homeTab != HomeTab.Chats -> ""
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
                // Older Android versions only support light system-bar icons.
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
                                        org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
                                        inChat = false
                                    } else if (nav.canPop) {
                                        org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
                                        nav.pop()
                                    } else {
                                        finishFragment()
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
                                Text(
                                    nav.homeTab.label,
                                    style = MaterialTheme.typography.titleLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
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
                            drafts = chatDrafts,
                            activeDialogId = activeChatSelection?.dialogId,
                            listPosition = dialogsListState,
                            onMultiSelectChanged = { dialogMultiSelect = it },
                            onOpenWithAnchor = { account, row, anchorId ->
                                org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
                                nav.openChat(ChatSelection(account, row.id, row.name, row.kind, row.avatarFile), initialAnchorId = anchorId)
                            }
                        ) { account, row ->
                            org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
                            nav.openChat(ChatSelection(account, row.id, row.name, row.kind, row.avatarFile))
                        }
                        if (!inChat && nav.homeTab == HomeTab.Contacts) {
                            ExpressiveContactsTab(
                                account = activeAccount,
                                quickActions = ContactsQuickActions(
                                    onNewGroup = { presentFragment(org.telegram.ui.GroupCreateActivity(android.os.Bundle())) },
                                    onNewChannel = { presentFragment(org.telegram.ui.ChannelCreateActivity(android.os.Bundle())) },
                                    onAddContact = { presentFragment(org.telegram.ui.ContactsActivity(android.os.Bundle())) }
                                ),
                                onOpenContact = { account, contact ->
                                    nav.openChat(ChatSelection(account, contact.userId, contact.name, PeerKind.User, contact.avatarFile))
                                }
                            )
                        } else if (!inChat && nav.homeTab == HomeTab.Settings) {
                            val settingsState = remember(settingsRevision, themeMode, dynamicColor) {
                                readNativeSettingsState(themeMode, dynamicColor)
                            }
                            ExpressiveSettingsScreen(
                                state = settingsState,
                                callbacks = ExpressiveSettingsCallbacks(
                                    onSwitchAccount = { slot ->
                                        val act = parentActivity as? org.telegram.ui.LaunchActivity
                                        act?.switchToAccount(slot, true)
                                        nav.clearForAccountChange()
                                        settingsRevision++
                                    },
                                    onAddAccount = { addAccountSlot = findAvailableAuthSlot() },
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
                                        settingsRevision++
                                    },
                                    onSetArchiveRetentionDays = { days ->
                                        org.telegram.messenger.SharedConfig.setLocalArchiveRetentionDays(days)
                                        settingsRevision++
                                    },
                                    onOpenNativeSetting = { targetKey ->
                                        when (targetKey) {
                                            "notifications" -> presentFragment(org.telegram.ui.NotificationsSettingsActivity())
                                            "privacy" -> presentFragment(org.telegram.ui.PrivacySettingsActivity())
                                            "data" -> presentFragment(org.telegram.ui.DataSettingsActivity())
                                            "sessions" -> presentFragment(org.telegram.ui.SessionsActivity(0))
                                            "proxy" -> presentFragment(org.telegram.ui.ProxyListActivity())
                                            "language" -> presentFragment(org.telegram.ui.LanguageSelectActivity())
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
                                    val kind = when (name) {
                                        "收藏消息" -> PeerKind.Self
                                        "Android 开发" -> PeerKind.Channel
                                        "产品协作群", "设计读书会" -> PeerKind.Group
                                        else -> PeerKind.User
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(22.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                                        modifier = Modifier.fillMaxWidth().then(if (name == "林晓") Modifier.clickable { inChat = true } else Modifier)
                                    ) {
                                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                            ExpressiveAvatar(name, name.hashCode().toLong(), kind, size = 48.dp)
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
                                            org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
                                            inChat = false
                                        } else if (nav.canPop) {
                                            org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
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
                                key(reading, destination.initialAnchorId) {
                                    CachedChat(
                                        selection = reading.copy(initialAnchorId = destination.initialAnchorId),
                                        store = chatDrafts,
                                        autoOpenSearch = destination.autoOpenSearch,
                                        onOpenReactionRank = { loaded ->
                                            if (reading.dialogId < 0 && reading.account.isCurrent()) {
                                                val objs = ArrayList(loaded.mapNotNull { msg ->
                                                    msg.source?.let { org.telegram.messenger.MessageObject(reading.account.slot, it, false, false) }
                                                })
                                                presentFragment(org.telegram.ui.ChannelReactionRankActivity(-reading.dialogId, objs))
                                            }
                                        },
                                        onOpenComments = { msg ->
                                            if (msg.commentsChannelId != 0L) {
                                                org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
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
                                        onOpenUsername = { username ->
                                            if (reading.account.isCurrent()) {
                                                org.telegram.messenger.MessagesController.getInstance(reading.account.slot)
                                                    .openByUserName(username, this@ExpressiveHomeFragment, 0)
                                            }
                                        },
                                        onOpenUrl = { url ->
                                            parentActivity?.let { org.telegram.messenger.browser.Browser.openUrl(it, url) }
                                        },
                                        onRegisterBackHandler = { handler -> chatBackHandler = handler },
                                        onAccountGone = {
                                            org.telegram.messenger.AndroidUtilities.hideKeyboard(compose)
                                            nav.clearForAccountChange()
                                        }
                                    )
                                }
                            }
                            is ExpressiveDestination.Profile -> {
                                val sel = destination.selection
                                var profileGen by remember(sel) { mutableIntStateOf(0) }
                                val snapshot = remember(sel, profileGen) { readNativeProfileSnapshot(sel) }
                                val sharedRepo = remember(sel) { nativeSharedMediaRepository(sel.account, sel.dialogId) }
                                val profileActions = remember(sel) {
                                    nativeProfileActions(
                                        selection = sel,
                                        context = context,
                                        activityProvider = { parentActivity },
                                        fragment = this@ExpressiveHomeFragment,
                                        onSearch = { nav.popToChatOrOpen(sel, autoOpenSearch = true) },
                                        onManageGroup = { nav.push(ExpressiveDestination.GroupManagement(sel)) },
                                        onReactionRank = {
                                            if (sel.dialogId < 0 && sel.account.isCurrent()) {
                                                presentFragment(org.telegram.ui.ChannelReactionRankActivity(-sel.dialogId, ArrayList()))
                                            }
                                        },
                                        onOpenLinked = { linkedId, linkedTitle ->
                                            nav.openChat(ChatSelection(sel.account, linkedId, linkedTitle, PeerKind.Group))
                                        },
                                        onJumpToMessage = { msgId ->
                                            nav.popToChatOrOpen(sel, initialAnchorId = msgId)
                                        },
                                        onOpenUrl = { url ->
                                            parentActivity?.let { org.telegram.messenger.browser.Browser.openUrl(it, url) }
                                        }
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
                                    initialSection = destination.initialSection
                                )
                            }
                            is ExpressiveDestination.ChannelComments -> {
                                ChannelCommentsScreen(
                                    destination = destination,
                                    store = chatDrafts,
                                    onOpenUsername = { username ->
                                        if (destination.selection.account.isCurrent()) {
                                            org.telegram.messenger.MessagesController.getInstance(destination.selection.account.slot)
                                                .openByUserName(username, this@ExpressiveHomeFragment, 0)
                                        }
                                    },
                                    onOpenUrl = { url ->
                                        parentActivity?.let { org.telegram.messenger.browser.Browser.openUrl(it, url) }
                                    },
                                    onRegisterBackHandler = { handler -> chatBackHandler = handler },
                                    onAccountGone = { nav.clearForAccountChange() }
                                )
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
                                        item { Bubble("把常用操作放近一点，交流会不会更轻松？", false) }
                                        item { Bubble("我想先试试聊天与输入。", true) }
                                        item { Bubble("这个版本，我们一起试试？", false) }
                                        item { TextButton(onClick = { reply = true; prefs.edit().putBoolean("reply", true).apply() }) { Text("回复这条消息") } }
                                        items(sent.size, key = { "sent$it" }) { i -> Bubble(sent[i], true) }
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
                                                TextButton(onClick = { reply = false; prefs.edit().putBoolean("reply", false).apply() }) { Text("取消") }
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
                                            ) { Text("发送") }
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
                                inChat = false
                            } else {
                                nav.homeTab = tab
                            }
                        },
                        tabsEnabled = launcherHome || realDialogs,
                        hasDetail = inSubScreen,
                        onNewChat = if (launcherHome) ({
                            if (windowClass != ExpressiveWindowClass.Expanded) {
                                nav.resetToHome(HomeTab.Contacts)
                                inChat = false
                            } else {
                                nav.homeTab = HomeTab.Contacts
                            }
                        }) else null,
                        onOpenSavedMessages = openSavedMessages,
                        savedMessagesSelected = savedMessagesSelected,
                        railHeader = if (isExpanded && !launcherHome) ({
                            TextButton(
                                onClick = { finishFragment() },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    "关闭",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1
                                )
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
    @Composable private fun Bubble(text: String, mine: Boolean) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
            Surface(
                shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomEnd = if (mine) 6.dp else 22.dp, bottomStart = if (mine) 22.dp else 6.dp),
                color = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                contentColor = if (mine) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.widthIn(max = 320.dp)
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(text, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        if (mine) "09:41 · 已发送" else "09:38",
                        Modifier.align(Alignment.End).padding(top = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (mine) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.72f) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
