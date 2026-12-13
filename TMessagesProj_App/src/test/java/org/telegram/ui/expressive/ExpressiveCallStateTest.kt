package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Test
import org.telegram.messenger.ChatObject
import org.telegram.messenger.voip.VoIPGroupNotification
import org.telegram.messenger.voip.VoIPPreNotificationService
import org.telegram.messenger.voip.VoIPService
import org.telegram.tgnet.SerializedData
import org.telegram.tgnet.TLRPC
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

    private fun conference(id: Long = 85) = TLRPC.TL_groupCall().apply { this.id = id; conference = true }

    private fun invite(call: TLRPC.GroupCall = conference(), expires: Long = Long.MAX_VALUE) =
        VoIPGroupNotification.State(1, 9000000001L, 123, 7, 85, 11, true, expires, call, arrayListOf())

    @Test
    fun groupInviteActionsAreBoundToOneLiveInvite() {
        val invite = invite()
        assertEquals(true, invite.matchesInvite(1, 85, 11))
        assertEquals(false, invite.matchesInvite(0, 85, 11))
        assertEquals(false, invite.matchesInvite(1, 86, 11))
        assertEquals(false, invite.matchesInvite(1, 85, 12))
        assertEquals(false, invite.matchesIncomingCall(1, 85))
        invite.destroy()
        assertEquals(false, invite.matchesInvite(1, 85, 11))
    }

    @Test
    fun groupAnswerRequiresTheOriginalUnlockedLoginEvenIfIdsAreReused() {
        val owner = DialogAccount(1, 9000000001L, 123)
        val first = invite()
        val answer = ExpressiveIncomingAction.VoipCall(1, 85, first)
        assertEquals(true, answer.matches(first, owner, false))
        assertEquals(false, answer.matches(first, owner, true))
        assertEquals(false, answer.matches(first, owner.copy(slot = 0), false))
        assertEquals(false, answer.matches(first, owner.copy(loginTime = 124), false))
        assertEquals(false, answer.matches(first, owner.copy(userId = 7), false))
        assertEquals(false, answer.matches(invite(), owner, false))
        assertEquals(false, answer.copy(invite = null).matches(first, owner, false))
        val privateCall = VoIPPreNotificationService.State(1, 7, TL_phone.phoneCallRequested().apply {
            id = 85; participant_id = owner.userId
        })
        assertEquals(false, answer.matches(privateCall, owner, false))
        assertEquals(true, answer.copy(invite = null).matches(privateCall, owner, true))
        first.destroy()
        assertEquals(false, answer.matches(first, owner, false))
    }

    @Test
    fun expiredDiscardedOrMismatchedConferenceCannotBeJoined() {
        for (invalid in listOf(invite(expires = 0), invite(conference(86)), invite(conference().apply { conference = false }),
            invite(TLRPC.TL_groupCallDiscarded().apply { id = 85 }))) {
            assertEquals(false, invalid.matchesInvite(1, 85, 11))
        }
    }

    @Test
    fun conferenceWithoutAnInviteLinkCanLoadMembersAndLeave() {
        val group = ChatObject.Call().apply {
            isConference = true
            call = conference().apply { access_hash = 9000000001L }
        }
        assertEquals(null, group.getInputGroupCall(true))
        val members = TL_phone.getGroupParticipants().apply { call = group.getInputGroupCall(); offset = "" }
        val leave = TL_phone.leaveGroupCall().apply { call = group.getInputGroupCall() }
        for (request in listOf(members, leave)) {
            val bytes = SerializedData().also { request.serializeToStream(it) }.toByteArray()
            val input = SerializedData(bytes)
            input.readInt32(true)
            val ref = TLRPC.InputGroupCall.TLdeserialize(input, input.readInt32(true), true)
            assertEquals(85L, ref.id)
            assertEquals(9000000001L, ref.access_hash)
        }
    }

    @Test
    fun conferenceCameraOnlyUsesALiveRemoteEndpoint() {
        fun camera(id: Long) = TLRPC.TL_groupCallParticipant().apply {
            peer = TLRPC.TL_peerUser().apply { user_id = id }
            videoEndpoint = "camera-$id"
            video = TLRPC.TL_groupCallParticipantVideo().apply { endpoint = videoEndpoint }
        }
        val remote = camera(7)
        val peers = listOf(camera(1), camera(2).apply { self = true }, camera(3).apply { left = true },
            camera(4).apply { video.paused = true }, camera(5).apply { videoEndpoint = null },
            camera(6).apply { video.endpoint = "replaced" }, remote)
        assertEquals(remote, conferenceCamera(peers, 1))
        remote.video = null
        assertEquals(null, conferenceCamera(peers, 1))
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
