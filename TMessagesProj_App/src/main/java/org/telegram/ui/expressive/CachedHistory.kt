package org.telegram.ui.expressive

import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC

internal data class CacheCursor(val date: Int, val id: Int)
internal val CachedMessage.cursor get() = CacheCursor(date, id)
internal data class CacheQuery(
    val before: CacheCursor? = null, val after: CacheCursor? = null,
    val inclusive: Boolean = false, val ascending: Boolean = false,
    val limit: Int? = 100, val anchorId: Int = 0
)

internal fun formatSpecialReplyPreview(
    header: TLRPC.MessageReplyHeader?,
    replyId: Int,
    cachedPreview: String?
): String {
    val quote = header?.quote_text?.takeIf { it.isNotBlank() }?.let {
        maskSpoilerText(it, header.quote_entities)
    }
    val prefix = when {
        header?.reply_to_scheduled == true -> "定时消息："
        header?.reply_to_ephemeral == true -> "限时消息："
        else -> ""
    }
    if (quote != null) return (prefix + quote).take(180)
    if (header?.reply_to_scheduled == true) return "定时消息 #$replyId"
    if (cachedPreview != null) return (prefix + cachedPreview.ifBlank { "媒体消息" }).take(180)
    return if (header?.reply_to_ephemeral == true) "限时消息 #$replyId" else "原消息不在本机缓存 #$replyId"
}

/** All SQL is confined to the selected account's storage queue and dialog/topic. */
internal fun readCachedMessages(database: SQLiteDatabase, key: ChatKey, query: CacheQuery = CacheQuery()): List<CachedMessage> {
    require(isSupportedDialogId(key.dialogId))
    require(key.topicId >= 0 && (key.topicId == 0L || DialogObject.isChatDialog(key.dialogId)))
    require(query.limit == null || query.limit in 1..101)
    val table = if (key.topicId == 0L) "messages_v2" else "messages_topics"
    val scope = "uid = ?" + if (key.topicId == 0L) "" else " AND topic_id = ?"
    val args = arrayListOf<Any>(key.dialogId).apply { if (key.topicId != 0L) add(key.topicId) }
    var before = query.before
    var inclusive = query.inclusive
    if (query.anchorId != 0) {
        val anchor = database.queryFinalized("SELECT date, mid FROM $table WHERE $scope AND mid = ?", *args.toTypedArray(), query.anchorId)
        try { if (anchor.next()) { before = CacheCursor(anchor.intValue(0), anchor.intValue(1)); inclusive = true } }
        finally { anchor.dispose() }
    }
    val where = StringBuilder(scope)
    fun bound(cursor: CacheCursor?, operator: String) {
        if (cursor == null) return
        where.append(" AND (date $operator ? OR (date = ? AND mid $operator${if (inclusive) "=" else ""} ?))")
        args.add(cursor.date); args.add(cursor.date); args.add(cursor.id)
    }
    bound(before, "<"); bound(query.after, ">")
    val order = if (query.ascending) "ASC" else "DESC"
    val limit = if (query.limit != null) { args.add(query.limit); " LIMIT ?" } else ""
    val outboxMax = runCatching {
        val c = database.queryFinalized("SELECT outbox_max FROM dialogs WHERE did = ?", key.dialogId)
        try { if (c.next()) c.intValue(0) else 0 } finally { c.dispose() }
    }.getOrDefault(0)
    val cursor = database.queryFinalized("SELECT mid, data, date, out, ttl, send_state, read_state FROM $table WHERE $where ORDER BY date $order, mid $order$limit", *args.toTypedArray())
    val ignoredRestrictions = ignoredRestrictionReasonsForAccount(key.account.slot)
    val messages = ArrayList<CachedMessage>()
    try {
        while (cursor.next()) {
            val buffer = cursor.byteBufferValue(1) ?: error("Missing cached message")
            val message = try {
                val parsed = TLRPC.Message.TLdeserialize(buffer, buffer.readInt32(false), false) ?: error("Invalid cached message")
                parsed.readAttachPath(buffer, key.account.userId)
                parsed
            } finally { buffer.reuse() }
            message.id = cursor.intValue(0); message.date = cursor.intValue(2); message.out = cursor.intValue(3) != 0
            message.dialog_id = key.dialogId; message.send_state = cursor.intValue(5)
            if (message.id < 0) {
                val random = database.queryFinalized("SELECT random_id FROM randoms_v2 WHERE mid = ? AND uid = ?", message.id, key.dialogId)
                try { if (random.next()) message.random_id = random.longValue(0) } finally { random.dispose() }
            }
            val row = cachedMessage(message, message.id, message.date, message.out, cursor.intValue(4), ignoredRestrictions)
            messages.add(if (row.mine && row.id > 0) row.copy(unread = !isOutgoingMessageRead(row.id, cursor.intValue(6), outboxMax)) else row)
        }
    } finally { cursor.dispose() }
    val holesTable = if (key.topicId == 0L) "messages_holes" else "messages_holes_topics"
    val scopeArgs = arrayListOf<Any>(key.dialogId).apply { if (key.topicId != 0L) add(key.topicId) }
    val holesCursor = database.queryFinalized("SELECT start, end FROM $holesTable WHERE $scope AND end > start + 1", *scopeArgs.toTypedArray())
    val holes = ArrayList<Pair<Int, Int>>()
    try { while (holesCursor.next()) holes.add(holesCursor.intValue(0) to holesCursor.intValue(1)) }
    finally { holesCursor.dispose() }
    val ordered = messages.sortedWith(compareByDescending<CachedMessage> { it.date }.thenByDescending { it.id })
    val gaps = ordered.mapIndexedNotNull { index, row ->
        val olderId = ordered.getOrNull(index + 1)?.id ?: if (query.ascending) query.after?.id else null
        if (olderId != null && olderId > 0 && row.id > olderId && holes.any { (start, end) ->
            maxOf(start.toLong(), olderId.toLong()) + 1 < minOf(end.toLong(), row.id.toLong())
        }) row.id else null
    }.toSet()
    // Look up each referenced message once. Never fall back to a different dialog or topic.
    val replies = HashMap<Int, String>()
    return messages.map { original ->
        val row = original.copy(olderGap = original.id in gaps)
        val header = row.source?.reply_to
        val replyId = header?.reply_to_msg_id ?: 0
        if (replyId == 0) row else {
            val peer = DialogObject.getPeerDialogId(header?.reply_to_peer_id)
            val preview = if (peer != 0L && peer != key.dialogId) {
                "跨会话引用 #$replyId"
            } else if (header?.reply_to_scheduled == true || !header?.quote_text.isNullOrBlank()) {
                formatSpecialReplyPreview(header, replyId, null)
            } else {
                val cachedText = replies.getOrPut(replyId) {
                    val replyArgs = arrayListOf<Any>(key.dialogId).apply { if (key.topicId != 0L) add(key.topicId); add(replyId) }
                    val replyCursor = database.queryFinalized("SELECT data, ttl FROM $table WHERE $scope AND mid = ?", *replyArgs.toTypedArray())
                    try {
                        if (!replyCursor.next()) "" else {
                            val buffer = replyCursor.byteBufferValue(0)
                            if (buffer == null) "原消息无法读取 #$replyId" else try {
                                val source = TLRPC.Message.TLdeserialize(buffer, buffer.readInt32(false), false)
                                if (source == null) {
                                    "原消息无法读取 #$replyId"
                                } else {
                                    val cached = cachedMessage(source, replyId, source.date, source.out, replyCursor.intValue(1), ignoredRestrictions)
                                    val raw = if (cached.hasTextSpoiler && cached.source != null && !cached.source.message.isNullOrBlank()) {
                                        maskSpoilerText(cached.source.message, cached.source.entities)
                                    } else {
                                        cached.text
                                    }
                                    raw.ifBlank { "媒体消息" }.take(180)
                                }
                            } finally { buffer.reuse() }
                        }
                    } finally { replyCursor.dispose() }
                }.takeIf { it.isNotEmpty() }
                formatSpecialReplyPreview(header, replyId, cachedText)
            }
            row.copy(replyPreview = preview)
        }
    }
}

internal suspend fun loadCachedMessages(key: ChatKey, query: CacheQuery = CacheQuery()): List<CachedMessage> = suspendCancellableCoroutine { continuation ->
    val storage = MessagesStorage.getInstance(key.account.slot)
    storage.storageQueue.postRunnable {
        if (!continuation.isActive) return@postRunnable
        val result = runCatching {
            check(key.account.isCurrent()) { "Account changed" }
            val rows = readCachedMessages(storage.database, key, query).map { row -> row.copy(media = row.source?.let { cachedMedia(it, key.account.slot) }) }
            val merged = if ((SharedConfig.antiDeleteEnabled || SharedConfig.repeatViewOnceEnabled) && query.after == null) {
                // P1-3: merge archived (deleted / view-once) messages into the page instead of only flagging rows.
                runCatching {
                    mergeArchivedMessages(key, query, rows, ignoredRestrictionReasonsForAccount(key.account.slot))
                }.getOrDefault(rows)
            } else rows
            // P2-A1: enrich (sender names, service texts) on the storage thread, not the main thread.
            merged.map { row -> enrichCachedMessage(row, key.account.slot) }
        }
        AndroidUtilities.runOnUIThread {
            if (continuation.isActive) continuation.resumeWith(if (key.account.isCurrent()) result
            else Result.failure(IllegalStateException("Account changed")))
        }
    }
}

/** Sorts newest first (date, then id) — the order used by every cached page. */
internal fun sortCachedNewestFirst(rows: List<CachedMessage>): List<CachedMessage> =
    rows.sortedWith(compareByDescending<CachedMessage> { it.date }.thenByDescending { it.id })

/** Must run on the storage queue. */
private fun mergeArchivedMessages(key: ChatKey, query: CacheQuery, rows: List<CachedMessage>, ignored: Set<String>): List<CachedMessage> {
    val archive = LocalMessageArchive.getInstance(key.account.slot)
    val loaded = ArrayList(rows.mapNotNull { it.source })
    val latestPage = query.before == null && query.anchorId == 0
    val maxId = if (latestPage || rows.isEmpty()) 0 else (rows.maxOf { it.id } + 1)
    val archived = archive.loadMessages(key.dialogId, loaded, maxId, (query.limit ?: rows.size) + 20, key.topicId)
    if (archived.isEmpty()) return rows
    val archivedAll = archived.map { it.id }.toSet()
    val inserted = archive.mergeMessages(key.dialogId, loaded, ArrayList(archived))
    val existing = rows.map { row -> if (row.id in archivedAll) row.copy(antiDeleted = true) else row }
    val extra = archived.filter { it.id in inserted }.map { msg ->
        cachedMessage(msg, msg.id, msg.date, msg.out, 0, ignored)
            .copy(antiDeleted = true, media = cachedMedia(msg, key.account.slot))
    }
    return sortCachedNewestFirst(existing + extra)
}

/** Keyset pages; a saved anchor starts a bounded window even deep in the local history. */
internal class CachedHistory(private val read: suspend (CacheQuery) -> List<CachedMessage>) {
    var messages by mutableStateOf(emptyList<CachedMessage>()); private set
    var initialized by mutableStateOf(false); private set
    var loading by mutableStateOf(false); private set
    var failure by mutableStateOf<Throwable?>(null); private set
    var hasOlder by mutableStateOf(false); private set
    var hasNewer by mutableStateOf(false); private set
    private val mutex = Mutex()
    private var retryAction: (suspend () -> Unit)? = null
    private suspend fun update(action: suspend () -> Unit) = mutex.withLock {
        loading = true; failure = null; retryAction = action
        try { action() } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { failure = error }
        finally { loading = false }
    }
    suspend fun open(anchorId: Int = 0) = update {
        val rows = read(CacheQuery(anchorId = anchorId, limit = 101))
        val newer = rows.firstOrNull()?.let { read(CacheQuery(after = it.cursor, limit = 1)).isNotEmpty() } ?: false
        messages = rows.take(100); hasOlder = rows.size > 100; hasNewer = newer; initialized = true
    }
    suspend fun older() {
        if (loading || !hasOlder) return
        update {
            val rows = read(CacheQuery(before = messages.lastOrNull()?.cursor, limit = 101))
            messages = (messages + rows.take(100)).distinctBy { it.id }
            hasOlder = rows.size > 100
        }
    }
    suspend fun newer() {
        if (loading || !hasNewer) return
        update {
            val rows = read(CacheQuery(after = messages.firstOrNull()?.cursor, ascending = true, limit = 101))
            messages = (rows.take(100).asReversed() + messages).distinctBy { it.id }
            hasNewer = rows.size > 100
        }
    }
    suspend fun refresh() {
        if (!initialized || messages.isEmpty()) { open(); return }
        update {
            // Re-read the loaded interval so edits/deletions are reconciled, including older pages.
            // ponytail: keep the user-loaded interval in memory; use an evicting window if profiling requires it.
            var rows = read(CacheQuery(before = if (hasNewer) messages.first().cursor else null,
                after = messages.last().cursor, inclusive = true, limit = null))
            if (rows.isEmpty()) rows = read(CacheQuery()).take(100)
            val older = rows.lastOrNull()?.let { read(CacheQuery(before = it.cursor, limit = 1)).isNotEmpty() } ?: false
            val newer = rows.firstOrNull()?.let { read(CacheQuery(after = it.cursor, limit = 1)).isNotEmpty() } ?: false
            messages = rows; hasOlder = older; hasNewer = newer
        }
    }
    suspend fun retry() { retryAction?.let { if (!loading) update(it) } }

    /** P2-A1: re-resolves downloaded media for the loaded window on a background thread (no SQL). */
    suspend fun remapMedia(account: Int) {
        if (loading) return
        mutex.withLock {
            val snapshot = messages
            if (snapshot.isEmpty()) return@withLock
            val mapped = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                snapshot.map { row ->
                    val source = row.source ?: return@map row
                    val media = runCatching { cachedMedia(source, account) }.getOrNull() ?: return@map row
                    if (media == row.media) row else row.copy(media = media)
                }
            }
            if (messages === snapshot) messages = mapped
        }
    }
}
