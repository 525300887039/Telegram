package org.telegram.ui.expressive

import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.telegram.SQLite.SQLiteCursor
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC

internal data class CacheCursor(val date: Int, val id: Int)
internal val CachedMessage.cursor get() = CacheCursor(date, id)
internal data class CacheQuery(
    val before: CacheCursor? = null, val after: CacheCursor? = null,
    val inclusive: Boolean = false, val ascending: Boolean = false,
    val limit: Int? = 100, val anchorId: Int = 0,
    /** Only messages that came after the one with this id, which need not be cached. */
    val newerThan: Int? = null
)

/** Server ids rise with every message. The local ids of a secret chat fall. */
internal fun isNewerMessage(id: Int, than: Int, secret: Boolean): Boolean = if (secret) id < than else id > than


/** What a message says in a line about it, such as a reply to it. What is hidden in it stays hidden. */
internal val CachedMessage.preview: String
    get() = (if (hasTextSpoiler) maskSpoilerText(text, entities) else text).ifBlank { "媒体消息" }.take(180)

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
    if (header?.reply_to_ephemeral == true) return "限时消息 #$replyId"
    return describeMediaFallback(header?.reply_media).ifBlank { "原消息未加载" }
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

private fun SQLiteDatabase.hasRow(sql: String, args: List<Any>): Boolean {
    val cursor = queryFinalized(sql, *args.toTypedArray())
    try { return cursor.next() } finally { cursor.dispose() }
}

private fun SQLiteDatabase.change(sql: String, args: List<Any>) {
    val state = executeFast(sql)
    try {
        state.requery()
        args.forEachIndexed { index, value -> state.bindLong(index + 1, (value as Number).toLong()) }
        state.step()
    } finally { state.dispose() }
}

/**
 * Whether messages of this chat can appear on the server without the database hearing of them. [recordMissingMessages]
 * marks such a chat with a hole that has no end.
 */
internal fun missesUpdates(database: SQLiteDatabase, key: ChatKey): Boolean {
    val spec = cachedMessagesSqlSpec(key)
    return database.hasRow("SELECT 1 FROM ${spec.holesTable} WHERE ${spec.holesScope} AND end = ?", spec.holesArgs + Int.MAX_VALUE)
}

/**
 * The native storage records the messages it lacks for the chats in the chat list and for known topics. For any other
 * chat, such as a channel that was not joined or the comments of a post, the record starts here: all of it is missing,
 * until an answer of the server closes the part that it covers. Storage queue only.
 */
internal fun recordMissingMessages(database: SQLiteDatabase, key: ChatKey) {
    if (isSecretDialog(key.dialogId)) return
    val spec = cachedMessagesSqlSpec(key)
    val recorded = when {
        key.isCommentThread -> false
        key.topicId != 0L -> database.hasRow("SELECT 1 FROM topics WHERE did = ? AND topic_id = ?", listOf(key.dialogId, key.topicId))
        else -> database.hasRow("SELECT 1 FROM dialogs WHERE did = ?", listOf(key.dialogId))
    }
    val open = missesUpdates(database, key)
    val args = spec.holesArgs + Int.MAX_VALUE
    // Once the chat was joined, the native storage started a record of its own.
    if (recorded && open) database.change("DELETE FROM ${spec.holesTable} WHERE ${spec.holesScope} AND end = ?", args)
    else if (!recorded && !open) database.change("REPLACE INTO ${spec.holesTable} VALUES(${spec.holesArgs.joinToString { "?" }}, 0, ?)", args)
}

/** The message in a [column] of the row, or null when there is none that can be read. */
internal fun SQLiteCursor.message(column: Int): TLRPC.Message? = byteBufferValue(column)?.let { buffer ->
    try { TLRPC.Message.TLdeserialize(buffer, buffer.readInt32(false), false) } finally { buffer.reuse() }
}

/** A message in a line about it: what it says, and whose it is. */
private class QuotedMessage(val text: String, val senderId: Long)

/** The [CachedMessage.preview] of the message with this [id], or null when the cache does not have it. Storage queue only. */
internal fun cachedPreview(database: SQLiteDatabase, spec: CachedMessagesSqlSpec, id: Int, ignoredRestrictions: Set<String>): String? =
    cachedQuote(database, spec, id, ignoredRestrictions)?.text

private fun cachedQuote(database: SQLiteDatabase, spec: CachedMessagesSqlSpec, id: Int, ignoredRestrictions: Set<String>): QuotedMessage? {
    val cursor = database.queryFinalized("SELECT data, ttl FROM ${spec.replyTable} WHERE ${spec.replyScope} AND mid = ?", *(spec.replyArgsPrefix + id).toTypedArray())
    try {
        if (!cursor.next()) return null
        val source = cursor.message(0) ?: return QuotedMessage("原消息无法读取", 0L)
        return QuotedMessage(cachedMessage(source, id, source.date, source.out, cursor.intValue(1), ignoredRestrictions).preview, DialogObject.getPeerDialogId(source.from_id))
    } finally { cursor.dispose() }
}

/** The message that is [replied] to, if this device has it. Storage queue only. */
private fun repliedMessage(database: SQLiteDatabase, key: ChatKey, spec: CachedMessagesSqlSpec, replied: PeerLink, ignoredRestrictions: Set<String>): QuotedMessage? {
    // One from another topic is only among all the messages of the chat.
    val places = listOfNotNull(spec.takeIf { replied.dialogId == key.dialogId }, cachedMessagesSqlSpec(ChatKey(key.account, replied.dialogId)))
    return places.distinct().firstNotNullOfOrNull { cachedQuote(database, it, replied.messageId, ignoredRestrictions) }
}

/**
 * The message [replyId] by the copy that came from the server: see [nativeLoadReplies]. It is kept with the reply [id]. Among
 * the messages of the chat it would stand without those around it. Storage queue only.
 */
private fun fetchedMessage(database: SQLiteDatabase, spec: CachedMessagesSqlSpec, id: Int, replyId: Int, ignoredRestrictions: Set<String>): QuotedMessage? {
    if (!hasTableColumn(database, spec.table, "replydata")) return null
    val cursor = database.queryFinalized("SELECT replydata FROM ${spec.table} WHERE ${spec.scope} AND mid = ? AND reply_to_message_id = ?",
        *(spec.args + id + replyId).toTypedArray())
    try {
        val source = (if (cursor.next()) cursor.message(0) else null) ?: return null
        return if (source is TLRPC.TL_messageEmpty) QuotedMessage("原消息已删除", 0L)
        else QuotedMessage(cachedMessage(source, replyId, source.date, source.out, 0, ignoredRestrictions).preview, DialogObject.getPeerDialogId(source.from_id))
    } finally { cursor.dispose() }
}

/** The rows of the chat that [query] bounds, as a WHERE clause for [CachedMessagesSqlSpec.table] with its arguments. */
private fun boundedRows(database: SQLiteDatabase, spec: CachedMessagesSqlSpec, query: CacheQuery): Pair<String, ArrayList<Any>> {
    val args = ArrayList<Any>(spec.args)
    var before = query.before
    var inclusive = query.inclusive
    if (query.anchorId != 0) {
        val anchor = database.queryFinalized("SELECT date, mid FROM ${spec.table} WHERE ${spec.scope} AND mid = ?", *args.toTypedArray(), query.anchorId)
        try { if (anchor.next()) { before = CacheCursor(anchor.intValue(0), anchor.intValue(1)); inclusive = true } }
        finally { anchor.dispose() }
    }
    val where = StringBuilder(spec.scope)
    fun bound(cursor: CacheCursor?, operator: String) {
        if (cursor == null) return
        // P2-B6: secret chat local negative IDs decrease as newer messages arrive.
        val midOp = if (spec.encrypted) (if (operator == "<") ">" else "<") else operator
        where.append(" AND (date $operator ? OR (date = ? AND mid $midOp${if (inclusive) "=" else ""} ?))")
        args.add(cursor.date); args.add(cursor.date); args.add(cursor.id)
    }
    bound(before, "<"); bound(query.after, ">")
    query.newerThan?.let { where.append(if (spec.encrypted) " AND mid < ?" else " AND mid > ?"); args.add(it) }
    return where.toString() to args
}

/** Whether the cache has any row that [query] bounds, without reading it. Storage queue only. */
internal fun hasCachedMessages(database: SQLiteDatabase, key: ChatKey, query: CacheQuery): Boolean {
    val spec = cachedMessagesSqlSpec(key)
    val (where, args) = boundedRows(database, spec, query)
    return database.hasRow("SELECT 1 FROM ${spec.table} WHERE $where LIMIT 1", args)
}

/** All SQL is confined to the selected account's storage queue and dialog/topic. */
internal fun readCachedMessages(database: SQLiteDatabase, key: ChatKey, query: CacheQuery = CacheQuery()): List<CachedMessage> {
    require(isSupportedDialogId(key.dialogId))
    require(key.topicId >= 0 && (key.topicId == 0L || DialogObject.isChatDialog(key.dialogId)))
    require(query.limit == null || query.limit in 1..101)
    val spec = cachedMessagesSqlSpec(key)
    val table = spec.table
    val scope = spec.scope
    val (where, args) = boundedRows(database, spec, query)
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
    fun column(name: String, other: String = "0") = if (hasTableColumn(database, table, name)) name else other
    val cursor = database.queryFinalized(
        "SELECT mid, data, date, out, ttl, send_state, ${column("read_state")}, ${column("media")}, ${column("forwards")}, ${column("replies_data", "NULL")} " +
            "FROM $table WHERE $where ORDER BY date $order, mid $midOrder$limit", *args.toTypedArray())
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
            // The same goes for how often it was seen and forwarded, and for its comments.
            if ((message.flags and TLRPC.MESSAGE_FLAG_HAS_VIEWS) != 0) {
                message.views = maxOf(message.views, cursor.intValue(7))
                message.forwards = maxOf(message.forwards, cursor.intValue(8))
            }
            cursor.byteBufferValue(9)?.let { replies ->
                try { TLRPC.MessageReplies.TLdeserialize(replies, replies.readInt32(false), false)?.let { message.replies = it } } finally { replies.reuse() }
            }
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
    fun missingBetween(older: Int, newer: Int): Boolean =
        holes.any { (start, end) -> maxOf(start.toLong(), older.toLong()) + 1 < minOf(end.toLong(), newer.toLong()) }
    val ordered = sortCachedNewestFirst(messages, encrypted = spec.encrypted).filter { it.id > 0 }
    // The oldest row is compared with the one that the next page starts with.
    val next = ordered.lastOrNull()?.let { row ->
        val older = database.queryFinalized("SELECT mid FROM $table WHERE $scope AND mid > 0 AND (date < ? OR (date = ? AND mid < ?)) ORDER BY date DESC, mid DESC LIMIT 1",
            *spec.args.toTypedArray(), row.date, row.date, row.id)
        try { if (older.next()) older.intValue(0) else null } finally { older.dispose() }
    }
    val gaps = ordered.mapIndexedNotNull { index, row ->
        val olderId = ordered.getOrNull(index + 1)?.id ?: next
        row.id.takeIf { olderId != null && row.id > olderId && missingBetween(olderId, row.id) }
    }.toSet()
    // Look up each referenced message once.
    val notHere = QuotedMessage("", 0L)
    val originals = HashMap<PeerLink, QuotedMessage>()
    return messages.map { original ->
        val row = original.copy(olderGap = original.id in gaps)
        val header = row.source?.reply_to
        val replied = row.replied(key.dialogId)
        if (header == null || replied == null || isThreadRootOnly(header, key)) return@map row
        val quoted = header.reply_to_scheduled || !header.quote_text.isNullOrBlank()
        val found = if (header.reply_to_scheduled) null else
            originals.getOrPut(replied) { repliedMessage(database, key, spec, replied, ignoredRestrictions) ?: notHere }.takeIf { it !== notHere }
                ?: fetchedMessage(database, spec, row.id, replied.messageId, ignoredRestrictions)
        row.copy(
            replyPreview = formatSpecialReplyPreview(header, replied.messageId, if (quoted) null else found?.text),
            replySenderId = found?.senderId ?: 0L,
            replyMissing = found == null && !quoted && !header.reply_to_ephemeral
        )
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
            recordMissingMessages(storage.database, key)
            val rows = readCachedMessages(storage.database, key, query).map { row -> row.copy(media = row.source?.let { cachedMedia(it, key.account.slot) }) }
            val merged = if (query.mergesArchive) {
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

/** Whether a read adds what the archive keeps: messages that were taken back, or seen only once. A look for newer ones does not. */
private val CacheQuery.mergesArchive: Boolean
    get() = (SharedConfig.antiDeleteEnabled || SharedConfig.repeatViewOnceEnabled) && !(limit == 1 && anchorId == 0 && before == null)

/** Whether [loadCachedMessages] finds anything for [query]. What the archive adds comes with a full read only. */
internal suspend fun cachedMessagesExist(key: ChatKey, query: CacheQuery): Boolean {
    if (query.mergesArchive) return loadCachedMessages(key, query).isNotEmpty()
    // Without an answer the history assumes that there is more, and the next read tells.
    return readStorage(key, true) { hasCachedMessages(it, key, query) }
}

/** After a restart only the database knows most of the people and chats that [rows] name. Storage queue only. */
private fun loadCachedPeers(slot: Int, rows: List<CachedMessage>) {
    val users = ArrayList<Long>()
    val chats = ArrayList<Long>()
    rows.forEach { row ->
        val source = row.source ?: return@forEach
        MessagesStorage.addUsersAndChatsFromMessage(source, users, chats, null)
        val replied = listOfNotNull(source.reply_to?.reply_to_peer_id, source.reply_to?.reply_from?.from_id).map(DialogObject::getPeerDialogId)
        (replied + row.replySenderId).forEach { id -> if (id > 0) users.add(id) else if (id < 0) chats.add(-id) }
    }
    loadStoredPeers(slot, users, chats)
}

/** Reads into memory what is not there yet. Storage queue only. */
internal fun loadStoredPeers(slot: Int, users: List<Long>, chats: List<Long>) {
    val controller = MessagesController.getInstance(slot)
    val storage = MessagesStorage.getInstance(slot)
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
    return query.newerThan?.let { isNewerMessage(msgId, it, encrypted) } ?: true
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
    // A full page toward the present ends with its newest row: what lies beyond belongs to the next page.
    val end = rows.lastOrNull()?.takeIf { query.ascending && rows.size == query.limit }?.cursor
    val extra = archived
        .filter { it.id in inserted && messageMatchesArchiveQueryBounds(it.date, it.id, query, secret) }
        .filter { end == null || cursorCompareMessage(it.date, it.id, end, secret) < 0 }
        .map { msg ->
            cachedMessage(msg, msg.id, msg.date, msg.out, 0, ignored)
                .copy(antiDeleted = true, media = cachedMedia(msg, key.account.slot))
        }
    if (extra.isEmpty() && existing === rows) return rows
    val sorted = sortCachedNewestFirst(existing + extra, encrypted = secret)
    return if (query.ascending) sorted.asReversed() else sorted
}

/** Which messages to ask the server for, as seen from one of them. [Latest] is the few newest ones of the chat. */
internal enum class HistoryPage { Older, Newer, Around, Latest }

/** Rows with the newest first: those up to the first one that has messages missing behind it. */
private fun List<CachedMessage>.untilGap(): List<CachedMessage> =
    indexOfFirst { it.olderGap }.let { gap -> if (gap < 0) this else take(gap + 1) }

/** Rows with the oldest first: those before the first one that has messages missing in front of it, not counting [skip]. */
private fun List<CachedMessage>.beforeGap(skip: Int = 0): List<CachedMessage> =
    drop(skip).indexOfFirst { it.olderGap }.let { gap -> if (gap < 0) this else take(skip + gap) }

internal const val HISTORY_PAGE_SIZE = 100
internal const val HISTORY_MAX_WINDOW = 400

/** Active viewport state reported from the chat list so sliding-window eviction never drops visible or pinned rows. */
internal data class HistoryViewport(
    val anchorId: Int = 0,
    val visibleIds: Set<Int> = emptySet(),
    val pinnedAnchorId: Int = 0
)

/** Tracks boundary message IDs for prefetching so paging never stalls once window size stays constant at the cap. */
internal class HistoryPrefetchTracker {
    var olderAskedAtId: Int? = null; private set
    var newerAskedAtId: Int? = null; private set

    fun shouldAskNewer(newestId: Int?): Boolean {
        if (newestId == null || newerAskedAtId == newestId) return false
        newerAskedAtId = newestId
        return true
    }

    fun shouldAskOlder(oldestId: Int?): Boolean {
        if (oldestId == null || olderAskedAtId == oldestId) return false
        olderAskedAtId = oldestId
        return true
    }

    fun reset() {
        olderAskedAtId = null
        newerAskedAtId = null
    }
}

private fun addMediaIdentifier(out: MutableList<String>, raw: String?) {
    val name = raw?.trim()?.takeIf { it.isNotEmpty() }?.substringAfterLast('/') ?: return
    out.add(name)
    val stem = name.substringBeforeLast('.', "")
    if (stem.isNotEmpty() && stem != name) out.add(stem)
}

private fun addAttachmentIdentifiers(out: MutableList<String>, attach: org.telegram.tgnet.TLObject?) {
    if (attach == null) return
    runCatching { FileLoader.getAttachFileName(attach) }.getOrNull()?.let { addMediaIdentifier(out, it) }
    when (attach) {
        is TLRPC.PhotoSize -> attach.location
            ?.takeIf { it !is TLRPC.TL_fileLocationUnavailable }
            ?.let { addMediaIdentifier(out, "${it.volume_id}_${it.local_id}") }
        is TLRPC.Document -> if (attach.id != 0L) addMediaIdentifier(out, "${attach.dc_id}_${attach.id}")
    }
}

/** Lightweight file identifiers referenced by [row] so [CachedHistory.remapMedia] only re-resolves affected messages. */
internal fun mediaFileIdentifiers(row: CachedMessage): List<String> {
    val out = ArrayList<String>(4)
    addMediaIdentifier(out, row.media?.file?.name)
    addMediaIdentifier(out, row.media?.image?.name)
    val source = row.source ?: return out
    addMediaIdentifier(out, source.attachPath)
    when (val media = source.media) {
        is TLRPC.TL_messageMediaPhoto -> media.photo?.sizes.orEmpty().forEach { size ->
            if (size !is TLRPC.TL_photoStrippedSize && size !is TLRPC.TL_photoPathSize) addAttachmentIdentifiers(out, size)
        }
        is TLRPC.TL_messageMediaDocument -> media.document?.let { doc ->
            addAttachmentIdentifiers(out, doc)
            doc.thumbs.orEmpty().forEach { thumb ->
                if (thumb !is TLRPC.TL_photoStrippedSize && thumb !is TLRPC.TL_photoPathSize) addAttachmentIdentifiers(out, thumb)
            }
        }
        is TLRPC.TL_messageMediaWebPage -> media.webpage?.let { page ->
            page.photo?.sizes.orEmpty().forEach { size ->
                if (size !is TLRPC.TL_photoStrippedSize && size !is TLRPC.TL_photoPathSize) addAttachmentIdentifiers(out, size)
            }
            page.document?.thumbs.orEmpty().forEach { thumb ->
                if (thumb !is TLRPC.TL_photoStrippedSize && thumb !is TLRPC.TL_photoPathSize) addAttachmentIdentifiers(out, thumb)
            }
        }
    }
    return out
}

private fun buildMediaIndex(rows: List<CachedMessage>): Map<String, List<Int>> {
    val index = HashMap<String, MutableList<Int>>()
    for (row in rows) {
        if (row.media == null && row.source?.media == null && row.source?.attachPath.isNullOrBlank()) continue
        for (key in mediaFileIdentifiers(row)) {
            val ids = index.getOrPut(key) { ArrayList(2) }
            if (ids.lastOrNull() != row.id) ids.add(row.id)
        }
    }
    return index
}

/**
 * Keyset pages; a saved anchor starts a bounded window even deep in the local history.
 *
 * With [fill] the window has no holes. It ends where messages are missing from the cache, and going on from there asks
 * the server for them first; [fill] tells whether it answered. Without an answer the window goes on with whatever is
 * cached beyond, and the row in between keeps its [CachedMessage.olderGap].
 */
internal class CachedHistory(
    private val read: suspend (CacheQuery) -> List<CachedMessage>,
    private val fill: (suspend (from: Int, page: HistoryPage) -> Boolean)? = null,
    /** Whether [read] finds anything. Asked where only that matters, since it can be answered without reading. */
    private val exists: suspend (CacheQuery) -> Boolean = { read(it).isNotEmpty() },
    private val maxWindow: Int = HISTORY_MAX_WINDOW,
    private val resolveMedia: (TLRPC.Message, Int) -> CachedMedia? = ::cachedMedia
) {
    /** Whether messages are missing right after what [query] bounds: the next newer one is not here, or a gap comes before it. */
    private suspend fun gapAfter(query: CacheQuery): Boolean = read(query.copy(ascending = true, limit = 1)).firstOrNull()?.olderGap != false

    var messages by mutableStateOf(emptyList<CachedMessage>()); private set
    var initialized by mutableStateOf(false); private set
    var loading by mutableStateOf(false); private set
    var failure by mutableStateOf<Throwable?>(null); private set
    var hasOlder by mutableStateOf(false); private set
    var hasNewer by mutableStateOf(false); private set
    /** What the server is being asked for. */
    var filling by mutableStateOf<HistoryPage?>(null); private set
    private val mutex = Mutex()
    private var retryAction: (suspend () -> Unit)? = null
    private var paging = false
    // Only a committed replacement supersedes an opening or sync waiting for the network or mutex.
    @Volatile private var windowGeneration = 0L
    @Volatile private var viewport = HistoryViewport()
    private var mediaIndex: Map<String, List<Int>> = emptyMap()
    /** The cache goes on behind the last row; otherwise only the server can tell whether the chat does. */
    private var cachedOlder = false
    private var startReached = false

    fun updateViewport(next: HistoryViewport) {
        viewport = next
    }

    private suspend fun update(expectedWindow: Long? = null, action: suspend () -> Unit) = mutex.withLock {
        currentCoroutineContext().ensureActive()
        if (expectedWindow != null && expectedWindow != windowGeneration) return@withLock
        loading = true; failure = null; retryAction = action
        try { action() } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { failure = error }
        finally { loading = false }
    }
    private fun show(rows: List<CachedMessage>, older: Boolean, newer: Boolean) {
        messages = rows; cachedOlder = older; hasNewer = newer
        hasOlder = older || fill != null && !startReached
        mediaIndex = buildMediaIndex(rows)
    }
    private fun trimNewer(rows: List<CachedMessage>): Pair<List<CachedMessage>, Boolean> {
        if (rows.size <= maxWindow) return rows to false
        val desiredDrop = rows.size - maxWindow
        val vp = viewport
        var minViewportIdx = Int.MAX_VALUE
        var minPinnedIdx = Int.MAX_VALUE
        if (vp.anchorId != 0 || vp.visibleIds.isNotEmpty() || vp.pinnedAnchorId != 0) {
            rows.forEachIndexed { idx, row ->
                if (row.id == vp.anchorId || row.id in vp.visibleIds) {
                    if (idx < minViewportIdx) minViewportIdx = idx
                }
                if (vp.pinnedAnchorId != 0 && row.id == vp.pinnedAnchorId) {
                    if (idx < minPinnedIdx) minPinnedIdx = idx
                }
            }
        }
        var maxDrop = desiredDrop
        if (minViewportIdx != Int.MAX_VALUE) {
            maxDrop = minOf(maxDrop, (minViewportIdx - HISTORY_PAGE_SIZE).coerceAtLeast(0))
        }
        if (minPinnedIdx != Int.MAX_VALUE) {
            maxDrop = minOf(maxDrop, minPinnedIdx)
        }
        if (maxDrop <= 0) return rows to false
        return rows.drop(maxDrop) to true
    }
    private fun trimOlder(rows: List<CachedMessage>): Pair<List<CachedMessage>, Boolean> {
        if (rows.size <= maxWindow) return rows to false
        val desiredDrop = rows.size - maxWindow
        val vp = viewport
        var maxViewportIdx = -1
        var maxPinnedIdx = -1
        if (vp.anchorId != 0 || vp.visibleIds.isNotEmpty() || vp.pinnedAnchorId != 0) {
            rows.forEachIndexed { idx, row ->
                if (row.id == vp.anchorId || row.id in vp.visibleIds) {
                    if (idx > maxViewportIdx) maxViewportIdx = idx
                }
                if (vp.pinnedAnchorId != 0 && row.id == vp.pinnedAnchorId) {
                    if (idx > maxPinnedIdx) maxPinnedIdx = idx
                }
            }
        }
        var maxDrop = desiredDrop
        if (maxViewportIdx >= 0) {
            maxDrop = minOf(maxDrop, (rows.lastIndex - (maxViewportIdx + HISTORY_PAGE_SIZE)).coerceAtLeast(0))
        }
        if (maxPinnedIdx >= 0) {
            maxDrop = minOf(maxDrop, (rows.lastIndex - maxPinnedIdx).coerceAtLeast(0))
        }
        if (maxDrop <= 0) return rows to false
        return rows.dropLast(maxDrop) to true
    }
    private fun trimForRefresh(rows: List<CachedMessage>): Triple<List<CachedMessage>, Boolean, Boolean> {
        if (rows.size <= maxWindow) return Triple(rows, false, false)
        val vp = viewport
        val anchorIdx = if (vp.anchorId != 0) rows.indexOfFirst { it.id == vp.anchorId } else -1
        val preferTrimNewer = anchorIdx > rows.size / 2
        return if (preferTrimNewer) {
            val (afterNewer, trimmedNewer) = trimNewer(rows)
            val (afterOlder, trimmedOlder) = trimOlder(afterNewer)
            Triple(afterOlder, trimmedOlder, trimmedNewer)
        } else {
            val (afterOlder, trimmedOlder) = trimOlder(rows)
            val (afterNewer, trimmedNewer) = trimNewer(afterOlder)
            Triple(afterNewer, trimmedOlder, trimmedNewer)
        }
    }
    /** The mutex stays free meanwhile: a slow connection must not hold up what arrives. */
    private suspend fun ask(from: Int, page: HistoryPage): Boolean {
        val request = fill ?: return false
        filling = page
        return try { request(from, page) } finally { filling = null }
    }
    private suspend fun page(action: suspend () -> Unit) {
        if (paging) return
        paging = true
        try { action() } finally { paging = false }
    }
    private fun commitWindow(rows: List<CachedMessage>, older: Boolean, newer: Boolean) {
        show(rows, older, newer)
        initialized = true
        windowGeneration++
    }
    private suspend fun showFrom(anchorId: Int, exact: Boolean = false, canCommit: () -> Boolean = { true }) {
        val rows = read(CacheQuery(anchorId = anchorId, limit = HISTORY_PAGE_SIZE + 1))
        val newer = rows.firstOrNull()?.let { exists(CacheQuery(after = it.cursor, limit = 1)) } ?: false
        val shown = rows.take(HISTORY_PAGE_SIZE).let { if (fill == null) it else it.untilGap() }
        currentCoroutineContext().ensureActive()
        if (exact) check(shown.any { it.id == anchorId }) { "未找到目标消息。" }
        if (canCommit()) commitWindow(shown, older = rows.size > shown.size, newer = newer)
    }
    /** Failed or cancelled search windows must never become the general refresh button's retry target. */
    suspend fun openForJump(anchorId: Int) {
        mutex.withLock {
            // Until a first window exists, rememberChatOpening still needs to schedule its own initialization.
            loading = initialized
            try {
                showFrom(anchorId, exact = true)
                failure = null
                retryAction = null
            } finally { loading = false }
        }
    }
    suspend fun open(anchorId: Int = 0) {
        val initialWindow = windowGeneration.takeUnless { initialized }
        update(initialWindow) { showFrom(anchorId) }
    }
    /** Opens at the first message after [readUpTo], with a page of those before it. Without one it opens at the newest. */
    suspend fun openAfter(readUpTo: Int) {
        val opening = windowGeneration
        if (fill != null) {
            var missing = false
            update(opening) { missing = gapAfter(CacheQuery(newerThan = readUpTo)) }
            if (missing) ask(readUpTo, HistoryPage.Around)
        }
        update(opening) {
            val rows = read(CacheQuery(newerThan = readUpTo, ascending = true, limit = HISTORY_PAGE_SIZE + 1))
            val unread = rows.take(HISTORY_PAGE_SIZE).let { if (fill == null) it else it.beforeGap(skip = 1) }
            val first = unread.firstOrNull() ?: return@update showFrom(0)
            val before = read(CacheQuery(before = first.cursor, limit = HISTORY_PAGE_SIZE + 1))
            val context = if (fill == null) before.take(HISTORY_PAGE_SIZE) else if (first.olderGap) emptyList() else before.take(HISTORY_PAGE_SIZE).untilGap()
            currentCoroutineContext().ensureActive()
            commitWindow(unread.asReversed() + context, older = before.size > context.size, newer = rows.size > unread.size)
        }
    }
    /**
     * Asks for the newest messages of a chat that nobody reports them for. If others are missing in between, the window
     * stays where it is, unless the reader [follows] the end of the chat. Returns whether the server answered.
     */
    suspend fun sync(follows: () -> Boolean): Boolean {
        var answered = false
        page {
            val window = windowGeneration
            answered = ask(0, if (messages.isEmpty()) HistoryPage.Older else HistoryPage.Latest)
            if (!answered) return@page
            update(window) {
                // Retry a failed read without replaying a previous decision to follow the end.
                retryAction = ::refreshLocked
                val follow = !hasNewer && follows()
                refreshLocked()
                // The list can scroll even while we hold the mutex through the last cache read.
                if (follow && hasNewer) showFrom(0, canCommit = { window == windowGeneration && follows() })
            }
        }
        return answered
    }
    suspend fun older() = page {
        if (!hasOlder) return@page
        val last = messages.lastOrNull()
        val from = messages.lastOrNull { it.id > 0 }
        val missing = fill != null && (!cachedOlder || from?.olderGap == true)
        val answered = missing && ask(from?.id ?: 0, HistoryPage.Older)
        update {
            if (messages.lastOrNull()?.id != last?.id) return@update // Another window by now.
            val rows = read(CacheQuery(before = last?.cursor, limit = HISTORY_PAGE_SIZE + 1))
            val page = rows.take(HISTORY_PAGE_SIZE).let { if (fill == null || missing && !answered) it else it.untilGap() }
            if (answered && rows.isEmpty()) startReached = true
            val shown = if (answered) messages.map { if (it.id == from?.id) it.copy(olderGap = false) else it } else messages
            val combined = (shown + page).distinctBy { it.id }
            val (window, trimmedNewer) = trimNewer(combined)
            show(window, older = rows.size > page.size, newer = hasNewer || trimmedNewer)
        }
    }
    suspend fun newer() = page {
        val first = messages.firstOrNull()
        if (!hasNewer || first == null) return@page
        var missing = false
        if (fill != null) {
            update { missing = gapAfter(CacheQuery(after = first.cursor)) }
            if (failure != null) return@page
        }
        val answered = missing && ask(messages.firstOrNull { it.id > 0 }?.id ?: 0, HistoryPage.Newer)
        update {
            if (messages.firstOrNull()?.id != first.id) return@update
            val rows = read(CacheQuery(after = first.cursor, ascending = true, limit = HISTORY_PAGE_SIZE + 1))
            val page = rows.take(HISTORY_PAGE_SIZE).let { if (fill == null || missing && !answered) it else it.beforeGap(skip = if (answered) 1 else 0) }
                .mapIndexed { index, row -> if (answered && index == 0) row.copy(olderGap = false) else row }
            val combined = (page.asReversed() + messages).distinctBy { it.id }
            val (window, trimmedOlder) = trimOlder(combined)
            if (trimmedOlder) startReached = false
            show(window, older = cachedOlder || trimmedOlder, newer = rows.size > page.size)
        }
    }
    suspend fun refresh() = update { refreshLocked() }
    private suspend fun refreshLocked() {
        if (!initialized || messages.isEmpty()) return showFrom(0)
        // Re-read the capped window in bounded <=100-row chunks, prioritizing the visible viewport slice first.
        val first = messages.first()
        val last = messages.last()
        val vp = viewport
        val anchorRow = messages.firstOrNull { it.id == vp.anchorId }
            ?: messages.firstOrNull { it.id == vp.pinnedAnchorId }
        val maxChunks = ((maxWindow + HISTORY_PAGE_SIZE - 1) / HISTORY_PAGE_SIZE) + 2
        val seenIds = HashSet<Int>(minOf(messages.size + HISTORY_PAGE_SIZE, maxWindow + HISTORY_PAGE_SIZE))

        suspend fun readDescending(start: CacheCursor, end: CacheCursor): List<CachedMessage> {
            val acc = ArrayList<CachedMessage>()
            var cursor = start
            var chunks = 0
            while (chunks < maxChunks && acc.size < maxWindow) {
                chunks++
                val chunk = read(CacheQuery(before = cursor, after = end, inclusive = true, limit = HISTORY_PAGE_SIZE))
                val added = chunk.filter { seenIds.add(it.id) }
                acc.addAll(added)
                if (chunk.size < HISTORY_PAGE_SIZE || added.isEmpty() || chunk.last().cursor == end) break
                cursor = chunk.last().cursor
            }
            return acc
        }

        suspend fun readAscendingTo(start: CacheCursor, end: CacheCursor): List<CachedMessage> {
            val acc = ArrayList<CachedMessage>()
            var cursor = start
            var chunks = 0
            while (chunks < maxChunks && acc.size < maxWindow) {
                chunks++
                val chunk = read(CacheQuery(before = end, after = cursor, inclusive = true, ascending = true, limit = HISTORY_PAGE_SIZE))
                val added = chunk.filter { seenIds.add(it.id) }
                acc.addAll(added)
                if (chunk.size < HISTORY_PAGE_SIZE || added.isEmpty() || chunk.last().cursor == end) break
                cursor = chunk.last().cursor
            }
            return acc.asReversed()
        }

        suspend fun readNewerAbove(start: CacheCursor): List<CachedMessage> {
            val acc = ArrayList<CachedMessage>()
            var cursor = start
            var chunks = 0
            while (chunks < maxChunks && acc.size < maxWindow) {
                chunks++
                val raw = read(CacheQuery(after = cursor, ascending = true, limit = HISTORY_PAGE_SIZE))
                val chunk = if (fill != null) raw.beforeGap() else raw
                val added = chunk.filter { seenIds.add(it.id) }
                acc.addAll(added)
                if (chunk.size < raw.size || raw.size < HISTORY_PAGE_SIZE || added.isEmpty()) break
                cursor = raw.last().cursor
            }
            return acc.asReversed()
        }

        val combined = if (anchorRow != null && anchorRow.id != first.id) {
            val anchorAndOlder = readDescending(anchorRow.cursor, last.cursor)
            val betweenAnchorAndFirst = readAscendingTo(anchorRow.cursor, first.cursor)
            val aboveFirst = if (!hasNewer) readNewerAbove(first.cursor) else emptyList()
            aboveFirst + betweenAnchorAndFirst + anchorAndOlder
        } else {
            val interval = readDescending(first.cursor, last.cursor)
            val aboveFirst = if (!hasNewer) readNewerAbove(first.cursor) else emptyList()
            aboveFirst + interval
        }

        if (combined.isEmpty()) return showFrom(0)
        val (rows, trimmedOlder, trimmedNewer) = trimForRefresh(combined)
        if (trimmedOlder) startReached = false
        val older = trimmedOlder || exists(CacheQuery(before = rows.last().cursor, limit = 1))
        val newer = trimmedNewer || exists(CacheQuery(after = rows.first().cursor, limit = 1))
        currentCoroutineContext().ensureActive()
        show(rows, older, newer)
    }
    suspend fun retry() { retryAction?.let { if (!loading) update(windowGeneration, it) } }

    /** Re-resolves only messages matching [changedFiles] (or visible/pending media rows on wildcard) on IO without SQL. */
    suspend fun remapMedia(account: Int, changedFiles: Set<String>? = null) {
        if (loading) return
        mutex.withLock {
            val snapshot = messages
            if (snapshot.isEmpty()) return@withLock
            val targetIds: Set<Int> = if (!changedFiles.isNullOrEmpty()) {
                val matched = HashSet<Int>()
                val idx = mediaIndex
                for (raw in changedFiles) {
                    val name = raw.trim().substringAfterLast('/')
                    if (name.isEmpty()) continue
                    idx[name]?.let(matched::addAll)
                    val stem = name.substringBeforeLast('.', "")
                    if (stem.isNotEmpty() && stem != name) idx[stem]?.let(matched::addAll)
                }
                if (matched.isEmpty()) return@withLock
                matched
            } else {
                val vp = viewport
                val visibleMedia = if (vp.visibleIds.isNotEmpty()) {
                    snapshot.mapNotNullTo(HashSet()) { row ->
                        row.id.takeIf { it in vp.visibleIds && row.source != null && (row.media != null || row.source.media != null) }
                    }
                } else emptySet()
                if (visibleMedia.isNotEmpty()) visibleMedia
                else snapshot.mapNotNullTo(HashSet()) { row ->
                    row.id.takeIf { row.source != null && row.media != null && (row.media.file == null || row.media.image == null) }
                }
            }
            if (targetIds.isEmpty()) return@withLock
            val updates = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val resolved = HashMap<Int, CachedMedia>(targetIds.size)
                for (row in snapshot) {
                    if (row.id !in targetIds) continue
                    val source = row.source ?: continue
                    val media = runCatching { resolveMedia(source, account) }.getOrNull() ?: continue
                    if (media != row.media) resolved[row.id] = media
                }
                resolved
            }
            if (updates.isNotEmpty() && messages === snapshot) {
                val mapped = snapshot.map { row -> updates[row.id]?.let { row.copy(media = it) } ?: row }
                messages = mapped
                mediaIndex = buildMediaIndex(mapped)
            }
        }
    }
}
