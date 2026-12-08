package org.telegram.ui.expressive

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.DialogObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.tgnet.TLRPC

class ExpressiveAuditP0P1Test {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = this }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v === this) data.remove(k) else data[k] = v }
                return true
            }
            override fun apply() { commit() }
        }
    }

    private val account = DialogAccount(0, 42L, 100)

    @Test
    fun cachedMessagesSqlSpec_routesCommentThreadsForumsAndSecretChats() {
        val commentSpec = cachedMessagesSqlSpec(ChatKey(account, -1001L, topicId = 55L, isCommentThread = true))
        assertEquals("messages_v2", commentSpec.table)
        assertEquals("uid = ? AND thread_reply_id = ?", commentSpec.scope)
        assertEquals(listOf(-1001L, 55L), commentSpec.args)
        assertEquals("messages_v2", commentSpec.replyTable)
        assertEquals("uid = ?", commentSpec.replyScope)
        assertFalse(commentSpec.encrypted)

        val forumSpec = cachedMessagesSqlSpec(ChatKey(account, -1001L, topicId = 55L, isCommentThread = false))
        assertEquals("messages_topics", forumSpec.table)
        assertEquals("uid = ? AND topic_id = ?", forumSpec.scope)
        assertEquals(listOf(-1001L, 55L), forumSpec.args)

        val secretDialogId = DialogObject.makeEncryptedDialogId(12L)
        val secretSpec = cachedMessagesSqlSpec(ChatKey(account, secretDialogId))
        assertEquals("messages_v2", secretSpec.table)
        assertEquals("uid = ?", secretSpec.scope)
        assertTrue(secretSpec.encrypted)
    }

    @Test
    fun buildAssistReplyTo_preservesTopMsgIdInCommentThreads() {
        val replyInComment = buildAssistReplyTo(replyToId = 77, topicId = 10L, isCommentThread = true)
        assertNotNull(replyInComment)
        assertEquals(77, replyInComment!!.reply_to_msg_id)
        assertEquals(10, replyInComment.top_msg_id)
        assertTrue((replyInComment.flags and 1) != 0)

        val replyInForum = buildAssistReplyTo(replyToId = 77, topicId = 10L, isCommentThread = false)
        assertNotNull(replyInForum)
        assertEquals(77, replyInForum!!.reply_to_msg_id)
        assertEquals(10, replyInForum.top_msg_id)

        val rootComment = buildAssistReplyTo(replyToId = 0, topicId = 10L, isCommentThread = true)
        assertNotNull(rootComment)
        assertEquals(10, rootComment!!.reply_to_msg_id)
    }

    @Test
    fun secretChat_negativeIdOrderingAndReadTicks() {
        val secretRows = listOf(
            CachedMessage(-2, "older-same-date", 200, false, true),
            CachedMessage(-1, "newer-same-date", 200, false, true),
            CachedMessage(-3, "oldest", 100, false, true)
        )
        val sorted = sortCachedNewestFirst(secretRows, encrypted = true)
        assertEquals(listOf(-2, -1, -3), sorted.map { it.id })

        // Negative ids in secret chats are sent messages (bit 0 of readState indicates peer read).
        assertTrue(isOutgoingMessageRead(id = -5, readState = 1, outboxMaxId = 0, encrypted = true))
        assertFalse(isOutgoingMessageRead(id = -5, readState = 0, outboxMaxId = 0, encrypted = true))
        assertFalse(isOutgoingMessageRead(id = -5, readState = 1, outboxMaxId = 10, encrypted = false))
    }

    @Test
    fun resolveDialogOutState_secretChatTreatsNegativeServerIdsAsSent() {
        assertEquals(DialogOutState.Sent, resolveDialogOutState(out = true, messageId = -10, sendState = 0, readOutboxMaxId = 0, encrypted = true))
        assertEquals(DialogOutState.Sending, resolveDialogOutState(out = true, messageId = -10, sendState = 1, readOutboxMaxId = 0, encrypted = true))
        assertEquals(DialogOutState.Failed, resolveDialogOutState(out = true, messageId = -10, sendState = 2, readOutboxMaxId = 0, encrypted = true))
        assertEquals(DialogOutState.Sending, resolveDialogOutState(out = true, messageId = -10, sendState = 0, readOutboxMaxId = 0, encrypted = false))
    }

    @Test
    fun compactPollOptions_remapsQuizCorrectIndexAcrossBlanks() {
        val (compacted, remapped) = compactPollOptions(listOf("", "  Alpha ", "   ", "Beta "), correctIndex = 3)
        assertEquals(listOf("Alpha", "Beta"), compacted)
        assertEquals(1, remapped)

        val (_, cleared) = compactPollOptions(listOf("A", "   ", "B"), correctIndex = 1)
        assertEquals(-1, cleared)

        val validDraft = PollDraftInput(
            question = "Pick one",
            options = listOf("", "First", "", "Second"),
            quiz = true,
            correctIndex = 3
        )
        assertNull(validatePollDraft(validDraft))
        val media = buildInputMediaPoll(validDraft, pollId = 123L)
        assertEquals(123L, media.poll.id)
        assertEquals(listOf(1), media.correct_answers)
        assertEquals(listOf("First", "Second"), media.poll.answers.map { it.text.text })

        val blankSelectedDraft = validDraft.copy(correctIndex = 0)
        assertNotNull(validatePollDraft(blankSelectedDraft))
    }

    @Test
    fun viewOnceMedia_protectedFromExportWhenRepeatDisabled() {
        val key = ChatKey(account, 100L)
        val viewOnceMsg = CachedMessage(id = 9, text = "", date = 1000, mine = false, replyable = true, service = false, secretMediaTtlSeconds = Int.MAX_VALUE)
        assertTrue(isMessageProtectedFromExport(key, viewOnceMsg, repeatViewOnceEnabled = false))
    }

    @Test
    fun chatEvents_tracksEncryptedChatAndExcludesNoisyGlobalUpdateMasks() {
        val secretDid = DialogObject.makeEncryptedDialogId(55L)
        val encChat = TLRPC.TL_encryptedChat().apply { id = 55 }
        assertEquals(ChatEventKind.Reload, classifyChatEvent(NotificationCenter.encryptedChatUpdated, arrayOf(encChat), secretDid))
        assertEquals(ChatEventKind.Ignore, classifyChatEvent(NotificationCenter.encryptedChatUpdated, arrayOf(encChat), 999L))

        assertEquals(
            ChatEventKind.Ignore,
            classifyChatEvent(NotificationCenter.updateInterfaces, arrayOf(MessagesController.UPDATE_MASK_NEW_MESSAGE), secretDid)
        )
        assertEquals(
            ChatEventKind.Ignore,
            classifyChatEvent(NotificationCenter.updateInterfaces, arrayOf(MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE), secretDid)
        )
        assertEquals(
            ChatEventKind.Reload,
            classifyChatEvent(NotificationCenter.updateInterfaces, arrayOf(MessagesController.UPDATE_MASK_REACTIONS_READ), secretDid)
        )
    }

    @Test
    fun parseExpressiveTelegramUrl_parsesTgResolveAndPrivatePostThreadAndComment() {
        val resolveAction = parseExpressiveTelegramUrl("tg://resolve?domain=durov&post=42&thread=7&comment=99")
            as? ExpressiveIncomingAction.OpenUsername
        assertNotNull(resolveAction)
        assertEquals("durov", resolveAction!!.username)
        assertEquals(42, resolveAction.anchorMessageId)
        assertEquals(7L, resolveAction.topicId)
        assertEquals(99, resolveAction.commentId)

        val privateAction = parseExpressiveTelegramUrl("tg://privatepost?channel=123456&post=88&topic=12&comment=55")
            as? ExpressiveIncomingAction.OpenPrivateChannelPost
        assertNotNull(privateAction)
        assertEquals(123456L, privateAction!!.channelId)
        assertEquals(88, privateAction.anchorMessageId)
        assertEquals(12L, privateAction.topicId)
        assertEquals(55, privateAction.commentId)
    }

    @Test
    fun chatDraftStore_nextDraftClearsQuoteState() {
        val submitted = LocalChatDraft(
            text = "hello",
            replyId = 15,
            anchor = 20,
            offset = 4,
            submission = "sub-1",
            quoteReplyId = 15,
            quoteStart = 2,
            quoteEnd = 7
        )
        val next = submitted.resetAfterSubmission()
        assertEquals(0, next.replyId)
        assertEquals(0, next.quoteReplyId)
        assertEquals(0, next.quoteStart)
        assertEquals(0, next.quoteEnd)
        assertEquals("", next.submission)
        assertEquals("", next.text)
        assertEquals(20, next.anchor)
        assertEquals(4, next.offset)
    }

    @Test
    fun authSentCodeHelpers_distinguishAlphanumericAndEmailSetup() {
        assertTrue(isAlphanumericSentCode(TLRPC.TL_auth_sentCodeTypeSmsWord()))
        assertTrue(isAlphanumericSentCode(TLRPC.TL_auth_sentCodeTypeSmsPhrase()))
        assertFalse(isAlphanumericSentCode(TLRPC.TL_auth_sentCodeTypeSms()))

        assertTrue(isEmailSetupRequiredSentCode(TLRPC.TL_auth_sentCodeTypeSetUpEmailRequired()))
        assertFalse(isEmailSetupRequiredSentCode(TLRPC.TL_auth_sentCodeTypeEmailCode()))
    }

    @Test
    fun shouldUseNativeAudioPlayerRequiresActivatedAccountAndServerDocument() {
        fun audioMsg(msgId: Int, docId: Long): TLRPC.Message = TLRPC.TL_message().apply {
            id = msgId
            media = TLRPC.TL_messageMediaDocument().apply {
                document = TLRPC.TL_document().apply { id = docId }
            }
        }
        assertTrue(shouldUseNativeAudioPlayer(audioMsg(233, 9001L), hasLocalFile = true, accountActivated = true))
        assertFalse(shouldUseNativeAudioPlayer(audioMsg(233, 9001L), hasLocalFile = true, accountActivated = false))
        assertFalse(shouldUseNativeAudioPlayer(audioMsg(233, -233L), hasLocalFile = true, accountActivated = true))
        assertFalse(shouldUseNativeAudioPlayer(audioMsg(-10, 9001L), hasLocalFile = true, accountActivated = true))
        assertFalse(shouldUseNativeAudioPlayer(audioMsg(233, 9001L), hasLocalFile = false, accountActivated = true))
        assertFalse(shouldUseNativeAudioPlayer(null, hasLocalFile = true, accountActivated = true))
    }

    @Test
    fun chatHeader_reactsOnlyToSubtitleUpdatesAndOwnPeerLoads() {
        val userDid = 42L
        val chatDid = -100L
        assertTrue(isChatHeaderEvent(NotificationCenter.updateInterfaces, arrayOf(MessagesController.UPDATE_MASK_USER_PRINT), userDid))
        assertTrue(isChatHeaderEvent(NotificationCenter.updateInterfaces, arrayOf(MessagesController.UPDATE_MASK_STATUS), userDid))
        assertTrue(isChatHeaderEvent(NotificationCenter.updateInterfaces, arrayOf(MessagesController.UPDATE_MASK_CHAT_MEMBERS), chatDid))
        assertFalse(isChatHeaderEvent(NotificationCenter.updateInterfaces, arrayOf(MessagesController.UPDATE_MASK_NEW_MESSAGE), userDid))
        assertFalse(isChatHeaderEvent(NotificationCenter.updateInterfaces, arrayOf(MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE), chatDid))
        assertTrue(isChatHeaderEvent(NotificationCenter.userInfoDidLoad, arrayOf(userDid), userDid))
        assertFalse(isChatHeaderEvent(NotificationCenter.userInfoDidLoad, arrayOf(7L), userDid))
        assertFalse(isChatHeaderEvent(NotificationCenter.userInfoDidLoad, arrayOf(userDid), chatDid))
        val full = TLRPC.TL_channelFull().apply { id = 100L }
        assertTrue(isChatHeaderEvent(NotificationCenter.chatInfoDidLoad, arrayOf(full), chatDid))
        assertFalse(isChatHeaderEvent(NotificationCenter.chatInfoDidLoad, arrayOf(TLRPC.TL_channelFull().apply { id = 5L }), chatDid))
        assertFalse(isChatHeaderEvent(NotificationCenter.chatInfoDidLoad, arrayOf(full), userDid))
    }
}
