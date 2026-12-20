package org.telegram.ui.expressive

import org.telegram.SQLite.SQLiteCursor
import org.telegram.SQLite.SQLiteDatabase
import org.telegram.messenger.DialogObject
import org.telegram.messenger.MessageObject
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
