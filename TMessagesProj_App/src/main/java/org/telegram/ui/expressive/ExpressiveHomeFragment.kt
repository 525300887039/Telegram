package org.telegram.ui.expressive

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import org.telegram.messenger.*
import org.telegram.messenger.browser.Browser
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.EdgeToEdgeSupportMode
import org.telegram.ui.Components.voip.VoIPHelper
import java.io.File

/** Thin BaseFragment host bridge rendering pure Compose ExpressiveRootScreen. */
class ExpressiveHomeFragment @JvmOverloads constructor(internal val launcherHome: Boolean = false) : BaseFragment() {
    internal val nav = ExpressiveNavState()
    private val activeChatSelection: ChatSelection?
        get() = when (val dest = nav.current) {
            is ExpressiveDestination.Chat -> dest.selection
            is ExpressiveDestination.ChannelComments -> dest.selection
            else -> null
        }
    private val chatDrafts by lazy {
        ChatDraftStore(
            parentActivity.getSharedPreferences("expressive_chat_drafts", Context.MODE_PRIVATE),
            File(parentActivity.filesDir, "expressive-attachments")
        )
    }
    private var inChat by mutableStateOf(false)
    private var imeVisible = false
    private var mediaActive by mutableStateOf(false)
    private var studyDark = false
    override fun isLightStatusBar(): Boolean = !studyDark
    override fun getEdgeToEdgeSupportMode() = EdgeToEdgeSupportMode.FULL
    override fun getNavigationBarColor(): Int =
        if (Build.VERSION.SDK_INT < 26) android.graphics.Color.BLACK else super.getNavigationBarColor()

    private var compose: ComposeView? = null
    private var attachmentResult: CancellableContinuation<List<android.net.Uri>>? = null
    private var attachmentRequestCode = 7340
    private var audioPermissionResult: CancellableContinuation<Boolean>? = null
    private var audioPermissionRequestCode = 7440

    private var chatBackHandler: (() -> Boolean)? = null
    private var pendingExternalRoute by mutableStateOf<ExpressiveExternalChatRoute?>(null)
    private var pendingExternalShare by mutableStateOf<ExpressivePendingShare?>(null)
    private var passcodeLocked by mutableStateOf(false)
    private var addAccountSlot by mutableStateOf<Int?>(null)

    internal fun openExternalChat(selection: ChatSelection, anchorMessageId: Int = 0) {
        pendingExternalRoute = ExpressiveExternalChatRoute(selection, anchorMessageId, System.nanoTime())
    }

    internal fun openExternalShare(pending: ExpressivePendingShare) {
        pendingExternalShare = pending
    }

    private suspend fun pickAttachments(kind: String): List<android.net.Uri> {
        val selection = activeChatSelection ?: error("请先选择会话。")
        val identity = selection.account
        check(identity.isCurrent() && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter)
        val uris = suspendCancellableCoroutine<List<android.net.Uri>> { continuation ->
            check(attachmentResult == null) { "文件选择器已打开。" }
            attachmentResult = continuation
            continuation.invokeOnCancellation { if (attachmentResult === continuation) attachmentResult = null }
            try {
                startActivityForResult(attachmentIntent(kind), ++attachmentRequestCode)
            } catch (error: Exception) {
                attachmentResult = null
                continuation.resumeWith(Result.failure(error))
            }
        }
        check(activeChatSelection == selection && identity.isCurrent() && !SharedConfig.appLocked && !SharedConfig.isWaitingForPasscodeEnter) {
            "账号已变化，请重新选择。"
        }
        return uris
    }

    private suspend fun pickAttachment(kind: String): android.net.Uri? = pickAttachments(kind).firstOrNull()

    private suspend fun requestAudioPermission(): Boolean {
        val activity = parentActivity ?: return false
        if (hasRecordAudioPermission(activity)) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return suspendCancellableCoroutine { continuation ->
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
            val continuation = audioPermissionResult
            audioPermissionResult = null
            val granted = grantResults != null && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (continuation?.isActive == true) continuation.resumeWith(Result.success(granted))
        }
    }

    override fun onActivityResultFragment(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResultFragment(requestCode, resultCode, data)
        if (requestCode == attachmentRequestCode) {
            val continuation = attachmentResult
            attachmentResult = null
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
                val callbacks = remember {
                    ExpressiveHostCallbacks(
                        onFinishHost = { finishFragment() },
                        onSwitchAccount = { slot ->
                            (parentActivity as? org.telegram.ui.LaunchActivity)?.switchToAccount(slot, true)
                        },
                        onStartCall = { sel, video ->
                            val act = parentActivity ?: return@ExpressiveHostCallbacks
                            val slot = sel.account.slot
                            val controller = MessagesController.getInstance(slot)
                            if (sel.dialogId > 0) {
                                val user = controller.getUser(sel.dialogId) ?: return@ExpressiveHostCallbacks
                                val full = controller.getUserFull(sel.dialogId)
                                VoIPHelper.startCall(user, video, full?.video_calls_available == true, act, full, AccountInstance.getInstance(slot))
                            } else {
                                val chat = controller.getChat(-sel.dialogId) ?: return@ExpressiveHostCallbacks
                                VoIPHelper.startCall(chat, null, null, true, act, this@ExpressiveHomeFragment, AccountInstance.getInstance(slot))
                            }
                        },
                        onOpenUrl = { url -> parentActivity?.let { act -> Browser.openUrl(act, url) } },
                        onDarkThemeChanged = { dark ->
                            studyDark = dark
                            checkSystemBarColors()
                        },
                        onMarkHealthy = { ExpressiveLauncher.guardFor(context).markHealthy() }
                    )
                }
                CompositionLocalProvider(
                    LocalLayoutDirection provides if (LocaleController.isRTL) LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalChatMediaActive provides mediaActive,
                    LocalAttachmentPicker provides ::pickAttachment,
                    LocalMultiAttachmentPicker provides ::pickAttachments,
                    LocalAudioPermissionRequester provides ::requestAudioPermission
                ) {
                    ExpressiveRootScreen(
                        nav = nav,
                        chatDrafts = chatDrafts,
                        launcherHome = launcherHome,
                        passcodeLocked = passcodeLocked,
                        onUnlocked = { passcodeLocked = false },
                        onPasscodeLockedChanged = { passcodeLocked = it },
                        addAccountSlot = addAccountSlot,
                        onAddAccountSlotChanged = { addAccountSlot = it },
                        inChat = inChat,
                        onInChatChanged = { inChat = it },
                        pendingExternalRoute = pendingExternalRoute,
                        onConsumeExternalRoute = { pendingExternalRoute = null },
                        pendingExternalShare = pendingExternalShare,
                        onConsumeExternalShare = { pendingExternalShare = null },
                        onRegisterChatBackHandler = { handler -> chatBackHandler = handler },
                        onImeVisibleChanged = { imeVisible = it },
                        callbacks = callbacks
                    )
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
                AndroidUtilities.hideKeyboard(compose)
                addAccountSlot = null
            }
            return false
        }
        if (imeVisible) {
            if (invoked) AndroidUtilities.hideKeyboard(compose)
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
                AndroidUtilities.hideKeyboard(compose)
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
}
