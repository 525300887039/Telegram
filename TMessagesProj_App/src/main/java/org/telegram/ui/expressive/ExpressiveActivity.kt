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
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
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
internal val LocalCameraCapturer = staticCompositionLocalOf<(suspend (ChatKey, Boolean, LocalChatDraft) -> Unit)?> { null }
internal val ChatKey.cameraTarget: String get() = "${storageKey}:${isCommentThread}"
internal class RecoveredCameraCapture(
    val uri: Uri, val isVideo: Boolean, val target: String, val original: LocalChatDraft?, val onConsumed: () -> Unit
) {
    // Restored activities have no trusted in-memory snapshot. Never persist draft text in a Bundle.
    var needsDecision by mutableStateOf(original == null)
}
internal val LocalRecoveredCameraCaptures = staticCompositionLocalOf<List<RecoveredCameraCapture>> { emptyList() }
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

    private val chatDrafts by lazy { ChatDraftStore.open(this) }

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

    private var multiPermissionContinuation: CancellableContinuation<Boolean>? = null
    private var rootComposeView: ComposeView? = null
    private val hostScope = kotlinx.coroutines.MainScope()
    /** True while the call fills the screen. */
    private var callWindowFlagsActive by mutableStateOf(false)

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
                val picked = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it)?.uri }
                if (picked.size != clip.itemCount) {
                    if (cont?.isActive == true) cont.resumeWith(Result.failure(IllegalStateException(ExCommon.someFilesCouldnTBeRead)))
                    return@registerForActivityResult
                }
                picked
            } else {
                listOfNotNull(data.data)
            }
        } else emptyList()
        if (cont?.isActive == true) cont.resumeWith(Result.success(uris))
    }


    private val galleryLauncher = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_DRAFT_ATTACHMENTS)) { uris ->
        val cont = attachmentContinuation
        attachmentContinuation = null
        if (cont?.isActive == true) cont.resumeWith(Result.success(uris))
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
    private var pendingCameraTarget: String? = null
    private var pendingCameraDraft: LocalChatDraft? = null
    private val recoveredCameraCaptures = mutableStateListOf<RecoveredCameraCapture>()

    private fun onCameraResult(success: Boolean) {
        val file = pendingCameraPath?.let(::File) ?: return
        val target = pendingCameraTarget
        pendingCameraPath = null
        pendingCameraTarget = null
        val original = pendingCameraDraft
        pendingCameraDraft = null
        if (success && target != null) retainCapture(file, pendingCameraIsVideo, target, original) else file.delete()
    }

    private fun retainCapture(file: File, isVideo: Boolean, target: String, original: LocalChatDraft? = null) {
        if (file.parentFile != File(filesDir, "cache/expressive-camera") || !file.name.startsWith("camera_")) return
        fun removeOriginal() {
            if (runCatching { file.delete() || !file.exists() }.getOrDefault(false)) {
                runCatching { chatDrafts.forgetCapture(target, file.name) }
            }
        }
        if (runCatching { chatDrafts.hasCaptureReceipt(target, file.name) }.getOrDefault(false)) {
            removeOriginal()
            return
        }
        val uri = if (file.isFile && file.length() > 0) {
            runCatching { FileProvider.getUriForFile(this, "${packageName}.provider", file) }.getOrNull()
        } else null
        if (uri == null) {
            file.delete()
            return
        }
        recoveredCameraCaptures += RecoveredCameraCapture(uri, isVideo, target, original) {
            recoveredCameraCaptures.removeAll { it.uri == uri }
            removeOriginal()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // The system may close the app in the background. The chat that was open is what the reader comes back for.
        (pendingIncomingAction as? ExpressiveIncomingAction.AccountTarget ?: nav.wayToOpenChat())?.let {
            outState.putBundle(STATE_PENDING_ROUTE, it.savedRoute())
        }
        pendingCameraPath?.let {
            outState.putString(STATE_CAMERA_PATH, it)
            outState.putBoolean(STATE_CAMERA_VIDEO, pendingCameraIsVideo)
            outState.putString(STATE_CAMERA_TARGET, pendingCameraTarget)
        }
        if (recoveredCameraCaptures.isNotEmpty()) {
            outState.putBundle(STATE_CAMERA_READY, Bundle().apply {
                for (capture in recoveredCameraCaptures) putString(checkNotNull(capture.uri.lastPathSegment), capture.target)
            })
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
            pendingCameraTarget = savedInstanceState.getString(STATE_CAMERA_TARGET)
        }
        savedInstanceState?.getBundle(STATE_CAMERA_READY)?.let { ready ->
            for (name in ready.keySet()) {
                val target = ready.getString(name) ?: continue
                retainCapture(File(filesDir, "cache/expressive-camera/${name}"), name.endsWith(".mp4"), target)
            }
        }
        if (hasActiveExpressiveCall()) setCallWindowFlags(true)
        NotificationCenter.getGlobalInstance().addObserver(activeAccountObserver, NotificationCenter.activeAccountChanged)
        // P2-A5: production crash-loop breaker (markHealthy fires after the home screen survives).
        // The debug-study entry (also used by instrumentation) never reaches the healthy home screen,
        // so counting it would trip the breaker falsely.
        if (intent?.action != "org.telegram.messenger.DEBUG_EXPRESSIVE") {
            runCatching { ExpressiveLauncher.guardFor(this).beginLaunch() }
        }
        ApplicationLoader.postInitApplication()
        hostScope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { chatDrafts.pruneAfterStartup() }.onFailure { FileLog.e(it) } }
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
        } else {
            pendingIncomingAction = savedInstanceState.getBundle(STATE_PENDING_ROUTE)?.let(::restorePendingRoute)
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
                if (nav.dialogList?.cancelSelection() == true) return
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
                if (nav.dialogList?.stepBack() == true) return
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

                val callbacks = remember {
                    ExpressiveHostCallbacks(
                        onFinishHost = { finish() },
                        onSwitchAccount = { slot -> switchAccount(slot) },
                        onStartCall = { selection, video ->
                            hostScope.launch {
                                startExpressiveVoipCall(this@ExpressiveActivity, selection, video, ::requestPermissions)
                            }
                        },
                        onAnswerIncomingCall = { call ->
                            hostScope.launch {
                                acceptExpressiveIncomingCall(this@ExpressiveActivity, call, ::requestPermissions)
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
                val pendingCamera = if (!locked && mediaActive) recoveredCameraCaptures else emptyList()
                CompositionLocalProvider(
                    LocalChatMediaActive provides mediaActive,
                    LocalChatInView provides !callWindowFlagsActive,
                    LocalMultiAttachmentPicker provides ::pickAttachments,
                    LocalAudioPermissionRequester provides ::requestAudioPermission,
                    LocalNotificationPermissionRequester provides ::requestNotificationPermission,
                    LocalCameraCapturer provides ::captureCameraMedia,
                    LocalRecoveredCameraCaptures provides pendingCamera,
                    LocalImageUriPicker provides ::pickStandaloneImage,
                    LocalPermissionsRequester provides ::requestPermissions
                ) {
                    ExpressiveLocaleProvider {
                    val audioState = rememberGlobalAudioState()
                    val audioActive by remember(audioState) { derivedStateOf { audioState.value.active } }
                    val showAudioBar = !locked && !passcodeLocked && audioActive
                    val callWindow = remember { CallWindow() }
                    val theme = remember { ThemeChoice(getSharedPreferences(EXPRESSIVE_UI_PREFS_NAME, Context.MODE_PRIVATE)) }
                    val dark = theme.dark
                    val lightIcons = dark || callWindow.onPicture
                    LaunchedEffect(theme.mode) { tellSystemTheme(this@ExpressiveActivity, theme.mode) }
                    LaunchedEffect(dark) { ExpressiveHostBridge.setDarkTheme(dark) }
                    LaunchedEffect(lightIcons) {
                        WindowCompat.getInsetsController(window, window.decorView).run {
                            isAppearanceLightStatusBars = !lightIcons
                            isAppearanceLightNavigationBars = !lightIcons
                        }
                    }
                    Box(Modifier.fillMaxSize()) {
                        Column(Modifier.fillMaxSize()) {
                            // The first of these lines takes the room of the status bar. The page begins below them.
                            val call = callWindow.aside
                            ExpressiveTheme(theme) {
                                if (call != null) CallBar(call, { callWindow.open() }, Modifier.statusBarsPadding())
                                if (showAudioBar) ExpressiveAudioPlayerBar(if (call == null) Modifier.statusBarsPadding() else Modifier) { slot, dialogId, msgId ->
                                    pendingIncomingAction = ExpressiveIncomingAction.OpenChatById(slot, dialogId, msgId)
                                }
                            }
                            @OptIn(ExperimentalLayoutApi::class)
                            Box(
                                Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .then(if (showAudioBar || call != null) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier)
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
                                    onConsumeIncomingAction = { token ->
                                        val current = pendingIncomingAction?.token == token
                                        if (current) pendingIncomingAction = null
                                        current
                                    },
                                    onRegisterChatBackHandler = { handler -> chatBackHandler = handler },
                                    onImeVisibleChanged = { imeVisible = it },
                                    theme = theme,
                                    callbacks = callbacks
                                )
                            }
                        }
                        ExpressiveTheme(theme) { ExpressiveCallOverlay(callWindow, passcodeLocked = locked, onCallPresenceChanged = ::setCallWindowFlags) }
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
            if (!opened) Toast.makeText(this, ExCommon.couldnTOpenThisLinkIn, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, ExCommon.thisTelegramLinkIsnTSupported, Toast.LENGTH_SHORT).show()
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

    private suspend fun pickAttachments(kind: MediaKind): List<Uri> {
        val selection = activeChatSelection
        val share = nav.current as? ExpressiveDestination.ShareSheet
        val identity = selection?.account ?: share?.session?.owner ?: error(ExCommon.pleaseSelectAChatFirst)
        fun current() = activeChatSelection == selection && (share == null || nav.current === share) && UserConfig.selectedAccount == identity.slot &&
            identity.isCurrent() && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter
        check(current())
        val uris = suspendCancellableCoroutine<List<Uri>> { cont ->
            check(attachmentContinuation == null) { ExCommon.filePickerOpened }
            attachmentContinuation = cont
            try {
                if (kind == MediaKind.Photo) galleryLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                else attachmentLauncher.launch(filePickerIntent())
            } catch (err: Exception) {
                attachmentContinuation = null
                cont.resumeWith(Result.failure(err))
            }
        }
        check(current()) {
            ExCommon.accountChangedPleaseSelectAgain
        }
        return uris
    }

    private suspend fun pickStandaloneImage(): Uri? {
        val currentSlot = UserConfig.selectedAccount
        check(UserConfig.isValidAccount(currentSlot) && UserConfig.getInstance(currentSlot).isClientActivated && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter) {
            ExCommon.accountStateIsUnavailablePleaseTry
        }
        val account = DialogAccount.of(currentSlot)
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val uris = suspendCancellableCoroutine<List<Uri>> { cont ->
            check(attachmentContinuation == null) { ExCommon.filePickerOpened }
            attachmentContinuation = cont
            try {
                attachmentLauncher.launch(intent)
            } catch (err: Exception) {
                attachmentContinuation = null
                cont.resumeWith(Result.failure(err))
            }
        }
        check(UserConfig.selectedAccount == currentSlot && account.isCurrent() && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter) {
            ExCommon.accountStateChangedPleaseSelectAgain
        }
        return uris.firstOrNull()
    }

    private suspend fun requestAudioPermission(): Boolean = requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO))

    private suspend fun requestNotificationPermission(): Boolean {
        if (hasPostNotificationsPermission(this)) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return NotificationManagerCompat.from(this).areNotificationsEnabled()
        return requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
    }

    private suspend fun requestCameraPermission(): Boolean = requestPermissions(arrayOf(Manifest.permission.CAMERA))

    private suspend fun captureCameraMedia(key: ChatKey, isVideo: Boolean, original: LocalChatDraft) {
        val selection = activeChatSelection ?: error(ExCommon.pleaseSelectAChatFirst)
        fun current() = activeChatSelection == selection && selection.account == key.account &&
            (if (key.isCommentThread) nav.current is ExpressiveDestination.ChannelComments else nav.visibleChat == key) &&
            key.account.isActive()
        check(current())
        if (!requestCameraPermission()) {
            error(ExCommon.cameraPermissionDeniedEnableItIn)
        }
        check(current()) { ExCommon.accountChangedPleaseCaptureAgain }
        check(pendingCameraPath == null) { ExCommon.cameraIsOpening }
        val camDir = File(filesDir, "cache/expressive-camera").apply {
            check(mkdirs() || isDirectory) { ExCommon.couldnTCreateTemporaryCameraDirectory }
            val cutoff = System.currentTimeMillis() - 30L * 60L * 1000L
            listFiles()?.filter { file -> file.lastModified() < cutoff && recoveredCameraCaptures.none { it.uri.lastPathSegment == file.name } }
                ?.forEach { runCatching { it.delete() } }
        }
        val tempFile = File(camDir, "camera_${UUID.randomUUID()}.${if (isVideo) "mp4" else "jpg"}")
        val authority = "${packageName}.provider"
        val outputUri = FileProvider.getUriForFile(this, authority, tempFile)
        pendingCameraPath = tempFile.absolutePath
        pendingCameraIsVideo = isVideo
        pendingCameraTarget = key.cameraTarget
        pendingCameraDraft = original
        try {
            if (isVideo) captureVideoLauncher.launch(outputUri) else takePictureLauncher.launch(outputUri)
        } catch (err: Exception) {
            pendingCameraPath = null
            pendingCameraTarget = null
            pendingCameraDraft = null
            tempFile.delete()
            throw err
        }
    }
}

private const val STATE_PENDING_ROUTE = "expressive_pending_route"
private const val STATE_CAMERA_PATH = "expressive_pending_camera_path"
private const val STATE_CAMERA_VIDEO = "expressive_pending_camera_video"
private const val STATE_CAMERA_TARGET = "expressive_pending_camera_target"
private const val STATE_CAMERA_READY = "expressive_ready_camera_files"
