package org.telegram.ui.expressive

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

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
    val synced: Boolean = false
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
    synced = synced && nextText.isBlank()
)

/**
 * What becomes of [stored] when the composer hands over [next]. The composer can be a frame behind: it may still hold a
 * submission that has ended meanwhile, or not know yet that one has begun. Only what was typed since counts then.
 */
internal fun composerEdit(stored: LocalChatDraft, next: LocalChatDraft): LocalChatDraft = when {
    next.submission == stored.submission -> next
    next.submission.isNotEmpty() -> stored.withComposerText(next.composerText)
    next.allAttachments != stored.allAttachments -> next
    stored.text.startsWith(next.text) -> stored
    else -> stored.withComposerText(next.text.removePrefix(stored.text))
}

/** Editing remains local; submission is a separate explicit action, persisted before handoff. */
internal class ChatDraftStore(private val prefs: SharedPreferences, private val attachments: File? = null) {
    var writeFailed by mutableStateOf(false)
        private set
    fun flush(): Boolean {
        writeFailed = !prefs.edit().commit()
        return !writeFailed
    }

    fun read(key: ChatKey): LocalChatDraft {
        val raw = prefs.getString(key.storageKey, null) ?: return LocalChatDraft()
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
            synced = json.optBoolean("synced")
        )
    }

    fun write(key: ChatKey, draft: LocalChatDraft) {
        val all = draft.allAttachments
        val arr = JSONArray().apply { all.forEach { put(it.json()) } }
        val spansArr = ComposerEntitySpan.listToJsonArray(draft.entitySpans)
        prefs.edit().putString(
            key.storageKey,
            JSONObject()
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
                }
                .toString()
        ).apply()
    }

    fun nextDraft(key: ChatKey, expectedSubmission: String): LocalChatDraft {
        val previous = read(key)
        check(expectedSubmission.isNotEmpty() && previous.submission == expectedSubmission) { "提交记录已变化，请刷新核对。" }
        // Retain every submitted copy until this login identity is removed, including uncertain handoffs.
        prefs.edit().putString("${key.storageKey}:sent:${previous.submission}", prefs.getString(key.storageKey, null)).apply()
        check(flush()) { "提交副本保存失败，原草稿保留。" }
        return previous.resetAfterSubmission()
            .also { write(key, it); check(flush()) { "新草稿保存失败，请重试。" } }
    }

    /** [failed]: nothing was sent. Otherwise Telegram has taken the message over. */
    fun endSubmission(key: ChatKey, submission: String, failed: Boolean) {
        val current = read(key)
        if (submission.isEmpty() || current.submission != submission) return
        if (failed) { write(key, current.resumeAfterFailure()); flush() } else nextDraft(key, submission)
        submissionsEnded++
    }

    companion object {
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

    fun submittedCopies(key: ChatKey): List<String> = prefs.all.filterKeys { it.startsWith("${key.storageKey}:sent:") }
        .values.map {
            JSONObject(it as String).let { json ->
                val arr = json.optJSONArray("attachments")
                val names = if (arr != null && arr.length() > 0) {
                    (0 until arr.length()).mapNotNull { idx -> arr.optJSONObject(idx)?.optString("name")?.takeIf { n -> n.isNotBlank() } }
                } else listOfNotNull(json.optJSONObject("attachment")?.optString("name")?.takeIf { n -> n.isNotBlank() })
                json.optString("text") + if (names.isNotEmpty()) "\n附件：${names.joinToString("、")}" else ""
            }
        }

    /**
     * P2-A4: deletes attachment copies that no live draft references and that are older than [maxAgeMs].
     * Submitted copies (":sent:") are records only; their files may be pruned once old.
     * Must be called off the main thread.
     */
    fun pruneUnreferencedAttachments(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = ATTACHMENT_MAX_AGE_MS): Int {
        val root = attachments ?: return 0
        val referenced = HashSet<String>()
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
