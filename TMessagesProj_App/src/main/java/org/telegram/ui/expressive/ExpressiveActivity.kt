package org.telegram.ui.expressive

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.view.WindowCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import org.telegram.messenger.*
import org.telegram.messenger.browser.Browser
import org.telegram.tgnet.ConnectionsManager
import java.io.File

/**
 * Pure standalone Compose Activity host (Phase C Manifest cutover target).
 * Zero dependency on LaunchActivity, MainTabsActivity, LoginActivity, or BaseFragment.
 */
class ExpressiveActivity : FragmentActivity() {
    internal val nav = ExpressiveNavState()
    private val activeChatSelection: ChatSelection?
        get() = when (val dest = nav.current) {
            is ExpressiveDestination.Chat -> dest.selection
            is ExpressiveDestination.ChannelComments -> dest.selection
            else -> null
        }

    private val chatDrafts by lazy {
        ChatDraftStore(
            getSharedPreferences("expressive_chat_drafts", Context.MODE_PRIVATE),
            File(filesDir, "expressive-attachments")
        )
    }

    private var passcodeLocked by mutableStateOf(false)
    private var addAccountSlot by mutableStateOf<Int?>(null)
    private var accountRevision by mutableIntStateOf(0)
    private var inChat by mutableStateOf(false)
    private var mediaActive by mutableStateOf(false)
    private var imeVisible = false
    private var chatBackHandler: (() -> Boolean)? = null
    private var pendingIncomingAction by mutableStateOf<ExpressiveIncomingAction?>(null)
    private var lockRunnable: Runnable? = null

    private var attachmentContinuation: CancellableContinuation<List<Uri>>? = null
    private var audioPermissionContinuation: CancellableContinuation<Boolean>? = null
    private var rootComposeView: ComposeView? = null

    private val attachmentLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val cont = attachmentContinuation
        attachmentContinuation = null
        val data = result.data
        val uris = if (result.resultCode == Activity.RESULT_OK && data != null) {
            val clip = data.clipData
            if (clip != null && clip.itemCount > 0) {
                (0 until minOf(clip.itemCount, MAX_DRAFT_ATTACHMENTS)).mapNotNull { clip.getItemAt(it)?.uri }
            } else {
                listOfNotNull(data.data)
            }
        } else emptyList()
        if (cont?.isActive == true) cont.resumeWith(Result.success(uris))
    }

    private val audioPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val cont = audioPermissionContinuation
        audioPermissionContinuation = null
        if (cont?.isActive == true) cont.resumeWith(Result.success(granted))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ExpressiveHostBridge.setCurrentActivity(this)
        ApplicationLoader.postInitApplication()
        AndroidUtilities.checkDisplaySize(this, resources.configuration)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 21) {
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = if (Build.VERSION.SDK_INT < 26) Color.BLACK else Color.TRANSPARENT
        }
        refreshLockState()
        if (savedInstanceState == null) {
            consumeIncomingIntent(intent)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (passcodeLocked) {
                    moveTaskToBack(true)
                    return
                }
                if (addAccountSlot != null) {
                    AndroidUtilities.hideKeyboard(rootComposeView)
                    addAccountSlot = null
                    return
                }
                if (imeVisible) {
                    AndroidUtilities.hideKeyboard(rootComposeView)
                    return
                }
                val inner = chatBackHandler
                if (activeChatSelection != null && inner != null && inner()) {
                    return
                }
                if (inChat) {
                    inChat = false
                    return
                }
                if (nav.canPop || nav.homeTab != HomeTab.Chats) {
                    AndroidUtilities.hideKeyboard(rootComposeView)
                    nav.pop()
                    return
                }
                moveTaskToBack(true)
            }
        })

        val composeView = ComposeView(this).apply {
            rootComposeView = this
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val locked = passcodeLocked
                LaunchedEffect(locked) {
                    if (locked) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    else if (!SharedConfig.disableFlagSecureEnabled) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
                DisposableEffect(activeChatSelection, passcodeLocked, mediaActive) {
                    val active = if (mediaActive && !passcodeLocked) activeChatSelection else null
                    if (active != null && UserConfig.isValidAccount(active.account.slot)) {
                        val nc = NotificationsController.getInstance(active.account.slot)
                        nc.setOpenedDialogId(active.dialogId, 0)
                        nc.removeNotificationsForDialog(active.dialogId)
                    }
                    onDispose {
                        val slot = active?.account?.slot ?: UserConfig.selectedAccount
                        if (UserConfig.isValidAccount(slot)) {
                            NotificationsController.getInstance(slot).setOpenedDialogId(0, 0)
                        }
                    }
                }
                val callbacks = remember {
                    ExpressiveHostCallbacks(
                        onFinishHost = { finish() },
                        onSwitchAccount = { slot -> switchAccount(slot) },
                        onStartCall = { selection, video ->
                            startExpressiveVoipCall(this@ExpressiveActivity, selection, video)
                        },
                        onOpenUrl = { url ->
                            val internalAction = runCatching { parseExpressiveUri(Uri.parse(url)) }.getOrNull()
                            if (internalAction != null) {
                                pendingIncomingAction = internalAction
                            } else {
                                Browser.openUrl(this@ExpressiveActivity, url)
                            }
                        },
                        onDarkThemeChanged = { dark ->
                            ExpressiveHostBridge.setDarkTheme(dark)
                            WindowCompat.getInsetsController(window, window.decorView)?.let { ctrl ->
                                ctrl.isAppearanceLightStatusBars = !dark
                                ctrl.isAppearanceLightNavigationBars = !dark
                            }
                        },
                        onMarkHealthy = { ExpressiveLauncher.guardFor(this@ExpressiveActivity).markHealthy() }
                    )
                }
                val isDebugStudy = BuildConfig.DEBUG && intent?.action == "org.telegram.messenger.DEBUG_EXPRESSIVE"
                CompositionLocalProvider(
                    LocalLayoutDirection provides if (LocaleController.isRTL) LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalChatMediaActive provides mediaActive,
                    LocalAttachmentPicker provides ::pickAttachment,
                    LocalMultiAttachmentPicker provides ::pickAttachments,
                    LocalAudioPermissionRequester provides ::requestAudioPermission
                ) {
                    Box(Modifier.fillMaxSize()) {
                        ExpressiveRootScreen(
                            nav = nav,
                            chatDrafts = chatDrafts,
                            launcherHome = !isDebugStudy,
                            accountRevision = accountRevision,
                            passcodeLocked = passcodeLocked,
                            onUnlocked = { passcodeLocked = false },
                            onPasscodeLockedChanged = { passcodeLocked = it },
                            addAccountSlot = addAccountSlot,
                            onAddAccountSlotChanged = { addAccountSlot = it },
                            inChat = inChat,
                            onInChatChanged = { inChat = it },
                            pendingIncomingAction = pendingIncomingAction,
                            onConsumeIncomingAction = { pendingIncomingAction = null },
                            onRegisterChatBackHandler = { handler -> chatBackHandler = handler },
                            onImeVisibleChanged = { imeVisible = it },
                            callbacks = callbacks
                        )
                        ExpressiveCallOverlay()
                    }
                }
            }
        }
        setContentView(composeView)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIncomingIntent(intent)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        AndroidUtilities.checkDisplaySize(this, newConfig)
    }

    override fun onStart() {
        super.onStart()
        Browser.bindCustomTabsService(this)
        ApplicationLoader.mainInterfaceStopped = false
    }

    override fun onResume() {
        super.onResume()
        ExpressiveHostBridge.setCurrentActivity(this)
        cancelLockTimer()
        mediaActive = true
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.startAllHeavyOperations, 4096)
        ApplicationLoader.mainInterfacePaused = false
        Utilities.stageQueue.postRunnable {
            ApplicationLoader.mainInterfacePausedStageQueue = false
            ApplicationLoader.mainInterfacePausedStageQueueTime = System.currentTimeMillis()
        }
        refreshLockState()
        if (SharedConfig.lastPauseTime != 0) {
            SharedConfig.lastPauseTime = 0
            SharedConfig.saveConfig()
        }
        val current = UserConfig.selectedAccount
        if (UserConfig.isValidAccount(current)) {
            ConnectionsManager.getInstance(current).setAppPaused(false, false)
        }
    }

    override fun onPause() {
        mediaActive = false
        chatDrafts.flush()
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.stopAllHeavyOperations, 4096)
        ApplicationLoader.mainInterfacePaused = true
        val current = UserConfig.selectedAccount
        Utilities.stageQueue.postRunnable {
            ApplicationLoader.mainInterfacePausedStageQueue = true
            ApplicationLoader.mainInterfacePausedStageQueueTime = 0
            if (UserConfig.isValidAccount(current)) {
                MessagesController.getInstance(current).ignoreSetOnline = false
            }
        }
        schedulePasscodeLockTimer()
        if (UserConfig.isValidAccount(current)) {
            ConnectionsManager.getInstance(current).setAppPaused(true, false)
            NotificationsController.getInstance(current).setOpenedDialogId(0, 0)
        }
        super.onPause()
    }

    override fun onStop() {
        Browser.unbindCustomTabsService(this)
        ApplicationLoader.mainInterfaceStopped = true
        super.onStop()
    }

    override fun onLowMemory() {
        ExpressiveBitmapCache.evictAll()
        super.onLowMemory()
    }

    override fun onDestroy() {
        ExpressiveHostBridge.clearCurrentActivity(this)
        cancelLockTimer()
        attachmentContinuation?.cancel(); attachmentContinuation = null
        audioPermissionContinuation?.cancel(); audioPermissionContinuation = null
        chatBackHandler = null
        chatDrafts.flush()
        rootComposeView = null
        super.onDestroy()
    }

    private fun refreshLockState() {
        passcodeLocked = isExpressivePasscodeLocked()
    }

    private fun cancelLockTimer() {
        lockRunnable?.let { AndroidUtilities.cancelRunOnUIThread(it) }
        lockRunnable = null
    }

    private fun schedulePasscodeLockTimer() {
        cancelLockTimer()
        if (SharedConfig.passcodeHash.isEmpty()) {
            SharedConfig.lastPauseTime = 0
            SharedConfig.saveConfig()
            return
        }
        SharedConfig.lastPauseTime = (SystemClock.elapsedRealtime() / 1000).toInt()
        SharedConfig.saveConfig()
        val delayMs = when {
            SharedConfig.appLocked -> 1000L
            SharedConfig.autoLockIn > 0 -> SharedConfig.autoLockIn.toLong() * 1000L + 1000L
            else -> return
        }
        val runnable = object : Runnable {
            override fun run() {
                if (lockRunnable === this) {
                    if (AndroidUtilities.needShowPasscode(true)) {
                        refreshLockState()
                    }
                    lockRunnable = null
                }
            }
        }
        lockRunnable = runnable
        AndroidUtilities.runOnUIThread(runnable, delayMs)
    }

    private fun consumeIncomingIntent(intent: Intent?) {
        parseExpressiveIntent(intent)?.let { action ->
            pendingIncomingAction = action
        }
    }

    private fun switchAccount(slot: Int) {
        val current = UserConfig.selectedAccount
        if (slot == current || !UserConfig.isValidAccount(slot)) return
        ConnectionsManager.getInstance(current).setAppPaused(true, false)
        UserConfig.selectedAccount = slot
        UserConfig.getInstance(0).saveConfig(false)
        accountRevision++
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.activeAccountChanged, slot)
        if (!ApplicationLoader.mainInterfacePaused) {
            ConnectionsManager.getInstance(slot).setAppPaused(false, false)
        }
    }

    private suspend fun pickAttachments(kind: String): List<Uri> {
        val selection = activeChatSelection ?: error("请先选择会话。")
        val identity = selection.account
        check(identity.isCurrent() && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter)
        val uris = suspendCancellableCoroutine<List<Uri>> { cont ->
            check(attachmentContinuation == null) { "文件选择器已打开。" }
            attachmentContinuation = cont
            cont.invokeOnCancellation { if (attachmentContinuation === cont) attachmentContinuation = null }
            try {
                attachmentLauncher.launch(attachmentIntent(kind))
            } catch (err: Exception) {
                attachmentContinuation = null
                cont.resumeWith(Result.failure(err))
            }
        }
        check(activeChatSelection == selection && identity.isCurrent() && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter) {
            "账号已变化，请重新选择。"
        }
        return uris
    }

    private suspend fun pickAttachment(kind: String): Uri? = pickAttachments(kind).firstOrNull()

    private suspend fun requestAudioPermission(): Boolean {
        if (hasRecordAudioPermission(this)) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return suspendCancellableCoroutine { cont ->
            if (audioPermissionContinuation != null) {
                cont.resumeWith(Result.success(false))
                return@suspendCancellableCoroutine
            }
            audioPermissionContinuation = cont
            cont.invokeOnCancellation { if (audioPermissionContinuation === cont) audioPermissionContinuation = null }
            try {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } catch (_: Exception) {
                audioPermissionContinuation = null
                if (cont.isActive) cont.resumeWith(Result.success(false))
            }
        }
    }
}
