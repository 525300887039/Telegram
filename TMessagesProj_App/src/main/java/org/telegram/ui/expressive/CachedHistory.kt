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

/**
 * Whether the header only places the message in its thread. It then points at the channel post or the forum topic that
 * the screen is already showing; a reply to a message inside the thread names the root in reply_to_top_id as well.
 */
internal fun isThreadRootOnly(header: TLRPC.MessageReplyHeader, key: ChatKey): Boolean {
    val peer = DialogObject.getPeerDialogId(header.reply_to_peer_id)
    return (peer == 0L || peer == key.dialogId) && header.reply_to_top_id == 0 && header.quote_text.isNullOrBlank() &&
        (header.forum_topic || key.isCommentThread && header.reply_to_msg_id.toLong() == key.topicId)
}

internal data class CachedMessagesSqlSpec(
    val table: String,
    val scope: String,
    val args: List<Any>,
    val holesTable: String,
    val holesScope: String,
    val holesArgs: List<Any>,
    val replyTable: String,
    val replyScope: String,
    val replyArgsPrefix: List<Any>,
    val encrypted: Boolean
)

/** P0-6 / P2-B6: routes SQLite queries across normal dialogs, forum topics (`messages_topics`), and channel comment threads (`messages_v2.thread_reply_id`). */
internal fun cachedMessagesSqlSpec(key: ChatKey): CachedMessagesSqlSpec {
    val encrypted = isSecretDialog(key.dialogId)
    val isComment = key.isCommentThread && key.topicId > 0L
    val isForumTopic = !key.isCommentThread && key.topicId > 0L
    return when {
        isComment -> CachedMessagesSqlSpec(
            table = "messages_v2",
            scope = "uid = ? AND thread_reply_id = ?",
            args = listOf(key.dialogId, key.topicId),
            holesTable = "messages_holes_topics",
            holesScope = "uid = ? AND topic_id = ?",
            holesArgs = listOf(key.dialogId, key.topicId),
            replyTable = "messages_v2",
            replyScope = "uid = ?",
            replyArgsPrefix = listOf(key.dialogId),
            encrypted = false
        )
        isForumTopic -> CachedMessagesSqlSpec(
            table = "messages_topics",
            scope = "uid = ? AND topic_id = ?",
            args = listOf(key.dialogId, key.topicId),
            holesTable = "messages_holes_topics",
            holesScope = "uid = ? AND topic_id = ?",
            holesArgs = listOf(key.dialogId, key.topicId),
            replyTable = "messages_topics",
            replyScope = "uid = ? AND topic_id = ?",
            replyArgsPrefix = listOf(key.dialogId, key.topicId),
            encrypted = false
        )
        else -> CachedMessagesSqlSpec(
            table = "messages_v2",
            scope = "uid = ?",
            args = listOf(key.dialogId),
            holesTable = "messages_holes",
            holesScope = "uid = ?",
            holesArgs = listOf(key.dialogId),
            replyTable = "messages_v2",
            replyScope = "uid = ?",
            replyArgsPrefix = listOf(key.dialogId),
            encrypted = encrypted
        )
    }
}

/** The schema only changes when MessagesStorage recreates the database, so PRAGMA results are kept per instance. */
private val tableColumnCache = java.util.WeakHashMap<SQLiteDatabase, MutableMap<String, Boolean>>()

private fun hasTableColumn(database: SQLiteDatabase, table: String, column: String): Boolean {
    val cacheKey = "$table.$column"
    synchronized(tableColumnCache) { tableColumnCache[database]?.get(cacheKey) }?.let { return it }
    val found = runCatching {
        val cursor = database.queryFinalized("PRAGMA table_info($table)")
        try {
            var hit = false
            while (!hit && cursor.next()) hit = column.equals(cursor.stringValue(1), ignoreCase = true)
            hit
        } finally { cursor.dispose() }
    }.getOrNull() ?: return false
    synchronized(tableColumnCache) { tableColumnCache.getOrPut(database) { HashMap() }[cacheKey] = found }
    return found
}

/** All SQL is confined to the selected account's storage queue and dialog/topic. */
internal fun readCachedMessages(database: SQLiteDatabase, key: ChatKey, query: CacheQuery = CacheQuery()): List<CachedMessage> {
    require(isSupportedDialogId(key.dialogId))
    require(key.topicId >= 0 && (key.topicId == 0L || DialogObject.isChatDialog(key.dialogId)))
    require(query.limit == null || query.limit in 1..101)
    val spec = cachedMessagesSqlSpec(key)
    val table = spec.table
    val scope = spec.scope
    val args = ArrayList<Any>(spec.args)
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
        // P2-B6: secret chat local negative IDs decrease as newer messages arrive.
        val midOp = if (spec.encrypted) (if (operator == "<") ">" else "<") else operator
        where.append(" AND (date $operator ? OR (date = ? AND mid $midOp${if (inclusive) "=" else ""} ?))")
        args.add(cursor.date); args.add(cursor.date); args.add(cursor.id)
    }
    bound(before, "<"); bound(query.after, ">")
    val order = if (query.ascending) "ASC" else "DESC"
    val midOrder = if (spec.encrypted) (if (query.ascending) "DESC" else "ASC") else order
    val limit = if (query.limit != null) { args.add(query.limit); " LIMIT ?" } else ""
    val outboxMax = runCatching {
        if (!key.isCommentThread && key.topicId > 0L) {
            val c = database.queryFinalized("SELECT read_outbox FROM topics WHERE did = ? AND topic_id = ?", key.dialogId, key.topicId)
            try { if (c.next()) c.intValue(0) else 0 } finally { c.dispose() }
        } else 0
    }.getOrDefault(0).let { topicOutbox ->
        if (topicOutbox > 0) topicOutbox else runCatching {
            val c = database.queryFinalized("SELECT outbox_max FROM dialogs WHERE did = ?", key.dialogId)
            try { if (c.next()) c.intValue(0) else 0 } finally { c.dispose() }
        }.getOrDefault(0)
    }
    val readStateSelect = if (hasTableColumn(database, table, "read_state")) "read_state" else "0"
    val cursor = database.queryFinalized("SELECT mid, data, date, out, ttl, send_state, $readStateSelect FROM $table WHERE $where ORDER BY date $order, mid $midOrder$limit", *args.toTypedArray())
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
            // The stored payload keeps the flag the message arrived with; what was read since is only in read_state.
            if ((cursor.intValue(6) and 2) != 0) message.media_unread = false
            if (message.id < 0) {
                val random = database.queryFinalized("SELECT random_id FROM randoms_v2 WHERE mid = ? AND uid = ?", message.id, key.dialogId)
                try { if (random.next()) message.random_id = random.longValue(0) } finally { random.dispose() }
            }
            val row = cachedMessage(message, message.id, message.date, message.out, cursor.intValue(4), ignoredRestrictions)
            val readState = cursor.intValue(6)
            val unread = if (row.mine && (row.id > 0 || (spec.encrypted && row.sendState == 0))) {
                !isOutgoingMessageRead(row.id, readState, outboxMax, encrypted = spec.encrypted)
            } else false
            messages.add(if (unread) row.copy(unread = true) else row)
        }
    } finally { cursor.dispose() }
    val holesTable = spec.holesTable
    val holesCursor = database.queryFinalized("SELECT start, end FROM $holesTable WHERE ${spec.holesScope} AND end > start + 1", *spec.holesArgs.toTypedArray())
    val holes = ArrayList<Pair<Int, Int>>()
    try { while (holesCursor.next()) holes.add(holesCursor.intValue(0) to holesCursor.intValue(1)) }
    finally { holesCursor.dispose() }
    val ordered = sortCachedNewestFirst(messages, encrypted = spec.encrypted)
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
        if (header == null || replyId == 0 || isThreadRootOnly(header, key)) row else {
            val peer = DialogObject.getPeerDialogId(header.reply_to_peer_id)
            val preview = if (peer != 0L && peer != key.dialogId) {
                "跨会话引用 #$replyId"
            } else if (header.reply_to_scheduled || !header.quote_text.isNullOrBlank()) {
                formatSpecialReplyPreview(header, replyId, null)
            } else {
                val cachedText = replies.getOrPut(replyId) {
                    val replyArgs = ArrayList<Any>(spec.replyArgsPrefix).apply { add(replyId) }
                    val replyCursor = database.queryFinalized("SELECT data, ttl FROM ${spec.replyTable} WHERE ${spec.replyScope} AND mid = ?", *replyArgs.toTypedArray())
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

/** Re-reads one message (fresh TL source) from the local cache; null once it is gone. */
internal suspend fun loadCachedMessage(key: ChatKey, id: Int): CachedMessage? =
    loadCachedMessages(key, CacheQuery(anchorId = id, limit = 1)).firstOrNull { it.id == id }

internal suspend fun loadCachedMessages(key: ChatKey, query: CacheQuery = CacheQuery()): List<CachedMessage> = suspendCancellableCoroutine { continuation ->
    val storage = MessagesStorage.getInstance(key.account.slot)
    storage.storageQueue.postRunnable {
        if (!continuation.isActive) return@postRunnable
        val result = runCatching {
            check(key.account.isCurrent()) { "Account changed" }
            val rows = readCachedMessages(storage.database, key, query).map { row -> row.copy(media = row.source?.let { cachedMedia(it, key.account.slot) }) }
            val isAfterProbe = query.limit == 1 && query.after != null && query.before == null
            val merged = if ((SharedConfig.antiDeleteEnabled || SharedConfig.repeatViewOnceEnabled) && !isAfterProbe) {
                // P1-3: merge archived (deleted / view-once) messages on initial pages and refresh() windows too.
                runCatching {
                    mergeArchivedMessages(key, query, rows, ignoredRestrictionReasonsForAccount(key.account.slot))
                }.getOrDefault(rows)
            } else rows
            // P2-A1: enrich (sender names, service texts) on the storage thread, not the main thread.
            runCatching { loadCachedPeers(key.account.slot, merged) }.onFailure { FileLog.e(it) }
            merged.map { row -> enrichCachedMessage(row, key.account.slot) }
        }
        AndroidUtilities.runOnUIThread {
            if (continuation.isActive) continuation.resumeWith(if (key.account.isCurrent()) result
            else Result.failure(IllegalStateException("Account changed")))
        }
    }
}

/** After a restart only the database knows most of the people and chats that [rows] name. Storage queue only. */
private fun loadCachedPeers(slot: Int, rows: List<CachedMessage>) {
    val controller = MessagesController.getInstance(slot)
    val storage = MessagesStorage.getInstance(slot)
    val users = ArrayList<Long>()
    val chats = ArrayList<Long>()
    rows.forEach { row -> row.source?.let { MessagesStorage.addUsersAndChatsFromMessage(it, users, chats, null) } }
    controller.putUsers(storage.getUsers(users.filterTo(ArrayList()) { controller.getUser(it) == null }), true)
    val missing = storage.getChats(chats.filterTo(ArrayList()) { controller.getChat(it) == null })
    controller.putChats(missing.filterTo(ArrayList()) { it !is TLRPC.TL_community }, true)
}

/** Sorts newest first (date, then id — decreasing negative ids are newer in secret chats). */
internal fun sortCachedNewestFirst(rows: List<CachedMessage>, encrypted: Boolean = false): List<CachedMessage> =
    if (encrypted) rows.sortedWith(compareByDescending<CachedMessage> { it.date }.thenBy { it.id })
    else rows.sortedWith(compareByDescending<CachedMessage> { it.date }.thenByDescending { it.id })

internal fun cursorCompareMessage(msgDate: Int, msgId: Int, cursor: CacheCursor, encrypted: Boolean): Int {
    if (msgDate != cursor.date) return msgDate.compareTo(cursor.date)
    return if (encrypted) cursor.id.compareTo(msgId) else msgId.compareTo(cursor.id)
}

internal fun messageMatchesArchiveQueryBounds(msgDate: Int, msgId: Int, query: CacheQuery, encrypted: Boolean): Boolean {
    query.before?.let { before ->
        val c = cursorCompareMessage(msgDate, msgId, before, encrypted)
        if (!(c < 0 || (query.inclusive && c == 0))) return false
    }
    query.after?.let { after ->
        val c = cursorCompareMessage(msgDate, msgId, after, encrypted)
        if (!(c > 0 || (query.inclusive && c == 0))) return false
    }
    return true
}

/** Must run on the storage queue. */
private fun mergeArchivedMessages(key: ChatKey, query: CacheQuery, rows: List<CachedMessage>, ignored: Set<String>): List<CachedMessage> {
    val secret = isSecretDialog(key.dialogId)
    val archive = LocalMessageArchive.getInstance(key.account.slot)
    val loaded = ArrayList(rows.mapNotNull { it.source })
    val maxId = when {
        secret -> 0
        query.before != null -> (query.before.id + if (query.inclusive) 1 else 0).coerceAtLeast(1)
        query.anchorId > 0 -> (if (rows.isNotEmpty()) rows.maxOf { it.id } else query.anchorId) + 1
        else -> 0
    }
    val archived = archive.loadMessages(key.dialogId, loaded, maxId, (query.limit ?: rows.size) + 20, key.topicId)
    if (archived.isEmpty()) return rows
    val archivedAll = archived.map { it.id }.toSet()
    val inserted = archive.mergeMessages(key.dialogId, loaded, ArrayList(archived))
    val existing = rows.map { row -> if (row.id in archivedAll) row.copy(antiDeleted = true) else row }
    val extra = archived
        .filter { it.id in inserted && messageMatchesArchiveQueryBounds(it.date, it.id, query, secret) }
        .map { msg ->
            cachedMessage(msg, msg.id, msg.date, msg.out, 0, ignored)
                .copy(antiDeleted = true, media = cachedMedia(msg, key.account.slot))
        }
    if (extra.isEmpty() && existing === rows) return rows
    val sorted = sortCachedNewestFirst(existing + extra, encrypted = secret)
    return if (query.ascending) sorted.asReversed() else sorted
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
