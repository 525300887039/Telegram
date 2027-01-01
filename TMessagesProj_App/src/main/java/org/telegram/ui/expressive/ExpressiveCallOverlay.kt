package org.telegram.ui.expressive

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import android.content.Context
import android.os.Build
import kotlinx.coroutines.launch
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import kotlinx.coroutines.delay
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ContactsController
import org.telegram.messenger.MessagesController
import org.telegram.messenger.UserConfig
import org.telegram.messenger.voip.Instance
import org.telegram.messenger.voip.VideoCapturerDevice
import org.telegram.messenger.voip.VoIPGroupNotification
import org.telegram.messenger.voip.VoIPPreNotificationService
import org.telegram.messenger.voip.VoIPService
import org.telegram.messenger.voip.VoIPServiceState
import org.telegram.tgnet.TLRPC
import org.webrtc.RendererCommon
import org.telegram.messenger.voip.render.TextureViewRenderer
import java.util.Locale

internal enum class ExpressiveCallPhase {
    Incoming,
    Outgoing,
    Connecting,
    Active,
    Reconnecting,
    Ended
}

internal data class ExpressiveCallUiState(
    val peerName: String,
    val peerId: Long,
    val isOutgoing: Boolean,
    val isVideo: Boolean,
    val phase: ExpressiveCallPhase,
    val statusLabel: String,
    val durationText: String,
    val muted: Boolean,
    val speakerOn: Boolean,
    val signalBars: Int = 4,
    val localVideoActive: Boolean = false,
    val remoteVideoActive: Boolean = false,
    val isFrontCamera: Boolean = true,
    /** P2-B7: 4-emoji end-to-end key visualisation (empty until keys are exchanged). */
    val emojiKey: List<String> = emptyList(),
    val owner: VoIPServiceState? = null,
    val conferenceEndpoint: String? = null
) {
    val callId = owner?.privateCall?.id ?: owner?.groupCall?.id ?: 0L
}

/** P2-B7: latest signal strength reported by VoIPService.StateListener.onSignalBarsCountChanged. */
@Volatile
private var expressiveSignalBars = 4

/** Text bars for a 0..4 signal value, e.g. "▂▄▆_" for 3. */
internal fun formatSignalBars(bars: Int): String {
    val b = bars.coerceIn(0, 4)
    val glyphs = charArrayOf('▂', '▄', '▆', '█')
    return buildString { for (i in 0 until 4) append(if (i < b) glyphs[i] else '·') }
}

/** Emoji fingerprint of an established call: emojifyForCall(SHA256(key ‖ g_a)). */
internal fun computeCallEmojiKey(key: ByteArray?, ga: ByteArray?): List<String> {
    if (key == null || ga == null || key.isEmpty() || ga.isEmpty()) return emptyList()
    return runCatching {
        org.telegram.messenger.voip.EncryptionKeyEmojifier.emojifyForCall(org.telegram.messenger.Utilities.computeSHA256(key, ga)).toList()
    }.getOrDefault(emptyList())
}

internal fun formatCallDuration(durationMs: Long): String {
    val totalSec = (durationMs.coerceAtLeast(0L) / 1000L)
    val hours = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, secs)
    }
}

internal fun mapVoipCallState(
    callState: Int,
    isOutgoing: Boolean,
    isVideo: Boolean,
    peerName: String,
    peerId: Long,
    muted: Boolean,
    speakerOn: Boolean,
    durationMs: Long,
    signalBars: Int = 4,
    localVideoActive: Boolean = false,
    remoteVideoActive: Boolean = false,
    isFrontCamera: Boolean = true,
    owner: VoIPServiceState? = null
): ExpressiveCallUiState {
    val (phase, label) = when (callState) {
        VoIPService.STATE_WAITING_INCOMING ->
            ExpressiveCallPhase.Incoming to if (isVideo) ExGroup.invitingToVideoCall else ExGroup.invitingToVoiceCall
        VoIPService.STATE_REQUESTING,
        VoIPService.STATE_WAITING ->
            ExpressiveCallPhase.Outgoing to ExGroup.calling
        VoIPService.STATE_RINGING ->
            ExpressiveCallPhase.Outgoing to ExGroup.ringing
        VoIPService.STATE_WAIT_INIT,
        VoIPService.STATE_WAIT_INIT_ACK,
        VoIPService.STATE_CREATING,
        VoIPService.STATE_EXCHANGING_KEYS ->
            ExpressiveCallPhase.Connecting to ExGroup.establishingEncryptedConnection
        VoIPService.STATE_ESTABLISHED ->
            ExpressiveCallPhase.Active to formatCallDuration(durationMs)
        VoIPService.STATE_RECONNECTING ->
            ExpressiveCallPhase.Reconnecting to ExGroup.reconnecting
        VoIPService.STATE_BUSY ->
            ExpressiveCallPhase.Ended to ExGroup.lineBusy
        VoIPService.STATE_FAILED ->
            ExpressiveCallPhase.Ended to ExGroup.callConnectionFailed
        VoIPService.STATE_HANGING_UP,
        VoIPService.STATE_ENDED ->
            ExpressiveCallPhase.Ended to ExGroup.callEnded
        else ->
            (if (isOutgoing) ExpressiveCallPhase.Connecting else ExpressiveCallPhase.Incoming) to ExGroup.handlingCall
    }
    return ExpressiveCallUiState(
        peerName = peerName.ifBlank { ExGroup.telegramCall },
        peerId = peerId,
        isOutgoing = isOutgoing,
        isVideo = isVideo,
        phase = phase,
        statusLabel = label,
        durationText = formatCallDuration(durationMs),
        muted = muted,
        speakerOn = speakerOn,
        signalBars = signalBars.coerceIn(0, 4),
        localVideoActive = localVideoActive,
        remoteVideoActive = remoteVideoActive,
        isFrontCamera = isFrontCamera,
        owner = owner
    )
}

/** Runtime permissions a call still needs (microphone, plus camera for video). */
internal fun requiredCallPermissions(video: Boolean, isGranted: (String) -> Boolean): Array<String> = buildList {
    if (!isGranted(Manifest.permission.RECORD_AUDIO)) add(Manifest.permission.RECORD_AUDIO)
    if (video && !isGranted(Manifest.permission.CAMERA)) add(Manifest.permission.CAMERA)
}.toTypedArray()

private fun Context.isPermissionGranted(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

private fun currentCall(): VoIPServiceState? = VoIPService.getSharedState()

internal fun ExpressiveIncomingAction.VoipCall.matches(call: VoIPServiceState?, identity: DialogAccount, locked: Boolean): Boolean {
    if (identity.slot != accountSlot || identity.userId <= 0 || call == null) return false
    if (invite != null) {
        return !locked && call === invite && invite.matchesInvite(accountSlot, callId, invite.msg_id) &&
            invite.matchesLogin(identity.userId, identity.loginTime)
    }
    return call.matchesIncomingCall(accountSlot, callId) && call.privateCall?.participant_id == identity.userId
}

internal fun hasActiveExpressiveCall(): Boolean = currentCall()?.callState?.let {
    it != VoIPService.STATE_ENDED && it != VoIPService.STATE_FAILED && it != VoIPService.STATE_BUSY && it != VoIPService.STATE_HANGING_UP
} == true

internal suspend fun acceptExpressiveIncomingCall(
    activity: FragmentActivity,
    target: ExpressiveIncomingAction.VoipCall,
    requestPermissions: (suspend (Array<String>) -> Boolean)?
): Boolean {
    val account = target.accountSlot
    if (!UserConfig.isValidAccount(account)) return false
    val identity = DialogAccount.of(account)
    fun matchingCall() = currentCall()?.takeIf { target.matches(it, identity, isExpressivePasscodeLocked()) }
    val call = matchingCall() ?: return false
    val isVideo = call.isCallingVideo
    val needed = requiredCallPermissions(isVideo) { activity.isPermissionGranted(it) }
    if (needed.isNotEmpty()) {
        requestPermissions?.invoke(needed)
        // ActivityResult may be delivered before the host resumes. Never start the conference from the background.
        if (target.invite != null) {
            if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return false
            activity.withResumed { }
        }
    }
    // A private pre-notification may have handed this same call to the service during the permission prompt.
    val live = matchingCall() ?: return false
    if (!identity.isCurrent() || activity.isFinishing) return false
    if (!activity.isPermissionGranted(Manifest.permission.RECORD_AUDIO)) {
        Toast.makeText(activity, ExGroup.microphonePermissionDeniedCannotAnswerCall, Toast.LENGTH_SHORT).show()
        return false
    }
    val audioOnlyFallback = isVideo && !activity.isPermissionGranted(Manifest.permission.CAMERA)
    if (audioOnlyFallback) Toast.makeText(activity, ExGroup.cameraPermissionDeniedAnsweringInVoice, Toast.LENGTH_SHORT).show()
    if (live is VoIPGroupNotification.State) {
        if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            VoIPService.callIShouldHavePutIntoIntent != null || VoIPPreNotificationService.getState() != null) return false
        return try {
            // Only the service that takes over this exact invite may dismiss the notification.
            ContextCompat.startForegroundService(activity, live.joinIntent(activity, audioOnlyFallback)) != null
        } catch (_: RuntimeException) {
            Toast.makeText(activity, ExGroup.couldnTJoinGroupCallPlease, Toast.LENGTH_SHORT).show()
            false
        }
    }
    if (live is VoIPService) {
        if (audioOnlyFallback) {
            live.videoCall = false
            live.setVideoState(false, Instance.VIDEO_STATE_INACTIVE)
        }
        live.acceptIncomingCall()
        live.updateCurrentForegroundType()
    } else {
        VoIPPreNotificationService.answer(activity, audioOnlyFallback)
    }
    return true
}

internal suspend fun startExpressiveVoipCall(
    activity: FragmentActivity,
    selection: ChatSelection,
    video: Boolean,
    requestPermissions: (suspend (Array<String>) -> Boolean)? = null
) {
    if (selection.dialogId <= 0L || !UserConfig.isValidAccount(selection.account.slot)) {
        Toast.makeText(activity, ExGroup.callsAreOnlySupportedForPrivate, Toast.LENGTH_SHORT).show()
        return
    }
    val user = MessagesController.getInstance(selection.account.slot).getUser(selection.dialogId)
    if (user == null || user.bot) {
        Toast.makeText(activity, ExGroup.voiceVideoCallsArenTSupported, Toast.LENGTH_SHORT).show()
        return
    }
    val neededPermissions = requiredCallPermissions(video) { activity.isPermissionGranted(it) }
    if (neededPermissions.isNotEmpty()) {
        val granted = requestPermissions?.invoke(neededPermissions) ?: false
        if (!granted) {
            Toast.makeText(activity, ExGroup.grantMicrophoneCameraPermissionsBeforeStarting, Toast.LENGTH_SHORT).show()
            return
        }
    }
    if (!selection.account.isCurrent() || UserConfig.selectedAccount != selection.account.slot || isExpressivePasscodeLocked()) return
    if (hasActiveExpressiveCall() || VoIPService.callIShouldHavePutIntoIntent != null) {
        Toast.makeText(activity, ExGroup.aCallIsAlreadyInProgress, Toast.LENGTH_SHORT).show()
        return
    }
    val intent = Intent(activity, VoIPService::class.java).apply {
        putExtra("user_id", selection.dialogId)
        putExtra("is_outgoing", true)
        putExtra("video_call", video)
        putExtra("can_video_call", video)
        putExtra("account", selection.account.slot)
    }
    runCatching {
        ContextCompat.startForegroundService(activity, intent)
    }.onFailure { err ->
        Toast.makeText(activity, err.message ?: ExGroup.couldnTStartCallService, Toast.LENGTH_SHORT).show()
    }
}

internal fun conferenceCamera(participants: List<TLRPC.GroupCallParticipant>?, selfId: Long) = participants?.firstOrNull {
    !it.self && !it.left && it.peer != null && it.peer.user_id > 0 && it.peer.user_id != selfId &&
        it.video?.paused == false && !it.videoEndpoint.isNullOrEmpty() && it.videoEndpoint == it.video.endpoint
}

private fun snapshotActiveCallState(): ExpressiveCallUiState? {
    val service = VoIPService.getSharedInstance()
    if (service != null) {
        val state = service.getCallState()
        if (state != VoIPService.STATE_ENDED) {
            val user = service.getUser()
            val name = if (service.isConference) ExGroup.groupCall else user?.let { ContactsController.formatName(it.first_name, it.last_name) }.orEmpty()
            val localActive = service.getVideoState(false) == Instance.VIDEO_STATE_ACTIVE
            val endpoint = if (service.isConference && state == VoIPService.STATE_ESTABLISHED) {
                conferenceCamera(service.groupParticipants, service.selfId)?.videoEndpoint
            } else null
            val remoteActive = if (service.isConference) endpoint != null else service.getRemoteVideoState() == Instance.VIDEO_STATE_ACTIVE
            return mapVoipCallState(
                callState = state,
                isOutgoing = service.isOutgoing(),
                isVideo = (!service.isConference && service.videoCall) || localActive || remoteActive,
                peerName = name,
                peerId = user?.id ?: 0L,
                muted = service.isMicMute(),
                speakerOn = service.isSpeakerphoneOn(),
                durationMs = service.getCallDuration(),
                localVideoActive = localActive,
                remoteVideoActive = remoteActive,
                isFrontCamera = service.isFrontFaceCamera(),
                signalBars = expressiveSignalBars,
                owner = service
            ).let { mapped ->
                if (service.isConference) mapped.copy(conferenceEndpoint = endpoint)
                else if (state == VoIPService.STATE_ESTABLISHED || state == VoIPService.STATE_RECONNECTING) {
                    mapped.copy(emojiKey = computeCallEmojiKey(runCatching { service.getEncryptionKey() }.getOrNull(), runCatching { service.getGA() }.getOrNull()))
                } else mapped
            }
        }
    }
    val preState = currentCall()
    if (preState != null && preState !is VoIPService) {
        val state = preState.getCallState()
        if (state != VoIPService.STATE_ENDED) {
            val user = preState.getUser()
            val name = user?.let { ContactsController.formatName(it.first_name, it.last_name) }.orEmpty()
            return mapVoipCallState(
                callState = state,
                isOutgoing = preState.isOutgoing(),
                isVideo = preState.isCallingVideo(),
                peerName = name,
                peerId = user?.id ?: 0L,
                muted = false,
                speakerOn = false,
                durationMs = preState.getCallDuration(),
                owner = preState
            )
        }
    }
    return null
}

internal fun audioRouteLabel(route: Int): String = when (route) {
    VoIPService.AUDIO_ROUTE_SPEAKER -> ExGroup.speaker
    VoIPService.AUDIO_ROUTE_BLUETOOTH -> ExGroup.bluetooth
    else -> ExGroup.earpiece
}

/** Whether the call that is going on was put aside, for the page to make room for its line. */
@Stable
internal class CallWindow {
    var aside by mutableStateOf<ExpressiveCallUiState?>(null)
    /** Whether the picture of a call fills the window. What the system draws over it has to be light then. */
    var onPicture by mutableStateOf(false)
    /** Brings the call back. */
    var open: () -> Unit = {}
}

/** A call that was put aside. */
@Composable
internal fun CallBar(call: ExpressiveCallUiState, onOpen: () -> Unit, modifier: Modifier = Modifier) =
    OngoingBar(MaterialTheme.colorScheme.primaryContainer, ExGroup.returnToCall, onOpen, modifier) {
        Icon(if (call.isVideo) ExpressiveIcons.Video else ExpressiveIcons.Phone, contentDescription = null, modifier = Modifier.padding(horizontal = 12.dp).size(20.dp))
        Text(call.peerName, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(call.statusLabel, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        IconButton(onClick = { (call.owner as? VoIPService)?.takeIf { it === currentCall() }?.hangUp() }) {
            Icon(ExpressiveIcons.HangUp, contentDescription = ExGroup.endCall, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(22.dp))
        }
    }

/** A round button of a call, with a word below it. [on] is null for what is not switched on and off. */
@Composable
private fun RowScope.CallButton(
    icon: ImageVector, label: String, on: Boolean? = null,
    color: Color = if (on == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest, onClick: () -> Unit
) = Column(
    Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
        .then(if (on == null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier.toggleable(on, role = Role.Switch) { onClick() })
        .padding(vertical = 4.dp),
    Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally
) {
    Surface(Modifier.size(52.dp), CircleShape, color) {
        Box(contentAlignment = Alignment.Center) { Icon(icon, contentDescription = null) }
    }
    Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
}

/** What can be done in a call that goes on. [sound] says where it is heard. Without [onCamera] there is nobody yet to show anything to. */
@Composable
internal fun RowScope.CallControls(
    call: ExpressiveCallUiState, sound: String, loud: Boolean,
    onMute: () -> Unit, onSound: () -> Unit, onCamera: (() -> Unit)?, onSwitchCamera: () -> Unit, onHangUp: () -> Unit
) {
    CallButton(if (call.muted) ExpressiveIcons.MicOff else ExpressiveIcons.Mic, ExProfile.mute, call.muted, onClick = onMute)
    CallButton(ExpressiveIcons.Unmute, sound, loud, onClick = onSound)
    if (onCamera != null) {
        CallButton(if (call.localVideoActive) ExpressiveIcons.Video else ExpressiveIcons.VideoOff, ExGroup.camera, call.localVideoActive, onClick = onCamera)
        if (call.localVideoActive) CallButton(ExpressiveIcons.SwitchCamera, ExGroup.switchCamera, onClick = onSwitchCamera)
    }
    CallButton(ExpressiveIcons.HangUp, ExGroup.endCall, color = MaterialTheme.colorScheme.error, onClick = onHangUp)
}

@Composable
internal fun ExpressiveCallOverlay(
    window: CallWindow, modifier: Modifier = Modifier, passcodeLocked: Boolean = false, onCallPresenceChanged: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val permissionsRequester = LocalPermissionsRequester.current
    var callUi by remember { mutableStateOf(snapshotActiveCallState()) }
    // Never cover the passcode keypad with a conference invitation that requires unlocking.
    val visible = callUi?.takeUnless { passcodeLocked && it.owner is VoIPGroupNotification.State }
    val owner = visible?.owner
    var expanded by remember(owner) { mutableStateOf(true) }
    var revision by remember { mutableIntStateOf(0) }
    var routeDialogOpen by remember(owner) { mutableStateOf(false) }
    var cameraPausedHere by remember(owner) { mutableStateOf(false) }
    val callPresent = visible != null && visible.phase != ExpressiveCallPhase.Ended
    LaunchedEffect(callPresent, expanded) { onCallPresenceChanged(callPresent && expanded) }
    SideEffect {
        window.aside = visible.takeUnless { expanded }
        window.open = { expanded = true }
    }
    DisposableEffect(window) { onDispose { window.aside = null; onCallPresenceChanged(false) } }

    LaunchedEffect(revision, callUi != null) {
        while (true) {
            val next = snapshotActiveCallState()
            if (next?.owner !== callUi?.owner) expressiveSignalBars = 4
            callUi = next
            delay(if (next != null) 500L else 1500L)
        }
    }

    val liveService = owner as? VoIPService
    DisposableEffect(liveService) {
        if (liveService == null) {
            onDispose {}
        } else {
            val listener = object : VoIPService.StateListener {
                override fun onStateChanged(state: Int) {
                    AndroidUtilities.runOnUIThread { revision++ }
                }

                override fun onAudioSettingsChanged() {
                    AndroidUtilities.runOnUIThread { revision++ }
                }

                override fun onMediaStateUpdated(audioState: Int, videoState: Int) {
                    AndroidUtilities.runOnUIThread { revision++ }
                }

                override fun onSignalBarsCountChanged(count: Int) {
                    AndroidUtilities.runOnUIThread {
                        if (liveService === currentCall()) {
                            expressiveSignalBars = count.coerceIn(0, 4)
                            revision++
                        }
                    }
                }
            }
            liveService.registerStateListener(listener)
            onDispose { liveService.unregisterStateListener(listener) }
        }
    }

    val state = visible ?: return
    // Collapse the full-screen overlay on system back instead of leaving the screen.
    val backOwner = context as? androidx.activity.ComponentActivity
    val backEnabled = expanded && state.phase != ExpressiveCallPhase.Incoming
    DisposableEffect(backOwner, backEnabled, owner) {
        val callback = object : androidx.activity.OnBackPressedCallback(backEnabled) {
            override fun handleOnBackPressed() { expanded = false }
        }
        backOwner?.onBackPressedDispatcher?.addCallback(callback)
        onDispose { callback.remove() }
    }
    // There is no picture-in-picture call window, so leaving the app or locking the phone must stop the camera. Handle
    // ON_STOP directly: recomposition halts with the activity and would only notice on return. A permission prompt or
    // split screen merely pauses the activity and keeps the camera running.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, liveService) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && backOwner?.isChangingConfigurations != true &&
                liveService != null && liveService === VoIPService.getSharedInstance() &&
                liveService.getVideoState(false) == Instance.VIDEO_STATE_ACTIVE
            ) {
                liveService.setVideoState(false, Instance.VIDEO_STATE_PAUSED)
                cameraPausedHere = true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // Only resume a camera this overlay paused on the same live service.
    val foreground = LocalChatMediaActive.current
    LaunchedEffect(liveService, expanded, state.localVideoActive, state.phase, foreground, cameraPausedHere) {
        val svc = liveService ?: return@LaunchedEffect
        if (svc !== VoIPService.getSharedInstance() || !callPresent) return@LaunchedEffect
        if (!expanded && svc.getVideoState(false) == Instance.VIDEO_STATE_ACTIVE) {
            svc.setVideoState(false, Instance.VIDEO_STATE_PAUSED)
            cameraPausedHere = true
        } else if (expanded && foreground && cameraPausedHere) {
            cameraPausedHere = false
            if (svc.getVideoState(false) == Instance.VIDEO_STATE_PAUSED && context.isPermissionGranted(Manifest.permission.CAMERA)) {
                svc.setVideoState(false, Instance.VIDEO_STATE_ACTIVE)
            }
        }
    }
    if (routeDialogOpen && liveService != null && callPresent) {
        val svc = liveService
        val current = svc.getCurrentAudioRoute()
        AlertDialog(
            onDismissRequest = { routeDialogOpen = false },
            title = { Text(ExGroup.audioOutput) },
            text = {
                Column {
                    buildList {
                        if (svc.hasEarpiece()) add(VoIPService.AUDIO_ROUTE_EARPIECE)
                        add(VoIPService.AUDIO_ROUTE_SPEAKER)
                        if (svc.isBluetoothHeadsetConnected()) add(VoIPService.AUDIO_ROUTE_BLUETOOTH)
                    }.forEach { route ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                if (svc === VoIPService.getSharedInstance()) svc.setAudioRoute(route)
                                routeDialogOpen = false
                                revision++
                            }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = route == current, onClick = null)
                            Spacer(Modifier.width(8.dp))
                            Text(audioRouteLabel(route))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { routeDialogOpen = false }) { Text(Ex.close) } }
        )
    }
    if (!expanded) return

    val showVideoCanvas = state.phase != ExpressiveCallPhase.Incoming &&
        (state.isVideo || state.localVideoActive || state.remoteVideoActive)
    DisposableEffect(window, showVideoCanvas) {
        window.onPicture = showVideoCanvas
        onDispose { window.onPicture = false }
    }

    var remoteRenderer by remember { mutableStateOf<TextureViewRenderer?>(null) }
    var localRenderer by remember { mutableStateOf<TextureViewRenderer?>(null) }

    // Separate sinks so toggling the local camera never interrupts the remote picture.
    val endpoint = state.conferenceEndpoint
    DisposableEffect(liveService, showVideoCanvas, remoteRenderer, endpoint) {
        val svc = liveService
        val renderer = remoteRenderer
        if (svc != null && svc.isConference) {
            val participant = svc.groupParticipants?.firstOrNull { endpoint != null && it.videoEndpoint == endpoint && it.video != null }
            val attached = participant != null && renderer != null && svc === currentCall() &&
                svc.addExtraRemoteSink(participant, false, renderer)
            // ChatObject mutates the participant in place; detach the original endpoint, not its replacement.
            onDispose { if (attached) svc.removeExtraRemoteSink(endpoint, renderer) }
        } else {
            if (showVideoCanvas) svc?.setRemoteSink(renderer, false)
            onDispose { svc?.setRemoteSink(null, false) }
        }
    }
    DisposableEffect(liveService, showVideoCanvas, localRenderer) {
        val svc = liveService
        if (svc != null && showVideoCanvas) svc.setLocalSink(localRenderer, false)
        onDispose { svc?.setLocalSink(null, false) }
    }

    Surface(
        color = if (showVideoCanvas) Color(0xFF0E1014) else MaterialTheme.colorScheme.surface.copy(alpha = 0.98f),
        contentColor = if (showVideoCanvas) Color.White else MaterialTheme.colorScheme.onSurface,
        modifier = modifier.fillMaxSize().zIndex(20f)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding(),
            contentAlignment = Alignment.Center
        ) {
            if (showVideoCanvas) {
                AndroidView(
                    factory = { ctx ->
                        TextureViewRenderer(ctx).apply {
                            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                            setEnableHardwareScaler(true)
                            runCatching {
                                val egl = VideoCapturerDevice.getEglBase()
                                if (egl != null) init(egl.eglBaseContext, null)
                            }
                            remoteRenderer = this
                        }
                    },
                    // A call with a picture is watched, not touched: do not let the screen time out.
                    update = { view -> view.keepScreenOn = state.localVideoActive || state.remoteVideoActive },
                    onRelease = { view ->
                        if (remoteRenderer === view) {
                            if (liveService?.isConference == false) liveService.setRemoteSink(null, false)
                            remoteRenderer = null
                        }
                        runCatching { view.release() }
                    },
                    modifier = Modifier.fillMaxSize()
                )
                if (state.localVideoActive) {
                    AndroidView(
                        factory = { ctx ->
                            TextureViewRenderer(ctx).apply {
                                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                                setEnableHardwareScaler(true)
                                setMirror(state.isFrontCamera)
                                runCatching {
                                    val egl = VideoCapturerDevice.getEglBase()
                                    if (egl != null) init(egl.eglBaseContext, null)
                                }
                                localRenderer = this
                            }
                        },
                        update = { view ->
                            view.setMirror(state.isFrontCamera)
                        },
                        onRelease = { view ->
                            if (localRenderer === view) {
                                liveService?.setLocalSink(null, false)
                                localRenderer = null
                            }
                            runCatching { view.release() }
                        },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(16.dp)
                            .size(width = 108.dp, height = 152.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color.Black.copy(alpha = 0.45f))
                    )
                }
            }

            val cardAlign = if (showVideoCanvas) Alignment.BottomCenter else Alignment.Center
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = if (showVideoCanvas) MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.9f)
                else MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurface,
                tonalElevation = 3.dp,
                modifier = Modifier
                    .align(cardAlign)
                    .padding(20.dp)
                    .widthIn(max = 420.dp)
                    .fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (!showVideoCanvas) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.size(72.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    if (state.isVideo) ExpressiveIcons.Video else ExpressiveIcons.Phone,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(32.dp)
                                )
                            }
                        }
                    }
                    if (owner is VoIPGroupNotification.State) Text(
                        if (state.isVideo) ExGroup.groupVideoCall else ExGroup.groupVoiceCall, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        state.peerName,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        state.statusLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (state.phase == ExpressiveCallPhase.Active || state.emojiKey.isNotEmpty()) {
                        var emojiHelp by remember { mutableStateOf(false) }
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                formatSignalBars(state.signalBars),
                                style = MaterialTheme.typography.titleMedium,
                                color = if (state.signalBars <= 1) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                modifier = Modifier.semanticsLabel(ExGroup.signalBars(state.signalBars))
                            )
                            if (state.emojiKey.isNotEmpty()) {
                                Text(
                                    state.emojiKey.joinToString(" "),
                                    style = MaterialTheme.typography.headlineSmall,
                                    modifier = Modifier.clickable(onClickLabel = ExGroup.encryptionInfo) { emojiHelp = true }
                                )
                            }
                        }
                        if (emojiHelp) {
                            AlertDialog(
                                onDismissRequest = { emojiHelp = false },
                                title = { Text(ExProfile.endToEndEncrypted) },
                                text = { Text(ExGroup.ifThe4EmojiOnThe(state.emojiKey.joinToString(" "))) },
                                confirmButton = { TextButton(onClick = { emojiHelp = false }) { Text(Ex.gotIt) } }
                            )
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                        val scheme = MaterialTheme.colorScheme
                        if (state.phase == ExpressiveCallPhase.Incoming && owner != null) {
                            val target = ExpressiveIncomingAction.VoipCall(owner.account, state.callId, owner as? VoIPGroupNotification.State)
                            CallButton(ExpressiveIcons.HangUp, ExGroup.decline, color = scheme.error) {
                                val live = currentCall()
                                if (owner is VoIPGroupNotification.State) {
                                    if (live === owner) owner.declineIncomingCall()
                                } else if (live?.matchesIncomingCall(owner.account, state.callId) == true) {
                                    live.declineIncomingCall()
                                }
                                revision++
                            }
                            CallButton(if (state.isVideo) ExpressiveIcons.Video else ExpressiveIcons.Phone, ExGroup.answer, color = scheme.primary) {
                                val activity = context as? FragmentActivity ?: return@CallButton
                                scope.launch {
                                    acceptExpressiveIncomingCall(activity, target, permissionsRequester)
                                    revision++
                                }
                            }
                        } else {
                            val svc = liveService
                            // Where the sound goes has a name only if there is more than the speaker to choose.
                            val route = svc?.getCurrentAudioRoute()
                            val headset = svc?.isBluetoothHeadsetConnected() == true
                            CallControls(
                                state, if (headset && route != null) audioRouteLabel(route) else ExGroup.speaker, state.speakerOn || route == VoIPService.AUDIO_ROUTE_BLUETOOTH,
                                onMute = {
                                    if (svc != null && svc === currentCall()) svc.setMicMute(!state.muted, false, true)
                                    revision++
                                },
                                onSound = sound@{
                                    val service = svc ?: return@sound
                                    scope.launch {
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                            !context.isPermissionGranted(Manifest.permission.BLUETOOTH_CONNECT)) {
                                            permissionsRequester?.invoke(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
                                        }
                                        if (service !== currentCall() || !hasActiveExpressiveCall()) return@launch
                                        if (service.isBluetoothHeadsetConnected()) {
                                            routeDialogOpen = true
                                        } else {
                                            // Not setAudioOutput: its numbers mean speaker / earpiece / bluetooth, not AUDIO_ROUTE_*.
                                            service.setAudioRoute(
                                                if (service.getCurrentAudioRoute() == VoIPService.AUDIO_ROUTE_SPEAKER) VoIPService.AUDIO_ROUTE_EARPIECE
                                                else VoIPService.AUDIO_ROUTE_SPEAKER
                                            )
                                        }
                                        revision++
                                    }
                                },
                                onCamera = if (svc == null || state.phase != ExpressiveCallPhase.Active) null else ({
                                    if (!state.localVideoActive) {
                                        scope.launch {
                                            val granted = context.isPermissionGranted(Manifest.permission.CAMERA) ||
                                                (permissionsRequester?.invoke(arrayOf(Manifest.permission.CAMERA)) ?: false)
                                            if (svc !== currentCall() || svc.callState != VoIPService.STATE_ESTABLISHED ||
                                                (svc.isConference && isExpressivePasscodeLocked())) return@launch
                                            if (!granted) {
                                                Toast.makeText(context, ExGroup.cameraPermissionDeniedCannotEnableVideo, Toast.LENGTH_SHORT).show()
                                            } else {
                                                if (!svc.hasVideoCapturer()) {
                                                    svc.requestVideoCall(false)
                                                }
                                                svc.setVideoState(false, Instance.VIDEO_STATE_ACTIVE)
                                                svc.updateCurrentForegroundType()
                                            }
                                            revision++
                                        }
                                    } else {
                                        svc.setVideoState(false, Instance.VIDEO_STATE_INACTIVE)
                                    }
                                    revision++
                                }),
                                onSwitchCamera = {
                                    svc?.switchCamera()
                                    revision++
                                },
                                onHangUp = {
                                    if (svc != null && svc === currentCall()) svc.hangUp()
                                    revision++
                                }
                            )
                        }
                    }
                }
            }
            if (state.phase != ExpressiveCallPhase.Incoming) IconButton(onClick = { expanded = false }, modifier = Modifier.align(Alignment.TopStart).padding(8.dp)) {
                Icon(ExpressiveIcons.ArrowDown, contentDescription = ExGroup.minimizeCall, tint = if (showVideoCanvas) Color.White else MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

private fun Modifier.semanticsLabel(label: String): Modifier =
    this.semantics { contentDescription = label }
