package org.telegram.ui.expressive

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.UnconfirmedAuthController
import org.telegram.tgnet.SerializedData
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account

/** Actions that looked done on this phone while the server or the other side never heard about them. */
class ExpressiveTrustFixesTest {

    /** Some TL serializers ask the Application which environment they run in. */
    private fun wire(value: TLObject): SerializedData {
        val previous = ApplicationLoader.applicationLoaderInstance
        ApplicationLoader.applicationLoaderInstance = ApplicationLoader()
        try {
            return SerializedData(SerializedData().also { value.serializeToStream(it) }.toByteArray())
        } finally {
            ApplicationLoader.applicationLoaderInstance = previous
        }
    }

    // ---- Leaving chats ----
    @Test
    fun deletingAChatWeAreInLeavesItOnTheServer() {
        assertEquals(DialogExit.LeaveGroup, dialogExitFor(TLRPC.TL_chat()))
        assertEquals(DialogExit.LeaveGroup, dialogExitFor(TLRPC.TL_chat().apply { creator = true }))
        assertEquals(DialogExit.LeaveChannel, dialogExitFor(TLRPC.TL_channel()))
        assertEquals(DialogExit.LeaveChannel, dialogExitFor(TLRPC.TL_channel().apply { megagroup = true }))
    }

    @Test
    fun ownersAreStoppedBeforeTheChannelChangesHands() {
        assertEquals(DialogExit.OwnerMustDecide, dialogExitFor(TLRPC.TL_channel().apply { creator = true }))
        assertEquals(DialogExit.OwnerMustDecide, dialogExitFor(TLRPC.TL_channel().apply { creator = true; megagroup = true }))
    }

    @Test
    fun chatsWeAreNotInAreOnlyRemovedLocally() {
        assertEquals(DialogExit.DeleteOnly, dialogExitFor(null))
        assertEquals(DialogExit.DeleteOnly, dialogExitFor(TLRPC.TL_channel().apply { left = true; creator = true }))
        assertEquals(DialogExit.DeleteOnly, dialogExitFor(TLRPC.TL_channel().apply { kicked = true }))
        assertEquals(DialogExit.DeleteOnly, dialogExitFor(TLRPC.TL_channelForbidden()))
        assertEquals(DialogExit.DeleteOnly, dialogExitFor(TLRPC.TL_chat().apply { deactivated = true }))
        assertEquals(DialogExit.DeleteOnly, dialogExitFor(TLRPC.TL_channel().apply { monoforum = true }))
    }

    @Test
    fun onlyMembershipErrorsCountAsAlreadyLeft() {
        assertTrue(isAlreadyOutOfChat(ExpressiveRpcException(400, "USER_NOT_PARTICIPANT")))
        assertTrue(isAlreadyOutOfChat(ExpressiveRpcException(400, "CHANNEL_PRIVATE")))
        assertFalse(isAlreadyOutOfChat(ExpressiveRpcException(420, "FLOOD_WAIT_30")))
        assertFalse(isAlreadyOutOfChat(ExpressiveRpcException(500, "INTERNAL")))
    }

    @Test
    fun failedChatsAreNamedWithTheirReason() {
        assertNull(dialogFailureText(emptyList()))
        assertEquals("「甲」：原因一\n「乙」：原因二", dialogFailureText(listOf("甲" to "原因一", "乙" to "原因二")))
        assertEquals(
            "「1」：x\n「2」：x\n「3」：x\n另有 2 个会话未处理。",
            dialogFailureText((1..5).map { it.toString() to "x" })
        )
    }

    // ---- Muting ----
    @Test
    fun muteReachesTheServerAsAFullSendBan() {
        val request = muteRights(TLRPC.TL_chatBannedRights(), 1_700_000_000)
        val data = wire(request)
        val sent = TLRPC.TL_chatBannedRights.TLdeserialize(data, data.readInt32(true), true)
        assertTrue(sent.send_messages)
        assertTrue(sent.send_media)
        assertTrue(sent.send_plain && sent.send_stickers && sent.send_gifs && sent.send_games && sent.send_inline)
        assertTrue(sent.send_photos && sent.send_videos && sent.send_roundvideos)
        assertTrue(sent.send_audios && sent.send_voices && sent.send_docs)
        assertTrue(sent.embed_links && sent.send_polls && sent.send_reactions)
        assertFalse(sent.view_messages) // that would be a ban
        assertEquals(1_700_000_000, sent.until_date)
    }

    @Test
    fun muteKeepsLimitsSetElsewhere() {
        val rights = muteRights(TLRPC.TL_chatBannedRights().apply { invite_users = true; pin_messages = true; until_date = 5 }, 0)
        assertTrue(rights.invite_users && rights.pin_messages)
        assertFalse(rights.change_info)
        assertEquals(0, rights.until_date)
    }

    // ---- Secret chats ----
    @Test
    fun secretDeleteNamesTheMessagesTheOtherSideHas() {
        val sources = listOf(
            TLRPC.TL_message().apply { random_id = 11L },
            TLRPC.TL_message().apply { random_id = 0L },
            TLRPC.TL_messageService().apply { random_id = 22L; action = TLRPC.TL_messageEncryptedAction() },
            TLRPC.TL_message().apply { random_id = -33L; action = TLRPC.TL_messageActionEmpty() }
        )
        assertEquals(arrayListOf(11L, -33L), secretDeleteRandomIds(sources))
    }

    // ---- Logins ----
    @Test
    fun loginLinkNeverCarriesAToken() {
        assertTrue(parseExpressiveTelegramUrl("tg://login?token=-_8Bfg") is ExpressiveIncomingAction.LoginLink)
        assertFalse(parseExpressiveTelegramUrl("tg://login?token=") is ExpressiveIncomingAction.LoginLink)
        // The scanner still reads the same code.
        assertArrayEquals(byteArrayOf(0xFB.toByte(), 0xFF.toByte(), 0x01, 0x7E), parseLoginTokenFromQr("tg://login?token=-_8Bfg"))
    }

    @Test
    fun unconfirmedLoginsRunOut() {
        val week = 604_800L
        assertEquals(week, UnconfirmedAuthController.secondsUntilAutoConfirm(1_000, week, 1_000))
        assertEquals(1, UnconfirmedAuthController.secondsUntilAutoConfirm(1_000, week, 1_000 + week - 1))
        assertEquals(0, UnconfirmedAuthController.secondsUntilAutoConfirm(1_000, week, 1_000 + week))
        // 2038 and beyond must not wrap around
        assertEquals(week, UnconfirmedAuthController.secondsUntilAutoConfirm(Int.MAX_VALUE.toLong(), week, Int.MAX_VALUE.toLong()))
    }

    @Test
    fun confirmingABotNamesTheMethod() {
        val data = wire(TL_account.confirmBotConnection().apply { bot_id = TLRPC.TL_inputUserSelf() })
        assertEquals(TL_account.confirmBotConnection.constructor, data.readInt32(true))
        assertEquals(TLRPC.TL_inputUserSelf.constructor, data.readInt32(true))
    }

    @Test
    fun loginSourceFallsBackToUnknown() {
        assertEquals("Chrome，Berlin", loginSourceText("Chrome", "Berlin"))
        assertEquals("Chrome", loginSourceText("Chrome", " "))
        assertEquals("未知设备", loginSourceText(null, ""))
    }

    // ---- Admin rights ----
    @Test
    fun editingAnAdminKeepsRightsTheDialogDoesNotList() {
        val base = TLRPC.TL_chatAdminRights().apply {
            anonymous = true; post_stories = true; manage_ranks = true; manage_direct_messages = true
            ban_users = true
        }
        val rights = applyListedAdminRights(base, broadcast = false) { it == "置顶消息" }
        assertTrue(rights.anonymous && rights.post_stories && rights.manage_ranks && rights.manage_direct_messages)
        assertTrue(rights.pin_messages && rights.other)
        assertFalse(rights.ban_users)
        assertFalse(rights.post_messages)
    }

    @Test
    fun channelAdminsMayPostWithoutEditing() {
        val rights = applyListedAdminRights(TLRPC.TL_chatAdminRights(), broadcast = true) { it == "发布消息（频道）" }
        assertTrue(rights.post_messages)
        assertFalse(rights.edit_messages)
    }
}
