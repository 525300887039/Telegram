package org.telegram.ui.expressive

import org.telegram.SQLite.SQLiteCursor
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.DialogObject
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.SendMessagesHelper
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC

private val outgoingTables = listOf("messages_v2", "scheduled_messages_v2")

private fun SQLiteCursor.outgoingMessage(column: Int, userId: Long): TLRPC.Message {
    val buffer = checkNotNull(byteBufferValue(column))
    return try {
        checkNotNull(TLRPC.Message.TLdeserialize(buffer, buffer.readInt32(true), true)).also {
            it.readAttachPath(buffer, userId)
        }
    } finally { buffer.reuse() }
}

/** Run behind putMessages on the storage queue. Server versions can lose local-only params. */
internal fun hasStoredSubmission(
    db: SQLiteDatabase, key: ChatKey, token: String, localId: Int, index: Int?, randomId: Long, serverId: Int
): Boolean {
    if (localId == 0 || token.isBlank()) return false
    val secret = DialogObject.isEncryptedDialog(key.dialogId)
    for (table in outgoingTables) {
        val cursor = db.queryFinalized(
            "SELECT mid, send_state, data FROM $table WHERE uid = ? AND (mid IN (?, ?) OR " +
                "mid IN (SELECT mid FROM randoms_v2 WHERE random_id = ? AND uid = ? AND mid > 0))",
            key.dialogId, localId, serverId.takeIf { it > 0 } ?: localId, randomId, key.dialogId
        )
        try {
            while (cursor.next()) {
                val id = cursor.intValue(0)
                val state = cursor.intValue(1)
                if (state != MessageObject.MESSAGE_SEND_STATE_SENDING && state != MessageObject.MESSAGE_SEND_STATE_SENT) continue
                val row = cursor.outgoingMessage(2, key.account.userId)
                if (!row.out) continue
                val storedToken = row.params?.get("expressive_submission")
                if (storedToken != null) {
                    if (storedToken == token && row.params?.get("expressive_album_index") == index?.takeIf { it >= 0 }?.toString()) return true
                    continue
                }
                if (state != MessageObject.MESSAGE_SEND_STATE_SENT || randomId == 0L) continue
                // Secret messages keep their negative id. Ordinary receipts can replace the blob while
                // randoms_v2 still points at the original id. Only a matching receipt bridges those ids.
                if (secret && id != localId || !secret && id <= 0) continue
                val original = if (id == serverId && localId < 0) localId else id
                if (db.executeInt("SELECT 1 FROM randoms_v2 WHERE random_id = ? AND uid = ? AND mid IN (?, ?) LIMIT 1",
                        randomId, key.dialogId, id, original) != null) return true
            }
        } finally { cursor.dispose() }
    }
    return false
}

internal enum class SubmissionFailure { Ordinary, Scheduled }

/** Only ordinary failures have a local row in the conversation that can be retried. */
internal fun submissionFailure(db: SQLiteDatabase, key: ChatKey, token: String, entry: DispatchEntry): SubmissionFailure? {
    if (token.isBlank() || entry.localId >= 0 || entry.randomId == 0L || entry.serverId != 0 || entry.index < -1) return null
    // A receipt can move the random ID before either copy of the message has been removed.
    val links = db.queryFinalized("SELECT random_id, mid FROM randoms_v2 WHERE uid = ? AND (random_id = ? OR mid = ?)",
        key.dialogId, entry.randomId, entry.localId)
    try {
        if (!links.next() || links.longValue(0) != entry.randomId || links.intValue(1) != entry.localId || links.next()) return null
    } finally { links.dispose() }

    var failed: SubmissionFailure? = null
    for (table in outgoingTables) {
        val cursor = db.queryFinalized("SELECT send_state, data FROM $table WHERE uid = ? AND mid = ?", key.dialogId, entry.localId)
        try {
            if (!cursor.next()) continue
            if (failed != null || cursor.intValue(0) != MessageObject.MESSAGE_SEND_STATE_SEND_ERROR) return null
            val row = cursor.outgoingMessage(1, key.account.userId)
            if (!row.out || row.id != entry.localId || row.random_id != 0L && row.random_id != entry.randomId ||
                !isSecretDialog(key.dialogId) && MessageObject.getDialogId(row) != key.dialogId ||
                row.params?.get("expressive_submission") != token ||
                row.params?.get("expressive_album_index") != entry.index.takeIf { it >= 0 }?.toString()) return null
            if (key.isCommentThread) {
                val reply = row.reply_to ?: return null
                if (reply.forum_topic || (reply.reply_to_top_id.takeIf { it != 0 } ?: reply.reply_to_msg_id).toLong() != key.topicId) return null
            } else if (key.topicId != 0L || row.reply_to?.forum_topic == true) {
                if (MessageObject.getTopicId(key.account.slot, row, MessagesStorage.FORUM_TYPE_CHAT) != key.topicId) return null
            }
            failed = if (table == "scheduled_messages_v2") SubmissionFailure.Scheduled else SubmissionFailure.Ordinary
        } finally { cursor.dispose() }
    }
    return failed
}

/** Read-only. A draft checkpoint or handoff by itself says nothing about delivery. */
internal suspend fun submissionFailures(key: ChatKey, token: String, entries: List<DispatchEntry>): List<SubmissionFailure> {
    if (key.account.userId == 0L || !key.account.isCurrent()) return emptyList()
    val failed = readStorage(key, emptyList<Pair<Int, SubmissionFailure>>()) { db ->
        entries.mapNotNull { entry -> submissionFailure(db, key, token, entry)?.let { entry.localId to it } }
    }
    if (failed.isEmpty() || !key.account.isCurrent()) return emptyList()
    val sender = SendMessagesHelper.getInstance(key.account.slot)
    return failed.mapNotNull { (id, failure) -> failure.takeUnless { sender.isSendingMessage(id) } }
}

/** A queued upload or failed, retryable message still owns its recording or document. */
internal fun queuedAttachmentPaths(db: SQLiteDatabase, userId: Long): Set<String> = buildSet {
    for (table in outgoingTables) {
        val cursor = db.queryFinalized("SELECT data FROM $table WHERE mid < 0 AND send_state != 0")
        try {
            while (cursor.next()) {
                val row = cursor.outgoingMessage(0, userId)
                row.attachPath?.takeIf { it.isNotBlank() }?.let(::add)
            }
        } finally { cursor.dispose() }
    }
}

/** Skip the sweep on database errors or account changes. A later launch can reclaim the space. */
internal suspend fun ChatDraftStore.pruneAfterStartup() {
    val referenced = mutableSetOf<String>()
    for (slot in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
        val user = UserConfig.getInstance(slot)
        if (!user.isClientActivated) continue
        val account = DialogAccount(slot, user.clientUserId, user.loginTime)
        val paths = readStorage<Set<String>?>(ChatKey(account, account.userId), null) { db ->
            queuedAttachmentPaths(db, account.userId)
        } ?: return
        if (!account.isCurrent()) return
        referenced += paths
    }
    pruneUnreferencedAttachments(nativePaths = referenced)
}
