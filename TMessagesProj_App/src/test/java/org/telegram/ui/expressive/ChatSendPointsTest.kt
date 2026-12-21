package org.telegram.ui.expressive

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.telegram.tgnet.TLRPC

class ChatSendPointsTest {
    private fun business(
        state: ChatPermissions,
        textReason: String? = null,
        media: (MediaKind) -> String? = { null }
    ) = ChatBusiness(
        readDraft = { error("Unexpected draft access") }, permission = { textReason },
        send = { _, _, _ -> error("Unexpected composer send") }, retry = { error("Unexpected retry") },
        clearNativeDraft = { error("Unexpected draft clear") }, mediaPermission = media, permissionState = state
    )

    @Test fun openPollAndBotStartRecheckOnTheTapIncludingAfterReconnect() = runBlocking {
        val state = ChatPermissions({ true }, initialReady = true) {}
        val kinds = mutableListOf<MediaKind>()
        var denial: String? = null
        val sender = business(state, "禁止文字") { kinds += it; denial }
        val bot = ChatKey(DialogAccount(0, 101, 42), 300L)
        fun confirm() = checkPollSubmission(sender, "编辑") { "编辑" }
        suspend fun blocked(reason: String) {
            assertEquals(reason, runCatching { confirm() }.exceptionOrNull()?.message)
            for (param in listOf(null, "  ", "invite")) {
                assertEquals(reason, runCatching { nativeSendBotStart(bot, param, sender) }.exceptionOrNull()?.message)
            }
        }
        confirm()
        state.onConnection(true, false)
        blocked(CHAT_PERMISSION_WAITING)
        state.onConnection(true, true)
        blocked(CHAT_PERMISSION_CHECKING)
        state.load()
        assertEquals(listOf(MediaKind.Poll), kinds)
        assertEquals("禁止文字", runCatching { nativeSendBotStart(bot, null, sender) }.exceptionOrNull()?.message)
        denial = "禁止投票"
        assertEquals(denial, runCatching { confirm() }.exceptionOrNull()?.message)
        denial = null
        assertThrows(NotSubmitted::class.java) { checkPollSubmission(sender, "编辑") { "其他身份" } }
        confirm()
        assertEquals(List(4) { MediaKind.Poll }, kinds)
    }

    @Test fun stickerAndGifLookupAndDelayedHandoffBothUseLivePermissions() = runBlocking {
        for (kind in listOf(MediaKind.Sticker, MediaKind.Gif)) {
            var current = true
            val state = ChatPermissions({ current }, initialReady = true) {}
            val reply = CompletableDeferred<Int>()
            val submitted = mutableListOf<Int>()
            var allowed: (() -> Boolean)? = null
            suspend fun tap() = sendPanelDocument(kind, {
                assertEquals(kind, it)
                if (state.readyForSubmission) null else state.sendRestriction() ?: CHAT_PERMISSION_CHECKING
            }, { reply.await() }) { id, stillAllowed ->
                submitted += id
                allowed = stillAllowed
            }
            val pending = async(start = CoroutineStart.UNDISPATCHED) { runCatching { tap() }.exceptionOrNull() }
            state.onConnection(true, false)
            state.onConnection(true, true)
            reply.complete(17)
            assertEquals(CHAT_PERMISSION_CHECKING, pending.await()?.message)
            state.load()
            assertTrue(submitted.isEmpty())
            tap()
            assertEquals(listOf(17), submitted)
            assertTrue(checkNotNull(allowed).invoke())
            state.close()
            assertNotNull(state.sendRestriction())
            assertTrue(checkNotNull(allowed).invoke())
            current = false
            assertFalse(checkNotNull(allowed).invoke())
        }
    }

    @Test fun panelAcknowledgesOnlyTheActualOutgoingQueueAndRevokesLateWork() = runBlocking {
        for (accept in listOf(true, false)) {
            var current = true
            lateinit var canQueue: () -> Boolean
            lateinit var complete: (Boolean) -> Unit
            val work = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { awaitPanelEnqueue({ current }) { check, result -> canQueue = check; complete = result } }
            }
            assertTrue(canQueue())
            assertFalse(work.isCompleted)
            current = accept
            complete(canQueue())
            val result = work.await()
            assertEquals(accept, result.isSuccess)
            if (!accept) assertTrue(result.exceptionOrNull() is NotSubmitted)
            assertFalse(canQueue())
        }
        lateinit var late: () -> Boolean
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitPanelEnqueue({ true }) { current, _ -> late = current }
        }
        job.cancelAndJoin()
        assertFalse(late())
    }

    @Test fun cancelledReplyLookupCannotFallThroughToASend() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        var sent = false
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            sendPanelDocument(MediaKind.Gif, { null }, {
                withContext(NonCancellable) { ready.await() }
            }) { _, _ -> sent = true }
        }
        job.cancel()
        ready.complete(Unit)
        job.join()
        assertFalse(sent)
    }

    @Test fun scheduledSendChecksTheWholeSelectionAfterReloadAndNeverResumesAutomatically() = runBlocking {
        val state = ChatPermissions({ true }, initialReady = true) {}
        val sender = business(state, "禁止文字") { if (it == MediaKind.Document) "禁止文件" else null }
        val photo = TLRPC.TL_message().apply { id = 7; media = TLRPC.TL_messageMediaPhoto() }
        val file = TLRPC.TL_message().apply { id = 8; media = TLRPC.TL_messageMediaDocument() }
        val text = TLRPC.TL_message().apply { id = 9 }
        val rows = mapScheduledTlMessages(listOf(photo, file, text)).associateBy { it.id }
        val submitted = mutableListOf<List<Int>>()
        var reads = 0
        suspend fun tap(ids: List<Int>, vararg found: TLRPC.Message) = runCatching {
            sendScheduledNow(ids.map { rows.getValue(it) }, sender, {
                if (++reads == 1) state.onConnection(true, false)
                found.toList()
            }) { submitted.add(it) }
        }
        assertEquals(CHAT_PERMISSION_WAITING, tap(listOf(7), photo).exceptionOrNull()?.message)
        state.onConnection(true, true)
        assertEquals(CHAT_PERMISSION_CHECKING, tap(listOf(7), photo).exceptionOrNull()?.message)
        assertEquals(1, reads)
        state.load()
        assertEquals(ScheduledSendResult.Changed, tap(listOf(7), file).getOrThrow())
        assertEquals(ScheduledSendResult.Changed, tap(listOf(7, 8), photo).getOrThrow())
        assertEquals(ScheduledSendResult.Changed, tap(listOf(7, 8), photo, photo).getOrThrow())
        assertEquals("禁止文件", tap(listOf(7, 8), photo, file).exceptionOrNull()?.message)
        assertEquals("禁止文字", tap(listOf(9), text).exceptionOrNull()?.message)
        assertTrue(submitted.isEmpty())
        assertEquals(ScheduledSendResult.Sent, tap(listOf(7, 7), photo).getOrThrow())
        assertEquals(listOf(listOf(7)), submitted)
    }

    @Test fun scheduledRereadCannotSurviveAReconnectOrANewerQueue() = runBlocking {
        val state = ChatPermissions({ true }, initialReady = true) {}
        val sender = business(state)
        val message = TLRPC.TL_message().apply { id = 17; message = "原文" }
        val clicked = mapScheduledTlMessages(listOf(message))
        var version = 0
        suspend fun tap(during: suspend () -> Unit): ScheduledSendResult {
            val start = version
            return sendScheduledNow(clicked, sender, { during(); listOf(message) }, { start == version }) {
                error("Stale send")
            }
        }
        assertEquals(ScheduledSendResult.Changed, tap {
            state.onConnection(true, false)
            state.onConnection(true, true)
            state.load()
        })
        assertTrue(state.ready)
        assertEquals(ScheduledSendResult.Changed, tap { version++ })
    }

    @Test fun scheduledSendRequiresANewTapForChangedContentEvenWithTheSameIds() = runBlocking {
        val sender = business(ChatPermissions({ true }, initialReady = true) {})
        fun photo() = TLRPC.TL_message().apply {
            id = 17; date = 1000; edit_date = 600; message = "链接正文"
            media = TLRPC.TL_messageMediaPhoto().apply { photo = TLRPC.TL_photo().apply { id = 101 } }
            entities.add(TLRPC.TL_messageEntityTextUrl().apply { offset = 0; length = 2; url = "https://example.org/a" })
        }
        val file = TLRPC.TL_message().apply {
            id = 18; date = 2000
            media = TLRPC.TL_messageMediaDocument().apply { document = TLRPC.TL_document().apply { id = 201 } }
        }
        val shown = photo()
        val clicked = mapScheduledTlMessages(listOf(shown, file))
        val submitted = mutableListOf<List<Int>>()
        suspend fun tap(items: List<ScheduledMessageItem>, read: suspend () -> List<TLRPC.Message>) =
            sendScheduledNow(items, sender, { ids ->
                assertEquals(listOf(17, 18), ids)
                read()
            }) { submitted.add(it) }
        val failure = runCatching { tap(clicked) { error("核对失败") } }.exceptionOrNull()
        assertEquals("核对失败", failure?.message)
        val cancelled = runCatching { tap(clicked) { throw CancellationException() } }.exceptionOrNull()
        assertTrue(cancelled is CancellationException)
        val changes = listOf<TLRPC.TL_message.() -> Unit>(
            { message = "新的说明" }, { message = "链接正文 " }, { date++ }, { edit_date++ }, { schedule_repeat_period++ },
            { media.photo.id++ }, { media.spoiler = true }, { media = TLRPC.TL_messageMediaDocument() },
            { entities[0].url = "https://example.org/b" }, { entities[0].offset++ }, { entities[0].length++ },
            { entities[0] = TLRPC.TL_messageEntityBold().apply { offset = 0; length = 2 } }
        )
        changes.forEach { change ->
            assertEquals(ScheduledSendResult.Changed, tap(clicked) { listOf(file, photo().apply(change)) })
        }
        // The original objects can be mutated in place. Neither that nor a queue refresh authorizes a send.
        file.media.document.id++
        assertEquals(ScheduledSendResult.Changed, tap(clicked) { listOf(shown, file) })
        file.media.document.id--
        shown.entities[0].url = "https://example.org/new"
        assertEquals(ScheduledSendResult.Changed, tap(clicked) { listOf(shown, file) })
        val refreshed = mapScheduledTlMessages(listOf(shown, file))
        assertEquals(clicked.map { it.preview }, refreshed.map { it.preview })
        assertTrue(submitted.isEmpty())
        val reread = photo().apply {
            entities[0].url = "https://example.org/new"
            media.photo.file_reference = byteArrayOf(5, 6)
        }
        assertEquals(ScheduledSendResult.Sent, tap(refreshed) { listOf(file, reread) })
        assertEquals(listOf(listOf(17, 18)), submitted)
    }

    @Test fun mediaChecksUseThePayloadAndIgnoreInlineTextPreviews() {
        fun kind(vararg attrs: TLRPC.DocumentAttribute) = scheduledSendKind(TLRPC.TL_messageMediaDocument().apply {
            document = TLRPC.TL_document().apply { attributes.addAll(attrs.toList()) }
        })
        assertEquals(MediaKind.Sticker, kind(TLRPC.TL_documentAttributeVideo(), TLRPC.TL_documentAttributeSticker()))
        assertEquals(MediaKind.Gif, kind(TLRPC.TL_documentAttributeVideo(), TLRPC.TL_documentAttributeAnimated()))
        assertEquals(MediaKind.Gif, scheduledSendKind(TLRPC.TL_messageMediaDocument().apply {
            document = TLRPC.TL_document().apply { mime_type = "image/gif" }
        }))
        assertEquals(MediaKind.Voice, kind(TLRPC.TL_documentAttributeAudio().apply { voice = true }))
        assertEquals(MediaKind.Audio, kind(TLRPC.TL_documentAttributeAudio()))
        assertEquals(MediaKind.Poll, scheduledSendKind(TLRPC.TL_messageMediaPoll()))
        val result = TLRPC.TL_botInlineMediaResult().apply {
            type = "photo"
            send_message = TLRPC.TL_botInlineMessageText()
        }
        assertNull(inlineResultSendKind(result))
        result.send_message = TLRPC.TL_botInlineMessageMediaAuto()
        assertEquals(MediaKind.Photo, inlineResultSendKind(result))
        result.type = "mpeg4_gif"
        assertEquals(MediaKind.Gif, inlineResultSendKind(result))
    }
}
