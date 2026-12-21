package org.telegram.ui.expressive

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.telegram.messenger.DialogObject
import org.telegram.messenger.SendMessagesHelper.SendMessageParams
import java.io.File

class DailyDriverReliabilityTest {
    private val account = DialogAccount(0, 101, 42)
    private val club = ChatSelection(account, -2001, "读书会", PeerKind.Group)
    private val original = ChatSelection(account, 301, "同事")
    private fun share(token: Long) = ExpressiveDestination.ShareSheet(ExpressivePendingShare("说明", emptyList(), "text/plain", token = token))

    @Test fun reviewRetainsOnlyTheUnattemptedSuffixAndNeverLosesLaterTyping() {
        val files = (0..3).map { DraftAttachment("path$it", "$it.png", "image/png", MediaKind.Photo, 1) }
        val draft = LocalChatDraft("原说明", replyId = 7, submission = "token", nextText = "第二条").withAttachments(files)
        for (count in 0..files.size) for (ack in 0..count) {
            val entries = files.indices.map { i -> DispatchEntry(i, localId = if (i < count) -1-i else 0,
                serverId = if (i < ack) 41+i else 0) }
            val next = draft.afterDispatchReview(entries)
            assertEquals(files.drop(count), next.allAttachments)
            assertEquals(if (count == 0) "原说明\n第二条" else "第二条", next.composerText)
            assertEquals(if (count == 0) 7 else 0, next.replyId)
            assertTrue(next.submission.isEmpty() && next.nextText.isEmpty())
        }
    }

    @Test fun receiptsBelongToTheExactSubmissionAndDialogIncludingSecretChats() {
        val normal = ChatKey(account, -144L)
        val secret = ChatKey(account, DialogObject.makeEncryptedDialogId(88))
        fun ack(key: ChatKey, server: Int, dialog: Long = key.dialogId, random: Long = 5L, token: String = "token"): Int? {
            val message = org.telegram.tgnet.TLRPC.TL_message().apply {
                random_id = random
                params = hashMapOf("expressive_submission" to token)
            }
            return matchingReceipt(key, "token", -7, 5L, arrayOf(-7, server, message, dialog))
        }
        assertEquals(35, ack(normal, 35))
        assertNull(ack(normal, 35, dialog = -145))
        assertNull(ack(normal, 35, random = 8L))
        assertNull(ack(normal, 35, token = "other"))
        assertNull(ack(normal, -7))
        assertEquals(-7, ack(secret, -7))
        assertNull(ack(secret, -8))
        assertNull(ack(secret, 35))
    }

    @Test fun replacedShareStopsBeforeThisTargetAndAllLaterTargets() = runBlocking {
        val sheet = share(1)
        val nav = ExpressiveNavState().apply { push(sheet) }
        sheet.session.targets.addAll(listOf(original, club))
        var calls = 0
        val sent = sheet.session.send(validate = { nav.pop(); nav.push(share(2)) },
            submit = { calls++; true }, current = { nav.current === sheet })
        assertFalse(sent)
        assertEquals(0, calls)
        assertTrue(sheet.session.results.isEmpty())
    }

    @Test fun staleInputDuringFailureKeepsTheRestoredPrefixAndClearsTheSyncFlag() {
        val sent = LocalChatDraft("A", replyId = 9, synced = true, submission = "token", nextText = "B")
        val recovered = composerEdit(sent.resumeAfterFailure(), sent.withComposerText("BC"))
        assertEquals(LocalChatDraft("A\nBC", replyId = 9), recovered)
        val business = ChatBusiness({ NativeDraft() }, { null }, { _, _, _ -> }, {}, syncNativeDraft = { _, _ -> })
        assertNull(business.newerDraft(recovered))
    }

    @Test fun secretChatRejectsSchedulingAndBotLookupsBeforeAnyControllerAccess() = runBlocking {
        val key = ChatKey(account, DialogObject.makeEncryptedDialogId(12))
        assertNull(nativeScheduledMessagesProvider(key))
        assertTrue(loadInlineBotResults(key, "gif", "私人内容").isEmpty())
        assertThrows(NotSubmitted::class.java) {
            textSendParams(key, LocalChatDraft("不要立即发出"), null, null, "token", SendOptions(scheduleDate = 9))
        }
        Unit
    }

    @Test fun aFinishedShareNeverReappearsOnBack() {
        for (start in listOf(null, original, club)) {
            val nav = ExpressiveNavState()
            start?.let { nav.openChat(it) }
            nav.push(share(42))
            assertTrue(nav.finishShare(42, club))
            assertEquals(club, (nav.current as ExpressiveDestination.Chat).selection)
            assertTrue(nav.pop())
            assertTrue(nav.backStack.none { it is ExpressiveDestination.ShareSheet })
            if (start == original) assertEquals(original, (nav.current as ExpressiveDestination.Chat).selection)
            else assertEquals(ExpressiveDestination.Home, nav.current)
        }
    }

    @Test fun aStalePickerCannotReplaceAPendingSubmission() {
        val pending = LocalChatDraft("已提交", submission = "sending", nextText = "下一条")
        val file = DraftAttachment("file", "file", "text/plain", MediaKind.Document, 1)
        assertEquals(pending, composerEdit(pending, LocalChatDraft("已提交").withAttachments(listOf(file))))
    }

    @Test fun aNewSheetIsImmuneToOldCompletionAndCancellation() {
        val nav = ExpressiveNavState()
        val newer = share(73)
        nav.push(newer)
        assertFalse(nav.finishShare(42, original))
        assertFalse(nav.finishShare(42))
        assertSame(newer, nav.current)
        assertTrue(nav.finishShare(73, club.copy(initialTopicId = 6)))
        assertFalse(nav.finishShare(73, club))
        assertEquals(6L, (nav.current as ExpressiveDestination.Chat).selection.initialTopicId)
    }

    @Test fun notificationShareAndForwardDefaultToKeepingDraftsEvenForIdenticalText() {
        val reply = SendMessageParams.of("原稿", 301L, null, null, null, true, null, null, null, true, 0, 0, null, false)
        for (params in listOf(reply, SendMessageParams.of("原稿", 301L))) {
            assertFalse(params.shouldClearDraft())
            params.params = hashMapOf("expressive_submission" to "copied")
            assertFalse(params.shouldClearDraft())
            params.consumeMatchingDraft = true
            assertTrue(params.shouldClearDraft())
            params.params["expressive_keep_draft"] = "1"
            assertFalse(params.shouldClearDraft())
        }
    }

    @Test fun cloudRefreshCannotEraseLocalFormattingOrQuotes() {
        val business = ChatBusiness({ NativeDraft() }, { null }, { _, _, _ -> }, {}, syncNativeDraft = { _, _ -> })
        val draft = LocalChatDraft("保留", synced = true)
        assertNull(business.newerDraft(draft.copy(entitySpans = listOf(ComposerEntitySpan(0, 2, ComposerFormatStyle.Bold)))))
        assertNull(business.newerDraft(draft.copy(replyId = 12, quoteReplyId = 12, quoteStart = 1, quoteEnd = 2)))
    }

    @Test fun failedPreparationLocksOutCaptionEvenAfterEditing() = runBlocking {
        val session = ShareSession(share(1).pending.copy(attachmentIssue = "missing"))
        session.targets.add(club)
        session.preparing = false
        session.fileError = "无法读取"
        session.caption = "编辑后的说明"
        var calls = 0
        assertFalse(session.send({}, { calls++; true }))
        assertEquals(0, calls)
        session.prepareAgain()
        assertFalse(session.canSubmit)
        session.prepareAgain(share(1).pending)
        assertTrue(session.send({}, { calls++; true }))
        assertEquals(1, calls)
        assertFalse(session.canSubmit)
    }

    @Test fun revalidateEveryStagedItemIncludingTheLastOne() {
        val file = File.createTempFile("share", ".bin")
        try {
            fun item(bytes: Long) = StagedShareFile(file.path, file.name, "application/octet-stream", MediaKind.Document, bytes)
            assertThrows(IllegalStateException::class.java) { validateStagedFiles(listOf(item(0)), 5) }
            file.writeText("123")
            validateStagedFiles(listOf(item(3)), 4)
            assertThrows(IllegalStateException::class.java) { validateStagedFiles(listOf(item(3)), 3) }
            assertThrows(IllegalStateException::class.java) { validateStagedFiles(listOf(item(3), item(2)), 4) }
            assertTrue(file.delete())
            assertThrows(IllegalStateException::class.java) { validateStagedFiles(listOf(item(3)), 4) }
        } finally { file.delete() }
    }

    @Test fun retryOnlyRefusedTargetsAndNeverRequeuePartialOrUncertainOnes() = runBlocking {
        val session = share(1).session
        val topicA = club.copy(initialTopicId = 1)
        val topicB = club.copy(initialTopicId = 9)
        val otherLogin = original.copy(account = account.copy(loginTime = 43))
        session.targets.addAll(listOf(topicA, topicB, original, topicA, otherLogin))
        val handedOff = mutableListOf<ChatKey>()
        assertFalse(session.send({ if (it == topicB) error("无权限") }, {
            handedOff += it.shareKey
            if (it == original) error("交接中断")
            it != otherLogin
        }))
        assertEquals(ShareStatus.Submitted, session.results[topicA.shareKey]?.status)
        assertEquals(ShareStatus.Failed, session.results[topicB.shareKey]?.status)
        assertEquals(ShareStatus.Uncertain, session.results[original.shareKey]?.status)
        assertEquals(ShareStatus.Uncertain, session.results[otherLogin.shareKey]?.status)
        assertEquals(listOf(topicB), session.remaining)
        assertFalse(session.send({}, { handedOff += it.shareKey; true }))
        assertEquals(listOf(topicA, original, otherLogin, topicB).map { it.shareKey }, handedOff)
        assertFalse(session.canSubmit)
    }

    @Test fun cancellationDuringHandoffDoesNotRearmTheSameTarget() = runBlocking {
        val session = share(1).session
        session.targets.add(club)
        val result = runCatching { session.send({}, { throw CancellationException() }) }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertFalse(session.sending)
        assertFalse(session.canSubmit)
        assertTrue(session.locked)
    }

    @Test fun inlineResultCanOnlyConsumeTheWholeUnmodifiedQuery() {
        val query = LocalChatDraft("@gif 猫")
        val suffix = query.copy(text = query.text + " 明天开会")
        assertTrue(query.mayClearInlineQuery(query, query.text.length))
        assertFalse(suffix.mayClearInlineQuery(suffix, query.text.length))
        assertFalse(suffix.mayClearInlineQuery(query, suffix.text.length))
        assertFalse(query.withReply(7).mayClearInlineQuery(query.withReply(7), query.text.length))
    }

    @Test fun galleryAppendsAndTheOtherPickersRequireReplacement() {
        val photo = DraftAttachment("a", "a.jpg", "image/jpeg", MediaKind.Photo, 1)
        val album = LocalChatDraft(attachment = photo)
        assertTrue(album.canAppendSelection(MediaKind.Photo))
        assertFalse(album.canAppendSelection(MediaKind.Document))
        assertFalse(album.canAppendSelection(MediaKind.Video))
        assertFalse(album.withAttachments(listOf(photo.copy(kind = MediaKind.Voice))).canAppendSelection(MediaKind.Photo))
        assertTrue(album.sameContent(album.copy(anchor = 23, synced = true)))
        assertFalse(album.sameContent(album.copy(text = "编辑")))
        assertFalse(album.sameContent(album.withReply(4)))
    }

    @Test fun inlineReplacementLeavesOnlyTheQueryAndReadingPosition() {
        val before = LocalChatDraft("原稿", replyId = 4, quoteReplyId = 4, quoteStart = 1, quoteEnd = 2, synced = true,
            entitySpans = listOf(ComposerEntitySpan(0, 2, ComposerFormatStyle.Bold)), anchor = 6, offset = 7,
            attachment = DraftAttachment("a", "a.ogg", "audio/ogg", MediaKind.Voice, 1))
        assertTrue(before.hasInput)
        assertTrue(LocalChatDraft(replyId = 4).hasInput)
        assertFalse(LocalChatDraft(anchor = 3).hasInput)
        assertEquals(LocalChatDraft("@bot 词", anchor = 6, offset = 7), before.forInlineQuery("@bot 词"))
        assertThrows(IllegalStateException::class.java) { before.copy(submission = "pending").forInlineQuery("@bot") }
    }

    @Test fun pruneCopiesByAgeScopeAndCountWithoutMixingTopics() {
        val now = 2 * COPY_LIFETIME_MS
        fun id(chat: Long, topic: Long, n: Int) = "${ChatKey(account, chat, topic).storageKey}:sent:$n"
        val secret = id(DialogObject.makeEncryptedDialogId(2), 0, 1)
        val dated = (0..COPIES_PER_CHAT).map { id(77, 3, it) to now - it } + listOf(
            id(77, 4, 1) to now, id(78, 4, 1) to now - COPY_LIFETIME_MS, secret to now, id(81, 0, 1) to 0L)
        assertEquals(setOf(id(77, 3, COPIES_PER_CHAT), id(78, 4, 1), secret, id(81, 0, 1)), expiredCopyKeys(dated, now).toSet())
        val many = (1..COPIES_TOTAL + 5).map { id(it.toLong(), 2, 1) to now - it }
        assertEquals(5, expiredCopyKeys(many, now).size)
    }

    @Test fun secretSearchAndPinnedSearchStopBeforeLookingUpAnyPeer() = runBlocking {
        val key = ChatKey(account, DialogObject.makeEncryptedDialogId(12))
        for (pinned in listOf(false, true)) {
            val failure = runCatching { nativeCloudSearch(key, "本机", pinnedOnly = pinned) }.exceptionOrNull()
            assertEquals("私密聊天仅支持本机搜索。", failure?.message)
        }
    }
}

private suspend fun nativeCloudSearch(key: ChatKey, query: String, pinnedOnly: Boolean = false, offsetId: Int = 0, limit: Int = 50): List<CloudSearchHit> =
    nativeChatSearchPage(ChatSearchRequest(key, query, pinnedOnly = pinnedOnly, offsetId = offsetId, limit = limit)).hits
