package org.telegram.messenger

import android.app.Instrumentation
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.tgnet.TLRPC
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Only the signed-out beta instrumentation host may use this reserved synthetic forum. */
internal fun Instrumentation.checkForumStorage() {
    check(targetContext.packageName == "org.telegram.messenger.beta")
    // Propagate assertions to the instrumentation thread so cleanup always runs after a failure.
    fun checkOnMain(action: () -> Unit) {
        var result = Result.success(Unit)
        runOnMainSync { result = runCatching(action) }
        result.getOrThrow()
    }
    checkOnMain { for (slot in 0 until UserConfig.MAX_ACCOUNT_COUNT) UserConfig.getInstance(slot).loadConfig() }
    fun signedOut() = (0 until UserConfig.MAX_ACCOUNT_COUNT).all {
        val config = UserConfig.getInstance(it)
        !config.isClientActivated && config.clientUserId == 0L
    }
    check(signedOut())
    val slot = 3
    val owner = UserConfig.getInstance(slot).captureLogin()
    val storage = MessagesStorage.getInstance(slot)
    val channel = 95311L
    val did = -channel
    val topicId = 7
    fun onStorage(work: SQLiteDatabase.() -> Unit) {
        val done = CountDownLatch(1)
        var result = Result.success(Unit)
        check(storage.storageQueue.postRunnable {
            result = runCatching {
                check(owner.isCurrent() && signedOut())
                storage.database.work()
            }
            done.countDown()
        })
        check(done.await(10, TimeUnit.SECONDS)) { "Forum storage queue timed out" }
        result.getOrThrow()
    }
    fun SQLiteDatabase.sql(statement: String) = executeFast(statement).stepThis().dispose()
    fun row(mid: Int) = TLRPC.TL_message().apply {
        id = mid
        date = 10000 + mid
        dialog_id = did
        peer_id = TLRPC.TL_peerChannel().apply { channel_id = channel }
        from_id = TLRPC.TL_peerUser().apply { user_id = 95312L }
        message = "合成话题消息 $mid"
        flags = 256 or 8
        reply_to = TLRPC.TL_messageReplyHeader().apply {
            flags = 2 or 8 or 16
            forum_topic = true
            reply_to_msg_id = topicId
            reply_to_top_id = topicId
        }
        unread = true
        mentioned = true
        media_unread = true
    }
    fun topic(mid: Int, unread: Int, mentions: Int) = TLRPC.TL_forumTopic().apply {
        val top = row(mid)
        id = topicId
        title = "合成话题"
        peer = top.peer_id
        from_id = top.from_id
        notify_settings = TLRPC.TL_peerNotifySettings()
        topicStartMessage = row(topicId)
        topMessage = top
        top_message = mid
        read_inbox_max_id = 100
        unread_count = unread
        unread_mentions_count = mentions
    }
    fun SQLiteDatabase.verify(top: Int, mentions: Int, read: Int = 100) {
        check(executeInt("SELECT top_message FROM topics WHERE did = $did AND topic_id = $topicId") == top)
        check(executeInt("SELECT max_read_id FROM topics WHERE did = $did AND topic_id = $topicId") == read)
        val actual = executeInt("SELECT unread_mentions FROM topics WHERE did = $did AND topic_id = $topicId")
        check(actual == mentions) { "Topic $topicId at $top has $actual mentions, expected $mentions" }
    }
    val indexed = listOf("messages_v2", "messages_topics", "messages_holes_topics", "media_holes_topics", "media_holes_v2", "media_topics")
    val cursorKey = "topic_read:$did:$topicId"
    val controller = MessagesController.getInstance(slot).topicsController
    val local = topic(110, 2, 2)
    @Suppress("UNCHECKED_CAST")
    val cursors = MessagesStorage::class.java.getDeclaredField("historyCursors").run {
        isAccessible = true
        get(storage) as MutableMap<String, Int>
    }
    var registered = false
    var seeded = false
    try {
        onStorage {
            check(executeInt("SELECT 1 FROM dialogs WHERE did = $did UNION ALL SELECT 1 FROM topics WHERE did = $did " +
                "UNION ALL SELECT 1 FROM chats WHERE uid = $channel UNION ALL SELECT 1 FROM keyvalue WHERE id = '$cursorKey'") == null)
            for (table in indexed + listOf("unread_push_messages", "media_v4", "messages_holes")) check(executeInt("SELECT 1 FROM $table WHERE uid = $did LIMIT 1") == null)
            check(cursorKey !in cursors)
            seeded = true
            val chat = TLRPC.TL_channel().apply {
                id = channel
                title = "合成论坛"
                photo = TLRPC.TL_chatPhotoEmpty()
                megagroup = true
                forum = true
            }
            storage.putUsersAndChats(null, listOf(chat), false, false)
            sql("INSERT INTO dialogs(did, unread_count, unread_count_i, inbox_max, last_mid) VALUES ($did,1,1,100,110)")
        }
        repeat(2) {
            onStorage {
                val topic = topic(110, 1, 1)
                val top = topic.topMessage
                // Queue from the storage thread so these mutations deterministically precede the write.
                storage.saveForumPage(did, listOf(topic), true, listOf(top), 10110)
                topic.read_inbox_max_id = 99
                topic.unread_count = 4
                topic.unread_mentions_count = 3
                top.media_unread = false
            }
            onStorage {
                verify(110, 1)
                check(executeInt("SELECT unread_count FROM topics WHERE did = $did AND topic_id = $topicId") == 1)
                check(executeInt("SELECT unread_count_i FROM dialogs WHERE did = $did") == 1)
                check(executeInt("SELECT mention FROM messages_topics WHERE uid = $did AND topic_id = $topicId AND mid = 110 AND read_state IN (0,1)") == 1)
            }
        }
        repeat(2) {
            onStorage { storage.markMessagesContentAsRead(did, arrayListOf(110), 0, 0) }
            onStorage {
                verify(110, 0)
                for (table in listOf("messages_topics", "messages_v2")) {
                    check(executeInt("SELECT read_state & 2 FROM $table WHERE uid = $did AND mid = 110") == 2)
                }
            }
        }
        // A late live delivery below the top and a new one above it must both count exactly once.
        repeat(2) {
            onStorage {
                storage.putMessages(arrayListOf<TLRPC.Message>(row(109), row(111)), false, false, false, 0, ChatMode.MODE_DEFAULT, 0L)
                verify(111, 2)
            }
        }
        onStorage { storage.markMessagesContentAsRead(did, arrayListOf(109, 111), 0, 0) }
        fun SQLiteDatabase.resetFixture(mentions: Int) {
            // Reuse just the reserved fixture. No additional peers, topics or message IDs.
            for (table in indexed) sql("DELETE FROM $table WHERE uid = $did")
            sql("DELETE FROM topics WHERE did = $did AND topic_id = $topicId")
            sql("UPDATE dialogs SET unread_count = 1, unread_count_i = $mentions, last_mid = 110 WHERE did = $did")
        }
        onStorage {
            verify(111, 0)
            resetFixture(1)
        }
        checkOnMain {
            check(owner.isCurrent() && signedOut() && controller.getTopics(channel) == null)
            check(controller.topicsMapByChatId.get(channel) == null)
            controller.onTopicCreated(did, local, false)
            registered = true
        }
        fun checkReloadedMentions(expected: Int) {
            var reloaded: TLRPC.TL_forumTopic? = null
            onStorage { storage.loadTopics(did) { reloaded = it?.singleOrNull() } }
            onStorage {
                val topic = checkNotNull(reloaded)
                check(topic.top_message == 111 && topic.topMessage.id == 111)
                check(topic.unread_mentions_count == expected && topic.topMessage.media_unread == (expected > 0)) {
                    "Reloaded top 111 with count ${topic.unread_mentions_count}, media_unread=${topic.topMessage.media_unread}, expected $expected"
                }
            }
        }
        // The callback for 110 is pending on the UI queue when the page changes the top to 111.
        // Include a stale copy, omit it entirely, and also accept an already adjusted server total.
        for ((attachOld, reported) in listOf(false to 2, true to 2, false to 1)) {
            checkOnMain {
                check(owner.isCurrent() && signedOut())
                local.top_message = 110
                local.topMessage = row(110)
                local.unread_count = 1
                local.unread_mentions_count = 1
                storage.saveForumPage(did, listOf(local), true, listOf(local.topMessage), 10110)
            }
            onStorage { verify(110, 1) }
            checkOnMain {
                check(owner.isCurrent() && signedOut() && controller.findTopic(channel, topicId.toLong()) === local)
                val receipts = storage.beginForumPage(did)
                val request = TopicsController.TopicSnapshot(local)
                storage.markMessagesContentAsRead(did, arrayListOf(110, 110), 0, 0)
                onStorage { verify(110, 0) } // Queue the real callback before merging the page.
                check(local.unread_mentions_count == 1 && local.topMessage.media_unread)
                val next = topic(111, 2, reported)
                check(request.merge(local, next, next.topMessage))
                val rows = if (attachOld) listOf(row(110), next.topMessage) else listOf(next.topMessage)
                storage.saveForumPage(did, listOf(local), true, rows, 10111, receipts)
            }
            onStorage {
                verify(111, 1)
                for (table in listOf("messages_topics", "messages_v2")) {
                    check(executeInt("SELECT read_state & 2 FROM $table WHERE uid = $did AND mid = 110") == 2)
                    check(executeInt("SELECT read_state & 2 FROM $table WHERE uid = $did AND mid = 111") == 0)
                }
            }
            checkOnMain {
                check(owner.isCurrent() && signedOut())
                check(local.top_message == 111 && local.topMessage.id == 111 && local.topMessage.media_unread)
                check(local.unread_mentions_count == 1 && local.unread_count == 2)
            }
            checkReloadedMentions(1)
            onStorage { storage.markMessagesContentAsRead(did, arrayListOf(110), 0, 0) }
            onStorage {
                verify(111, 1)
                storage.markMessagesContentAsRead(did, arrayListOf(111), 0, 0)
            }
            onStorage { verify(111, 0) }
            checkOnMain { check(local.unread_mentions_count == 0 && !local.topMessage.media_unread) }
            checkReloadedMentions(0)
            onStorage { resetFixture(1) }
        }
        onStorage { sql("UPDATE dialogs SET unread_count_i = 2 WHERE did = $did") }
        checkOnMain {
            check(owner.isCurrent() && signedOut())
            local.top_message = 110
            local.topMessage = row(110)
            local.unread_count = 2
            local.unread_mentions_count = 2
            storage.saveForumPage(did, listOf(local), true, listOf(row(109), row(110)), 10110)
        }
        onStorage { verify(110, 2) }

        // Start preload, consume only the top mention, then deliver the rejected response.
        lateinit var before: TopicsController.TopicSnapshot
        checkOnMain { before = TopicsController.TopicSnapshot(local) }
        onStorage { storage.markMessagesContentAsRead(did, arrayListOf(110), 0, 0) }
        onStorage { verify(110, 1) }
        checkOnMain {
            check(owner.isCurrent() && signedOut() && local.unread_mentions_count == 1 && !local.topMessage.media_unread)
            val stale = topic(110, 2, 2)
            stale.topMessage.date = 9999
            val applied = before.merge(local, stale, stale.topMessage)
            check(!applied)
            storage.saveForumPage(did, if (applied) listOf(local) else emptyList(), false, listOf(stale.topMessage), 10110)
        }
        fun SQLiteDatabase.checkContent() {
            verify(110, 1)
            for (table in listOf("messages_topics", "messages_v2")) {
                check(executeInt("SELECT read_state & 2 FROM $table WHERE uid = $did AND mid = 110") == 2)
                check(executeInt("SELECT read_state & 2 FROM $table WHERE uid = $did AND mid = 109") == 0)
            }
        }
        onStorage {
            checkContent()
            check(executeInt("SELECT date FROM messages_v2 WHERE uid = $did AND mid = 110") == 10110)
        }
        // A later accepted retry can still carry the old content bit. Either copy must protect both.
        for (evicted in listOf("messages_topics", "messages_v2")) {
            onStorage { sql("DELETE FROM $evicted WHERE uid = $did AND mid = 110") }
            checkOnMain {
                check(owner.isCurrent() && signedOut())
                val retry = topic(110, 2, 2)
                check(TopicsController.TopicSnapshot(local).merge(local, retry, retry.topMessage))
                storage.saveForumPage(did, listOf(local), false, listOf(retry.topMessage), 10110)
            }
            onStorage { checkContent() }
            onStorage { storage.markMessagesContentAsRead(did, arrayListOf(110), 0, 0) }
            onStorage { checkContent() }
            checkOnMain { check(local.unread_mentions_count == 1 && !local.topMessage.media_unread) }
        }
        onStorage {
            storage.putMessages(arrayListOf<TLRPC.Message>(row(110)), false, false, false, 0, ChatMode.MODE_DEFAULT, 0L)
            checkContent()
        }
        onStorage { storage.markMessagesContentAsRead(did, arrayListOf(110), 0, 0) }
        onStorage { checkContent() }

        // The UI cannot receive the read callback until this main-thread turn finishes.
        // The storage queue sees read(110) first and page(111, read=100, unread=3) second.
        checkOnMain {
            check(owner.isCurrent() && signedOut() && controller.findTopic(channel, topicId.toLong()) === local)
            check(local.top_message == 110 && local.read_inbox_max_id == 100 && local.unread_count == 2)
            val receipts = storage.beginForumPage(did)
            val request = TopicsController.TopicSnapshot(local)
            storage.updateRepliesMaxReadIdByDialog(did, topicId.toLong(), 110, -1, true)
            val next = topic(111, 3, 2)
            next.topMessage.unread = false // wire format has no inbox unread flag
            check(request.merge(local, next, next.topMessage))
            storage.saveForumPage(did, listOf(local), true, listOf(next.topMessage), 10111, receipts)
        }
        onStorage {
            verify(111, 2, 110)
            check(executeInt("SELECT unread_count FROM topics WHERE did = $did AND topic_id = $topicId") == 1)
            check(executeInt("SELECT CAST(value AS INTEGER) FROM keyvalue WHERE id = '$cursorKey'") == 110)
            for (table in listOf("messages_topics", "messages_v2")) {
                check(executeInt("SELECT read_state FROM $table WHERE uid = $did AND mid = 110") == 3)
                check(executeInt("SELECT read_state FROM $table WHERE uid = $did AND mid = 111") == 0)
            }
        }
        fun checkSuffix(value: TLRPC.TL_forumTopic) {
            check(value.top_message == 111 && value.read_inbox_max_id == 110 && value.unread_count == 1)
            check(value.unread_mentions_count == 2 && value.topMessage.id == 111 && value.topMessage.unread)
        }
        checkOnMain { checkSuffix(local) }
        var loaded: TLRPC.TL_forumTopic? = null
        onStorage { storage.loadTopics(did) { loaded = it?.singleOrNull() } }
        onStorage { checkSuffix(checkNotNull(loaded)) }
        onStorage { storage.markMessagesContentAsRead(did, arrayListOf(109), 0, 0) }
        onStorage { verify(111, 1, 110) }
    } finally {
        if (registered) checkOnMain {
            if (owner.isCurrent() && signedOut() && controller.findTopic(channel, topicId.toLong()) === local) {
                controller.topicsByChatId.remove(channel)
                controller.topicsMapByChatId.remove(channel)
                val tops = controller.topicsByTopMsgId
                for (i in tops.size() - 1 downTo 0) if (tops.valueAt(i) === local) tops.removeAt(i)
            }
        }
        if (seeded) onStorage {
            for (table in indexed) sql("DELETE FROM $table WHERE uid = $did")
            sql("DELETE FROM topics WHERE did = $did")
            sql("DELETE FROM dialogs WHERE did = $did")
            sql("DELETE FROM chats WHERE uid = $channel")
            sql("DELETE FROM keyvalue WHERE id = '$cursorKey'")
            cursors.remove(cursorKey)
            storage.resetAllUnreadCounters(false)
        }
    }
}
