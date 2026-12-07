package org.telegram.ui.expressive

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.telegram.messenger.*
import org.telegram.messenger.browser.Browser
import org.telegram.tgnet.ConnectionsManager
import java.io.File
import java.util.UUID

internal val LocalNotificationPermissionRequester = staticCompositionLocalOf<(suspend () -> Boolean)?> { null }
internal val LocalCameraCapturer = staticCompositionLocalOf<(suspend (Boolean) -> Uri?)?> { null }
internal data class RecoveredCameraCapture(val uri: Uri, val isVideo: Boolean, val accountSlot: Int, val dialogId: Long)
/** P2-A6: a camera result that arrived after process death; consuming it matches (accountSlot, dialogId) once. */
internal val LocalRecoveredCameraCapture = staticCompositionLocalOf<((Int, Long) -> Pair<Uri, Boolean>?)?> { null }
internal val LocalImageUriPicker = staticCompositionLocalOf<(suspend () -> Uri?)?> { null }
/** P0-9: requests several runtime permissions and resumes with true when all were granted. */
internal val LocalPermissionsRequester = staticCompositionLocalOf<(suspend (Array<String>) -> Boolean)?> { null }

internal fun hasPostNotificationsPermission(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
    }
    return NotificationManagerCompat.from(context).areNotificationsEnabled()
}

private fun isRunningUnderInstrumentation(): Boolean = runCatching {
    val cls = Class.forName("androidx.test.platform.app.InstrumentationRegistry")
    cls.getMethod("getInstrumentation").invoke(null) != null
}.getOrDefault(false)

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
    private var notificationPermissionContinuation: CancellableContinuation<Boolean>? = null
    private var cameraPermissionContinuation: CancellableContinuation<Boolean>? = null
    private var cameraCaptureContinuation: CancellableContinuation<Boolean>? = null
    private var multiPermissionContinuation: CancellableContinuation<Boolean>? = null
    private var rootComposeView: ComposeView? = null
    private val hostScope = kotlinx.coroutines.MainScope()
    private var callWindowFlagsActive = false

    private val multiPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val cont = multiPermissionContinuation
        multiPermissionContinuation = null
        if (cont?.isActive == true) cont.resumeWith(Result.success(result.values.all { it }))
    }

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

    private val notificationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val cont = notificationPermissionContinuation
        notificationPermissionContinuation = null
        if (cont?.isActive == true) cont.resumeWith(Result.success(granted))
    }

    private val cameraPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val cont = cameraPermissionContinuation
        cameraPermissionContinuation = null
        if (cont?.isActive == true) cont.resumeWith(Result.success(granted))
    }

    private val takePictureLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        onCameraResult(success)
    }

    private val captureVideoLauncher = registerForActivityResult(ActivityResultContracts.CaptureVideo()) { success ->
        onCameraResult(success)
    }

    /** P2-A6: survives process death via onSaveInstanceState. */
    private var pendingCameraPath: String? = null
    private var pendingCameraIsVideo = false
    private var pendingCameraAccountSlot = -1
    private var pendingCameraDialogId = 0L
    private var recoveredCameraCapture by mutableStateOf<RecoveredCameraCapture?>(null)

    private fun onCameraResult(success: Boolean) {
        val cont = cameraCaptureContinuation
        cameraCaptureContinuation = null
        if (cont?.isActive == true) {
            cont.resumeWith(Result.success(success))
        } else {
            // The process was recreated while the camera app was open: hand the file to the originating chat only.
            val path = pendingCameraPath
            val file = path?.let(::File)
            val slot = pendingCameraAccountSlot
            val dialogId = pendingCameraDialogId
            if (success && file != null && file.isFile && file.length() > 0L && slot >= 0 && dialogId != 0L) {
                runCatching { FileProvider.getUriForFile(this, "${packageName}.provider", file) }.getOrNull()?.let {
                    recoveredCameraCapture = RecoveredCameraCapture(it, pendingCameraIsVideo, slot, dialogId)
                }
            } else {
                file?.let { runCatching { it.delete() } }
            }
        }
        pendingCameraPath = null
        pendingCameraAccountSlot = -1
        pendingCameraDialogId = 0L
    }

    private fun consumeRecoveredCameraCapture(accountSlot: Int, dialogId: Long): Pair<Uri, Boolean>? {
        val cap = recoveredCameraCapture ?: return null
        if (cap.accountSlot != accountSlot || cap.dialogId != dialogId) return null
        recoveredCameraCapture = null
        return cap.uri to cap.isVideo
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingCameraPath?.let {
            outState.putString(STATE_CAMERA_PATH, it)
            outState.putBoolean(STATE_CAMERA_VIDEO, pendingCameraIsVideo)
            outState.putInt(STATE_CAMERA_SLOT, pendingCameraAccountSlot)
            outState.putLong(STATE_CAMERA_DIALOG, pendingCameraDialogId)
        }
    }

    /** P1-10: any activation / account switch (login, QR, notification) re-runs per-account effects. */
    private val activeAccountObserver = NotificationCenter.NotificationCenterDelegate { id, _, _ ->
        if (id == NotificationCenter.activeAccountChanged) accountRevision++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ExpressiveHostBridge.setCurrentActivity(this)
        savedInstanceState?.getString(STATE_CAMERA_PATH)?.let {
            pendingCameraPath = it
            pendingCameraIsVideo = savedInstanceState.getBoolean(STATE_CAMERA_VIDEO, false)
            pendingCameraAccountSlot = savedInstanceState.getInt(STATE_CAMERA_SLOT, -1)
            pendingCameraDialogId = savedInstanceState.getLong(STATE_CAMERA_DIALOG, 0L)
        }
        if (isCallLaunchIntentOrActive(intent)) {
            setCallWindowFlags(true)
        }
        NotificationCenter.getGlobalInstance().addObserver(activeAccountObserver, NotificationCenter.activeAccountChanged)
        // P2-A5: production crash-loop breaker (markHealthy fires after the home screen survives).
        // The debug-study entry (also used by instrumentation) never reaches the healthy home screen,
        // so counting it would trip the breaker falsely.
        if (intent?.action != "org.telegram.messenger.DEBUG_EXPRESSIVE") {
            runCatching { ExpressiveLauncher.guardFor(this).beginLaunch() }
        }
        // P2-A4: startup GC of attachment copies nobody references any more.
        hostScope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { chatDrafts.pruneUnreferencedAttachments() } }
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
                val secureRevision = ExpressiveSecureState.revision
                LaunchedEffect(locked, secureRevision) { applySecureFlag(locked) }
                val activeTopicId = if (ExpressiveActiveChatState.dialogId == activeChatSelection?.dialogId) ExpressiveActiveChatState.topicId else 0L
                DisposableEffect(activeChatSelection, passcodeLocked, mediaActive, activeTopicId) {
                    val active = if (mediaActive && !passcodeLocked) activeChatSelection else null
                    if (active != null && UserConfig.isValidAccount(active.account.slot)) {
                        val nc = NotificationsController.getInstance(active.account.slot)
                        nc.setOpenedDialogId(active.dialogId, activeTopicId)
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
                            hostScope.launch {
                                startExpressiveVoipCall(this@ExpressiveActivity, selection, video, ::requestPermissions)
                            }
                        },
                        onAnswerIncomingCall = {
                            hostScope.launch {
                                acceptExpressiveIncomingCall(this@ExpressiveActivity, ::requestPermissions)
                            }
                        },
                        onOpenUrl = { url ->
                            val internalAction = runCatching { parseExpressiveUri(Uri.parse(url)) }.getOrNull()
                            if (internalAction != null) {
                                pendingIncomingAction = internalAction
                            } else if (isUnsupportedInternalLink(url)) {
                                // P1-5: Browser would bounce an unsupported t.me / tg:// link back here (black hole).
                                openUnsupportedInternalLink(url)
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
                LaunchedEffect(isDebugStudy, accountRevision, locked) {
                    if (!isDebugStudy && !locked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !isRunningUnderInstrumentation()) {
                        val slot = UserConfig.selectedAccount
                        if (UserConfig.isValidAccount(slot) && UserConfig.getInstance(slot).isClientActivated) {
                            val mainPrefs = MessagesController.getGlobalMainSettings()
                            val promptedKey = "expressive_notif_perm_prompted_v1"
                            if (!mainPrefs.getBoolean(promptedKey, false) && !hasPostNotificationsPermission(this@ExpressiveActivity)) {
                                delay(800)
                                mainPrefs.edit().putBoolean(promptedKey, true).apply()
                                requestNotificationPermission()
                            }
                        }
                    }
                }
                val pendingCamera = recoveredCameraCapture
                CompositionLocalProvider(
                    LocalChatMediaActive provides mediaActive,
                    LocalAttachmentPicker provides ::pickAttachment,
                    LocalMultiAttachmentPicker provides ::pickAttachments,
                    LocalAudioPermissionRequester provides ::requestAudioPermission,
                    LocalNotificationPermissionRequester provides ::requestNotificationPermission,
                    LocalCameraCapturer provides ::captureCameraMedia,
                    LocalRecoveredCameraCapture provides remember(pendingCamera) {
                        if (pendingCamera != null) ({ slot, did -> consumeRecoveredCameraCapture(slot, did) }) else null
                    },
                    LocalImageUriPicker provides ::pickStandaloneImage,
                    LocalPermissionsRequester provides ::requestPermissions
                ) {
                    ExpressiveLocaleProvider {
                    val audioState by rememberGlobalAudioState()
                    val showAudioBar = !locked && !passcodeLocked && audioState.active
                    Box(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize()) {
                            if (showAudioBar) {
                                // Docked top bar with statusBarsPadding so it never obscures the bottom composer.
                                ExpressiveAudioPlayerBar(
                                    modifier = Modifier.statusBarsPadding(),
                                    onOpenMessage = { slot, dialogId, msgId ->
                                        pendingIncomingAction = ExpressiveIncomingAction.OpenChatById(slot, dialogId, msgId)
                                    }
                                )
                            }
                            @OptIn(ExperimentalLayoutApi::class)
                            Box(
                                Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .then(if (showAudioBar) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier)
                            ) {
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
                            }
                        }
                        ExpressiveCallOverlay(onCallPresenceChanged = ::setCallWindowFlags)
                    }
                    }
                }
            }
        }
        setContentView(composeView)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isCallLaunchIntentOrActive(intent)) {
            setCallWindowFlags(true)
        }
        consumeIncomingIntent(intent)
    }

    private fun isCallLaunchIntentOrActive(intent: Intent?): Boolean {
        val action = intent?.action
        return action == "voip" || action == "voip_answer" ||
            org.telegram.messenger.voip.VoIPService.getSharedInstance() != null ||
            org.telegram.messenger.voip.VoIPPreNotificationService.getState() != null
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
        val lockedNow = evaluateAndLatchPasscodeLock(reset = true)
        // Only clear the pause timestamp when the evaluation says "unlocked"; otherwise returning
        // from background would erase the evidence needed for the auto-lock decision.
        if (!lockedNow && SharedConfig.lastPauseTime != 0) {
            SharedConfig.lastPauseTime = 0
            SharedConfig.saveConfig()
        }
        applySecureFlag(lockedNow)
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
        // Hide chat content from the recent-apps thumbnail while a passcode is configured.
        if (SharedConfig.passcodeHash.isNotEmpty() && !SharedConfig.allowScreenCapture && !SharedConfig.disableFlagSecureEnabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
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

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        ExpressiveBitmapCache.trim(level)
    }

    override fun onDestroy() {
        NotificationCenter.getGlobalInstance().removeObserver(activeAccountObserver, NotificationCenter.activeAccountChanged)
        ExpressiveHostBridge.clearCurrentActivity(this)
        cancelLockTimer()
        attachmentContinuation?.cancel(); attachmentContinuation = null
        audioPermissionContinuation?.cancel(); audioPermissionContinuation = null
        notificationPermissionContinuation?.cancel(); notificationPermissionContinuation = null
        cameraPermissionContinuation?.cancel(); cameraPermissionContinuation = null
        cameraCaptureContinuation?.cancel(); cameraCaptureContinuation = null
        multiPermissionContinuation?.cancel(); multiPermissionContinuation = null
        hostScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        chatBackHandler = null
        chatDrafts.flush()
        rootComposeView = null
        super.onDestroy()
    }

    /** P0-9: an incoming or active call must show over the keyguard and wake the screen. */
    private fun setCallWindowFlags(active: Boolean) {
        if (active == callWindowFlagsActive) return
        callWindowFlagsActive = active
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(active)
            setTurnScreenOn(active)
        } else {
            @Suppress("DEPRECATION")
            val flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            if (active) window.addFlags(flags) else window.clearFlags(flags)
        }
    }

    internal suspend fun requestPermissions(permissions: Array<String>): Boolean {
        val missing = permissions.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty() || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return suspendCancellableCoroutine { cont ->
            if (multiPermissionContinuation != null) {
                cont.resumeWith(Result.success(false))
                return@suspendCancellableCoroutine
            }
            multiPermissionContinuation = cont
            cont.invokeOnCancellation { if (multiPermissionContinuation === cont) multiPermissionContinuation = null }
            try {
                multiPermissionLauncher.launch(missing.toTypedArray())
            } catch (_: Exception) {
                multiPermissionContinuation = null
                if (cont.isActive) cont.resumeWith(Result.success(false))
            }
        }
    }

    private fun refreshLockState() {
        evaluateAndLatchPasscodeLock(reset = true)
    }

    /**
     * P0-4: evaluates the auto-lock once and latches the result into SharedConfig so a second
     * needShowPasscode() call (which would see a consumed wasInBackground) cannot unlock the app.
     */
    private fun evaluateAndLatchPasscodeLock(reset: Boolean): Boolean {
        if (SharedConfig.passcodeHash.isEmpty()) {
            passcodeLocked = false
            return false
        }
        val locked = SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter || AndroidUtilities.needShowPasscode(reset)
        if (locked && (!SharedConfig.appLocked || !SharedConfig.isWaitingForPasscodeEnter)) {
            SharedConfig.appLocked = true
            SharedConfig.isWaitingForPasscodeEnter = true
            SharedConfig.saveConfig()
        }
        passcodeLocked = locked
        return locked
    }

    private fun applySecureFlag(locked: Boolean) {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        when {
            SharedConfig.disableFlagSecureEnabled -> window.clearFlags(flag)
            locked || (SharedConfig.passcodeHash.isNotEmpty() && !SharedConfig.allowScreenCapture) -> window.addFlags(flag)
            else -> window.clearFlags(flag)
        }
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
                    // Read-only check here; the latch persists the lock so onResume cannot miss it.
                    evaluateAndLatchPasscodeLock(reset = false)
                    lockRunnable = null
                }
            }
        }
        lockRunnable = runnable
        AndroidUtilities.runOnUIThread(runnable, delayMs)
    }

    private fun consumeIncomingIntent(intent: Intent?) {
        val action = parseExpressiveIntent(intent)
        if (action != null) {
            pendingIncomingAction = action
            return
        }
        val data = intent?.data
        if (intent?.action == Intent.ACTION_VIEW && data != null &&
            (isUnsupportedInternalLink(data.toString()) || intent.getBooleanExtra(Browser.EXTRA_FROM_INTERNAL_BROWSER, false))
        ) {
            openUnsupportedInternalLink(data.toString())
        }
    }

    private fun isUnsupportedInternalLink(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        return scheme == "tg" || ((scheme == "http" || scheme == "https") &&
            host in setOf("t.me", "telegram.me", "telegram.dog", "www.t.me", "www.telegram.me", "www.telegram.dog"))
    }

    /** Unsupported internal links open in the system browser (http) or show a clear notice (tg://). */
    private fun openUnsupportedInternalLink(url: String) {
        val scheme = runCatching { Uri.parse(url).scheme?.lowercase() }.getOrNull()
        if (scheme == "http" || scheme == "https") {
            val opened = runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    // Resolve through a generic https selector so the default browser (not this app's
                    // t.me filter) receives the link and it cannot bounce back here.
                    selector = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).addCategory(Intent.CATEGORY_BROWSABLE)
                })
            }.isSuccess
            if (!opened) Toast.makeText(this, "无法在浏览器中打开该链接", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "当前独立版暂不支持该 Telegram 链接", Toast.LENGTH_SHORT).show()
        }
    }

    private fun switchAccount(slot: Int) {
        val current = UserConfig.selectedAccount
        if (slot == current || !UserConfig.isValidAccount(slot)) return
        ConnectionsManager.getInstance(current).setAppPaused(true, false)
        UserConfig.selectedAccount = slot
        UserConfig.getInstance(0).saveConfig(false)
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

    private suspend fun pickStandaloneImage(): Uri? {
        val currentSlot = UserConfig.selectedAccount
        check(UserConfig.isValidAccount(currentSlot) && UserConfig.getInstance(currentSlot).isClientActivated && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter) {
            "当前账号状态不可用，请重试。"
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val uris = suspendCancellableCoroutine<List<Uri>> { cont ->
            check(attachmentContinuation == null) { "文件选择器已打开。" }
            attachmentContinuation = cont
            cont.invokeOnCancellation { if (attachmentContinuation === cont) attachmentContinuation = null }
            try {
                attachmentLauncher.launch(intent)
            } catch (err: Exception) {
                attachmentContinuation = null
                cont.resumeWith(Result.failure(err))
            }
        }
        check(UserConfig.selectedAccount == currentSlot && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter) {
            "账号状态已变化，请重新选择。"
        }
        return uris.firstOrNull()
    }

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

    private suspend fun requestNotificationPermission(): Boolean {
        if (hasPostNotificationsPermission(this)) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return NotificationManagerCompat.from(this).areNotificationsEnabled()
        return suspendCancellableCoroutine { cont ->
            if (notificationPermissionContinuation != null) {
                cont.resumeWith(Result.success(false))
                return@suspendCancellableCoroutine
            }
            notificationPermissionContinuation = cont
            cont.invokeOnCancellation { if (notificationPermissionContinuation === cont) notificationPermissionContinuation = null }
            try {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } catch (_: Exception) {
                notificationPermissionContinuation = null
                if (cont.isActive) cont.resumeWith(Result.success(false))
            }
        }
    }

    private suspend fun requestCameraPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            return true
        }
        return suspendCancellableCoroutine { cont ->
            if (cameraPermissionContinuation != null) {
                cont.resumeWith(Result.success(false))
                return@suspendCancellableCoroutine
            }
            cameraPermissionContinuation = cont
            cont.invokeOnCancellation { if (cameraPermissionContinuation === cont) cameraPermissionContinuation = null }
            try {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            } catch (_: Exception) {
                cameraPermissionContinuation = null
                if (cont.isActive) cont.resumeWith(Result.success(false))
            }
        }
    }

    private suspend fun captureCameraMedia(isVideo: Boolean): Uri? {
        val selection = activeChatSelection ?: error("请先选择会话。")
        val identity = selection.account
        check(identity.isCurrent() && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter)
        if (!requestCameraPermission()) {
            error("未获得相机权限，请在系统设置中开启后重试。")
        }
        val camDir = File(filesDir, "cache/expressive-camera").apply {
            check(mkdirs() || isDirectory) { "无法创建相机临时目录。" }
            val cutoff = System.currentTimeMillis() - 30L * 60L * 1000L
            listFiles()?.filter { it.lastModified() < cutoff }?.forEach { runCatching { it.delete() } }
        }
        val tempFile = File(camDir, "camera_${UUID.randomUUID()}.${if (isVideo) "mp4" else "jpg"}")
        val authority = "${packageName}.provider"
        val outputUri = FileProvider.getUriForFile(this, authority, tempFile)
        pendingCameraPath = tempFile.absolutePath
        pendingCameraIsVideo = isVideo
        pendingCameraAccountSlot = identity.slot
        pendingCameraDialogId = selection.dialogId
        val ok = suspendCancellableCoroutine<Boolean> { cont ->
            check(cameraCaptureContinuation == null) { "相机正在打开中。" }
            cameraCaptureContinuation = cont
            cont.invokeOnCancellation { if (cameraCaptureContinuation === cont) cameraCaptureContinuation = null }
            try {
                if (isVideo) captureVideoLauncher.launch(outputUri) else takePictureLauncher.launch(outputUri)
            } catch (err: Exception) {
                cameraCaptureContinuation = null
                runCatching { tempFile.delete() }
                cont.resumeWith(Result.failure(err))
            }
        }
        check(activeChatSelection == selection && identity.isCurrent() && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter) {
            runCatching { tempFile.delete() }
            "账号已变化，请重新拍摄。"
        }
        if (!ok || !tempFile.isFile || tempFile.length() <= 0L) {
            runCatching { tempFile.delete() }
            return null
        }
        return outputUri
    }
}

private const val STATE_CAMERA_PATH = "expressive_pending_camera_path"
private const val STATE_CAMERA_VIDEO = "expressive_pending_camera_video"
private const val STATE_CAMERA_SLOT = "expressive_pending_camera_slot"
private const val STATE_CAMERA_DIALOG = "expressive_pending_camera_dialog"
