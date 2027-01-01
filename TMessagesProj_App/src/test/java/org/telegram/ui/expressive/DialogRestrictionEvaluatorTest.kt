package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.telegram.messenger.DialogObject
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account

class DialogRestrictionEvaluatorTest {
    private val account = DialogAccount(slot = 0, userId = 101L, loginTime = 1)
    private val peerUserKey = ChatKey(account, dialogId = 202L)
    private val groupChatId = 555L
    private val groupKey = ChatKey(account, dialogId = -groupChatId)

    private fun normalUser(id: Long = 202L): TLRPC.TL_user = TLRPC.TL_user().apply {
        this.id = id
    }

    private fun normalUserFull(id: Long = 202L): TLRPC.TL_userFull = TLRPC.TL_userFull().apply {
        this.id = id
    }

    private fun openGroupChat(id: Long = groupChatId): TLRPC.TL_channel = TLRPC.TL_channel().apply {
        this.id = id
        megagroup = true
    }

    private fun openChatFull(id: Long = groupChatId): TLRPC.TL_channelFull = TLRPC.TL_channelFull().apply {
        this.id = id
    }

    private fun eval(
        key: ChatKey,
        mode: DialogRestrictionMode,
        kind: MediaKind? = null,
        metadata: PermissionMetadata? = null,
        isAccountCurrent: Boolean = true,
        isAppLocked: Boolean = false,
        selectedAccount: Int = account.slot,
        permissionLoginGeneration: Long = 1L,
        isConnected: Boolean = true,
        pendingPermissionCheck: Boolean = false,
        secretRestriction: String? = "私密聊天不可发送。",
        isPeerBlocked: Boolean = false,
        user: TLRPC.User? = normalUser(key.dialogId),
        userFull: TLRPC.UserFull? = normalUserFull(key.dialogId),
        isPremium: Boolean = false,
        contactRequirement: TL_account.RequirementToContact? = null,
        chat: TLRPC.Chat? = openGroupChat(-key.dialogId),
        chatFull: TLRPC.ChatFull? = openChatFull(-key.dialogId),
        canSendMessages: Boolean = true,
        canSendMedia: (MediaKind?) -> Boolean = { true },
        currentTimeSeconds: Int = 100,
        topic: TLRPC.TL_forumTopic? = TLRPC.TL_forumTopic().apply { id = key.topicId.toInt() },
        hasSendAsInputPeer: Boolean = true,
        paidMessagesStars: Long = 0L,
        hasInputPeer: Boolean = true
    ): String? = evaluateDialogRestriction(
        key = key,
        mode = mode,
        kind = kind,
        metadata = metadata,
        isAccountCurrent = { isAccountCurrent },
        isAppLocked = { isAppLocked },
        selectedAccount = { selectedAccount },
        permissionLoginGeneration = { permissionLoginGeneration },
        isConnected = { isConnected },
        pendingPermissionCheck = { pendingPermissionCheck },
        secretRestriction = { secretRestriction },
        isPeerBlocked = { isPeerBlocked },
        userLookup = { user },
        userFullLookup = { userFull },
        isPremium = { isPremium },
        contactRequirement = { contactRequirement },
        chatLookup = { chat },
        chatFullLookup = { chatFull },
        canSendMessages = { canSendMessages },
        canSendMedia = { _, mediaKind -> canSendMedia(mediaKind) },
        currentTimeSeconds = { currentTimeSeconds },
        topicLookup = { _, _ -> topic },
        hasSendAsInputPeer = { hasSendAsInputPeer },
        paidMessagesStars = { paidMessagesStars },
        hasInputPeer = { hasInputPeer }
    )

    @Test
    fun sharedPreChecksAndTailChecksPreserveExactLocalizedNotices() {
        assertEquals("账号已退出或重新登录，请重新打开会话。", eval(peerUserKey, DialogRestrictionMode.Send, isAccountCurrent = false))
        assertEquals("账号已退出或重新登录，请重新打开会话。", eval(peerUserKey, DialogRestrictionMode.Forward, isAccountCurrent = false))

        assertEquals("请先解锁 Telegram。", eval(peerUserKey, DialogRestrictionMode.Send, isAppLocked = true))
        assertEquals("请先解锁 Telegram。", eval(peerUserKey, DialogRestrictionMode.Forward, isAppLocked = true))

        assertEquals("请先在 Telegram 主界面切换到此账号，再发送。", eval(peerUserKey, DialogRestrictionMode.Send, selectedAccount = 1))
        assertEquals("请先在 Telegram 主界面切换到此账号，再转发。", eval(peerUserKey, DialogRestrictionMode.Forward, selectedAccount = 1))

        val unsupported = ChatKey(account, dialogId = 0L)
        assertEquals("此会话暂不支持发送。", eval(unsupported, DialogRestrictionMode.Send))
        assertEquals("目标会话不支持转发。", eval(unsupported, DialogRestrictionMode.Forward))

        assertEquals("此会话已被屏蔽，请先解除屏蔽后再发送。", eval(peerUserKey, DialogRestrictionMode.Send, isPeerBlocked = true))
        assertEquals("目标会话已被屏蔽，无法转发。", eval(peerUserKey, DialogRestrictionMode.Forward, isPeerBlocked = true))

        assertEquals(
            "此会话发送消息需支付 15 Stars，当前独立版暂不支持付费消息确认。",
            eval(peerUserKey, DialogRestrictionMode.Send, paidMessagesStars = 15L)
        )
        assertEquals(
            "目标会话需支付 15 Stars，当前独立版暂不支持付费转发。",
            eval(peerUserKey, DialogRestrictionMode.Forward, paidMessagesStars = 15L)
        )

        assertEquals("会话地址尚未加载。", eval(peerUserKey, DialogRestrictionMode.Send, hasInputPeer = false))
        assertEquals("目标会话地址尚未就绪。", eval(peerUserKey, DialogRestrictionMode.Forward, hasInputPeer = false))

        assertNull(eval(peerUserKey, DialogRestrictionMode.Send))
        assertNull(eval(peerUserKey, DialogRestrictionMode.Forward))
    }

    @Test
    fun sendOnlyPreGuardsApplyOnlyInSendMode() {
        val mismatched = PermissionMetadata().apply {
            bind(PermissionTarget(peerUserKey, 99L))
        }
        assertEquals(
            "账号或会话已变化，请重新打开。",
            eval(peerUserKey, DialogRestrictionMode.Send, metadata = mismatched, permissionLoginGeneration = 1L)
        )

        val matched = PermissionMetadata().apply {
            bind(PermissionTarget(peerUserKey, 1L))
        }
        assertEquals(
            CHAT_PERMISSION_WAITING,
            eval(peerUserKey, DialogRestrictionMode.Send, metadata = matched, permissionLoginGeneration = 1L, isConnected = false)
        )

        assertEquals(
            CHAT_PERMISSION_CHECKING,
            eval(peerUserKey, DialogRestrictionMode.Send, pendingPermissionCheck = true)
        )
        assertNull(eval(peerUserKey, DialogRestrictionMode.Forward, pendingPermissionCheck = true))

        val secretKey = ChatKey(account, DialogObject.makeEncryptedDialogId(42L))
        assertEquals("私密聊天不可发送。", eval(secretKey, DialogRestrictionMode.Send, secretRestriction = "私密聊天不可发送。"))
        assertEquals("目标会话不支持转发。", eval(secretKey, DialogRestrictionMode.Forward, secretRestriction = "私密聊天不可发送。"))
    }

    @Test
    fun userBranchPreservesNullUserFullAndSendOnlyPremiumAndBotGuards() {
        assertEquals("用户资料尚未加载。", eval(peerUserKey, DialogRestrictionMode.Send, user = null))
        assertEquals("目标用户资料尚未加载。", eval(peerUserKey, DialogRestrictionMode.Forward, user = null))

        assertEquals("用户已不可用。", eval(peerUserKey, DialogRestrictionMode.Send, user = TLRPC.TL_userEmpty()))
        assertEquals("目标用户已不可用。", eval(peerUserKey, DialogRestrictionMode.Forward, user = TLRPC.TL_userEmpty()))

        // Nullable UserFull: hard stop in Send (except self-chat), allowed in Forward.
        assertEquals("发送权限资料尚未加载。", eval(peerUserKey, DialogRestrictionMode.Send, userFull = null))
        assertNull(eval(peerUserKey, DialogRestrictionMode.Forward, userFull = null))
        val selfKey = ChatKey(account, account.userId)
        assertNull(eval(selfKey, DialogRestrictionMode.Send, user = normalUser(account.userId), userFull = null))

        // Send enforces user.contact_require_premium and DialogObject.isPremiumBlocked fallback; Forward does not alter existing runtime behavior.
        val premiumContact = normalUser().apply { contact_require_premium = true }
        assertEquals(
            "对方仅接收联系人或 Telegram Premium 用户的消息。",
            eval(peerUserKey, DialogRestrictionMode.Send, user = premiumContact, isPremium = false)
        )
        assertNull(eval(peerUserKey, DialogRestrictionMode.Send, user = premiumContact, isPremium = true))
        assertNull(eval(peerUserKey, DialogRestrictionMode.Forward, user = premiumContact, isPremium = false))

        val premiumRequirement = TL_account.requirementToContactPremium()
        assertEquals(
            "对方仅接收联系人或 Telegram Premium 用户的消息。",
            eval(peerUserKey, DialogRestrictionMode.Send, contactRequirement = premiumRequirement, isPremium = false)
        )
        assertNull(eval(peerUserKey, DialogRestrictionMode.Forward, contactRequirement = premiumRequirement, isPremium = false))

        // Send rejects bot topics; Forward skips that guard.
        val botTopicKey = peerUserKey.copy(topicId = 7L)
        val botUser = normalUser().apply { bot = true }
        assertEquals("当前独立版暂不支持机器人话题内发送。", eval(botTopicKey, DialogRestrictionMode.Send, user = botUser))
        assertNull(eval(botTopicKey, DialogRestrictionMode.Forward, user = botUser))
    }

    @Test
    fun chatBranchPreservesNullChatFullForumSkippingAndSendOnlyChecks() {
        assertEquals("群组资料尚未加载。", eval(groupKey, DialogRestrictionMode.Send, chat = null))
        assertEquals("目标群组资料尚未加载。", eval(groupKey, DialogRestrictionMode.Forward, chat = null))

        // Nullable ChatFull: hard stop in Send, allowed in Forward.
        assertEquals("发送权限资料尚未加载。", eval(groupKey, DialogRestrictionMode.Send, chatFull = null))
        assertNull(eval(groupKey, DialogRestrictionMode.Forward, chatFull = null))

        // Forum with targetTopicId == 0L: skipped in Forward (for ExpressiveShareSheet), required in Send.
        val forumChat = openGroupChat().apply { forum = true }
        assertEquals("请先选择具体话题。", eval(groupKey, DialogRestrictionMode.Send, chat = forumChat))
        assertNull(eval(groupKey, DialogRestrictionMode.Forward, chat = forumChat))

        // Forum with targetTopicId != 0L and missing topic: hard stop in Send, allowed in Forward.
        val forumTopicKey = groupKey.copy(topicId = 12L)
        assertEquals("话题资料尚未加载。", eval(forumTopicKey, DialogRestrictionMode.Send, chat = forumChat, topic = null))
        assertNull(eval(forumTopicKey, DialogRestrictionMode.Forward, chat = forumChat, topic = null))

        // Closed topic notices differ per mode.
        val closedTopic = TLRPC.TL_forumTopic().apply { id = 12; closed = true }
        assertEquals("该话题已关闭或隐藏，暂无法发送消息。", eval(forumTopicKey, DialogRestrictionMode.Send, chat = forumChat, topic = closedTopic))
        assertEquals("目标话题已关闭或隐藏，无法转发。", eval(forumTopicKey, DialogRestrictionMode.Forward, chat = forumChat, topic = closedTopic))

        // Send checks default_send_as; Forward does not.
        val withSendAs = openChatFull().apply { default_send_as = TLRPC.TL_peerUser().apply { user_id = 101L } }
        assertEquals("发送身份尚未加载。", eval(groupKey, DialogRestrictionMode.Send, chatFull = withSendAs, hasSendAsInputPeer = false))
        assertNull(eval(groupKey, DialogRestrictionMode.Forward, chatFull = withSendAs, hasSendAsInputPeer = false))

        // Send allows commenting on a left discussion group; Forward requires membership.
        val leftChat = openGroupChat().apply { left = true }
        val commentKey = groupKey.copy(topicId = 99L, isCommentThread = true)
        assertNull(eval(commentKey, DialogRestrictionMode.Send, chat = leftChat))
        assertEquals("当前没有向该目标发送消息的权限。", eval(commentKey, DialogRestrictionMode.Forward, chat = leftChat))

        // Send checks MediaKind; Forward only checks general send permission.
        assertEquals("当前没有发送文字的权限。", eval(groupKey, DialogRestrictionMode.Send, canSendMedia = { false }))
        assertEquals(
            "当前没有发送${MediaKind.Photo}的权限。",
            eval(groupKey, DialogRestrictionMode.Send, kind = MediaKind.Photo, canSendMedia = { it != MediaKind.Photo })
        )
        assertNull(eval(groupKey, DialogRestrictionMode.Forward, canSendMedia = { false }))
    }

    @Test
    fun chatCheckPrecedenceMatchesSendAndForwardOrder() {
        val blockedAndSlowForum = openGroupChat().apply {
            forum = true
            slowmode_enabled = true
        }
        val blockedFull = openChatFull().apply {
            blocked = true
            slowmode_next_send_date = 130
        }
        val closedTopic = TLRPC.TL_forumTopic().apply { id = 12; closed = true }
        val forumTopicKey = groupKey.copy(topicId = 12L)

        // Send order: full.blocked -> permissions -> monoForum -> slowmode -> topic.
        assertEquals(
            "此会话已被屏蔽，请先解除屏蔽后再发送。",
            eval(forumTopicKey, DialogRestrictionMode.Send, chat = blockedAndSlowForum, chatFull = blockedFull, topic = closedTopic)
        )
        val slowFull = openChatFull().apply { slowmode_next_send_date = 130 }
        assertEquals(
            "慢速模式冷却中，请 30秒 后再发送。",
            eval(forumTopicKey, DialogRestrictionMode.Send, chat = blockedAndSlowForum, chatFull = slowFull, topic = closedTopic)
        )

        // Forward order: permissions -> monoForum -> topic -> full?.blocked -> slowmode.
        assertEquals(
            "目标话题已关闭或隐藏，无法转发。",
            eval(forumTopicKey, DialogRestrictionMode.Forward, chat = blockedAndSlowForum, chatFull = blockedFull, topic = closedTopic)
        )
        val openTopic = TLRPC.TL_forumTopic().apply { id = 12; closed = false }
        assertEquals(
            "目标会话已被屏蔽。",
            eval(forumTopicKey, DialogRestrictionMode.Forward, chat = blockedAndSlowForum, chatFull = blockedFull, topic = openTopic)
        )
        assertEquals(
            "慢速模式冷却中，请 30秒 后再转发。",
            eval(forumTopicKey, DialogRestrictionMode.Forward, chat = blockedAndSlowForum, chatFull = slowFull, topic = openTopic)
        )

        // MonoForum precedes full.blocked in Forward, while full.blocked precedes MonoForum in Send.
        val monoForumChat = openGroupChat().apply { monoforum = true }
        assertEquals(
            "此会话已被屏蔽，请先解除屏蔽后再发送。",
            eval(groupKey, DialogRestrictionMode.Send, chat = monoForumChat, chatFull = blockedFull)
        )
        assertEquals(
            "当前独立版暂不支持向频道私信转发。",
            eval(groupKey, DialogRestrictionMode.Forward, chat = monoForumChat, chatFull = blockedFull)
        )
    }
}
