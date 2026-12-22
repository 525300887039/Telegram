package org.telegram.debug

import org.telegram.ui.expressive.*

import android.app.Activity
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Bundle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.ConnectionsManager
import org.telegram.messenger.ChatObject
import org.telegram.messenger.ExpressiveHostBridge
import org.telegram.messenger.SharedConfig
import org.telegram.messenger.UserConfig
import org.telegram.messenger.voip.VoIPGroupNotification
import org.telegram.messenger.voip.VoIPService
import org.telegram.tgnet.TLRPC
import java.io.File

/**
 * Isolated Stage 2 (Screen Coverage Expansion) regression check (signed-out device, zero real requests or SharedConfig mutations):
 * 1. Unified ExpressiveNavState stack push/pop/popToChatOrOpen/clearForAccountChange.
 * 2. ExpressiveProfileScreen with SharedMediaRepository counts, tabs, error-retry, and anchor jump.
 * 3. GroupManagementScreen role & 4-permission driven rendering, member mute confirm, request approve/fail-preserve, topic rename/close.
 * 4. ExpressiveContactsBody search/sort/open & ExpressiveSettingsScreen theme/enhancements/privacy panel (offline fixture only).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal fun ReadOnlyDialogsCheck.checkScreenCoverage(activity: Activity) {
    fun progress(text: String) = sendStatus(0, Bundle().apply { putString("stream", "Screens: $text\n") })
    fun capture(name: String) {
        settle()
        val shot = checkNotNull(uiAutomation.takeScreenshot())
        File(targetContext.filesDir, "screens-$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        shot.recycle()
    }
    fun scrollDown() {
        val scrollable = nodes().firstOrNull { it.isScrollable } ?: return
        scrollable.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        settle()
    }

    progress("Unified navigation stack push/pop/account-change")
    val account = DialogAccount(0, 701, 42)
    val sel = ChatSelection(account, -2001L, "研发协作话题群", PeerKind.Group)
    val nav = ExpressiveNavState()
    check(nav.current == ExpressiveDestination.Home && !nav.canPop)
    nav.openChat(sel)
    nav.visibleChat = ChatKey(account, sel.dialogId, 42)
    check(nav.topicFor(sel) == 42L)
    check(nav.topicFor(sel.copy(account = account.copy(loginTime = 43))) == 0L)
    check(nav.topicFor(sel.copy(dialogId = -3001L, initialTopicId = 17)) == 17L)
    check(nav.current is ExpressiveDestination.Chat && nav.canPop)
    nav.push(ExpressiveDestination.Profile(sel))
    nav.push(ExpressiveDestination.GroupManagement(sel, ManageSection.Topics))
    check(nav.backStack.size == 4 && nav.current is ExpressiveDestination.GroupManagement)
    check(nav.pop() && nav.current is ExpressiveDestination.Profile)
    nav.popToChatOrOpen(sel, initialAnchorId = 555, autoOpenSearch = true)
    val restoredChat = nav.current as ExpressiveDestination.Chat
    check(restoredChat.initialAnchorId == 555 && restoredChat.autoOpenSearch && nav.backStack.size == 2)
    nav.homeTab = HomeTab.Settings
    nav.clearForAccountChange()
    check(nav.current == ExpressiveDestination.Home && nav.homeTab == HomeTab.Chats && !nav.canPop)

    progress("Profile screen and SharedMediaRepository")
    var muteToggled = false
    var manageOpened = false
    var jumpedMessageId = 0
    var filesShouldFail = true
    val profileSnapshot = ProfileSnapshot(
        selection = sel,
        statusText = "128 位成员 · 14 人在线",
        badge = "话题群",
        username = "@dev_forum",
        about = "Telegram Expressive 设计与工程讨论群",
        inviteLink = "https://t.me/+expressive_demo",
        linkedChatId = -2002L,
        linkedChatTitle = "发布公告频道",
        canManageGroup = true,
        isBroadcastChannel = true
    )
    val profileActions = ProfileActions(
        toggleMute = { muteToggled = it },
        openGroupManagement = { manageOpened = true },
        jumpToMessage = { jumpedMessageId = it }
    )
    val sharedRepo = SharedMediaRepository(
        loadCounts = { mapOf(SharedMediaTab.Media to 3, SharedMediaTab.Files to 1, SharedMediaTab.Links to 2) },
        loadPage = { tab, _, _ ->
            when (tab) {
                SharedMediaTab.Media -> SharedMediaPage(
                    items = listOf(SharedMediaItem(401, tab, "设计评审截图.png", "1.2 MB · 10:12")),
                    reachedEnd = true
                )
                SharedMediaTab.Files -> {
                    if (filesShouldFail) error("模拟网络抖动，请重试")
                    SharedMediaPage(
                        items = listOf(SharedMediaItem(402, tab, "roadmap-v2.pdf", "860 KB · 昨天")),
                        reachedEnd = true
                    )
                }
                else -> SharedMediaPage(items = emptyList(), reachedEnd = true)
            }
        }
    )
    runOnMainSync {
        checkNotNull(composeView(activity.window.decorView)).setContent {
            ExpressiveTheme(dark = false, dynamicColor = false) {
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    ExpressiveProfileScreen(profileSnapshot, profileActions, sharedRepo)
                }
            }
        }
    }
    await("profile mounted with header") {
        has("研发协作话题群") && has("群管理")
    }
    capture("profile")
    tap("静音")
    await("mute updated") { muteToggled && has("取消静音") }
    tap("群管理")
    await("group management callback") { manageOpened }
    if (!has("设计评审截图.png")) scrollDown()
    await("profile mounted with shared media") { has("设计评审截图.png") }
    if (!has("定位")) scrollDown()
    await("shared media jump visible") { has("定位") }
    tap("定位")
    await("shared media jump") { jumpedMessageId == 401 }
    tap("文件 · 1")
    await("shared media error shown") { has("模拟网络抖动，请重试") }
    filesShouldFail = false
    tap("重试")
    await("shared media retry succeeded") { has("roadmap-v2.pdf") }

    progress("Group, Request, and Topic management state machine")
    var rolePerms by mutableStateOf(
        ManagePermissions(
            role = ManageRole.Owner,
            canBlockUsers = true,
            canAddUsers = true,
            canManageTopics = true,
            canPost = true,
            isForum = true
        )
    )
    var restrictedUserId = 0L
    var failApproveOnce = true
    var approvedUserId = 0L
    var topicList = mutableListOf(
        ManagedTopic(10L, "版本发布", pinned = false, closed = false, unreadCount = 3),
        ManagedTopic(11L, "设计反馈", pinned = true, closed = false, unreadCount = 0)
    )
    val mgmtProvider = GroupManagementProvider(
        permissions = { rolePerms },
        loadMembers = { filter, _, _ ->
            val all = listOf(
                ManagedMember(1L, "林晓", "普通成员", ManageRole.Member, restricted = false),
                ManagedMember(2L, "陈越", "管理员", ManageRole.Admin, restricted = false)
            )
            when (filter) {
                MemberFilter.Admins -> all.filter { it.role != ManageRole.Member }
                MemberFilter.Restricted -> all.filter { it.restricted }
                MemberFilter.All -> all
                MemberFilter.Kicked -> emptyList()
            }
        },
        editMemberRestriction = { uid, _, _ -> restrictedUserId = uid },
        loadJoinRequests = {
            listOf(JoinRequestRow(88L, "新同学王明", "想参与 Android Expressive 测试", 1_700_000_100))
        },
        handleJoinRequest = { uid, approve ->
            if (failApproveOnce) {
                failApproveOnce = false
                error("模拟审批超时，已保留申请")
            }
            if (approve) approvedUserId = uid
        },
        loadTopics = { topicList.toList() },
        renameTopic = { id, title ->
            val idx = topicList.indexOfFirst { it.id == id }
            if (idx >= 0) topicList[idx] = topicList[idx].copy(title = title)
        },
        toggleTopicClosed = { id, closed ->
            val idx = topicList.indexOfFirst { it.id == id }
            if (idx >= 0) topicList[idx] = topicList[idx].copy(closed = closed)
        },
        toggleTopicPinned = { id, pinned ->
            val idx = topicList.indexOfFirst { it.id == id }
            if (idx >= 0) topicList[idx] = topicList[idx].copy(pinned = pinned)
        }
    )
    runOnMainSync {
        checkNotNull(composeView(activity.window.decorView)).setContent {
            ExpressiveTheme(dark = false, dynamicColor = false) {
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    GroupManagementScreen(sel, mgmtProvider)
                }
            }
        }
    }
    await("members section ready") { has("林晓") && has("陈越") }
    capture("management")
    tap("林晓")
    await("member action sheet") { has("禁言 1 小时") }
    tap("禁言 1 小时")
    await("mute confirm") { has("确认执行") }
    tap("确认执行")
    await("member muted") { restrictedUserId == 1L }

    tap("加入申请")
    await("join request loaded") { has("新同学王明") }
    tap("同意")
    await("request failure preserves item") { has("模拟审批超时，已保留申请") && has("新同学王明") }
    tap("同意")
    await("request approved and removed") { approvedUserId == 88L && !has("新同学王明") }

    tap("话题")
    await("topics loaded") { has("版本发布") && hasDescription("管理话题 版本发布") }
    tapDescription("管理话题 版本发布")
    await("topic menu") { has("关闭话题") }
    tap("关闭话题")
    await("topic closed badge") { has("已关闭") }

    // Switch role to read-only Member -> management actions must hide
    runOnMainSync {
        rolePerms = ManagePermissions(role = ManageRole.Member, isForum = true)
    }
    await("member read-only hides topic controls") { has("版本发布") && !hasDescription("管理话题 版本发布") }

    progress("Expressive Contacts search & sort")
    var openedContactId = 0L
    val fixtureContacts = listOf(
        ContactRow(101L, "林晓", "linxiao", "13800138000", "在线", lastSeenOrder = 100),
        ContactRow(102L, "陈越", "chenyue", "13900139000", "2 小时前上线", lastSeenOrder = 50),
        ContactRow(103L, "Alice", "alice_dev", "", "昨天上线", lastSeenOrder = 10)
    )
    runOnMainSync {
        checkNotNull(composeView(activity.window.decorView)).setContent {
            ExpressiveTheme(dark = false, dynamicColor = false) {
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    ExpressiveContactsBody(
                        contacts = fixtureContacts,
                        onOpenContact = { openedContactId = it.userId }
                    )
                }
            }
        }
    }
    await("contacts mounted") { has("林晓") && has("陈越") && has("Alice") }
    capture("contacts")
    tap("按姓名首字母")
    settle()
    search("alice")
    await("contact filtered") { has("Alice") && !has("林晓") }
    tap("Alice")
    await("contact opened") { openedContactId == 103L }

    progress("Expressive Settings theme & fork enhancement switches (isolated fixture)")
    var settingsState by mutableStateOf(
        ExpressiveSettingsState(
            accounts = listOf(
                SettingsAccountInfo(0, 701L, "测试账号一", "+86 13800138000", "@tester1", "Expressive 测试号", active = true),
                SettingsAccountInfo(1, 702L, "测试账号二", "+86 13900139000", "@tester2", active = false)
            ),
            themeMode = ExpressiveThemeMode.Light,
            dynamicColor = true,
            showDynamicColorOption = true,
            adFreeEnabled = false,
            downloadSpeedBoostMode = SharedConfig.DOWNLOAD_SPEED_BOOST_NONE,
            antiDeleteEnabled = false
        )
    )
    var openedNativeSetting = ""
    runOnMainSync {
        checkNotNull(composeView(activity.window.decorView)).setContent {
            ExpressiveTheme(dark = settingsState.themeMode == ExpressiveThemeMode.Dark, dynamicColor = false) {
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    ExpressiveSettingsScreen(
                        state = settingsState,
                        callbacks = ExpressiveSettingsCallbacks(
                            onSetThemeMode = { settingsState = settingsState.copy(themeMode = it) },
                            onSetDynamicColor = { settingsState = settingsState.copy(dynamicColor = it) },
                            onSetAdFree = { settingsState = settingsState.copy(adFreeEnabled = it) },
                            onSetDownloadBoost = { settingsState = settingsState.copy(downloadSpeedBoostMode = it) },
                            onSetAntiDelete = { settingsState = settingsState.copy(antiDeleteEnabled = it) },
                            onSetConfirmBeforeSend = { settingsState = settingsState.copy(confirmBeforeSend = it) },
                            onOpenNativeSetting = { openedNativeSetting = it }
                        )
                    )
                }
            }
        }
    }
    await("settings mounted") { has("测试账号一") && has("外观与主题") && has("编辑资料") && has("退出当前账号") }
    val attWithWf = DraftAttachment("/tmp/voice.ogg", "voice.ogg", "audio/ogg", MediaKind.Voice, 256L, byteArrayOf(1, 5, 9))
    check(DraftAttachment.fromJson(attWithWf.json()) == attWithWf)
    check(parseExpressiveIntent(android.content.Intent("voip_answer")) == null) { "Unbound action can answer an unrelated call" }
    val untrusted = android.content.Intent("voip_answer").putExtra("currentAccount", 1).putExtra("call_id", 79L)
    check(parseExpressiveIntent(untrusted) == null)
    fun answer(slot: Int, id: Long) = org.telegram.messenger.ExpressiveEntryIntent.createCallAnswerIntent(activity, slot, id)
    val answer = parseExpressiveIntent(answer(1, 79)) as ExpressiveIncomingAction.VoipCall
    check(answer.accountSlot == 1 && answer.callId == 79L)
    check(parseExpressiveIntent(answer(-1, 79)) == null && parseExpressiveIntent(answer(1, 0)) == null)
    runBlocking(Dispatchers.Main) {
        check(VoIPService.getSharedState() == null)
        fun fixture() = VoIPGroupNotification.State(1, 9000000001L, 123, 7, 85, 11, true, Long.MAX_VALUE,
            TLRPC.TL_groupCall().apply { id = 85; conference = true }, arrayListOf())
        val invite = fixture()
        val group = ChatObject.Call().apply {
            isConference = true
            call = TLRPC.TL_groupCall().apply { id = 85; access_hash = 9000000001L; invite_link = "https://t.me/call/fixture" }
        }
        check(group.getInputGroupCall().slug == "fixture" && group.getInputGroupCall(false).id == 85L)
        group.call.invite_link = "https://t.me/"
        check(group.getInputGroupCall(true) == null && group.getInputGroupCall().access_hash == 9000000001L)
        val intent = invite.answerIntent(activity)
        check(parseExpressiveIntent(intent) == null)
        VoIPGroupNotification.currentState = invite
        try {
            val incoming = mapVoipCallState(invite.callState, false, true, "fixture", 7, false, false, 0, owner = invite)
            check(incoming.callId == 85L) { "Conference overlay lost the invitation ID: ${incoming.callId}" }
            check(VoIPService.getSharedState() === invite && hasActiveExpressiveCall())
            val target = parseExpressiveIntent(intent) as ExpressiveIncomingAction.VoipCall
            check(target.invite === invite && target.matches(invite, DialogAccount(1, 9000000001L, 123), false))
            check(parseExpressiveIntent(invite.answerIntent(activity).putExtra("group_call_invite_msg_id", 12)) == null)
            check(parseExpressiveIntent(invite.answerIntent(activity).putExtra("currentAccount", 2)) == null)
            check(parseExpressiveIntent(invite.answerIntent(activity).putExtra("call_id", 86L)) == null)
            check(parseExpressiveIntent(invite.answerIntent(activity).putExtra("groupInviteToken", "stale")) == null)
            // Construct and resolve the service command, never dispatch it or request permissions.
            val join = invite.joinIntent(activity, false)
            check(join.component?.className == VoIPService::class.java.name && join.getBooleanExtra("video_call", false))
            check(VoIPGroupNotification.resolveJoin(join) === invite)
            val audio = invite.joinIntent(activity, true)
            check(!audio.getBooleanExtra("video_call", true) && VoIPGroupNotification.resolveJoin(audio) === invite)
            check(VoIPGroupNotification.resolveJoin(invite.joinIntent(activity, false).putExtra("account", 0)) == null)
            check(VoIPGroupNotification.resolveJoin(invite.joinIntent(activity, false).putExtra("joinConference", byteArrayOf())) == null)
            VoIPGroupNotification.currentState = fixture()
            check(parseExpressiveIntent(intent) == null && VoIPGroupNotification.resolveJoin(join) == null)
            VoIPGroupNotification.currentState = invite
            invite.destroy()
            check(parseExpressiveIntent(intent) == null && VoIPGroupNotification.resolveJoin(join) == null)
        } finally {
            VoIPGroupNotification.currentState = null
        }
    }
    progress("group invitation: identity, answer routing, service command, audio fallback and stale actions; no service start")
    check(parseExpressiveIntent(answer(1, 79).putExtra("group_call_invite_msg_id", 123)) == null)
    check(parseExpressiveIntent(answer(1, 79).addFlags(android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)) == null)
    capture("settings")
    var scrollAttempts = 0
    while (!has("发送前二次确认") && scrollAttempts++ < 4) scrollDown()
    await("chat and media UX card visible") { has("聊天与媒体体验") && has("发送前二次确认") }
    tap("发送前二次确认")
    await("confirm-before-send toggled in fixture") { settingsState.confirmBeforeSend }
    scrollAttempts = 0
    while (!has("去广告模式") && scrollAttempts++ < 4) scrollDown()
    await("enhancements visible") { has("增强功能") && has("去广告模式") }
    tap("去广告模式")
    await("ad-free toggled in fixture") { settingsState.adFreeEnabled }
    scrollAttempts = 0
    while (!has("极速") && scrollAttempts++ < 4) scrollDown()
    tap("极速")
    await("download boost updated") { settingsState.downloadSpeedBoostMode == SharedConfig.DOWNLOAD_SPEED_BOOST_EXTREME }
    scrollAttempts = 0
    while (!has("隐私控制面板") && scrollAttempts++ < 4) scrollDown()
    tap("隐私控制面板")
    scrollAttempts = 0
    while (!has("防撤回（保留已删消息）") && scrollAttempts++ < 4) scrollDown()
    await("privacy panel expanded") { has("防撤回（保留已删消息）") }
    tap("防撤回（保留已删消息）")
    await("anti-delete toggled in fixture") { settingsState.antiDeleteEnabled }
    scrollAttempts = 0
    while (!has("对话文件夹") && scrollAttempts++ < 6) scrollDown()
    await("folders bridge visible") { has("对话文件夹") }
    check(openedNativeSetting.isEmpty())
    progress("Notification settings, separate background switches, two account slots and lifecycle refresh")
    val global = MessagesController.getGlobalNotificationsSettings()
    val original = global.all
    val overrides = listOf("pushService", "pushConnection")
    val fixture = targetContext.getSharedPreferences("notification-reset-fixture", android.content.Context.MODE_PRIVATE)
    try {
        check(fixture.edit().clear().putBoolean("pushService", true).putBoolean("pushConnection", false).putInt("mute", 1).commit())
        check(MessagesController.resetNotificationSettings(0, fixture).commit())
        check(fixture.all == mapOf("pushService" to true, "pushConnection" to false))
        check(MessagesController.resetNotificationSettings(1, fixture).commit() && fixture.all.isEmpty())
        check(MessagesController.resetNotificationSettings(0, fixture).commit() && fixture.all.isEmpty())
    } finally { fixture.edit().clear().commit() }
    val connections = (0..1).map { ConnectionsManager.getInstance(it) }
    var settingsSlot by mutableIntStateOf(0)
    fun checkBackgroundValues(enabled: Boolean) {
        check(connections.all { it.isPushConnectionEnabled == enabled })
        check(ApplicationLoader.isPushServiceEnabled() != enabled)
    }
    try {
        check(global.edit().putBoolean("pushService", false).putBoolean("pushConnection", false).commit())
        runOnMainSync {
            checkNotNull(composeView(activity.window.decorView)).setContent {
                ExpressiveTheme(dark = false, dynamicColor = false) {
                    Column(Modifier.fillMaxSize().systemBarsPadding()) { ExpressiveNotificationsSettingsScreen(settingsSlot) }
                }
            }
        }
        await("both notification switches") { has("后台保活服务") && has("后台网络连接") && has("推送通道状态") }
        check(nodes().any { it.text?.contains("当前账号尚未确认注册") == true })
        tap("后台网络连接")
        checkBackgroundValues(true)
        capture("notifications-slot0")
        runOnMainSync { settingsSlot = 1 }
        settle()
        tap("后台网络连接")
        tap("后台保活服务")
        checkBackgroundValues(false)
        val controller = MessagesController.getInstance(1)
        runOnMainSync {
            controller.registeringForPush = true
            NotificationCenter.getInstance(1).postNotificationName(NotificationCenter.notificationsSettingsUpdated)
        }
        await("new account push observer") { nodes().any { it.text?.contains("当前账号正在注册") == true } }
        // Calling Activity.onResume directly skips Android's lifecycle dispatch. Use an actual round trip.
        runOnMainSync {
            activity.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.fromParts("package", targetContext.packageName, null)))
        }
        await("system settings opened") {
            val pkg = uiAutomation.rootInActiveWindow?.packageName?.toString()
            pkg != null && pkg != targetContext.packageName && !activity.hasWindowFocus()
        }
        settle()
        runOnMainSync { controller.registeringForPush = false }
        check(uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
        await("registration refreshed on resume") { nodes().any { it.text?.contains("当前账号尚未确认注册") == true } }
        capture("notifications-slot1")
        progress("notification settings restored from device overrides after slot change and resume")
    } finally {
        runOnMainSync {
            MessagesController.getInstance(1).registeringForPush = false
            val reset = global.edit()
            for (key in overrides) {
                val old = original[key] as? Boolean
                if (old == null) reset.remove(key) else reset.putBoolean(key, old)
            }
            check(reset.commit())
            ApplicationLoader.startPushService()
            ConnectionsManager.refreshPushConnections()
        }
    }
    progress("camera: unconsumed result survives a second activity recreation without launching a camera")
    val file = File(targetContext.filesDir, "cache/expressive-camera/camera_${java.util.UUID.randomUUID()}.jpg")
    val slot = UserConfig.selectedAccount
    val cameraKey = ChatKey(DialogAccount(slot, 0, UserConfig.getInstance(slot).loginTime), sel.dialogId, 42)
    val target = cameraKey.cameraTarget
    val prefs = targetContext.getSharedPreferences("expressive-camera-check", android.content.Context.MODE_PRIVATE)
    val copies = attachmentDirectory(targetContext, cameraKey)
    val existing = copies.listFiles().orEmpty().toSet()
    fun newCopies() = copies.listFiles().orEmpty().filterNot { it in existing }
    val host = ExpressiveActivity::class.java
    // Seed only the pending result fields; no permission prompt, account, camera intent or media capture.
    val result = host.getDeclaredMethod("onCameraResult", Boolean::class.javaPrimitiveType).apply { isAccessible = true }
    val captures = host.getDeclaredField("recoveredCameraCaptures").apply { isAccessible = true }
    fun captureOf(owner: Activity) = runBlocking(Dispatchers.Main) {
        (captures.get(owner) as List<*>).singleOrNull() as? RecoveredCameraCapture
    }
    fun recreate(old: Activity): ExpressiveActivity {
        runBlocking(Dispatchers.Main) { old.recreate() }
        await("recreated host") { runBlocking(Dispatchers.Main) {
            ExpressiveHostBridge.getCurrentActivity()?.let { it !== old && it.hasWindowFocus() } == true
        } }
        return ExpressiveHostBridge.getCurrentActivity() as ExpressiveActivity
    }
    try {
        file.parentFile!!.mkdirs()
        file.writeText("fixture")
        runBlocking(Dispatchers.Main) {
            host.getDeclaredField("pendingCameraPath").apply { isAccessible = true }.set(activity, file.path)
            host.getDeclaredField("pendingCameraTarget").apply { isAccessible = true }.set(activity, target)
        }
        val first = recreate(activity)
        runBlocking(Dispatchers.Main) { result.invoke(first, true) }
        val ready = checkNotNull(captureOf(first))
        check(ready.target == target && ready.uri.lastPathSegment == file.name && !ready.isVideo)
        val second = recreate(first)
        val restored = checkNotNull(captureOf(second)) { "Unconsumed camera result lost on second recreation" }
        check(restored.uri == ready.uri && restored.target == target && !restored.isVideo && restored.needsDecision)
        progress("camera: reject the draft commit after a successful copy, recreate, retry exactly once")
        val originalDraft = LocalChatDraft("保留正文", replyId = 7, anchor = 12)
        val disk = ChatDraftStore(prefs)
        check(prefs.edit().clear().commit())
        disk.write(cameraKey, originalDraft)
        check(disk.flush())
        var updates = 0
        fun mount(owner: Activity, capture: RecoveredCameraCapture, store: ChatDraftStore) {
            var draft by mutableStateOf(store.read(cameraKey))
            check(captureOf(owner) === capture)
            @Suppress("UNCHECKED_CAST")
            val pending = captures.get(owner) as List<RecoveredCameraCapture>
            show(owner) {
                CompositionLocalProvider(LocalRecoveredCameraCaptures provides pending) {
                    rememberAttachmentPickerController(cameraKey, draft, store) {
                        updates++
                        store.write(cameraKey, it)
                        draft = it
                    }
                }
            }
            await("camera confirmation") { has("加入草稿") }
        }
        val rejected = ChatDraftStore(RejectCameraCommit(prefs))
        mount(second, restored, rejected)
        tap("加入草稿")
        await("failed camera commit") { runBlocking(Dispatchers.Main) { rejected.writeFailed } && has("加入草稿") }
        check(updates == 0 && disk.read(cameraKey) == originalDraft && !disk.hasCaptureReceipt(target, file.name))
        check(restored.needsDecision)
        check(file.readText() == "fixture" && newCopies().isEmpty() && captureOf(second) === restored)

        val third = recreate(second)
        val retry = checkNotNull(captureOf(third)) { "Failed camera result lost on recreation" }
        check(retry.uri == restored.uri && retry.needsDecision)
        val edited = originalDraft.copy(text = "重试前的新正文")
        val interrupted = ChatDraftStore(RejectCameraCommit(prefs) {
            disk.write(cameraKey, edited)
            throw SecurityException("permission revoked after publishing")
        })
        mount(third, retry, interrupted)
        tap("加入草稿")
        await("newer edit survives rollback") { runBlocking(Dispatchers.Main) { interrupted.writeFailed } && has("加入草稿") }
        check(updates == 0 && disk.read(cameraKey) == edited && !disk.hasCaptureReceipt(target, file.name))
        check(file.isFile && newCopies().isEmpty() && captureOf(third) === retry)

        val fourth = recreate(third)
        val reopened = ChatDraftStore(prefs)
        mount(fourth, checkNotNull(captureOf(fourth)), reopened)
        val latest = edited.copy(anchor = 99, offset = 5, synced = true)
        reopened.write(cameraKey, latest)
        tap("加入草稿")
        await("camera retry committed") { runBlocking(Dispatchers.Main) { updates == 1 } && !file.exists() }
        val saved = ChatDraftStore(prefs).read(cameraKey)
        val copy = saved.allAttachments.single()
        check(saved == latest.withAttachments(listOf(copy)) && File(copy.path).readText() == "fixture")
        // Only the activity's own store gets the deletion callback. The isolated receipt models
        // a duplicate delivery between the commit and that callback.
        check(reopened.hasCaptureReceipt(target, file.name))
        check(runCatching { reopened.commitCapture(cameraKey, saved, file.name, copy) }.isFailure)
        check(reopened.read(cameraKey) == saved && newCopies() == listOf(File(copy.path)))
        check(captureOf(recreate(fourth)) == null) { "Consumed camera result replayed" }
    } finally {
        file.delete()
        newCopies().forEach { it.delete() }
        prefs.edit().clear().commit()
    }
}

/** A failed Android commit may already have published its changes to in-process readers. */
private class RejectCameraCommit(
    private val backing: SharedPreferences, private val afterPublish: () -> Unit = {}
) : SharedPreferences by backing {
    private var reject = true
    override fun edit(): SharedPreferences.Editor {
        val editor = backing.edit()
        return object : SharedPreferences.Editor by editor {
            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                editor.putString(key, value)
                return this
            }
            override fun commit(): Boolean {
                if (!reject) return editor.commit()
                reject = false
                editor.apply()
                afterPublish()
                return false
            }
        }
    }
}
