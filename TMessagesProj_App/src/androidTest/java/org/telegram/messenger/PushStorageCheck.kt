package org.telegram.messenger

import android.app.Instrumentation
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.collection.LongSparseArray
import org.json.JSONObject
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.SQLite.SQLiteException
import org.telegram.tgnet.SerializedData
import org.telegram.tgnet.TLObject
import org.telegram.tgnet.TLRPC
import org.telegram.ui.expressive.*
import java.io.File

internal fun NotificationsController.readFixtureThrough(topic: Long, remaining: Int) =
    removeReadNotifications(-9110, topic, 18, remaining)

internal fun NotificationsController.readFixtureReactions(topic: Long, ids: List<Int>?) =
    removeReadReactionNotifications(-9110, topic, ids)

internal fun checkPushIdentity(context: Context) {
    val users = longArrayOf(123, 5_000_000_001, 0, 0)
    fun slot(raw: Any?) = PushListenerController.resolvePushAccount(raw, users)
    check(slot(123) == 0 && slot("5000000001") == 1 && slot(5_000_000_001) == 1)
    check(listOf(null, JSONObject.NULL, true, 123.0, 0, -1, 999, "123oops", "bad123", "9223372036854775808").all { slot(it) == -1 })
    check(PushListenerController.resolvePushAccount(null, longArrayOf(0, 123, 0)) == 1)
    check(PushListenerController.resolvePushAccount(123, longArrayOf(123, 123)) == -1)
    check(PushListenerController.resolvePushAccount(null, longArrayOf(0, 0)) == -1)

    fun tag(account: Int, dialog: Long) = NotificationsController.dialogNotificationTag(account, dialog)
    check(setOf(tag(0, 0), tag(0, 123), tag(1, 123), tag(0, 4_294_967_418)).size == 4)
    fun action(account: Int = 0, login: Int = 37, dialog: Long = -77, topic: Long = 1, id: Int = 2) =
        Intent(context, WearReplyReceiver::class.java).apply {
            ExpressiveEntryIntent.bindNotificationAction(this, account, users[account], login, dialog, topic, id)
        }
    val first = action()
    check(ExpressiveEntryIntent.matchesNotificationOwner(first, 0, 123, 37))
    check(!ExpressiveEntryIntent.matchesNotificationOwner(first, 0, 123, 38))
    check(!ExpressiveEntryIntent.matchesNotificationOwner(first, 0, 124, 37))
    check(ExpressiveEntryIntent.notificationAccount(first) == -1) // Signed-out fixture.
    val pending = arrayListOf<PendingIntent>()
    try {
        fun token(intent: Intent) = PendingIntent.getBroadcast(context, 0, intent,
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT).also { pending.add(it) }
        val original = token(first)
        check(token(action()) == original)
        for (intent in listOf(action(1), action(login = 38), action(dialog = -78), action(topic = 2), action(id = 3))) {
            check(!first.filterEquals(intent) && token(intent) != original)
        }
    } finally {
        pending.forEach { it.cancel() }
    }
}

/** The text overload sends an RPC. Exercise its topic helper and the actual TL encoding separately. */
private fun checkForumDraftRequest(
    messages: MessagesController, did: Long, topic: Int, text: String, reply: TLRPC.InputReplyTo? = null
) {
    val expectedFlags = (reply?.flags ?: 0) or TLObject.FLAG_0
    val expectedId = reply?.reply_to_msg_id ?: topic
    val expectedQuote = reply?.quote_text
    val expectedOffset = reply?.quote_offset ?: 0
    val request = TLRPC.TL_messages_saveDraft().apply {
        peer = messages.getInputPeer(did)
        message = text
        reply_to = MediaDataController.forumDraftReply(topic, reply)
    }
    val output = SerializedData()
    val input = try {
        request.serializeToStream(output)
        SerializedData(output.toByteArray())
    } finally {
        output.cleanup()
    }
    try {
        check(input.readInt32(true) == TLRPC.TL_messages_saveDraft.constructor && input.readInt32(true) == TLObject.FLAG_4)
        val scope = TLRPC.InputReplyTo.TLdeserialize(input, input.readInt32(true), true)
        check(scope is TLRPC.TL_inputReplyToMessage && scope.flags == expectedFlags && scope.top_msg_id == topic) {
            "Wrong forum target for ${if (text.isEmpty()) "clearing" else "saving"} topic $topic"
        }
        check(scope.reply_to_msg_id == expectedId && scope.quote_text == expectedQuote && scope.quote_offset == expectedOffset) {
            "Reply or quote changed in topic $topic"
        }
        val peer = TLRPC.InputPeer.TLdeserialize(input, input.readInt32(true), true)
        check(peer is TLRPC.TL_inputPeerChannel && peer.channel_id == -did)
        check(input.readString(true) == text && input.remaining() == 0)
    } finally {
        input.cleanup()
    }
}

/** Reuse the signed-out notification fixture's controller. A fresh one starts unrelated network loads. */
private fun checkForumDrafts(context: Context, messages: MessagesController, drafts: MediaDataController) {
    val did = -95301L
    val forum = TLRPC.TL_channel().apply { id = -did; megagroup = true; this.forum = true }
    // A dialog with history keeps draft saves and clears out of the global dialog lists.
    val dialog = TLRPC.TL_dialog().apply { id = did; top_message = 90 }
    val prefs = context.getSharedPreferences("drafts", Context.MODE_PRIVATE)
    fun key(topic: Int) = if (topic == 0) "$did" else "t_${did}_$topic"
    fun replyKey(topic: Int) = if (topic == 0) "r_$did" else "rt_${did}_$topic"
    val threads = listOf(0, 4, 5)
    val keys = threads.flatMap { listOf(key(it), replyKey(it)) }
    check(messages.dialogs_dict[did] == null && drafts.getDrafts()[did] == null && keys.none(prefs::contains))
    check(threads.all { drafts.getDraftMessage(did, it.toLong()) == null })

    fun write(topic: Int, text: String) {
        val draft = if (text.isEmpty()) TLRPC.TL_draftMessageEmpty() else TLRPC.TL_draftMessage()
        draft.message = text
        drafts.saveDraft(did, topic.toLong(), draft, null, false)
        check(draft.reply_to == null)
        if (topic != 0) checkForumDraftRequest(messages, did, topic, text)
    }
    fun expect(topic: Int, text: String?) {
        val current = drafts.getDraft(did, topic.toLong())
        val stored = prefs.getString(key(topic), null)
        check(drafts.getDraftMessage(did, topic.toLong()) == null && !prefs.contains(replyKey(topic)))
        if (text == null) {
            check(current == null && stored == null) { "Cleared draft survived in topic $topic" }
            return
        }
        val data = SerializedData(Utilities.hexToBytes(checkNotNull(stored)))
        try {
            val restored = TLRPC.DraftMessage.TLdeserialize(data, data.readInt32(true), true)
            check(current is TLRPC.TL_draftMessage && current.reply_to == null && restored.reply_to == null)
            val snapshot = nativeDraftSnapshot(current)
            check(snapshot.matches(LocalChatDraft(text)) && nativeDraftSnapshot(restored) == snapshot) {
                "Wrong draft or synthetic reply in topic $topic"
            }
        } finally {
            data.cleanup()
        }
    }
    check(messages.getChats().putIfAbsent(forum.id, forum) == null)
    try {
        messages.dialogs_dict.put(did, dialog)
        check(messages.isForum(did) && !messages.isMonoForum(did))
        write(0, "主会话")
        write(4, "话题甲")
        write(5, "话题乙")
        expect(0, "主会话")
        expect(4, "话题甲")
        expect(5, "话题乙")
        write(4, "")
        expect(4, null)
        expect(5, "话题乙")
        expect(0, "主会话")
        write(4, "甲的新稿")
        write(5, "")
        expect(5, null)
        expect(4, "甲的新稿")
        expect(0, "主会话")
        checkForumDraftRequest(messages, did, 4, "带引用", TLRPC.TL_inputReplyToMessage().apply {
            flags = TLObject.FLAG_2 or TLObject.FLAG_4
            reply_to_msg_id = 40
            quote_text = "原文"
            quote_offset = 2
        })
    } finally {
        drafts.getDrafts().remove(did)
        messages.dialogs_dict.remove(did)
        messages.getChats().remove(forum.id, forum)
        val cleanup = prefs.edit()
        keys.forEach { cleanup.remove(it) }
        check(cleanup.commit())
    }
}

/** What becomes of a reply that was written into a notification of an app that is locked by now. */
internal fun Instrumentation.checkReplyKept(await: (String, () -> Boolean) -> Unit) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return // Nobody can look at the notifications there.
    check(targetContext.packageName == "org.telegram.messenger.beta")
    check((0 until UserConfig.MAX_ACCOUNT_COUNT).all {
        val config = UserConfig.getInstance(it)
        !config.isClientActivated && config.clientUserId == 0L
    })
    val account = AccountInstance.getInstance(0)
    val drafts = account.mediaDataController
    var result: Result<Unit>? = null
    runOnMainSync { result = runCatching { checkForumDrafts(targetContext, account.messagesController, drafts) } }
    checkNotNull(result).getOrThrow()
    sendStatus(0, android.os.Bundle().apply { putString("stream", "Navigation: ordinary forum drafts isolated across two topics and their parent\n") })
    val chat = -9315L
    val tag = NotificationsController.replyKeptTag(0, chat)
    val manager = targetContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val store = ChatDraftStore(targetContext.getSharedPreferences("expressive_chat_drafts", Context.MODE_PRIVATE))
    val user = UserConfig.getInstance(0)
    val key = ChatKey(DialogAccount(0, user.clientUserId, user.loginTime), chat, 4)
    val before = LocalChatDraft("原稿", replyId = 2, submission = "pending", nextText = "下一条",
        attachment = DraftAttachment("file", "原文件", "text/plain", MediaKind.Document, 23))
    val native = drafts.getDraft(chat, 4)
    val bot = key.copy(dialogId = 9316, topicId = 0)
    fun keep(text: String, messageId: Int) = runOnMainSync { WearReplyReceiver.keepAsDraft(account, text, chat, 4, messageId) }
    try {
        runOnMainSync { WearReplyReceiver.keepAsDraft(account, "原话题", bot.dialogId, 17, 21) }
        val saved = store.lockedReplies(bot, allTopics = true).single()
        check(saved.topicId == 17L && saved.text == "原话题" && store.lockedReplies(bot).isEmpty())
        store.write(key, before)
        keep("马上到", 18)
        await("a notification that says so") { manager.activeNotifications.any { it.tag == tag } }
        keep("带上伞", 19)
        check(store.lockedReplies(key).map { it.text to it.replyId }.toSet() == setOf("马上到" to 18, "带上伞" to 19))
        check(store.lockedReplies(key.copy(topicId = 5)).isEmpty())
        check(store.lockedReplies(key.copy(account = key.account.copy(loginTime = user.loginTime + 1))).isEmpty())
        check(store.read(key) == before && drafts.getDraft(chat, 4) === native)
    } finally {
        store.lockedReplies(bot, allTopics = true).forEach { store.removeLockedReply(bot.copy(topicId = it.topicId), it) }
        manager.activeNotifications.filter { it.tag == NotificationsController.replyKeptTag(0, bot.dialogId) }.forEach { manager.cancel(it.tag, it.id) }
        store.lockedReplies(key).forEach { store.removeLockedReply(key, it) }
        targetContext.getSharedPreferences("expressive_chat_drafts", Context.MODE_PRIVATE).edit().remove(key.storageKey).commit()
        manager.activeNotifications.filter { it.tag == tag }.forEach { manager.cancel(it.tag, it.id) }
    }
}

/** Exercise the production schema and codecs without opening an account database. */
internal fun checkPushStorage(cache: File): Pair<ArrayList<MessageObject>, Collection<NotificationsController.StoryNotification>> {
    val file = File.createTempFile("expressive-push-", ".db", cache)
    val db = SQLiteDatabase(file.absolutePath)
    try {
        MessagesStorage.createTables(db)
        fun sql(statement: String) = db.executeFast(statement).stepThis().dispose()
        val now = System.currentTimeMillis() / 1000 * 1000
        fun story(dialog: Long, id: Int, date: Long, live: Boolean = false) =
            MessagesStorage.writeStoryPush(db, dialog, id, date, null, !live, live)
        story(-9120, 27, now - 4000)
        story(-9120, 28, now - 3000)
        story(-9120, 29, now, live = true)
        story(-9121, 27, now - 2000)
        story(-9121, 28, now - 1000)
        story(-9121, 29, now, live = true)
        story(-9122, 29, now - 86401000)
        sql("CREATE TRIGGER reject_update BEFORE INSERT ON story_pushes BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        check(runCatching { story(-9120, 28, now) }.exceptionOrNull() is SQLiteException)
        sql("DROP TRIGGER reject_update")
        MessagesStorage.deleteStoryPushes(db, -9120, 0, 27)
        check(db.executeInt("SELECT COUNT(*) FROM story_pushes WHERE uid = -9120 AND sid = 28 AND date = ?", now - 3000) == 1)

        fun preview(dialog: Long, id: Int, random: Long, reaction: Boolean = false, topic: Int = 70, messageReaction: Boolean = false) {
            val row = TLRPC.TL_message().apply {
                this.id = id
                dialog_id = dialog
                peer_id = TLRPC.TL_peerChannel().apply { channel_id = -dialog }
                message = "push"
                date = (now / 1000).toInt() - 10
                random_id = random
                reply_to = TLRPC.TL_messageReplyHeader().apply { forum_topic = true; reply_to_top_id = topic }
            }
            val push = MessageObject(0, row, "preview", "fixture", null, false, false, true, false)
            push.localNoText = id == 18
            push.isStoryReactionPush = reaction
            push.isReactionPush = messageReaction
            MessagesStorage.writePushMessage(db, push)
        }
        sql("INSERT INTO randoms_v2 VALUES(811, -1, -9110), (913, -2, ${DialogObject.makeEncryptedDialogId(3)})")
        val secret = NotificationsController.globalSecretChatId
        val chat = DialogObject.makeEncryptedDialogId(3)
        sql("INSERT INTO randoms_v2 VALUES(912, -2, -9110)")
        sql("INSERT INTO messages_v2(uid, mid, out, read_state, date) VALUES($chat, -2, 0, 0, 1), ($chat, -3, 0, 0, 2)")
        val unread = MessagesStorage.queryUnreadNotifications(db, LongSparseArray<Int>().apply { put(chat, 2) })
        try {
            check(unread.next() && unread.intValue(3) == -3 && unread.isNull(7))
            check(unread.next() && unread.longValue(5) == chat && unread.longValue(7) == 913L && !unread.next())
        } finally {
            unread.dispose()
        }
        check(MessagesStorage.hasRandomMessage(db, -9110, 811) && !MessagesStorage.hasRandomMessage(db, -9111, 811))
        check(MessagesStorage.hasRandomMessage(db, secret, 913) && !MessagesStorage.hasRandomMessage(db, secret, 811))
        check(!MessagesStorage.hasRandomMessage(db, DialogObject.makeEncryptedDialogId(4), 913))
        preview(secret, 0, 913)
        preview(-9110, 0, 811)
        preview(-9111, 0, 811)
        preview(-9111, 0, 812)
        preview(-9111, 0, 812)
        preview(-9111, 0, 813)
        preview(-9111, 18, 813)
        preview(-9111, -29, 0, reaction = true)
        preview(-9110, 18, 0)
        preview(-9110, 19, 0)
        preview(-9120, 29, 0)
        check(db.executeInt("SELECT COUNT(*) FROM unread_push_messages WHERE uid = -9111") == 4)
        val stories = hashMapOf<Long, NotificationsController.StoryNotification>()
        val first = MessagesStorage.readPushMessages(db, 0, stories)
        check(first.none { it.dialogId == secret })
        check(first.count { it.isLiveStoryPush } == 2 && first.any { it.id == 18 && it.dialogId == -9110L })
        check(first.single { it.isStoryReactionPush }.id == -29 && first.none { it.isReactionPush })
        check(stories.keys == setOf(-9120L, -9121L) && stories.values.all { it.hidden })
        check(stories.getValue(-9120).dateByIds.keys == setOf(28) && stories.getValue(-9121).dateByIds.keys == setOf(27, 28))
        sql("INSERT INTO messages_v2(uid, mid, date) VALUES(-9110, 19, ${now / 1000})")
        sql("INSERT INTO dialogs(did, inbox_max) VALUES(-9110, 18)")
        MessagesStorage.deleteStoryPushes(db, -9121, 29, 29)
        stories.clear()
        val rows = MessagesStorage.readPushMessages(db, 0, stories)
        check(rows.none { it.dialogId == -9110L } && rows.single { it.isLiveStoryPush }.dialogId == -9120L)
        val previews = rows.filter { it.dialogId == -9111L && !it.isStoryReactionPush }
        check(previews.size == 3 && previews.map { it.messageOwner.random_id }.toSet() == setOf(811L, 812L, 813L))
        check(previews.all { it.messageOwner.reply_to.reply_to_top_id == 70 && it.messageText == "preview" })
        check(previews.single { it.id == 18 }.messageOwner.random_id == 813L)
        check(previews.single { it.localNoText }.id == 18)
        preview(-9112, -29, 0, reaction = true)
        MessagesStorage.deleteStoryReactionPushes(db, -9111)
        check(db.executeInt("SELECT COUNT(*) FROM unread_push_messages WHERE uid = -9111") == 3)
        check(db.executeInt("SELECT COUNT(*) FROM unread_push_messages WHERE uid = -9112 AND is_reaction = 2") == 1)
        MessagesStorage.deleteStoryReactionPushes(db, 0)
        check(db.executeInt("SELECT COUNT(*) FROM unread_push_messages WHERE is_reaction = 2") == 0)
        check(MessagesController.unreadAfterRead(2, 19, 18, 1) == 1)
        check(MessagesController.unreadAfterRead(4, 33, 18, 2) == 2)
        check(MessagesController.unreadAfterRead(2, 19, 19, 0) == 0)
        check(MessagesController.unreadAfterRead(2, 19, 18, 0) == 1)
        preview(-9111, 19, 0)
        preview(-9111, -29, 0, reaction = true)
        preview(-9112, 18, 0)
        MessagesStorage.deleteReadPushes(db, -9111, 71, 18)
        check(db.executeInt("SELECT COUNT(*) FROM unread_push_messages WHERE uid = -9111") == 5)
        MessagesStorage.deleteReadPushes(db, -9111, 70, 18)
        val kept = MessagesStorage.readPushMessages(db, 0, hashMapOf()).filter { it.dialogId == -9111L }
        check(kept.map { it.id }.sorted() == listOf(-29, 0, 0, 19))
        check(db.executeInt("SELECT COUNT(*) FROM unread_push_messages WHERE uid = -9112 AND mid = 18") == 1)
        MessagesStorage.deleteReadPushes(db, -9111, 0, 19)
        check(db.executeInt("SELECT COUNT(*) FROM unread_push_messages WHERE uid = -9111") == 3)
        // The ID of a reaction is the older message it refers to, regardless of when the reaction arrived.
        preview(-9113, 18, 0)
        preview(-9113, 19, 0)
        preview(-9113, 5, 0, messageReaction = true)
        preview(-9113, 6, 0, topic = 71, messageReaction = true)
        preview(-9113, 7, 0, topic = 71)
        preview(-9114, 5, 0, messageReaction = true)
        sql("UPDATE unread_push_messages SET date = ${now / 1000} WHERE is_reaction = 1")
        fun retained() = MessagesStorage.readPushMessages(db, 0, hashMapOf()).filter { it.dialogId == -9113L }
        MessagesStorage.deleteReadPushes(db, -9113, 70, 18)
        val scoped = retained()
        check(scoped.map { it.id }.sorted() == listOf(5, 6, 7, 19)) { "Topic read through 18 retained ${scoped.map { it.id }}" }
        check(scoped.filter { it.isReactionPush }.map { it.id }.sorted() == listOf(5, 6))
        MessagesStorage.deleteReadPushes(db, -9113, 0, 18)
        check(retained().map { it.id }.sorted() == listOf(5, 6, 19))
        preview(-9113, -29, 0, reaction = true)
        preview(-9113, 8, 0, messageReaction = true)
        MessagesStorage.deleteReadReactionPushes(db, -9113, 71, listOf(5))
        MessagesStorage.deleteReadReactionPushes(db, -9113, 70, emptyList())
        check(retained().map { it.id }.sorted() == listOf(-29, 5, 6, 8, 19))
        MessagesStorage.deleteReadReactionPushes(db, -9113, 70, listOf(5, 6, 19))
        check(retained().map { it.id }.sorted() == listOf(-29, 6, 8, 19))
        MessagesStorage.deleteReadReactionPushes(db, -9113, 70, null)
        check(retained().map { it.id }.sorted() == listOf(-29, 6, 19))
        MessagesStorage.deleteReadReactionPushes(db, -9113, 0, null)
        check(retained().map { it.id }.sorted() == listOf(-29, 19))
        // Ordinary read cleanup must leave reaction rows in place even when their mid is older.
        preview(-9113, 4, 0, messageReaction = true)
        MessagesStorage.deleteReadPushes(db, -9113, 0, 19)
        check(retained().any { it.isReactionPush && it.id == 4 })
        check(db.executeInt("SELECT COUNT(*) FROM unread_push_messages WHERE uid = -9114 AND mid = 5 AND is_reaction = 1") == 1)

        // A topic read must update both persistent message copies. The ordinary read bit is set for
        // every message. Only an explicit content receipt can consume a mention or playback.
        sql("INSERT INTO messages_v2(uid, mid, read_state, out, mention) VALUES(-9115, 17, 0, 0, 1), (-9115, 18, 0, 0, 0), (-9115, 19, 0, 0, 0)")
        sql("INSERT INTO messages_topics(uid, mid, topic_id, read_state, out, mention) VALUES(-9115, 17, 70, 0, 0, 1), (-9115, 18, 70, 0, 0, 0), (-9115, 19, 70, 0, 0, 0)")
        MessagesStorage.markTopicMessagesAsRead(db, -9115, 70, 18)
        check(db.executeInt("SELECT read_state FROM messages_topics WHERE uid = -9115 AND topic_id = 70 AND mid = 17") == 1)
        check(db.executeInt("SELECT read_state FROM messages_topics WHERE uid = -9115 AND topic_id = 70 AND mid = 18") == 1)
        check(db.executeInt("SELECT read_state FROM messages_topics WHERE uid = -9115 AND topic_id = 70 AND mid = 19") == 0)
        check(db.executeInt("SELECT read_state FROM messages_v2 WHERE uid = -9115 AND mid = 17") == 1)
        check(db.executeInt("SELECT read_state FROM messages_v2 WHERE uid = -9115 AND mid = 18") == 1)
        check(db.executeInt("SELECT read_state FROM messages_v2 WHERE uid = -9115 AND mid = 19") == 0)
        return rows to stories.values
    } finally {
        db.close()
        file.delete()
    }
}
