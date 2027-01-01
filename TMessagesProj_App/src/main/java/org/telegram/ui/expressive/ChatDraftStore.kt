package org.telegram.ui.expressive

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Collections
import org.telegram.tgnet.TLRPC

internal data class ChatSelection(
    val account: DialogAccount,
    val dialogId: Long,
    val name: String,
    val kind: PeerKind = PeerKind.User,
    val avatarFile: File? = null,
    val initialAnchorId: Int = 0,
    val botStartParam: String? = null,
    /** Forum topic to open first (from a notification or a t.me/c/<id>/<topic>/<msg> link). */
    val initialTopicId: Long = 0L
)


/**
 * [isCommentThread]: [topicId] is a channel post's discussion root message id (comment thread) rather
 * than a forum topic id; forum-only checks must be skipped for it.
 */
internal data class ChatKey(val account: DialogAccount, val dialogId: Long, val topicId: Long = 0, val isCommentThread: Boolean = false) {
    val storageKey: String get() = "${account.key}:$dialogId:$topicId"
}

internal data class CachedTopic(val id: Long, val title: String, val unread: Int = 0)

internal data class LocalChatDraft(
    val text: String = "",
    val replyId: Int = 0,
    val anchor: Int = 0,
    val offset: Int = 0,
    val submission: String = "",
    val attachment: DraftAttachment? = null,
    val attachments: List<DraftAttachment> = listOfNotNull(attachment),
    val entitySpans: List<ComposerEntitySpan> = emptyList(),
    /** P2-B5: quote-reply range; only valid while [quoteReplyId] == [replyId]. */
    val quoteReplyId: Int = 0,
    val quoteStart: Int = 0,
    val quoteEnd: Int = 0,
    /** Typed after [submission], while that was still on its way: the text of the next draft. */
    val nextText: String = "",
    /** The draft in the cloud is the same. If it is another one later, it was changed on another device. */
    val synced: Boolean = false,
    /** Captured at submission so a later TTL change cannot create a history entry. */
    val noHistory: Boolean = false
) {
    val allAttachments: List<DraftAttachment>
        get() = if (attachments.isNotEmpty()) attachments else listOfNotNull(attachment)
    val primaryAttachment: DraftAttachment?
        get() = allAttachments.firstOrNull()
    val hasAttachments: Boolean
        get() = allAttachments.isNotEmpty()
    fun withAttachments(list: List<DraftAttachment>): LocalChatDraft =
        copy(attachment = list.firstOrNull(), attachments = list)

    /** What the composer shows. A submission that is on its way has left it, and the next message can be typed. */
    val composerText: String
        get() = if (submission.isEmpty()) text else nextText
    fun withComposerText(next: String): LocalChatDraft =
        if (submission.isEmpty()) copy(text = next, entitySpans = adjustEntitySpansForTextEdit(text, next, entitySpans))
        else copy(nextText = next)
}

/** Scrolling and confirming a sync do not change what the user is sending. */
internal fun LocalChatDraft.sameContent(other: LocalChatDraft): Boolean =
    copy(anchor = 0, offset = 0, synced = false).withAttachments(allAttachments) ==
        other.copy(anchor = 0, offset = 0, synced = false).withAttachments(other.allAttachments)

internal val LocalChatDraft.hasInput: Boolean get() = text.isNotEmpty() || replyId != 0 || quoteReplyId != 0 ||
    hasAttachments || entitySpans.isNotEmpty() || submission.isNotEmpty() || nextText.isNotEmpty()

internal const val ATTACHMENT_MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L

/** P2-A4: pure selection of attachment files to delete (unreferenced and older than [maxAgeMs]). */
internal fun selectPrunableAttachments(
    files: List<Pair<String, Long>>,
    referenced: Set<String>,
    nowMs: Long,
    maxAgeMs: Long
): List<String> = files.filter { (path, modified) -> path !in referenced && nowMs - modified >= maxAgeMs }.map { it.first }

/** P2-A4: files the user removed from an unsent draft are deleted right away (off the main thread). */
internal fun releaseDraftAttachmentFiles(removed: List<DraftAttachment>) {
    if (removed.isEmpty()) return
    org.telegram.messenger.Utilities.globalQueue.postRunnable { removed.forEach { runCatching { File(it.path).delete() } } }
}

/** Sets (0 = clears) the reply target; a quote always belongs to the previous reply, so it is dropped. */
internal fun LocalChatDraft.withReply(replyId: Int): LocalChatDraft = copy(replyId = replyId, quoteReplyId = 0, quoteStart = 0, quoteEnd = 0)

internal fun LocalChatDraft.resetAfterSubmission(): LocalChatDraft = copy(
    text = nextText,
    nextText = "",
    synced = false,
    noHistory = false,
    replyId = 0,
    quoteReplyId = 0,
    quoteStart = 0,
    quoteEnd = 0,
    submission = "",
    attachment = null,
    attachments = emptyList(),
    entitySpans = emptyList()
)

/** A submission that came to nothing: its text is back, followed by what was typed since. */
internal fun LocalChatDraft.resumeAfterFailure(): LocalChatDraft = copy(
    submission = "",
    text = listOf(text, nextText).filter { it.isNotBlank() }.joinToString("\n"),
    nextText = "",
    noHistory = false,
    synced = false
)

/**
 * What becomes of [stored] when the composer hands over [next]. The composer can be a frame behind: it may still hold a
 * submission that has ended meanwhile, or not know yet that one has begun. Only what was typed since counts then.
 */
internal fun composerEdit(stored: LocalChatDraft, next: LocalChatDraft): LocalChatDraft = when {
    next.submission == stored.submission -> next
    next.submission.isNotEmpty() -> when {
        stored.submission.isNotEmpty() -> stored
        next.text.isNotBlank() && (stored.text == next.text || stored.text.startsWith(next.text + "\n")) ->
            stored.withComposerText(listOf(next.text, next.nextText).filter { it.isNotBlank() }.joinToString("\n"))
        else -> stored.withComposerText(next.composerText)
    }
    next.allAttachments != stored.allAttachments -> stored // A picker finished after this submission began.
    stored.text.startsWith(next.text) -> stored
    else -> stored.withComposerText(next.text.removePrefix(stored.text))
}

internal data class LockedReply(val id: String, val text: String, val replyId: Int, val created: Long, val topicId: Long)

internal const val COPY_LIFETIME_MS = 7L * 24 * 60 * 60 * 1000
internal const val COPIES_PER_CHAT = 10
internal const val COPIES_TOTAL = 100

internal data class DispatchEntry(
    val index: Int,
    val path: String = "",
    val name: String = "",
    val localId: Int = 0,
    val randomId: Long = 0L,
    val serverId: Int = 0
) {
    // This id is saved before putMessages. It prevents a resend but cannot prove persistence.
    val attempted get() = localId != 0
    fun json() = JSONObject().put("index", index).put("path", path).put("name", name)
        .put("local", localId).put("random", randomId).put("server", serverId)
    companion object {
        // Missing or coerced IDs are not evidence that an item was never attempted.
        fun from(json: JSONObject): DispatchEntry {
            val random = json.get("random")
            require(random is Int || random is Long)
            return DispatchEntry(json.get("index") as Int, json.get("path") as String, json.get("name") as String,
                json.get("local") as Int, (random as Number).toLong(), json.get("server") as Int)
        }
    }
}

internal data class SubmissionReview(val entries: List<DispatchEntry> = emptyList(), val handoff: Boolean = false) {
    val attempted = entries.count { it.attempted }
    val canRestore = entries.isNotEmpty() && attempted == 0 && !handoff

    // A missing journal or an unindexed handoff cannot identify the unsent files.
    fun needsDiscardConfirmation(draft: LocalChatDraft) = draft.hasAttachments &&
        (entries.isEmpty() || handoff && attempted == 0)

    fun hint(failures: List<SubmissionFailure> = emptyList()): String? {
        val look = "先看看会话里有没有这条，避免重复发送。"
        if (canRestore) return null
        if (attempted == 0) return look
        val remaining = entries.size - attempted
        val scheduled = failures.count { it == SubmissionFailure.Scheduled }
        val ordinary = failures.size - scheduled
        return buildString {
            if (failures.isEmpty()) append(look)
            if (ordinary > 0) append("$ordinary 项发送失败，请在会话里的那条消息上重试。")
            if (scheduled > 0) append("$scheduled 项定时发送失败，不能直接重新发送。先看看会话和定时消息里有没有，避免重复发送。")
            if (remaining > 0) append("其余 $remaining 个附件会留在输入框里。")
        }
    }
}

/** The native sender processes a prefix in order. Only the first item carries the caption. */
internal fun LocalChatDraft.afterDispatchReview(entries: List<DispatchEntry>): LocalChatDraft {
    if (entries.isEmpty() || !hasAttachments) return resetAfterSubmission()
    val remaining = allAttachments.filterIndexed { index, _ -> !entries[index].attempted }
    return if (!entries.first().attempted) resumeAfterFailure().withAttachments(remaining)
        else resetAfterSubmission().withAttachments(remaining)
}

internal fun expiredCopyKeys(dates: List<Pair<String, Long>>, now: Long): List<String> {
    val counts = mutableMapOf<String, Int>()
    var kept = 0
    return dates.sortedByDescending { it.second }.mapNotNull { (id, created) ->
        val chat = id.substringBefore(":sent:")
        val dialogId = chat.substringBeforeLast(':').substringAfterLast(':').toLongOrNull()
        val count = counts[chat] ?: 0
        if (created <= 0 || created > now || now - created >= COPY_LIFETIME_MS || dialogId == null ||
            isSecretDialog(dialogId) || count >= COPIES_PER_CHAT || kept >= COPIES_TOTAL) id
        else {
            counts[chat] = count + 1
            kept++
            null
        }
    }
}

/** Editing remains local; submission is a separate explicit action, persisted before handoff. */
internal class ChatDraftStore(
    private val prefs: SharedPreferences,
    private val attachments: File? = null,
    private val ioDispatcher: CoroutineDispatcher = sharedIoWriter,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) {
    private val writerScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    var writeFailed by mutableStateOf(false)
        private set

    fun flushAsync(): Job = writerScope.launch {
        val ok = runCatching { prefs.edit().commit() }.getOrDefault(false)
        withContext(mainDispatcher) { writeFailed = !ok }
    }

    suspend fun flushSuspend(): Boolean {
        val ok = withContext(ioDispatcher) {
            runCatching { prefs.edit().commit() }.getOrDefault(false)
        }
        withContext(mainDispatcher) { writeFailed = !ok }
        return ok
    }

    fun read(key: ChatKey): LocalChatDraft = decode(prefs.getString(key.storageKey, null))

    private fun decode(raw: String?): LocalChatDraft {
        if (raw == null) return LocalChatDraft()
        val json = JSONObject(raw) // Do not silently discard an unreadable draft.
        val list = json.optJSONArray("attachments")?.let { arr ->
            (0 until arr.length()).mapNotNull { idx -> arr.optJSONObject(idx)?.let(DraftAttachment::fromJson) }
        }.orEmpty()
        val legacy = json.optJSONObject("attachment")?.let(DraftAttachment::fromJson)
        val merged = if (list.isNotEmpty()) list else listOfNotNull(legacy)
        val entitySpans = ComposerEntitySpan.listFromJsonArray(json.optJSONArray("entity_spans"))
        return LocalChatDraft(
            text = json.optString("text"),
            replyId = json.optInt("reply"),
            anchor = json.optInt("anchor"),
            offset = json.optInt("offset").coerceAtLeast(0),
            submission = json.optString("submission"),
            attachment = merged.firstOrNull(),
            attachments = merged,
            entitySpans = entitySpans,
            quoteReplyId = json.optInt("quote_reply"),
            quoteStart = json.optInt("quote_start"),
            quoteEnd = json.optInt("quote_end"),
            nextText = json.optString("next_text"),
            synced = json.optBoolean("synced"),
            noHistory = json.optBoolean("no_history", json.optString("submission").isNotEmpty())
        )
    }

    fun write(key: ChatKey, draft: LocalChatDraft) {
        prefs.edit().putString(key.storageKey, encode(draft)).apply()
    }

    // The owner removes this receipt only after deleting the original. It covers a process
    // death between committing the draft and consuming the camera result.
    private fun captureReceipt(target: String, name: String) = "$target:camera:$name"

    fun hasCaptureReceipt(target: String, name: String): Boolean {
        val receipt = captureReceipt(target, name)
        return receipt !in unconfirmedCaptures && prefs.contains(receipt)
    }

    fun forgetCapture(target: String, name: String) {
        val receipt = captureReceipt(target, name)
        if (prefs.contains(receipt)) prefs.edit().remove(receipt).apply()
        unconfirmedCaptures.remove(receipt)
    }

    /** Runs durable commit and rollback on the serialized IO writer while guarding the capture receipt. */
    suspend fun commitCapture(key: ChatKey, expected: LocalChatDraft, name: String, imported: DraftAttachment): LocalChatDraft {
        val receipt = captureReceipt(key.cameraTarget, name)
        check(unconfirmedCaptures.add(receipt)) { "草稿已变化，请核对拍摄内容。" }
        val result = try {
            withContext(ioDispatcher) {
                val previous = prefs.getString(key.storageKey, null)
                val current = decode(previous)
                if (!current.sameContent(expected) || !current.canAddCapture() || prefs.contains(receipt)) {
                    unconfirmedCaptures.remove(receipt)
                    throw IllegalStateException("草稿已变化，请核对拍摄内容。")
                }
                // Preserve scrolling and sync changes that arrived during the copy.
                val next = current.withAttachments(current.allAttachments + imported)
                val encoded = encode(next)
                val committed = try {
                    prefs.edit().putString(key.storageKey, encoded).putString(receipt, imported.path).commit()
                } catch (_: Exception) {
                    false
                }
                if (!committed) {
                    // Even a failed commit can update the in-memory map. Roll back just this attempt,
                    // never a newer draft written by a listener or another screen.
                    val receiptGone = runCatching {
                        val restore = prefs.edit()
                        if (prefs.getString(key.storageKey, null) == encoded) {
                            if (previous == null) restore.remove(key.storageKey) else restore.putString(key.storageKey, previous)
                        }
                        if (prefs.getString(receipt, null) == imported.path) restore.remove(receipt)
                        restore.commit()
                        !prefs.contains(receipt)
                    }.getOrDefault(false)
                    // If even restoring memory failed, this process must not trust that receipt.
                    if (receiptGone) unconfirmedCaptures.remove(receipt)
                    null
                } else {
                    unconfirmedCaptures.remove(receipt)
                    next
                }
            }
        } catch (cancelled: CancellationException) {
            if (!prefs.contains(receipt)) unconfirmedCaptures.remove(receipt)
            throw cancelled
        }
        if (result == null) {
            withContext(mainDispatcher) { writeFailed = true }
            error("草稿保存失败，拍摄原件已保留。请检查存储空间后重试。")
        }
        withContext(mainDispatcher) { writeFailed = false }
        return result
    }

    private fun encode(draft: LocalChatDraft): String {
        val all = draft.allAttachments
        val arr = JSONArray().apply { all.forEach { put(it.json()) } }
        val spansArr = ComposerEntitySpan.listToJsonArray(draft.entitySpans)
        return JSONObject()
            .put("text", draft.text)
            .put("reply", draft.replyId)
            .put("quote_reply", draft.quoteReplyId)
            .put("quote_start", draft.quoteStart)
            .put("quote_end", draft.quoteEnd)
            .put("anchor", draft.anchor)
            .put("offset", draft.offset)
            .put("submission", draft.submission)
            .put("attachment", all.firstOrNull()?.json())
            .put("attachments", arr)
            .apply {
                if (spansArr.length() > 0) put("entity_spans", spansArr)
                if (draft.nextText.isNotEmpty()) put("next_text", draft.nextText)
                if (draft.synced) put("synced", true)
                if (draft.submission.isNotEmpty() || draft.noHistory) put("no_history", draft.noHistory)
            }.toString()
    }

    private fun dispatchKey(key: ChatKey) = "${key.storageKey}:dispatch"

    private fun handoffKey(key: ChatKey) = "${key.storageKey}:handoff"

    /** Ends the submission in the stored draft, which is [next] from then on. */
    private fun submissionEnd(key: ChatKey, next: LocalChatDraft): SharedPreferences.Editor =
        prefs.edit().putString(key.storageKey, encode(next)).remove(handoffKey(key)).remove(dispatchKey(key))

    private fun encodeDispatch(token: String, entries: List<DispatchEntry>): String =
        JSONObject().put("token", token).put("entries", JSONArray().apply { entries.forEach { put(it.json()) } }).toString()

    // commit() can return false after changing the in-memory map. Restore the whole transition together.
    private fun commitDraftOnIo(key: ChatKey, extra: String? = null, edit: (SharedPreferences.Editor) -> Unit): Boolean {
        val original = listOfNotNull(key.storageKey, dispatchKey(key), handoffKey(key), extra)
            .associateWith { prefs.getString(it, null) }
        val editor = prefs.edit().apply(edit)
        if (editor.commit()) return true
        val restore = prefs.edit()
        original.forEach { (name, value) ->
            if (value == null) restore.remove(name) else restore.putString(name, value)
        }
        restore.commit()
        return false
    }

    suspend fun beginSubmission(key: ChatKey, pending: LocalChatDraft) {
        require(pending.submission.isNotBlank())
        val entries = if (pending.allAttachments.isEmpty()) listOf(DispatchEntry(-1))
        else pending.allAttachments.mapIndexed { index, item -> DispatchEntry(index, item.path, item.name) }
        val encodedPending = encode(pending)
        val encodedDispatch = encodeDispatch(pending.submission, entries)
        val ok = withContext(ioDispatcher) {
            commitDraftOnIo(key) { editor ->
                editor.putString(key.storageKey, encodedPending)
                    .putString(dispatchKey(key), encodedDispatch)
                    .remove(handoffKey(key))
            }
        }
        withContext(mainDispatcher) {
            if (ok) dispatchRevision++ else writeFailed = true
        }
        check(ok) { "草稿未能落盘，未提交发送。" }
    }

    fun dispatchEntries(key: ChatKey, token: String): List<DispatchEntry> {
        val draft = read(key)
        if (token.isBlank() || draft.submission != token) return emptyList()
        val raw = prefs.getString(dispatchKey(key), null) ?: return emptyList() // Legacy drafts have no journal.
        val json = JSONObject(raw)
        val arr = json.getJSONArray("entries")
        val entries = List(arr.length()) { DispatchEntry.from(arr.getJSONObject(it)) }
        val files = draft.allAttachments
        val attempted = entries.takeWhile { it.attempted }
        check(json.get("token") == token && entries.size == files.size.coerceAtLeast(1) &&
            entries.withIndex().all { (i, item) ->
                if (files.isEmpty()) item.index == -1 && item.path.isEmpty() && item.name.isEmpty()
                else item.index == i && item.path == files[i].path && item.name == files[i].name
            } && attempted.all {
                it.localId < 0 && it.randomId != 0L && (it.serverId == 0 ||
                    if (isSecretDialog(key.dialogId)) it.serverId == it.localId else it.serverId > 0)
            } && attempted.distinctBy { it.localId }.size == attempted.size &&
            attempted.distinctBy { it.randomId }.size == attempted.size &&
            entries.drop(attempted.size).all { !it.attempted && it.randomId == 0L && it.serverId == 0 }) { "提交记录与草稿不一致，请保留原稿并核对。" }
        return entries
    }

    /** A single item or a complete native group crosses this boundary together, in selection order. */
    fun checkpoint(key: ChatKey, token: String, rows: List<TLRPC.Message>): Boolean {
        val entries = dispatchEntries(key, token).toMutableList()
        if (entries.isEmpty() || rows.isEmpty()) return false
        var next = entries.indexOfFirst { !it.attempted }
        for (row in rows) {
            val entry = entries.getOrNull(next) ?: return false
            if (!row.out || row.dialog_id != key.dialogId || row.id >= 0 || row.random_id == 0L ||
                row.params?.get("expressive_submission") != token ||
                row.params?.get("expressive_album_index") != entry.index.takeIf { it >= 0 }?.toString() ||
                entries.any { it.localId == row.id || it.randomId == row.random_id }) return false
            entries[next++] = entry.copy(localId = row.id, randomId = row.random_id)
        }
        prefs.edit().putString(dispatchKey(key), encodeDispatch(token, entries)).apply()
        dispatchRevision++
        flushAsync()
        return true
    }

    fun recordReceipt(key: ChatKey, token: String, args: Array<out Any?>) {
        if (args.getOrNull(3) != key.dialogId) return
        val entries = runCatching { dispatchEntries(key, token) }.getOrNull()?.toMutableList() ?: return
        val index = entries.indexOfFirst { it.localId == args.firstOrNull() }
        val entry = entries.getOrNull(index) ?: return
        if (entry.serverId != 0) return
        val server = matchingReceipt(key, token, entry.localId, entry.randomId, args) ?: return
        entries[index] = entry.copy(serverId = server)
        prefs.edit().putString(dispatchKey(key), encodeDispatch(token, entries)).apply()
        dispatchRevision++
        flushAsync()
    }

    fun recovery(key: ChatKey, token: String): SubmissionReview = runCatching {
        val marker = prefs.getString(handoffKey(key), null)
        check(marker == null || marker == token)
        SubmissionReview(dispatchEntries(key, token), marker != null)
    }.getOrElse { SubmissionReview() }

    fun noteHandoff(key: ChatKey, token: String) {
        val marker = handoffKey(key)
        // A conflicting marker is evidence of an inconsistent handoff. Keep it for manual review.
        if (!prefs.contains(marker) && read(key).submission == token) {
            prefs.edit().putString(marker, token).apply()
            dispatchRevision++
            flushAsync()
        }
    }

    suspend fun restoreUnsubmitted(key: ChatKey, token: String) {
        check(token !in preparingSubmissions) { "消息仍在准备，请稍后核对。" }
        check(endSubmission(key, token, failed = true)) { "无法确认消息尚未提交，请核对原消息，避免重复发送。" }
    }

    /** Called only by the explicit action on an uncertain handoff. */
    suspend fun nextDraft(
        key: ChatKey, expectedSubmission: String, now: Long = System.currentTimeMillis(), allowHistory: Boolean = true,
        confirmedDiscard: LocalChatDraft? = null
    ): LocalChatDraft {
        check(expectedSubmission.isNotEmpty()) { "提交记录已变化，请刷新核对。" }
        check(expectedSubmission !in preparingSubmissions) { "消息仍在准备，请稍后核对。" }
        val (ok, next) = withContext(ioDispatcher) {
            val previous = read(key)
            check(previous.submission == expectedSubmission) { "提交记录已变化，请刷新核对。" }
            val review = recovery(key, expectedSubmission)
            val uncertain = review.needsDiscardConfirmation(previous)
            check(if (uncertain) confirmedDiscard?.sameContent(previous) == true else confirmedDiscard == null) {
                "附件提交状态不明或已变化，请重新核对。原稿已保留。"
            }
            val nextDraft = if (uncertain) previous.resetAfterSubmission() else previous.afterDispatchReview(review.entries)
            val copyKey = "${key.storageKey}:sent:$expectedSubmission"
            val committed = commitDraftOnIo(key, copyKey) { editor ->
                editor.putString(key.storageKey, encode(nextDraft))
                    .remove(handoffKey(key))
                    .remove(dispatchKey(key))
                if (allowHistory && !previous.noHistory && !isSecretDialog(key.dialogId)) {
                    val summary = JSONObject().put("created", now).put("text", previous.text)
                        .put("names", JSONArray(previous.allAttachments.map { it.name }))
                    editor.putString(copyKey, summary.toString())
                }
            }
            committed to nextDraft
        }
        withContext(mainDispatcher) {
            if (ok) {
                dispatchRevision++
                submissionsEnded++
            } else {
                writeFailed = true
            }
        }
        check(ok) { "新草稿保存失败，原草稿保留。" }
        pruneCopies(now)
        return next
    }

    /** [failed]: nothing was sent. Otherwise Telegram has taken the message over. */
    suspend fun endSubmission(key: ChatKey, submission: String, failed: Boolean): Boolean {
        if (submission.isEmpty()) return false
        val result = withContext(ioDispatcher) {
            val current = read(key)
            if (current.submission != submission) return@withContext null
            if (failed && !recovery(key, submission).canRestore) return@withContext null
            val next = if (failed) current.resumeAfterFailure() else current.resetAfterSubmission()
            commitDraftOnIo(key) { editor ->
                editor.putString(key.storageKey, encode(next))
                    .remove(handoffKey(key))
                    .remove(dispatchKey(key))
            }
        }
        if (result == null) return false
        withContext(mainDispatcher) {
            if (result) {
                dispatchRevision++
                submissionsEnded++
            } else {
                writeFailed = true
            }
        }
        check(result) { "草稿保存失败，原提交仍待核对。" }
        return true
    }

    companion object {
        @OptIn(ExperimentalCoroutinesApi::class)
        private val sharedIoWriter: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

        // Multiple stores can share Android's in-memory preferences, including after recreation.
        private val unconfirmedCaptures: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

        fun open(context: Context) = ChatDraftStore(
            context.getSharedPreferences("expressive_chat_drafts", Context.MODE_PRIVATE),
            File(context.filesDir, "expressive-attachments")
        )

        /** A late checkpoint, receipt or handoff can change a review card that is already open. */
        var dispatchRevision by mutableIntStateOf(0)
            private set

        /** Changes when a submission ended. Its chat may have been left and opened again since it began. */
        var submissionsEnded by mutableIntStateOf(0)
            private set
    }

    /** A recording that was stopped, but is neither used nor thrown away yet. Null: it was. */
    fun keepRecording(key: ChatKey, voice: VoiceRecording?) {
        // Its file is an "attachment" here too, which keeps it from being cleared away.
        val json = voice?.let { JSONObject().put("attachment", it.attachment().json()).put("seconds", it.seconds).toString() }
        prefs.edit().putString("${key.storageKey}:voice", json).apply()
    }

    fun keptRecording(key: ChatKey): VoiceRecording? = prefs.getString("${key.storageKey}:voice", null)?.let { raw ->
        runCatching {
            val json = JSONObject(raw)
            val voice = DraftAttachment.fromJson(json.getJSONObject("attachment"))
            VoiceRecording(File(voice.path), voice.mime, voice.waveform, json.optInt("seconds"))
        }.getOrNull()
    }?.takeIf { it.file.isFile }

    /** Old full-draft copies have no trustworthy creation date or TTL. This never touches a live draft. */
    fun pruneCopies(now: Long = System.currentTimeMillis()) {
        val dates = prefs.all.mapNotNull { (key, value) ->
            if (!key.contains(":sent:")) return@mapNotNull null
            val date = runCatching { JSONObject(value as String).getLong("created") }.getOrDefault(0L)
            key to date
        }
        val expired = expiredCopyKeys(dates, now)
        if (expired.isNotEmpty()) prefs.edit().also { editor -> expired.forEach { editor.remove(it) } }.apply()
    }

    /** A history deletion covers every topic in the dialog, but never an unsent message or recording. */
    fun clearSubmittedCopies(key: ChatKey, allTopics: Boolean = false) {
        val prefix = if (allTopics) "${key.account.key}:${key.dialogId}:" else "${key.storageKey}:"
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(prefix) && it.contains(":sent:") }.forEach { editor.remove(it) }
        editor.apply()
    }

    fun submittedCopies(key: ChatKey, now: Long = System.currentTimeMillis()): List<String> {
        pruneCopies(now)
        return prefs.all.filterKeys { it.startsWith("${key.storageKey}:sent:") }
            .values.map { JSONObject(it as String) }.sortedByDescending { it.getLong("created") }.map { json ->
                val files = json.optJSONArray("names") ?: JSONArray()
                val names = (0 until files.length()).map { files.optString(it) }
                json.optString("text") + if (names.isEmpty()) "" else "\n附件：${names.joinToString("、")}"
            }
    }

    fun lockedReplies(key: ChatKey, allTopics: Boolean = false): List<LockedReply> {
        val prefix = "${key.account.key}:${key.dialogId}:"
        return prefs.all.mapNotNull { (id, value) ->
            if (!id.startsWith(prefix) || !id.contains(":locked:")) return@mapNotNull null
            val topic = id.removePrefix(prefix).substringBefore(":locked:").toLongOrNull() ?: return@mapNotNull null
            if (!allTopics && topic != key.topicId) return@mapNotNull null
            runCatching {
                val json = JSONObject(value as String)
                LockedReply(id, json.getString("text"), json.getInt("reply"), json.getLong("created"), topic)
            }.getOrNull()
        }.sortedBy { it.created }
    }

    fun removeLockedReply(key: ChatKey, reply: LockedReply) {
        require(reply.id.startsWith("${key.storageKey}:locked:"))
        prefs.edit().remove(reply.id).apply()
    }

    /**
     * P2-A4: deletes attachment copies that no live draft references and that are older than [maxAgeMs].
     * Submitted copies (":sent:") are records only; their files may be pruned once old.
     * Must be called off the main thread.
     */
    fun pruneUnreferencedAttachments(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = ATTACHMENT_MAX_AGE_MS, nativePaths: Set<String> = emptySet()): Int {
        pruneCopies(nowMs)
        val root = attachments ?: return 0
        val referenced = HashSet(nativePaths)
        prefs.all.forEach { (key, value) ->
            if (key.contains(":sent:") || value !is String) return@forEach
            runCatching {
                val json = JSONObject(value)
                json.optJSONArray("attachments")?.let { arr ->
                    for (i in 0 until arr.length()) arr.optJSONObject(i)?.optString("path")?.takeIf { it.isNotBlank() }?.let(referenced::add)
                }
                json.optJSONObject("attachment")?.optString("path")?.takeIf { it.isNotBlank() }?.let(referenced::add)
            }
        }
        val files = root.walkTopDown().filter { it.isFile }.map { it.absolutePath to it.lastModified() }.toList()
        val victims = selectPrunableAttachments(files, referenced, nowMs, maxAgeMs)
        victims.forEach { runCatching { File(it).delete() } }
        root.listFiles()?.filter { it.isDirectory && it.listFiles().isNullOrEmpty() }?.forEach { runCatching { it.delete() } }
        return victims.size
    }

    fun retainAccounts(accounts: List<DialogAccount>) {
        val prefixes = accounts.map { "${it.key}:" }
        val stale = prefs.all.keys.filter { key -> prefixes.none { key.startsWith(it) } }
        if (stale.isNotEmpty()) prefs.edit().also { editor -> stale.forEach { editor.remove(it) } }.apply()
        attachments?.listFiles()?.filter { directory -> prefixes.none { directory.name.startsWith(it) } }?.forEach { it.deleteRecursively() }
    }
}
