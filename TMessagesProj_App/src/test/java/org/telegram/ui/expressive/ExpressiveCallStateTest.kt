package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Test
import org.telegram.messenger.voip.VoIPGroupNotification
import org.telegram.messenger.voip.VoIPPreNotificationService
import org.telegram.messenger.voip.VoIPService
import org.telegram.tgnet.tl.TL_phone

class ExpressiveCallStateTest {
    @Test
    fun answerRequiresTheSameLiveIncomingCallAfterPermissionPrompt() {
        fun waiting(id: Long) = VoIPPreNotificationService.State(1, 77, TL_phone.phoneCallRequested().apply { this.id = id })
        val first = waiting(88)
        assertEquals(true, first.matchesIncomingCall(1, 88))
        assertEquals(false, first.matchesIncomingCall(2, 88))
        assertEquals(false, waiting(89).matchesIncomingCall(1, 88))
        assertEquals(false, waiting(0).matchesIncomingCall(1, 0))
        first.destroy()
        assertEquals(false, first.matchesIncomingCall(1, 88))
    }


    @Test
    fun groupInviteActionsAreBoundToOneLiveInvite() {
        val invite = VoIPGroupNotification.State(1, 7, 85, 11, false, null, arrayListOf())
        assertEquals(true, invite.matchesInvite(1, 85, 11))
        assertEquals(false, invite.matchesInvite(0, 85, 11))
        assertEquals(false, invite.matchesInvite(1, 86, 11))
        assertEquals(false, invite.matchesInvite(1, 85, 12))
        assertEquals(false, invite.matchesIncomingCall(1, 85))
        invite.destroy()
        assertEquals(false, invite.matchesInvite(1, 85, 11))
    }

    @Test
    fun formatCallDurationFormatsMinutesAndHours() {
        assertEquals("00:00", formatCallDuration(0L))
        assertEquals("00:00", formatCallDuration(-5000L))
        assertEquals("00:09", formatCallDuration(9_400L))
        assertEquals("01:05", formatCallDuration(65_000L))
        assertEquals("1:01:05", formatCallDuration(3_665_000L))
    }

    @Test
    fun mapVoipCallStateCoversIncomingRingingConnectingActiveAndEnded() {
        val incomingAudio = mapVoipCallState(
            callState = VoIPService.STATE_WAITING_INCOMING,
            isOutgoing = false,
            isVideo = false,
            peerName = "Alice",
            peerId = 1001L,
            muted = false,
            speakerOn = false,
            durationMs = 0L
        )
        assertEquals(ExpressiveCallPhase.Incoming, incomingAudio.phase)
        assertEquals("邀请语音通话…", incomingAudio.statusLabel)

        val incomingVideo = mapVoipCallState(
            callState = VoIPService.STATE_WAITING_INCOMING,
            isOutgoing = false,
            isVideo = true,
            peerName = "Alice",
            peerId = 1001L,
            muted = false,
            speakerOn = false,
            durationMs = 0L
        )
        assertEquals(ExpressiveCallPhase.Incoming, incomingVideo.phase)
        assertEquals("邀请视频通话…", incomingVideo.statusLabel)

        val ringing = mapVoipCallState(
            callState = VoIPService.STATE_RINGING,
            isOutgoing = true,
            isVideo = false,
            peerName = "Bob",
            peerId = 1002L,
            muted = true,
            speakerOn = false,
            durationMs = 0L
        )
        assertEquals(ExpressiveCallPhase.Outgoing, ringing.phase)
        assertEquals("对方振铃中…", ringing.statusLabel)

        val connecting = mapVoipCallState(
            callState = VoIPService.STATE_EXCHANGING_KEYS,
            isOutgoing = true,
            isVideo = false,
            peerName = "Bob",
            peerId = 1002L,
            muted = false,
            speakerOn = true,
            durationMs = 0L
        )
        assertEquals(ExpressiveCallPhase.Connecting, connecting.phase)
        assertEquals("正在建立加密连接…", connecting.statusLabel)

        val active = mapVoipCallState(
            callState = VoIPService.STATE_ESTABLISHED,
            isOutgoing = true,
            isVideo = false,
            peerName = "",
            peerId = 1002L,
            muted = true,
            speakerOn = true,
            durationMs = 125_000L,
            signalBars = 9
        )
        assertEquals(ExpressiveCallPhase.Active, active.phase)
        assertEquals("Telegram 通话", active.peerName)
        assertEquals("02:05", active.statusLabel)
        assertEquals(4, active.signalBars)

        val busy = mapVoipCallState(
            callState = VoIPService.STATE_BUSY,
            isOutgoing = true,
            isVideo = false,
            peerName = "Bob",
            peerId = 1002L,
            muted = false,
            speakerOn = false,
            durationMs = 0L
        )
        assertEquals(ExpressiveCallPhase.Ended, busy.phase)
        assertEquals("对方忙线", busy.statusLabel)
    }
}
