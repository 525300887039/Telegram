package org.telegram.messenger

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.app.RemoteInput
import org.telegram.debug.stopListening
import org.telegram.messenger.support.LongSparseIntArray
import org.telegram.ui.expressive.ChatDraftStore
import org.telegram.ui.expressive.ChatKey
import org.telegram.ui.expressive.DialogAccount
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.debug.put
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_update
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Only the signed-out debug runner may seed these reserved rows. Use the real storage and UI queues. */
internal fun Instrumentation.checkNotificationReads(report: (String) -> Unit) {
    check(targetContext.packageName == "org.telegram.messenger.beta")
    check((0 until UserConfig.MAX_ACCOUNT_COUNT).none { UserConfig.getInstance(it).isClientActivated })
    val slot = 3
    val account = AccountInstance.getInstance(slot)
    val storage = account.messagesStorage
    val messages = account.messagesController
    val channel = -95101L
    val forum = -95102L
    val cleared = -95103L
    val bot = 95104L
    val cold = -95109L
    val privateChat = 95110L
    val ids = "$channel,$forum,$cleared,${-cleared},$bot,$cold,$privateChat"
    fun onStorage(work: SQLiteDatabase.() -> Unit) {
        val done = CountDownLatch(1)
        var result = Result.success(Unit)
        check(storage.storageQueue.postRunnable {
            result = runCatching { storage.database.work() }
            done.countDown()
        })
        check(done.await(10, TimeUnit.SECONDS)) { "Storage queue did not drain" }
        result.getOrThrow()
    }
    fun SQLiteDatabase.sql(statement: String) = executeFast(statement).stepThis().dispose()
    fun SQLiteDatabase.clearRows() {
        for (table in listOf("messages_v2", "messages_topics", "unread_push_messages", "chat_pinned_v2", "messages_holes", "messages_holes_topics", "media_holes_v2")) {
            sql("DELETE FROM $table WHERE uid IN ($ids)")
        }
        for (table in listOf("dialogs", "topics")) sql("DELETE FROM $table WHERE did IN ($ids)")
        sql("DELETE FROM chats WHERE uid IN (${-channel},${-forum},${-cleared},${-cold})")
        sql("DELETE FROM keyvalue WHERE id LIKE 'topic_read:$cold:%' OR id IN ('deleted_mid:0:4','deleted_mid:$channel:4')")
        sql("DELETE FROM media_holes_topics WHERE uid IN ($ids)")
        sql("DELETE FROM keyvalue WHERE id LIKE 'topic_read:$forum:%' OR id LIKE 'topic_read:$bot:%' OR id IN ('channel_clear:$forum','channel_clear:$cleared')")
        sql("DELETE FROM users WHERE uid = $bot")
        sql("DELETE FROM reaction_mentions WHERE dialog_id = $privateChat")
        sql("DELETE FROM reaction_mentions_topics WHERE dialog_id = $forum")
        sql("DELETE FROM poll_votes_mentions_topics WHERE dialog_id = $forum")
    }
    fun row(did: Long, mid: Int, topic: Int = 0) = TLRPC.TL_message().apply {
        id = mid
        date = 10000 + mid
        dialog_id = did
        message = "read fixture $mid"
        peer_id = if (did < 0) TLRPC.TL_peerChannel().apply { channel_id = -did } else TLRPC.TL_peerUser().apply { user_id = did }
        from_id = peer_id
        flags = 256
        if (topic != 0) {
            flags = flags or 8
            reply_to = TLRPC.TL_messageReplyHeader().apply {
                flags = 2 or 8 or 16
                forum_topic = true
                reply_to_msg_id = topic
                reply_to_top_id = topic
            }
        }
    }
    fun SQLiteDatabase.preview(did: Long, id: Int, topic: Int, reaction: Boolean = false) {
        val item = MessageObject(slot, row(did, id, topic), "preview", "fixture", null, false, false, true, false)
        item.isReactionPush = reaction
        MessagesStorage.writePushMessage(this, item)
    }
    fun update(vararg updates: TLRPC.Update) {
        val done = CountDownLatch(1)
        var result = Result.success(false)
        Utilities.stageQueue.postRunnable {
            result = runCatching { messages.processUpdateArray(arrayListOf(*updates), null, null, false, 0) }
            done.countDown()
        }
        check(done.await(10, TimeUnit.SECONDS) && result.getOrThrow()) { "Read update was rejected" }
    }
    fun readChannel(max: Int, count: Int) = TL_update.TL_updateReadChannelInbox().apply {
        channel_id = -channel
        max_id = max
        still_unread_count = count
    }
    // Replace only the renderer. Signed-out production rendering dismisses the rows by design.
    val alert = CountDownLatch(1)
    val renderer = object : NotificationsController(slot) {
        override fun showOrUpdateNotification(notifyAboutLast: Boolean) {
            if (notifyAboutLast && pushMessagesSnapshot.any { it.dialogId == forum && it.id == 125 } &&
                pushMessagesSnapshot.none { it.dialogId == forum && it.id == 124 }) alert.countDown()
        }
        override fun showReplyKept(dialogId: Long, topicId: Long) = Unit
        override fun isGlobalNotificationsEnabled(type: Int) = true
        init { showBadgeNumber = false }
    }
    val original = account.notificationsController
    @Suppress("UNCHECKED_CAST")
    val instances = NotificationsController::class.java.getDeclaredField("Instance").run {
        isAccessible = true
        get(null) as Array<NotificationsController?>
    }
    val notifications = NotificationsController::class.java.getDeclaredField("notificationsQueue").run {
        isAccessible = true
        get(null) as DispatchQueue2
    }
    fun drain() {
        onStorage {}
        runOnMainSync {}
        val done = CountDownLatch(1)
        check(notifications.postRunnable { done.countDown() } && done.await(10, TimeUnit.SECONDS))
    }
    fun reload(did: Long, vararg mids: Int) {
        drain()
        storage.loadUnreadMessages()
        drain()
        val actual = renderer.pushMessagesSnapshot.filter { it.dialogId == did }.map { it.id }.sorted()
        check(actual == mids.sorted()) { "Reloaded $did with $actual, expected ${mids.toList()}" }
    }
    drain()
    instances[slot] = renderer
    try {
        val chats = listOf(channel, forum, cleared).map { did -> TLRPC.TL_channel().apply {
            id = -did
            title = "Isolated fixture"
            photo = TLRPC.TL_chatPhotoEmpty()
            megagroup = did == forum
            this.forum = did == forum
        } }
        runOnMainSync { messages.putChats(ArrayList<TLRPC.Chat>(chats), false) }
        onStorage {
            clearRows()
            storage.putUsersAndChats(null, chats, false, false)
            sql("INSERT INTO dialogs(did, unread_count, inbox_max, last_mid) VALUES ($channel,2,0,19),($forum,3,0,120)")
            for (id in 18..19) put(channel, row(channel, id))
            for (id in 118..120) {
                val topic = if (id == 119) 71 else 70
                put(forum, row(forum, id, topic), topic.toLong())
                sql("INSERT INTO messages_topics(mid,uid,topic_id,out,read_state,mention) VALUES ($id,$forum,$topic,0,0,0)")
            }
            sql("INSERT INTO topics(did,topic_id,top_message,max_read_id,unread_count,unread_mentions) VALUES ($forum,70,120,0,2,0),($forum,71,119,0,1,0)")
            preview(forum, 5, 70, reaction = true)
            preview(forum, 6, 71, reaction = true)
            for (did in listOf(cleared, -cleared)) {
                for (id in listOf(-8, 18, 19)) put(did, row(did, id))
                sql("UPDATE messages_v2 SET out = 1, send_state = 1 WHERE uid = $did AND mid = -8")
                sql("INSERT INTO chat_pinned_v2(uid,mid) VALUES ($did,18)")
            }
            sql("INSERT INTO dialogs(did, unread_count, inbox_max, last_mid) VALUES ($bot,2,0,120)")
            for (id in 118..119) {
                val topic = if (id == 118) 70 else 71
                put(bot, row(bot, id, topic), topic.toLong())
                sql("INSERT INTO messages_topics(mid,uid,topic_id,out,read_state,mention) VALUES ($id,$bot,$topic,0,0,0)")
                sql("INSERT INTO topics(did,topic_id,top_message,max_read_id,unread_count,unread_mentions) VALUES ($bot,$topic,$id,0,1,0)")
            }
            preview(cleared, 15, 0)
            preview(cleared, 16, 0, reaction = true)
        }
        reload(channel, 18, 19)
        val read = PushListenerController.readHistoryUpdate(channel, -channel, 0, 18) as TL_update.TL_updateReadChannelInbox
        check(read.still_unread_count == -1)
        check(PushListenerController.readHistoryUpdate(-channel, -channel, 0, 18) == null)
        update(read)
        reload(channel, 19)
        report("channel read without a server count survives processUpdateArray, SQLite and loadUnreadMessages")
        update(TL_update.TL_updateChannelAvailableMessages().apply { channel_id = -cleared; available_min_id = 18 })
        drain()
        onStorage {
            check(executeInt("SELECT COUNT(*) FROM messages_v2 WHERE uid = ${-cleared}") == 3) { "Channel clear deleted private messages" }
            check(executeInt("SELECT COUNT(*) FROM messages_v2 WHERE uid = $cleared AND mid = 18") == 0)
            check(executeInt("SELECT COUNT(*) FROM messages_v2 WHERE uid = $cleared AND mid IN (-8,19)") == 2) { "Channel clear erased a pending send or newer message" }
            check(executeInt("SELECT uid FROM chat_pinned_v2 WHERE uid IN ($cleared,${-cleared})") == (-cleared).toInt()) { "Channel clear targeted the wrong pin" }
        }
        reload(cleared)
        report("channel history clear preserves the pending send, newer rows and same-number private chat and pin")
        update(checkNotNull(PushListenerController.readHistoryUpdate(forum, -forum, 70, 118)))
        reload(forum, 5, 6, 119, 120)
        onStorage {
            for (table in listOf("messages_topics", "messages_v2")) {
                check(executeInt("SELECT read_state FROM $table WHERE uid = $forum AND mid = 118") == 1)
            }
        }
        report("remote topic read leaves sibling, newer message, content bits and reactions intact after reload")
        update(checkNotNull(PushListenerController.readHistoryUpdate(bot, 0, 70, 120)))
        reload(bot, 119)
        onStorage { check(executeInt("SELECT inbox_max FROM dialogs WHERE did = $bot") == 0) }
        report("bot topic read does not advance the whole dialog")
        update(readChannel(18, 0))
        reload(channel, 19)
        report("stale server zero cannot hide a newer local unread row on restart")
        onStorage {
            sql("UPDATE topics SET unread_reactions = 2 WHERE did = $forum AND topic_id = 70")
            sql("INSERT INTO reaction_mentions_topics VALUES (5,1,$forum,70)")
            sql("INSERT INTO poll_votes_mentions_topics VALUES (6,1,$forum,71)")
        }
        update(TL_update.TL_updateMessageReactions().apply {
            peer = TLRPC.TL_peerChannel().apply { channel_id = -forum }
            msg_id = 5
            top_msg_id = 70
            reactions = TLRPC.TL_messageReactions()
        })
        messages.checkUnreadPollVotes(forum, 71, android.util.SparseBooleanArray().apply { put(6, false) })
        drain()
        reload(forum, 6, 119, 120)
        onStorage { check(executeInt("SELECT unread_reactions FROM topics WHERE did = $forum AND topic_id = 70") == 1) }
        report("server reaction read retires only its own preview, poll votes leave reactions intact")
        runOnMainSync { messages.markDialogAsRead(forum, 120, 120, 0, false, 70, 0, true, 0) }
        reload(forum, 6, 119)
        onStorage {
            check(executeInt("SELECT max_read_id FROM topics WHERE did = $forum AND topic_id = 70") == 120)
            check(executeInt("SELECT inbox_max FROM dialogs WHERE did = $forum") == 0)
            check(executeInt("SELECT read_state FROM messages_v2 WHERE uid = $forum AND mid = 120") == 1)
            check(executeInt("SELECT read_state FROM messages_topics WHERE uid = $forum AND mid = 120") == 1)
        }
        report("local notification read advances both message copies without moving the dialog cursor")
        val failures = mutableListOf<String>()
        fun verify(condition: Boolean, label: String) {
            if (!condition) failures.add(label)
        }
        fun checkReplacement(source: String) {
            drain()
            onStorage {
                for (table in listOf("messages_v2", "messages_topics")) {
                    verify(executeInt("SELECT read_state & 1 FROM $table WHERE uid = $forum AND mid = 120") == 1, "$source $table")
                    verify(executeInt("SELECT read_state & 1 FROM $table WHERE uid = $forum AND mid = 119") == 0, "$source sibling $table")
                }
            }
            storage.loadUnreadMessages()
            drain()
            verify(renderer.pushMessagesSnapshot.filter { it.dialogId == forum }.map { it.id }.sorted() == listOf(6, 119), "$source reload")
        }
        update(TL_update.TL_updateEditChannelMessage().apply { message = row(forum, 120, 70).apply { message = "edited" } })
        checkReplacement("edit")
        fun backfill(mid: Int) {
            val page = TLRPC.TL_messages_messages().apply { this.messages.add(row(forum, mid, 70).apply { unread = true }) }
            storage.putMessages(page, forum, MessagesController.LOAD_BACKWARD, mid + 1, false, ChatMode.MODE_DEFAULT, 0)
        }
        backfill(120)
        checkReplacement("history")
        storage.putDialogs(TLRPC.TL_messages_dialogs().apply {
            val top = row(forum, 120, 70).apply { unread = true }
            this.messages.add(top)
            dialogs.add(TLRPC.TL_dialog().apply { id = forum; peer = top.peer_id; top_message = top.id; unread_count = 1 })
        }, 0)
        checkReplacement("dialog list")
        val staleTopic = TLRPC.TL_forumTopic().apply {
            id = 70; title = "fixture"; top_message = 118; unread_count = 1
            peer = TLRPC.TL_peerUser().apply { user_id = bot }; from_id = peer
            notify_settings = TLRPC.TL_peerNotifySettings()
            topicStartMessage = row(bot, 70, 70)
        }
        storage.saveTopics(bot, listOf(staleTopic), false, true, 0)
        onStorage {
            verify(executeInt("SELECT max_read_id FROM topics WHERE did = $bot AND topic_id = 70") == 120, "topic metadata cursor")
            verify(executeInt("SELECT unread_count FROM topics WHERE did = $bot AND topic_id = 70") == 0, "topic metadata badge")
        }
        update(TL_update.TL_updateNewChannelMessage().apply { message = row(forum, 121, 70) },
            TL_update.TL_updateReadChannelDiscussionInbox().apply { channel_id = -forum; top_msg_id = 70; read_max_id = 121 })
        drain()
        check(renderer.pushMessagesSnapshot.none { it.dialogId == forum && it.id == 121 })
        reload(forum, 6, 119)
        onStorage { check(executeInt("SELECT read_state & 1 FROM messages_v2 WHERE uid = $forum AND mid = 121") == 1) }
        report("same-batch new topic message and read cannot leave an unread notification")
        // processUpdates splits the channel PTS stream from discussion reads. Delay one channel update
        // until after the read is durable, then fill the gap through the real entry point.
        fun channelMessage(id: Int, topic: Int, position: Int) = TL_update.TL_updateNewChannelMessage().apply {
            message = row(forum, id, topic)
            pts = position
            pts_count = 1
        }
        fun process(vararg items: TLRPC.Update) {
            val batch = TLRPC.TL_updates().apply { updates.addAll(items) }
            val done = CountDownLatch(1)
            var result = Result.success(Unit)
            Utilities.stageQueue.postRunnable {
                result = runCatching { messages.processUpdates(batch, false) }
                done.countDown()
            }
            check(done.await(10, TimeUnit.SECONDS)) { "Update queue did not drain" }
            result.getOrThrow()
            drain()
        }
        fun readTopic(maxId: Int) = checkNotNull(PushListenerController.readHistoryUpdate(forum, -forum, 70, maxId))
        onStorage { sql("UPDATE dialogs SET pts = 10 WHERE did = $forum") }
        process(channelMessage(123, 70, 12), readTopic(123))
        onStorage {
            check(executeInt("SELECT mid FROM messages_v2 WHERE uid = $forum AND mid = 123") == null) { "Expected a channel PTS gap" }
            check(executeInt("SELECT max_read_id FROM topics WHERE did = $forum AND topic_id = 70") == 123)
        }
        process(channelMessage(122, 71, 11))
        onStorage {
            check(executeInt("SELECT pts FROM dialogs WHERE did = $forum") == 12) { "Channel replay did not run" }
            for (table in listOf("messages_v2", "messages_topics")) {
                verify(executeInt("SELECT read_state & 1 FROM $table WHERE uid = $forum AND mid = 123") == 1, "replay $table")
            }
            verify(executeInt("SELECT unread_count FROM topics WHERE did = $forum AND topic_id = 70") == 0, "replay counter")
        }
        verify(renderer.pushMessagesSnapshot.none { it.dialogId == forum && it.id == 123 }, "replayed notification")
        fun deliverPush(id: Int, topic: Int, reaction: Boolean = false) {
            val push = MessageObject(slot, row(forum, id, topic), "late", "fixture", null, false, false, true, false)
            push.isReactionPush = reaction
            val done = CountDownLatch(1)
            PushListenerController.dispatchPush(slot, 0, UserConfig.getInstance(slot).loginTime, arrayListOf(push), done)
            check(done.await(5, TimeUnit.SECONDS))
            drain()
        }
        deliverPush(123, 70)
        verify(renderer.pushMessagesSnapshot.none { it.dialogId == forum && it.id == 123 }, "late push")
        onStorage { verify(executeInt("SELECT mid FROM unread_push_messages WHERE uid = $forum AND mid = 123") == null, "late push persisted") }
        process(channelMessage(124, 70, 13), channelMessage(125, 71, 14), readTopic(124))
        verify(alert.await(4, TimeUnit.SECONDS), "sibling alert")
        drain()
        verify(renderer.pushMessagesSnapshot.none { it.dialogId == forum && it.id == 124 }, "covered notification")
        verify(renderer.pushMessagesSnapshot.any { it.dialogId == forum && it.id == 125 }, "sibling notification")
        onStorage {
            put(forum, row(forum, 126, 70), 70)
            put(forum, row(forum, 127, 71), 70) // Ordinary reply index alone cannot prove the topic.
            val voice = row(forum, 128, 70).apply {
                flags = flags or 512
                mentioned = true
                media_unread = true
                media = TLRPC.TL_messageMediaDocument().apply {
                    flags = 1
                    document = TLRPC.TL_document().apply {
                        id = 95128; dc_id = 1; file_reference = byteArrayOf(); size = 16000; mime_type = "audio/ogg"
                        attributes.add(TLRPC.TL_documentAttributeAudio().apply { this.voice = true; duration = 1.0 })
                    }
                }
            }
            check(MessageObject.isVoiceMessage(voice))
            put(forum, voice, 70)
            sql("UPDATE messages_v2 SET mention = 1 WHERE uid = $forum AND mid = 128")
            sql("INSERT INTO messages_topics(mid,uid,topic_id,out,read_state,mention,data) SELECT mid,uid,70,out,read_state,mention,data FROM messages_v2 WHERE uid = $forum AND mid = 128")
            sql("UPDATE topics SET unread_count = 2, unread_mentions = 1, top_message = 128 WHERE did = $forum AND topic_id = 70")
            sql("INSERT INTO messages_holes_topics VALUES ($forum,70,126,128)")
        }
        update(readTopic(126))
        drain()
        onStorage { verify(executeInt("SELECT unread_count FROM topics WHERE did = $forum AND topic_id = 70") == 1, "main-only hole count") }
        update(readTopic(128))
        drain()
        onStorage {
            verify(executeInt("SELECT read_state FROM messages_v2 WHERE uid = $forum AND mid = 126") == 1, "main-only topic row")
            verify(executeInt("SELECT read_state FROM messages_v2 WHERE uid = $forum AND mid = 127") == 0, "main-only sibling")
            for (table in listOf("messages_v2", "messages_topics")) {
                verify(executeInt("SELECT read_state FROM $table WHERE uid = $forum AND mid = 128") == 1, "voice content $table")
            }
            verify(executeInt("SELECT unread_mentions FROM topics WHERE did = $forum AND topic_id = 70") == 1, "unplayed mention badge")
        }
        repeat(2) {
            update(TL_update.TL_updateChannelReadMessagesContents().apply { channel_id = -forum; this.messages.add(128) })
            drain()
            onStorage {
                for (table in listOf("messages_v2", "messages_topics")) {
                    verify(executeInt("SELECT read_state FROM $table WHERE uid = $forum AND mid = 128") == 3, "remote content $table")
                }
                verify(executeInt("SELECT unread_mentions FROM topics WHERE did = $forum AND topic_id = 70") == 0, "remote mention count")
            }
        }
        val clearedTopic = TLRPC.TL_forumTopic().apply {
            id = 72; top_message = 129; topMessage = row(forum, 129, 72)
            unread_count = 1; unread_mentions_count = 1; totalMessagesCount = 1
        }
        runOnMainSync { messages.topicsController.onTopicCreated(forum, clearedTopic, false) }
        onStorage {
            put(forum, row(forum, 129, 72), 72)
            sql("INSERT INTO messages_topics(mid,uid,topic_id,out,read_state,mention) VALUES (129,$forum,72,0,0,1)")
            sql("INSERT INTO topics(did,topic_id,top_message,max_read_id,unread_count,unread_mentions,total_messages_count) VALUES ($forum,72,129,0,1,1,1)")
            put(forum, row(forum, 130, 71), 71)
            sql("INSERT INTO messages_topics(mid,uid,topic_id,out,read_state,mention) VALUES (130,$forum,71,0,0,0)")
            // Include message 127 which has no messages_topics row.
            sql("UPDATE topics SET top_message = 130, unread_count = 5, total_messages_count = 5 WHERE did = $forum AND topic_id = 71")
            sql("UPDATE dialogs SET unread_count = 6, last_mid = 130 WHERE did = $forum")
        }
        // Hold an earlier notification until the first history delete has finished on the storage queue.
        val late = MessageObject(slot, row(forum, 129, 72), "reaction", "fixture", null, false, false, true, false).apply { isReactionPush = true }
        val release = CountDownLatch(1)
        check(notifications.postRunnable {
            if (release.await(5, TimeUnit.SECONDS)) storage.putPushMessage(late)
        })
        try {
            update(TL_update.TL_updateChannelAvailableMessages().apply { channel_id = -forum; available_min_id = 129 })
            onStorage { check(executeInt("SELECT mid FROM messages_v2 WHERE uid = $forum AND mid = 129") == null) }
            runOnMainSync {}
        } finally { release.countDown() }
        drain()
        onStorage {
            verify(executeInt("SELECT COUNT(*) FROM unread_push_messages WHERE uid = $forum AND mid = 129") == 0, "late reaction write")
            verify(executeInt("SELECT COUNT(*) FROM topics WHERE did = $forum AND topic_id = 72 AND top_message = 0 AND unread_count = 0 AND unread_mentions = 0 AND total_messages_count = 0") == 1, "cleared topic counters")
            verify(executeInt("SELECT COUNT(*) FROM topics WHERE did = $forum AND topic_id = 71 AND top_message = 130 AND unread_count = 1 AND total_messages_count = 1") == 1, "surviving topic counters")
        }
        runOnMainSync {
            verify(clearedTopic.top_message == 0 && clearedTopic.topMessage == null && clearedTopic.unread_count == 0 &&
                clearedTopic.unread_mentions_count == 0 && clearedTopic.totalMessagesCount == 0, "cleared topic UI")
        }
        deliverPush(129, 72, reaction = true)
        verify(renderer.pushMessagesSnapshot.none { it.dialogId == forum && it.id == 129 }, "reaction after history clear")
        reload(forum, 130)
        process(channelMessage(133, 70, 16))
        onStorage { check(executeInt("SELECT mid FROM messages_v2 WHERE uid = $forum AND mid = 133") == null) }
        update(TL_update.TL_updateChannelAvailableMessages().apply { channel_id = -forum; available_min_id = 133 })
        drain()
        process(channelMessage(132, 71, 15))
        backfill(132)
        drain()
        onStorage {
            check(executeInt("SELECT pts FROM dialogs WHERE did = $forum") == 16)
            for (table in listOf("messages_v2", "messages_topics")) {
                verify(executeInt("SELECT COUNT(*) FROM $table WHERE uid = $forum AND mid IN (132,133)") == 0, "cleared replay $table")
            }
            verify(executeInt("SELECT COUNT(*) FROM topics WHERE did = $forum AND (top_message > 0 OR unread_count > 0)") == 0, "cleared replay counters")
            sql("INSERT INTO reaction_mentions_topics VALUES (145,0,$forum,70)")
        }
        // A read received after a push must not overtake that push while storage is busy.
        val unblock = CountDownLatch(1)
        val pushed = CountDownLatch(1)
        check(storage.storageQueue.postRunnable { unblock.await(5, TimeUnit.SECONDS) })
        try {
            val pending = MessageObject(slot, row(forum, 145, 70), "reaction", "fixture", null, false, false, true, false)
            pending.isReactionPush = true
            PushListenerController.dispatchPush(slot, 0, UserConfig.getInstance(slot).loginTime, arrayListOf(pending), pushed)
            messages.checkUnreadReactions(forum, 70, android.util.SparseBooleanArray().apply { put(145, false) })
            val barrier = CountDownLatch(1)
            check(notifications.postRunnable { barrier.countDown() } && barrier.await(3, TimeUnit.SECONDS))
        } finally { unblock.countDown() }
        check(pushed.await(5, TimeUnit.SECONDS))
        repeat(2) { drain() }
        verify(renderer.pushMessagesSnapshot.none { it.dialogId == forum && it.id == 145 }, "reaction read during storage wait")
        onStorage {
            verify(executeInt("SELECT mid FROM unread_push_messages WHERE uid = $forum AND mid = 145") == null, "late reaction preview")
            verify(executeInt("SELECT state FROM reaction_mentions_topics WHERE dialog_id = $forum AND message_id = 145") == 0, "late reaction state")
            for (id in 150..151) {
                preview(bot, id, 0)
                preview(channel, id, 0)
            }
        }
        storage.loadUnreadMessages()
        drain()
        update(TL_update.TL_updateDeleteMessages().apply { this.messages.add(150) },
            TL_update.TL_updateDeleteChannelMessages().apply { channel_id = -channel; this.messages.add(151) })
        repeat(2) { drain() }
        storage.loadUnreadMessages()
        drain()
        for ((did, keep) in listOf(bot to 151, channel to 150)) {
            val retained = renderer.pushMessagesSnapshot.filter { it.dialogId == did && it.id in 150..151 }.map { it.id }
            verify(retained == listOf(keep), "delete reload $did $retained")
        }
        // Reverse the earlier race. A reload can finish reading its snapshot before the
        // notification queue runs the removal, even when the read was received first.
        onStorage { preview(forum, 145, 70, reaction = true) }
        val resumeNotifications = CountDownLatch(1)
        check(notifications.postRunnable { resumeNotifications.await(8, TimeUnit.SECONDS) })
        try {
            messages.checkUnreadReactions(forum, 70, android.util.SparseBooleanArray().apply { put(145, false) })
            storage.loadUnreadMessages()
            onStorage { verify(executeInt("SELECT mid FROM unread_push_messages WHERE uid = $forum AND mid = 145") == null, "reaction reload snapshot") }
            runOnMainSync {}
        } finally { resumeNotifications.countDown() }
        repeat(2) { drain() }
        verify(renderer.pushMessagesSnapshot.none { it.dialogId == forum && it.id == 145 }, "reaction reload memory")
        // Place a reload between the old renderer's write and its removal. Neither operation
        // should be able to change persistent reaction state after storage has processed the read.
        val resumeRenderer = CountDownLatch(1)
        val beforeRemoval = CountDownLatch(1)
        val allowRemoval = CountDownLatch(1)
        val rendered = CountDownLatch(1)
        check(notifications.postRunnable { resumeRenderer.await(8, TimeUnit.SECONDS) })
        fun reaction145() = MessageObject(slot, row(forum, 145, 70), "reaction", "fixture", null, false, false, true, false)
            .apply { isReactionPush = true }
        try {
            PushListenerController.dispatchPush(slot, 0, UserConfig.getInstance(slot).loginTime, arrayListOf(reaction145()), rendered)
            onStorage { verify(executeInt("SELECT mid FROM unread_push_messages WHERE uid = $forum AND mid = 145") == 145, "reaction ordered write") }
            check(notifications.postRunnable {
                beforeRemoval.countDown()
                allowRemoval.await(8, TimeUnit.SECONDS)
            })
            messages.checkUnreadReactions(forum, 70, android.util.SparseBooleanArray().apply { put(145, false) })
            onStorage {}
            resumeRenderer.countDown()
            check(beforeRemoval.await(5, TimeUnit.SECONDS))
            storage.loadUnreadMessages()
            onStorage {}
            runOnMainSync {}
        } finally {
            resumeRenderer.countDown()
            allowRemoval.countDown()
        }
        check(rendered.await(5, TimeUnit.SECONDS))
        repeat(3) { drain() }
        verify(renderer.pushMessagesSnapshot.none { it.dialogId == forum && it.id == 145 }, "interleaved reaction snapshot")
        // An older snapshot waiting for the main thread must not overwrite a newer read either.
        val releaseMain = CountDownLatch(1)
        onStorage { preview(forum, 145, 70, reaction = true) }
        try {
            AndroidUtilities.runOnUIThread { releaseMain.await(4, TimeUnit.SECONDS) }
            storage.loadUnreadMessages()
            onStorage {}
            messages.checkUnreadReactions(forum, 70, android.util.SparseBooleanArray().apply { put(145, false) })
            onStorage {}
            val read = CountDownLatch(1)
            check(notifications.postRunnable { read.countDown() } && read.await(3, TimeUnit.SECONDS))
        } finally { releaseMain.countDown() }
        repeat(3) { drain() }
        verify(renderer.pushMessagesSnapshot.none { it.dialogId == forum && it.id == 145 }, "stale reaction snapshot")
        deliverPush(145, 70, reaction = true)
        storage.loadUnreadMessages()
        drain()
        verify(renderer.pushMessagesSnapshot.any { it.dialogId == forum && it.id == 145 && it.isReactionPush }, "new reaction to same message")
        // A read for the first reaction must not delete a later one while rendering is paused.
        val renderNew = CountDownLatch(1)
        val newPush = CountDownLatch(1)
        check(notifications.postRunnable { renderNew.await(8, TimeUnit.SECONDS) })
        try {
            messages.checkUnreadReactions(forum, 70, android.util.SparseBooleanArray().apply { put(145, false) })
            PushListenerController.dispatchPush(slot, 0, UserConfig.getInstance(slot).loginTime, arrayListOf(reaction145()), newPush)
            onStorage {}
        } finally { renderNew.countDown() }
        check(newPush.await(5, TimeUnit.SECONDS))
        repeat(2) { drain() }
        storage.loadUnreadMessages()
        drain()
        verify(renderer.pushMessagesSnapshot.any { it.dialogId == forum && it.id == 145 && it.isReactionPush }, "read erased later reaction")
        messages.checkUnreadReactions(forum, 70, android.util.SparseBooleanArray().apply { put(145, false) })
        drain()
        fun push(did: Long, id: Int) = MessageObject(slot, row(did, id), "late", "fixture", null, false, false, true, false)
        val lateDeletes = CountDownLatch(1)
        PushListenerController.dispatchPush(slot, 0, UserConfig.getInstance(slot).loginTime,
            arrayListOf(push(bot, 150), push(channel, 151)), lateDeletes)
        check(lateDeletes.await(5, TimeUnit.SECONDS))
        repeat(2) { drain() }
        verify(renderer.pushMessagesSnapshot.none { it.dialogId == bot && it.id == 150 || it.dialogId == channel && it.id == 151 }, "deleted FCM replay")
        for ((did, mid) in listOf(bot to 150, channel to 151)) {
            val replay = row(did, mid).apply { unread = true }
            storage.putMessages(arrayListOf<TLRPC.Message>(replay), true, true, false, 0, ChatMode.MODE_DEFAULT, 0)
            storage.putMessages(TLRPC.TL_messages_messages().apply { this.messages.add(replay) }, did, -1, 0, false, ChatMode.MODE_DEFAULT, 0)
            onStorage {
                verify(executeInt("SELECT mid FROM unread_push_messages WHERE uid = $did AND mid = $mid") == null, "deleted preview $did")
                verify(executeInt("SELECT mid FROM messages_v2 WHERE uid = $did AND mid = $mid") == null, "deleted history $did")
            }
        }
        onStorage {
            storage.putUsersAndChats(null, listOf<TLRPC.Chat>(TLRPC.TL_channel().apply {
                id = -cold; title = "Cold forum"; photo = TLRPC.TL_chatPhotoEmpty()
                megagroup = true; this.forum = true; forum_tabs = true
            }), false, false)
            sql("INSERT INTO dialogs(did, unread_count, inbox_max, last_mid) VALUES ($cold,2,0,180)")
            sql("INSERT INTO topics(did,topic_id,top_message,max_read_id,unread_count,unread_mentions) VALUES ($cold,1,180,170,2,0)")
            check(messages.getChat(-cold) == null)
            val pendingGeneral = arrayListOf(push(cold, 170), push(cold, 171))
            storage.filterReadNotifications(pendingGeneral)
            verify(pendingGeneral.map { it.id } == listOf(171), "cold General filter")
            storage.putPushMessage(pendingGeneral.last())
            put(cold, row(cold, 171))
            put(cold, row(cold, 180))
            sql("INSERT INTO messages_topics(mid,uid,topic_id,out,read_state,mention) VALUES (180,$cold,1,0,0,0)")
            sql("INSERT INTO messages_holes_topics VALUES ($cold,1,172,179)")
        }
        onStorage { verify(executeInt("SELECT topicId FROM unread_push_messages WHERE uid = $cold AND mid = 171") == 1, "cold General stored topic") }
        storage.processPendingRead(cold, 171, 171, 0) {}
        drain()
        onStorage {
            verify(executeInt("SELECT unread_count FROM topics WHERE did = $cold AND topic_id = 1") == 1, "whole forum missing row")
            sql("INSERT INTO messages_topics(mid,uid,topic_id,out,read_state,mention) VALUES (181,$cold,1,0,1,1)")
            sql("UPDATE topics SET unread_mentions = 2 WHERE did = $cold AND topic_id = 1")
        }
        repeat(2) {
            update(TL_update.TL_updateChannelReadMessagesContents().apply { channel_id = -cold; this.messages.add(181) })
            drain()
        }
        onStorage {
            verify(executeInt("SELECT unread_mentions FROM topics WHERE did = $cold AND topic_id = 1") == 1, "topic-only mention")
        }
        onStorage {
            storage.putUsersAndChats(listOf<TLRPC.User>(TLRPC.TL_user().apply {
                id = bot; first_name = "Forum bot"; bot_forum_view = true; this.bot = true
            }), null, false, false)
            check(storage.getUser(bot)?.bot_forum_view == true)
            sql("INSERT INTO messages_topics(mid,uid,topic_id,out,read_state,mention,is_channel,ttl) VALUES (182,$bot,71,0,1,1,0,0),(182,$cold,1,0,1,1,1,0)")
            sql("UPDATE topics SET unread_mentions = 2 WHERE did = $bot AND topic_id = 71")
            sql("UPDATE dialogs SET unread_count_i = 2 WHERE did = $bot")
        }
        repeat(2) {
            update(TL_update.TL_updateReadMessagesContents().apply { this.messages.add(182) })
            drain()
        }
        onStorage {
            verify(executeInt("SELECT unread_mentions FROM topics WHERE did = $bot AND topic_id = 71") == 1, "private topic-only mention")
            verify(executeInt("SELECT unread_count_i FROM dialogs WHERE did = $bot") == 1, "private topic-only dialog mentions")
            verify(executeInt("SELECT read_state FROM messages_topics WHERE uid = $bot AND mid = 182") == 3, "private topic-only content")
            verify(executeInt("SELECT read_state FROM messages_topics WHERE uid = $cold AND mid = 182") == 1, "same ID channel content")
        }
        fun privatePush(mid: Int, reaction: Boolean) = CountDownLatch(1).also { done ->
            val push = MessageObject(slot, row(privateChat, mid), "private", "fixture", null, false, false, true, false)
            push.isReactionPush = reaction
            PushListenerController.dispatchPush(slot, 0, UserConfig.getInstance(slot).loginTime, arrayListOf(push), done)
        }
        // A reload directly behind an ordinary push must include it, even while the renderer
        // and then the database are blocked. A late async insert alone won't restore the UI.
        fun checkOrdinaryReload() {
            val render = CountDownLatch(1)
            val write = CountDownLatch(1)
            val idle = CountDownLatch(1)
            check(notifications.postRunnable { render.await(8, TimeUnit.SECONDS) })
            try {
                val done = privatePush(183, false)
                storage.loadUnreadMessages()
                onStorage { verify(executeInt("SELECT mid FROM unread_push_messages WHERE uid = $privateChat AND mid = 183") == 183, "ordinary ordered write") }
                runOnMainSync {}
                check(storage.storageQueue.postRunnable { write.await(8, TimeUnit.SECONDS) })
                check(notifications.postRunnable { idle.countDown() })
                render.countDown()
                check(done.await(3, TimeUnit.SECONDS) && idle.await(3, TimeUnit.SECONDS))
                verify(renderer.pushMessagesSnapshot.count { it.dialogId == privateChat && it.id == 183 } == 1, "ordinary snapshot lost push")
            } finally {
                render.countDown()
                write.countDown()
            }
            drain()
        }
        checkOrdinaryReload()
        // A full private message edit predates the FCM. Delaying its UI work must not turn
        // that earlier edit into a read for the more recent reaction.
        val dialog = TLRPC.TL_dialog().apply { id = privateChat; peer = TLRPC.TL_peerUser().apply { user_id = privateChat } }
        onStorage {
            sql("INSERT INTO dialogs(did, unread_count, inbox_max, last_mid, unread_reactions) VALUES ($privateChat,0,0,184,0)")
            sql("INSERT INTO reaction_mentions VALUES (184,0,$privateChat)")
        }
        runOnMainSync {
            check(messages.dialogs_dict[privateChat] == null)
            messages.dialogs_dict.put(privateChat, dialog)
        }
        fun readPrivate() = messages.checkUnreadReactions(privateChat, 0, android.util.SparseBooleanArray().apply { put(184, false) })
        fun checkPrivateOrdering(edit: Boolean) {
            val resume = CountDownLatch(1)
            AndroidUtilities.runOnUIThread { resume.await(5, TimeUnit.SECONDS) }
            try {
                if (edit) {
                    update(TL_update.TL_updateEditMessage().apply {
                        message = row(privateChat, 184).apply { out = true; reactions = TLRPC.TL_messageReactions() }
                    })
                } else readPrivate()
                val newer = privatePush(184, true)
                onStorage {}
                check(newer.await(3, TimeUnit.SECONDS))
            } finally { resume.countDown() }
            repeat(3) { drain() }
            val label = if (edit) "late edit" else "stale zero count"
            onStorage {
                verify(executeInt("SELECT state FROM reaction_mentions WHERE dialog_id = $privateChat AND message_id = 184") == 1, "$label state")
                verify(executeInt("SELECT mid FROM unread_push_messages WHERE uid = $privateChat AND mid = 184 AND is_reaction = 1") == 184, "$label preview")
            }
            verify(renderer.pushMessagesSnapshot.any { it.dialogId == privateChat && it.id == 184 && it.isReactionPush }, "$label memory")
        }
        try {
            checkPrivateOrdering(true)
            onStorage {
                sql("UPDATE reaction_mentions SET state = 1 WHERE dialog_id = $privateChat AND message_id = 184")
                sql("UPDATE dialogs SET unread_reactions = 1 WHERE did = $privateChat")
            }
            runOnMainSync { dialog.unread_reactions_count = 1 }
            checkPrivateOrdering(false)
            // A duplicate ordinary FCM for this ID must not replace the pending reaction.
            check(privatePush(184, false).await(5, TimeUnit.SECONDS))
            verify(renderer.pushMessagesSnapshot.any { it.dialogId == privateChat && it.id == 184 && it.isReactionPush }, "ordinary duplicate hid reaction in memory")
            onStorage { verify(executeInt("SELECT is_reaction FROM unread_push_messages WHERE uid = $privateChat AND mid = 184") == 1, "ordinary duplicate hid reaction") }
            readPrivate()
            repeat(3) { drain() }
            verify(dialog.unread_reactions_count == 0, "final private reaction badge")
            onStorage { verify(executeInt("SELECT unread_reactions FROM dialogs WHERE did = $privateChat") == 0, "final private reaction count") }
        } finally {
            runOnMainSync { messages.dialogs_dict.remove(privateChat) }
        }
        // Updating an aggregate to zero does not authorize a bulk read. An explicit
        // read-all still clears the rows and badges in just the requested scope.
        onStorage {
            for (topic in 70..71) {
                val mid = 120 + topic
                sql("REPLACE INTO reaction_mentions_topics VALUES ($mid,1,$forum,$topic)")
                sql("UPDATE topics SET unread_reactions = 1 WHERE did = $forum AND topic_id = $topic")
                preview(forum, mid, topic, reaction = true)
            }
        }
        storage.updateUnreadReactionsCount(forum, 70, 0)
        onStorage { verify(executeInt("SELECT state FROM reaction_mentions_topics WHERE dialog_id = $forum AND message_id = 190") == 1, "badge erased topic state") }
        storage.markAllReactionsAsRead(forum, 70)
        onStorage {
            verify(executeInt("SELECT state FROM reaction_mentions_topics WHERE dialog_id = $forum AND message_id = 190") == 0, "explicit topic read")
            verify(executeInt("SELECT state FROM reaction_mentions_topics WHERE dialog_id = $forum AND message_id = 191") == 1, "explicit read crossed topics")
            verify(executeInt("SELECT COUNT(*) FROM unread_push_messages WHERE uid = $forum AND mid IN (190,191)") == 1, "topic preview scope")
        }
        storage.markAllReactionsAsRead(forum, 0)
        onStorage {
            verify(executeInt("SELECT COUNT(*) FROM reaction_mentions_topics WHERE dialog_id = $forum AND state = 1") == 0, "explicit dialog read")
            verify(executeInt("SELECT COUNT(*) FROM topics WHERE did = $forum AND unread_reactions > 0") == 0, "dialog read topic badges")
            verify(executeInt("SELECT COUNT(*) FROM unread_push_messages WHERE uid = $forum AND is_reaction = 1") == 0, "dialog reaction previews")
        }
        checkDifferenceOwnership(slot, channel, bot, ::drain, ::verify)
        // Let notification filtering finish before the same short update is delivered to the UI.
        val shortArrival = CountDownLatch(1)
        val observer = NotificationCenter.NotificationCenterDelegate { _, _, args ->
            if (args[0] == bot && (args[1] as List<*>).filterIsInstance<MessageObject>().any { it.id == 198 }) shortArrival.countDown()
        }
        val oldPts = storage.lastPtsValue
        val beforeRead = messages.dialogs_read_inbox_max[bot]
        val resumeUI = CountDownLatch(1)
        runOnMainSync {
            messages.putUser(TLRPC.TL_user().apply { id = bot; first_name = "Short fixture" }, false)
            account.notificationCenter.addObserver(observer, NotificationCenter.didReceiveNewMessages)
        }
        try {
            onStorage { sql("UPDATE dialogs SET inbox_max = 198 WHERE did = $bot") }
            messages.dialogs_read_inbox_max[bot] = 0
            AndroidUtilities.runOnUIThread { resumeUI.await(4, TimeUnit.SECONDS) }
            val staged = CountDownLatch(1)
            Utilities.stageQueue.postRunnable {
                messages.processUpdates(TLRPC.TL_updateShortMessage().apply {
                    user_id = bot; id = 198; pts_count = 1; pts = oldPts + 1; date = 10501; message = "short fixture"
                }, false)
                staged.countDown()
            }
            check(staged.await(3, TimeUnit.SECONDS))
            onStorage { verify(executeInt("SELECT read_state & 1 FROM messages_v2 WHERE uid = $bot AND mid = 198") == 1, "short storage") }
            resumeUI.countDown()
            drain()
            verify(shortArrival.await(2, TimeUnit.SECONDS), "short UI event")
            verify(renderer.pushMessagesSnapshot.none { it.dialogId == bot && it.id == 198 }, "short notification")
        } finally {
            resumeUI.countDown()
            runOnMainSync { account.notificationCenter.removeObserver(observer, NotificationCenter.didReceiveNewMessages) }
            if (beforeRead == null) messages.dialogs_read_inbox_max.remove(bot) else messages.dialogs_read_inbox_max[bot] = beforeRead
            storage.lastPtsValue = oldPts
            storage.saveDiffParams(storage.lastSeqValue, oldPts, storage.lastDateValue, storage.lastQtsValue)
        }
        val audible = CountDownLatch(1)
        val fresh = object : NotificationsController(slot) {
            override fun isGlobalNotificationsEnabled(type: Int) = true
            override fun showOrUpdateNotification(notifyAboutLast: Boolean) {
                if (notifyAboutLast && pushMessagesSnapshot.any { it.id == 155 }) audible.countDown()
            }
            init { showBadgeNumber = false }
        }
        try {
            fresh.processNewMessages(arrayListOf(MessageObject(slot, row(bot, 155).apply { unread = true }, false, false)), true, false, null)
            fresh.removeReadReactionNotifications(forum, 70, listOf(999))
            fresh.processDialogsUpdateRead(LongSparseIntArray().apply { put(bot, 1) })
            verify(audible.await(4, TimeUnit.SECONDS), "unmatched read swallowed alert")
        } finally {
            runOnMainSync { account.notificationCenter.removeObserver(fresh, NotificationCenter.fileLoaded) }
        }
        checkRegistrationOwnership(slot, ::verify)
        check(failures.isEmpty()) { "Notification regressions $failures" }
        report("ordinary preview before reload, edit before reaction, delayed zero count, active forum bot mentions")
        report("interleaved preview write and reload, stale snapshot, later reaction to the same message and private topic-only content")
        report("difference login, short UI event, reload during reaction read, deleted push replay, General, dialog read and topic-only mention")
        report("push confirmation survives settings reload and belongs to one login and token version")
        report("edit, history and dialog replacement, clear before PTS replay, remote playback, queued reaction read, preview deletion, pending alert")
        report("production PTS gap replay, sibling alert, main-only rows, unplayed mention and channel clear with a late write")
        val params = WearReplyReceiver.prepareReply(account, "reply", forum, 70, 121)
        check(!params.shouldClearDraft() && params.replyToMsg.id == 121 && params.replyToTopMsg.isTopicMainMessage)
        check(params.replyToMsg.topicId == 70L && params.replyToTopMsg.id == 70)
        report("reply target and topic root carry the same forum identity and preserve composer drafts")
        checkRefusedNotificationReplies(slot, ::drain)
        report("RemoteInput receiver retains missing contacts, missing chats and refused sends, rejects a stale login")
    } finally {
        try {
            drain()
            onStorage { clearRows() }
        } finally {
            instances[slot] = original
            runOnMainSync { account.notificationCenter.removeObserver(renderer, NotificationCenter.fileLoaded) }
        }
    }
}

/** Exercise the same RPC completion and queue hops without connecting a user or sending a request. */
private fun Instrumentation.checkDifferenceOwnership(slot: Int, channel: Long, bot: Long, drain: () -> Unit, verify: (Boolean, String) -> Unit) {
    val controller = MessagesController.getInstance(slot)
    val storage = MessagesStorage.getInstance(slot)
    val config = UserConfig.getInstance(slot)
    check(!config.isClientActivated)
    val login = config.loginTime
    val oldPts = storage.lastPtsValue
    val released = CountDownLatch(1)
    fun barrier(queue: DispatchQueue2) {
        val done = CountDownLatch(1)
        check(queue.postRunnable { done.countDown() } && done.await(10, TimeUnit.SECONDS))
    }
    fun incoming(did: Long, mid: Int) = TLRPC.TL_message().apply {
        id = mid; message = "isolated difference"; dialog_id = did; date = 10500
        peer_id = if (did < 0) TLRPC.TL_peerChannel().apply { channel_id = -did } else TLRPC.TL_peerUser().apply { user_id = did }
        from_id = peer_id; flags = 256
    }
    val globalDiff = TLRPC.TL_updates_difference().apply {
        new_messages.add(incoming(bot, 192))
        state = TLRPC.TL_updates_state().apply {
            pts = oldPts + 7; seq = storage.lastSeqValue; date = storage.lastDateValue; qts = storage.lastQtsValue
        }
        other_updates.add(checkNotNull(PushListenerController.readHistoryUpdate(bot, 0, 78, 191)))
    }
    val channelDiff = TLRPC.TL_updates_channelDifference().apply {
        isFinal = true; pts = 97
        new_messages.add(incoming(channel, 193))
    }
    try {
        check(storage.storageQueue.postRunnable { released.await(8, TimeUnit.SECONDS) })
        val queued = CountDownLatch(1)
        Utilities.stageQueue.postRunnable {
            controller.differenceCallback(0, 0).run(globalDiff, null)
            controller.channelDifferenceCallback(-channel, 0, 0).run(channelDiff, null)
            queued.countDown()
        }
        check(queued.await(5, TimeUnit.SECONDS))
        config.loginTime++
        released.countDown()
        repeat(2) {
            barrier(storage.storageQueue)
            val staged = CountDownLatch(1)
            Utilities.stageQueue.postRunnable { staged.countDown() }
            check(staged.await(10, TimeUnit.SECONDS))
            drain()
        }
        verify(storage.lastPtsValue == oldPts, "old login PTS")
        val checked = CountDownLatch(1)
        var counts = listOf<Int?>()
        storage.storageQueue.postRunnable {
            val db = storage.database
            counts = listOf(db.executeInt("SELECT COUNT(*) FROM messages_v2 WHERE (uid = $bot AND mid = 192) OR (uid = $channel AND mid = 193)"),
                db.executeInt("SELECT COUNT(*) FROM keyvalue WHERE id = 'topic_read:$bot:78'"),
                db.executeInt("SELECT COUNT(*) FROM dialogs WHERE did = $channel AND pts = 97"))
            checked.countDown()
        }
        check(checked.await(10, TimeUnit.SECONDS))
        verify(counts == listOf(0, 0, 0), "old login storage $counts")
        verify(controller.dialogMessage.get(bot)?.none { it.id == 192 } != false, "old login UI")
    } finally {
        released.countDown()
        config.loginTime = login
        storage.lastPtsValue = oldPts
        storage.saveDiffParams(storage.lastSeqValue, oldPts, storage.lastDateValue, storage.lastQtsValue)
        drain()
    }
}

/** Never install this config into a slot. Only the disposable preferences contain test values. */
private fun Instrumentation.checkRegistrationOwnership(slot: Int, verify: (Boolean, String) -> Unit) {
    val prefs = targetContext.getSharedPreferences("notification-registration-fixture", Context.MODE_PRIVATE)
    val previous = SharedConfig.pushTokenVersion
    val version = if (previous == 0L) 95120L else previous
    val first = 5_000_009_511L
    fun config(id: Long) = object : UserConfig(slot) {
        override fun getPreferences() = prefs
        override fun getClientUserId() = id
        override fun isClientActivated() = true
    }.apply { loadConfig() }
    check(prefs.edit().clear().putBoolean("registeredForPush", true).commit())
    try {
        runOnMainSync {
            SharedConfig.pushTokenVersion = version
            val original = config(first)
            verify(!original.isRegisteredForPush, "legacy push flag")
            original.loginTime = 9512
            original.confirmPushRegistration(version)
        }
        runOnMainSync {
            val same = config(first)
            verify(same.isRegisteredForPush && !prefs.contains("registeredForPush"), "registration reload")
            verify(!config(first + 1).isRegisteredForPush, "different registration owner")
            same.loginTime++
            verify(!same.isRegisteredForPush, "different registration login")
            SharedConfig.pushTokenVersion = version + 1
            verify(!config(first).isRegisteredForPush, "different token version")
        }
    } finally {
        runOnMainSync {
            SharedConfig.pushTokenVersion = previous
            SharedConfig.saveConfig()
        }
        check(prefs.edit().clear().commit())
    }
}

/** A synthetic in-memory owner and a rejecting sender. Never install an account or issue a request. */
private fun Instrumentation.checkRefusedNotificationReplies(slot: Int, drain: () -> Unit) {
    val original = UserConfig.getInstance(slot)
    check(!original.isClientActivated)
    val owner = object : UserConfig(slot) {
        override fun isClientActivated() = true
        override fun getClientUserId() = 5_000_009_511L
        override fun saveConfig(withFile: Boolean) = error("Never persist the synthetic owner")
        init { loginTime = android.os.Process.myPid() }
    }
    val originalSender = SendMessagesHelper.getInstance(slot)
    val sender = object : SendMessagesHelper(slot) {
        val refused = mutableListOf<SendMessageParams>()
        override fun sendPreparedMessages(prepared: List<SendMessageParams>): Boolean {
            refused += prepared.single()
            return false
        }
        override fun sendMessage(params: SendMessageParams) = error("Unprotected reply send")
    }
    @Suppress("UNCHECKED_CAST")
    val owners = UserConfig::class.java.getDeclaredField("Instance").apply { isAccessible = true }.get(null) as Array<UserConfig?>
    @Suppress("UNCHECKED_CAST")
    val senders = SendMessagesHelper::class.java.getDeclaredField("Instance").apply { isAccessible = true }.get(null) as Array<SendMessagesHelper?>
    val account = DialogAccount(slot, owner.getClientUserId(), owner.loginTime)
    val drafts = targetContext.getSharedPreferences("expressive_chat_drafts", Context.MODE_PRIVATE)
    val store = ChatDraftStore(drafts)
    val missingUser = ChatKey(account, 95105L, 0)
    val missingChat = ChatKey(account, -95106L, 70)
    val known = ChatKey(account, 95107L, 0)
    val stale = ChatKey(account, 95108L, 0)
    fun receive(key: ChatKey) {
        val intent = Intent(targetContext, WearReplyReceiver::class.java).apply {
            ExpressiveEntryIntent.bindNotificationAction(this, slot, account.userId, account.loginTime, key.dialogId, key.topicId, 123)
            putExtra("dialog_id", key.dialogId)
            putExtra("max_id", 123)
            putExtra("topic_id", key.topicId)
        }
        val input = RemoteInput.Builder(NotificationsController.EXTRA_VOICE_REPLY).build()
        RemoteInput.addResultsToIntent(arrayOf(input), intent, Bundle().apply { putCharSequence(input.resultKey, "reply ${key.dialogId}") })
        WearReplyReceiver().onReceive(targetContext, intent)
    }
    val targets = listOf(missingUser, missingChat, known, stale)
    check(targets.all { store.lockedReplies(it).isEmpty() })
    try {
        runOnMainSync {
            MessagesController.getInstance(slot).putUser(TLRPC.TL_user().apply { id = known.dialogId; first_name = "Fixture" }, false)
            senders[slot] = sender
            owners[slot] = owner
            receive(missingUser)
            receive(missingChat)
            receive(known)
        }
        drain()
        for (target in targets.take(3)) {
            val kept = store.lockedReplies(target).single()
            check(kept.text == "reply ${target.dialogId}" && kept.replyId == 123 && kept.topicId == target.topicId)
        }
        val refused = sender.refused.single()
        check(refused.peer == known.dialogId && refused.sendMessageChatArguments.rejectPaidMessages && !refused.shouldClearDraft())
        runOnMainSync {
            receive(stale)
            owner.loginTime++
        }
        drain()
        check(store.lockedReplies(stale).isEmpty() && store.lockedReplies(stale.copy(account = account.copy(loginTime = owner.loginTime))).isEmpty())
        check(sender.refused.size == 1)
    } finally {
        runOnMainSync {
            owners[slot] = original
            senders[slot] = originalSender
            stopListening(sender, slot)
        }
        // Instrumentation may terminate immediately. Flush fixture removals before returning.
        val cleanup = drafts.edit()
        for (key in targets) store.lockedReplies(key).forEach { cleanup.remove(it.id) }
        check(cleanup.commit())
    }
}
