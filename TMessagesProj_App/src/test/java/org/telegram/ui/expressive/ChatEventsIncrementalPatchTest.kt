package org.telegram.ui.expressive

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.FileLoader
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.support.LongSparseIntArray
import org.telegram.tgnet.TLRPC
import java.io.File

class ChatEventsIncrementalPatchTest {

    private fun plainMessage(
        id: Int,
        dialogId: Long = -100L,
        date: Int = 1_700_000_000 + id,
        mine: Boolean = false,
        unread: Boolean = false,
        hasViews: Boolean = true,
        views: Int = 10,
        senderId: Long = 200L + (id % 5),
        text: String = "msg-$id",
        olderGap: Boolean = false,
        antiDeleted: Boolean = false
    ): CachedMessage {
        val tl = TLRPC.TL_message().apply {
            this.id = id
            this.dialog_id = dialogId
            this.date = date
            this.out = mine
            this.message = text
            this.flags = if (hasViews) TLRPC.MESSAGE_FLAG_HAS_VIEWS else 0
            this.views = if (hasViews) views else 0
            this.from_id = TLRPC.TL_peerUser().apply { user_id = senderId }
            this.peer_id = TLRPC.TL_peerChannel().apply { channel_id = -dialogId }
        }
        return cachedMessage(tl, id, date, mine, 0).copy(
            sender = "User $senderId",
            unread = unread,
            olderGap = olderGap,
            antiDeleted = antiDeleted
        )
    }

    private fun photoMessage(id: Int, volumeId: Long, localId: Int): Pair<CachedMessage, String> {
        val photoSize = TLRPC.TL_photoSize().apply {
            type = "x"
            w = 640
            h = 480
            location = TLRPC.TL_fileLocationToBeDeprecated().apply {
                this.volume_id = volumeId
                this.local_id = localId
                this.dc_id = 2
            }
        }
        val tl = TLRPC.TL_message().apply {
            this.id = id
            this.dialog_id = -100L
            this.date = 1_700_000_000 + id
            this.media = TLRPC.TL_messageMediaPhoto().apply {
                photo = TLRPC.TL_photo().apply {
                    this.id = volumeId
                    sizes.add(photoSize)
                }
            }
        }
        val fileName = FileLoader.getAttachFileName(photoSize)
        val row = cachedMessage(tl, id, tl.date, false, 0).copy(
            media = CachedMedia(MediaKind.Photo, "图片")
        )
        return row to fileName
    }

    private fun pollMessage(id: Int, pollId: Long): CachedMessage {
        val ans0 = TLRPC.TL_pollAnswer().apply {
            text = TLRPC.TL_textWithEntities().apply { text = "Option A" }
            option = byteArrayOf(0)
        }
        val ans1 = TLRPC.TL_pollAnswer().apply {
            text = TLRPC.TL_textWithEntities().apply { text = "Option B" }
            option = byteArrayOf(1)
        }
        val poll = TLRPC.TL_poll().apply {
            this.id = pollId
            question = TLRPC.TL_textWithEntities().apply { text = "Pick one?" }
            answers.add(ans0)
            answers.add(ans1)
        }
        val results = TLRPC.TL_pollResults().apply {
            flags = 2 or 4
            total_voters = 1
            results.add(TLRPC.TL_pollAnswerVoters().apply {
                option = byteArrayOf(0)
                voters = 1
                chosen = true
            })
        }
        val media = TLRPC.TL_messageMediaPoll().apply {
            this.poll = poll
            this.results = results
        }
        val tl = TLRPC.TL_message().apply {
            this.id = id
            this.dialog_id = -100L
            this.date = 1_700_000_000 + id
            this.media = media
        }
        return cachedMessage(tl, id, tl.date, false, 0).copy(media = buildPollMedia(media))
    }

    private fun reactionsWith(emoji: String, count: Int, chosen: Boolean = false): TLRPC.TL_messageReactions =
        TLRPC.TL_messageReactions().apply {
            results.add(TLRPC.TL_reactionCount().apply {
                this.reaction = TLRPC.TL_reactionEmoji().apply { emoticon = emoji }
                this.count = count
                this.chosen = chosen
            })
        }

    // ---- 1. classifyChatEvent filtering tests ----

    @Test
    fun classifyChatEvent_filtersTopicsDidLoadedByChatId() {
        val dialogId = -555L
        assertEquals(ChatEventKind.Reload, classifyChatEvent(NotificationCenter.topicsDidLoaded, arrayOf<Any?>(555L, false), dialogId))
        assertEquals(ChatEventKind.Ignore, classifyChatEvent(NotificationCenter.topicsDidLoaded, arrayOf<Any?>(999L, false), dialogId))
        // Private user dialog should ignore forum topicsDidLoaded for positive chatId.
        assertEquals(ChatEventKind.Ignore, classifyChatEvent(NotificationCenter.topicsDidLoaded, arrayOf<Any?>(555L, false), 555L))
        // Missing/null argument falls back to Reload.
        assertEquals(ChatEventKind.Reload, classifyChatEvent(NotificationCenter.topicsDidLoaded, emptyArray(), dialogId))
    }

    @Test
    fun classifyChatEvent_replacesGlobalDialogsNeedReloadWithScopedClearEvents() {
        val dialogId = -100L
        assertFalse(NotificationCenter.dialogsNeedReload in CHAT_OBSERVED_EVENTS)
        assertTrue(NotificationCenter.removeAllMessagesFromDialog in CHAT_OBSERVED_EVENTS)
        assertTrue(NotificationCenter.historyCleared in CHAT_OBSERVED_EVENTS)

        assertEquals(ChatEventKind.Ignore, classifyChatEvent(NotificationCenter.dialogsNeedReload, emptyArray(), dialogId))
        assertEquals(ChatEventKind.Reload, classifyChatEvent(NotificationCenter.removeAllMessagesFromDialog, arrayOf<Any?>(dialogId, false, null), dialogId))
        assertEquals(ChatEventKind.Ignore, classifyChatEvent(NotificationCenter.removeAllMessagesFromDialog, arrayOf<Any?>(-200L, false, null), dialogId))
        assertEquals(ChatEventKind.Reload, classifyChatEvent(NotificationCenter.removeAllMessagesFromDialog, emptyArray(), dialogId))

        assertEquals(ChatEventKind.Reload, classifyChatEvent(NotificationCenter.historyCleared, arrayOf<Any?>(dialogId, 42), dialogId))
        assertEquals(ChatEventKind.Ignore, classifyChatEvent(NotificationCenter.historyCleared, arrayOf<Any?>(-200L, 42), dialogId))
        assertEquals(ChatEventKind.Reload, classifyChatEvent(NotificationCenter.historyCleared, emptyArray(), dialogId))
    }

    @Test
    fun classifyChatEvent_scopesPollResultsAndMediaEventsToActiveWindow() {
        val dialogId = -100L
        val activePolls = setOf(777L)
        assertEquals(ChatEventKind.Reload, classifyChatEvent(NotificationCenter.didUpdatePollResults, arrayOf<Any?>(777L, null, null), dialogId, activePollIds = activePolls))
        assertEquals(ChatEventKind.Ignore, classifyChatEvent(NotificationCenter.didUpdatePollResults, arrayOf<Any?>(888L, null, null), dialogId, activePollIds = activePolls))
        assertEquals(ChatEventKind.Reload, classifyChatEvent(NotificationCenter.didUpdatePollResults, emptyArray(), dialogId, activePollIds = activePolls))

        val activeFiles = setOf("100_1.jpg", "2_999.mp4")
        assertEquals(ChatEventKind.Media, classifyChatEvent(NotificationCenter.fileLoaded, arrayOf<Any?>("100_1.jpg", null), dialogId, activeMediaFileNames = activeFiles))
        assertEquals(ChatEventKind.Ignore, classifyChatEvent(NotificationCenter.fileLoaded, arrayOf<Any?>("999_9.jpg", null), dialogId, activeMediaFileNames = activeFiles))
        assertEquals(ChatEventKind.Ignore, classifyChatEvent(NotificationCenter.fileLoadFailed, arrayOf<Any?>("other.png", 0), dialogId, activeMediaFileNames = activeFiles))
        assertEquals(ChatEventKind.Media, classifyChatEvent(NotificationCenter.fileLoadFailed, arrayOf<Any?>("2_999.mp4", 0), dialogId, activeMediaFileNames = activeFiles))
        // Missing/blank filename falls back to Media remap.
        assertEquals(ChatEventKind.Media, classifyChatEvent(NotificationCenter.fileLoaded, emptyArray(), dialogId, activeMediaFileNames = activeFiles))
    }

    @Test
    fun classifyChatEvent_narrowsUpdateInterfacesSoPeerUpdatesDoNotTriggerSqlReload() {
        val dialogId = -100L
        assertEquals(ChatEventKind.PeerInfo, classifyChatEvent(NotificationCenter.updateInterfaces, arrayOf(MessagesController.UPDATE_MASK_NAME), dialogId))
        assertEquals(ChatEventKind.PeerInfo, classifyChatEvent(NotificationCenter.updateInterfaces, arrayOf(MessagesController.UPDATE_MASK_AVATAR), dialogId))
        assertEquals(ChatEventKind.PeerInfo, classifyChatEvent(NotificationCenter.updateInterfaces, arrayOf(MessagesController.UPDATE_MASK_CHAT_NAME), dialogId))
        assertEquals(ChatEventKind.Reload, classifyChatEvent(NotificationCenter.updateInterfaces, arrayOf(MessagesController.UPDATE_MASK_SEND_STATE), dialogId))
        assertEquals(ChatEventKind.Reload, classifyChatEvent(NotificationCenter.updateInterfaces, arrayOf(MessagesController.UPDATE_MASK_REACTIONS_READ), dialogId))
        assertEquals(ChatEventKind.Ignore, classifyChatEvent(NotificationCenter.updateInterfaces, arrayOf(MessagesController.UPDATE_MASK_STATUS), dialogId))
    }

    @Test
    fun extractChatPatch_returnsNullForStructuralEventsOrMissingArguments() {
        val dialogId = -100L
        // Structural events stay on full refreshLocked.
        assertNull(extractChatPatch(NotificationCenter.messagesDeleted, arrayOf<Any?>(arrayListOf(1), 100L), dialogId))
        assertNull(extractChatPatch(NotificationCenter.removeAllMessagesFromDialog, arrayOf<Any?>(dialogId, false, null), dialogId))
        assertNull(extractChatPatch(NotificationCenter.historyCleared, arrayOf<Any?>(dialogId, 10), dialogId))
        assertNull(extractChatPatch(NotificationCenter.adFilterChanged, emptyArray(), dialogId))
        assertNull(extractChatPatch(NotificationCenter.adFreeSettingsChanged, emptyArray(), dialogId))

        // Missing/null args fall back to reload (null patch).
        assertNull(extractChatPatch(NotificationCenter.didUpdateReactions, arrayOf<Any?>(dialogId), dialogId))
        assertNull(extractChatPatch(NotificationCenter.didUpdateMessagesViews, emptyArray(), dialogId))
        assertNull(extractChatPatch(NotificationCenter.didUpdatePollResults, emptyArray(), dialogId))
        assertNull(extractChatPatch(NotificationCenter.replaceMessagesObjects, arrayOf<Any?>(dialogId, null), dialogId))
        assertNull(extractChatPatch(NotificationCenter.updateMessageMedia, arrayOf<Any?>(null), dialogId))
        assertNull(extractChatPatch(NotificationCenter.didReceivedWebpages, emptyArray(), dialogId))

        // Valid arguments produce typed patches.
        val rPatch = extractChatPatch(NotificationCenter.didUpdateReactions, arrayOf<Any?>(dialogId, 5, reactionsWith("👍", 3)), dialogId)
        assertTrue(rPatch is ChatEventPatch.Reactions && rPatch.messageId == 5)
        val outbox = LongSparseIntArray().apply { put(dialogId, 20) }
        val readPatch = extractChatPatch(NotificationCenter.messagesRead, arrayOf<Any?>(null, outbox), dialogId)
        assertEquals(ChatEventPatch.MessagesRead(20), readPatch)
        val threadPatch = extractChatPatch(NotificationCenter.threadMessagesRead, arrayOf<Any?>(dialogId, 7, 10, 15), dialogId)
        assertEquals(ChatEventPatch.ThreadMessagesRead(7, 15), threadPatch)
    }

    // ---- 2. CachedHistory incremental patch & identity preservation tests ----

    @Test
    fun cachedHistory_incrementalPatchesUpdateOnlyTargetAndPreserveUntouchedIdentity() = runBlocking {
        val m1 = plainMessage(1, mine = true, unread = true)
        val m2 = plainMessage(2, mine = true, unread = true, olderGap = true)
        val m3 = pollMessage(3, pollId = 9001L)
        val m4 = plainMessage(4, antiDeleted = true)
        val initial = listOf(m4, m3, m2, m1)

        var fullReadCount = 0
        var byIdReads = mutableListOf<Set<Int>>()
        val dbRows = LinkedHashMap(initial.associateBy { it.id })

        val history = CachedHistory(
            read = {
                fullReadCount++
                initial
            },
            exists = { false },
            readByIds = { ids ->
                byIdReads.add(ids)
                ids.mapNotNull { dbRows[it] }
            },
            topicId = 7L
        )
        history.open()
        assertEquals(1, fullReadCount)
        val snap0 = history.messages

        // 1) patchReactions on id=4 -> 0 SQLite reads, only index 0 replaced.
        history.patchReactions(4, reactionsWith("🔥", 2, chosen = true))
        assertEquals(1, fullReadCount)
        assertTrue(byIdReads.isEmpty())
        assertEquals(listOf(MessageReactionChip("🔥", 2, chosen = true)), history.messages[0].reactions)
        assertSame(snap0[1], history.messages[1])
        assertSame(snap0[2], history.messages[2])
        assertSame(snap0[3], history.messages[3])

        // 2) patchMessageViews on id=2 -> 0 SQLite reads, only id=2 replaced.
        val snap1 = history.messages
        val replies = TLRPC.TL_messageReplies().apply {
            comments = true
            channel_id = 321L
            this.replies = 8
        }
        history.patchMessageViews(mapOf(2 to 99), mapOf(2 to 4), mapOf(2 to replies))
        assertEquals(1, fullReadCount)
        assertTrue(byIdReads.isEmpty())
        assertSame(snap1[0], history.messages[0])
        assertSame(snap1[1], history.messages[1])
        assertEquals(99, history.messages[2].views)
        assertTrue(history.messages[2].hasComments)
        assertEquals(8, history.messages[2].commentsCount)
        assertEquals(-321L, history.messages[2].commentsChannelId)
        assertSame(snap1[3], history.messages[3])

        // 3) patchPollResults on pollId=9001L (min=true preserves chosen=true) -> 0 SQLite reads.
        val snap2 = history.messages
        val newResults = TLRPC.TL_pollResults().apply {
            flags = 2 or 4
            min = true
            total_voters = 5
            results.add(TLRPC.TL_pollAnswerVoters().apply { option = byteArrayOf(0); voters = 2; chosen = false })
            results.add(TLRPC.TL_pollAnswerVoters().apply { option = byteArrayOf(1); voters = 3; chosen = false })
        }
        history.patchPollResults(9001L, null, newResults)
        assertEquals(1, fullReadCount)
        assertSame(snap2[0], history.messages[0])
        assertEquals(5, history.messages[1].media?.poll?.totalVoters)
        assertTrue(history.messages[1].media?.poll?.options?.get(0)?.chosen == true)
        assertSame(snap2[2], history.messages[2])
        assertSame(snap2[3], history.messages[3])

        // 4) patchThreadMessagesRead: wrong topicId ignored; matching topicId marks id=1 read, leaves id=2 unread.
        val snap3 = history.messages
        history.patchThreadMessagesRead(topMsgId = 999, readOutboxMaxId = 2)
        assertSame(snap3, history.messages)
        history.patchThreadMessagesRead(topMsgId = 7, readOutboxMaxId = 1)
        assertSame(snap3[0], history.messages[0])
        assertSame(snap3[1], history.messages[1])
        assertSame(snap3[2], history.messages[2])
        assertTrue(history.messages[2].unread)
        assertFalse(history.messages[3].unread)

        // 5) patchReplacedMessages on id=2 -> reads ONLY {2}, preserves olderGap=true and untouched identity.
        val snap4 = history.messages
        dbRows[2] = plainMessage(2, mine = true, unread = true, text = "edited-2", olderGap = false)
        history.patchReplacedMessages(setOf(2, 9999))
        assertEquals(listOf(setOf(2)), byIdReads)
        assertEquals("edited-2", history.messages[2].text)
        assertTrue("olderGap must be preserved on incremental patch", history.messages[2].olderGap)
        assertSame(snap4[0], history.messages[0])
        assertSame(snap4[1], history.messages[1])
        assertSame(snap4[3], history.messages[3])

        // 6) patchWebpages on id=4 -> reads ONLY {4}, preserves antiDeleted=true.
        val snap5 = history.messages
        dbRows[4] = plainMessage(4, text = "with-webpage", antiDeleted = false)
        history.patchWebpages(setOf(4))
        assertEquals(setOf(4), byIdReads.last())
        assertEquals("with-webpage", history.messages[0].text)
        assertTrue("antiDeleted must be preserved on incremental patch", history.messages[0].antiDeleted)
        assertSame(snap5[1], history.messages[1])
        assertSame(snap5[2], history.messages[2])
        assertSame(snap5[3], history.messages[3])
    }

    @Test
    fun cachedHistory_remapMediaRunsOnlyForMatchingFilenames() = runBlocking {
        val (p1, file1) = photoMessage(1, 1001L, 1)
        val (p2, file2) = photoMessage(2, 1002L, 2)
        val textMsg = plainMessage(3)
        val initial = listOf(textMsg, p2, p1)

        val resolvedIds = mutableListOf<Int>()
        val history = CachedHistory(
            read = { initial },
            resolveMedia = { msg, _ ->
                resolvedIds.add(msg.id)
                CachedMedia(MediaKind.Photo, "图片", file = File("/tmp/downloaded_${msg.id}.jpg"))
            }
        )
        history.open()
        val snap0 = history.messages
        assertEquals(setOf(file1, file2), history.activeMediaFileNames())

        // Non-matching filename -> 0 resolveMedia calls, list reference unchanged.
        history.remapMedia(0, setOf("9999_99.jpg"))
        assertTrue(resolvedIds.isEmpty())
        assertSame(snap0, history.messages)

        // Matching file1 only -> resolveMedia called ONLY for id=1, untouched rows preserve ===.
        history.remapMedia(0, setOf(file1))
        assertEquals(listOf(1), resolvedIds)
        assertSame(snap0[0], history.messages[0])
        assertSame(snap0[1], history.messages[1])
        assertEquals(File("/tmp/downloaded_1.jpg"), history.messages[2].media?.file)
    }

    @Test
    fun cachedHistory_refreshPeersUpdatesOnlyChangedSendersWithZeroSqlReads() = runBlocking {
        val m1 = plainMessage(1, senderId = 10L)
        val m2 = plainMessage(2, senderId = 20L)
        var sqlReads = 0
        var renamed = false
        val history = CachedHistory(
            read = {
                sqlReads++
                listOf(m2, m1)
            },
            exists = { false },
            enrichMessage = { row, _ ->
                if (renamed && row.senderId == 10L) row.copy(sender = "Alice Renamed") else row
            }
        )
        history.open()
        assertEquals(1, sqlReads)
        val snap0 = history.messages

        // Unrelated peer update -> 0 SQL reads, list unchanged.
        history.refreshPeers(0)
        assertEquals(1, sqlReads)
        assertSame(snap0, history.messages)

        // Loaded sender renamed -> 0 SQL reads, only m1 replaced, m2 preserves ===.
        renamed = true
        history.refreshPeers(0)
        assertEquals(1, sqlReads)
        assertSame(snap0[0], history.messages[0])
        assertEquals("Alice Renamed", history.messages[1].sender)
    }

    // ---- 3. 500-message regression & benchmark test ----

    @Test
    fun regression500Messages_unrelatedNotificationsAndSingleMessageUpdatesAreO1() = runBlocking {
        val dialogId = -500L
        val totalMessages = 500
        // Newest-first storage: id 500 down to 1.
        val store = LinkedHashMap<Int, CachedMessage>(totalMessages)
        for (id in totalMessages downTo 1) {
            store[id] = plainMessage(id, dialogId = dialogId)
        }
        val orderedAll = store.values.toList()

        var sqliteRowsRead = 0
        var mediaRemaps = 0

        fun queryStore(query: CacheQuery): List<CachedMessage> {
            val filtered = orderedAll.filter { row ->
                val beforeOk = query.before == null ||
                    row.date < query.before.date ||
                    (row.date == query.before.date && (if (query.inclusive) row.id <= query.before.id else row.id < query.before.id))
                val afterOk = query.after == null ||
                    row.date > query.after.date ||
                    (row.date == query.after.date && (if (query.inclusive) row.id >= query.after.id else row.id > query.after.id))
                beforeOk && afterOk
            }
            val page = if (query.limit != null) filtered.take(query.limit) else filtered
            sqliteRowsRead += page.size
            return page
        }

        val history = CachedHistory(
            read = { query -> queryStore(query) },
            exists = { query ->
                val before = query.before
                val after = query.after
                orderedAll.any { row ->
                    val beforeOk = before == null || row.date < before.date || (row.date == before.date && row.id < before.id)
                    val afterOk = after == null || row.date > after.date || (row.date == after.date && row.id > after.id)
                    beforeOk && afterOk
                }
            },
            readByIds = { ids ->
                ids.mapNotNull { store[it] }.also { sqliteRowsRead += it.size }
            },
            resolveMedia = { _, _ ->
                mediaRemaps++
                null
            }
        )

        // Load all 500 messages (5 pages of 100).
        history.open()
        repeat(4) { history.older() }
        assertEquals(totalMessages, history.messages.size)

        // Reset counters after initial load.
        sqliteRowsRead = 0
        mediaRemaps = 0
        val beforeEvents = history.messages

        // Dispatch 10 unrelated notifications through classifyChatEvent + extractChatPatch.
        val activePolls = history.activePollIds()
        val activeFiles = history.activeMediaFileNames()
        val unrelatedEvents: List<Pair<Int, Array<Any?>>> = listOf(
            NotificationCenter.topicsDidLoaded to arrayOf(999L, false),
            NotificationCenter.dialogsNeedReload to emptyArray(),
            NotificationCenter.removeAllMessagesFromDialog to arrayOf(-999L, false, null),
            NotificationCenter.historyCleared to arrayOf(-999L, 12),
            NotificationCenter.didUpdatePollResults to arrayOf(123456L, null, null),
            NotificationCenter.fileLoaded to arrayOf("unrelated_1.jpg", null),
            NotificationCenter.fileLoadFailed to arrayOf("unrelated_2.mp4", 0),
            NotificationCenter.didUpdateReactions to arrayOf(-999L, 250, reactionsWith("👍", 1)),
            NotificationCenter.replaceMessagesObjects to arrayOf(-999L, arrayListOf(TLRPC.TL_message().apply { id = 250 })),
            NotificationCenter.didReceivedWebpages to arrayOf(arrayListOf(TLRPC.TL_message().apply { id = 250; dialog_id = -999L }))
        )
        for ((eventId, args) in unrelatedEvents) {
            val kind = classifyChatEvent(eventId, args, dialogId, activePollIds = activePolls, activeMediaFileNames = activeFiles)
            assertEquals("Unrelated event $eventId must be ignored", ChatEventKind.Ignore, kind)
        }
        assertEquals(0, sqliteRowsRead)
        assertEquals(0, mediaRemaps)
        assertSame(beforeEvents, history.messages)

        // Dispatch 5 single-message reaction or view updates on distinct loaded IDs.
        val affectedIds = setOf(50, 150, 250, 350, 450)
        history.applyPatch(ChatEventPatch.Reactions(50, reactionsWith("❤️", 1)), 0)
        history.applyPatch(ChatEventPatch.Reactions(150, reactionsWith("🔥", 3)), 0)
        history.applyPatch(ChatEventPatch.Views(mapOf(250 to 500), emptyMap(), emptyMap()), 0)
        history.applyPatch(ChatEventPatch.Views(mapOf(350 to 600), emptyMap(), emptyMap()), 0)
        history.applyPatch(ChatEventPatch.Reactions(450, reactionsWith("🎉", 7)), 0)

        // Total SQLite rows read must not exceed affected row count (in fact 0 for in-memory reaction/view patches).
        assertTrue("SQLite rows read ($sqliteRowsRead) exceeded affected count (${affectedIds.size})", sqliteRowsRead <= affectedIds.size)
        assertEquals(0, sqliteRowsRead)
        assertEquals(0, mediaRemaps)

        // Every untouched row must preserve exact object identity (===).
        val afterPatches = history.messages
        assertEquals(totalMessages, afterPatches.size)
        for (i in 0 until totalMessages) {
            val id = beforeEvents[i].id
            if (id in affectedIds) {
                assertTrue("Affected row $id should be updated", afterPatches[i] !== beforeEvents[i])
            } else {
                assertSame("Untouched row $id must keep === identity", beforeEvents[i], afterPatches[i])
            }
        }

        // Targeted SQLite patch (replaceMessagesObjects) reads exactly 1 row out of 500.
        val targetReplaceId = 200
        store[targetReplaceId] = plainMessage(targetReplaceId, dialogId = dialogId, text = "edited-200")
        history.patchReplacedMessages(setOf(targetReplaceId))
        assertEquals(1, sqliteRowsRead)
        assertEquals("edited-200", history.messages.first { it.id == targetReplaceId }.text)

        // Verify before (full refresh) vs after (incremental patch) SQLite row-read drop > 80%.
        sqliteRowsRead = 0
        history.refresh()
        val baselineRows = sqliteRowsRead
        assertEquals(totalMessages, baselineRows)
        sqliteRowsRead = 0
        history.patchReplacedMessages(setOf(targetReplaceId))
        val incrementalRows = sqliteRowsRead
        assertEquals(1, incrementalRows)
        assertTrue("Expected >80% reduction in SQLite row reads ($baselineRows -> $incrementalRows)", incrementalRows * 5 < baselineRows)
    }
}
