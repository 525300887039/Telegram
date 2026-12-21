package org.telegram.messenger

import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import android.os.Process
import org.telegram.tgnet.TLRPC
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Run in two separate instrumentation processes. No logged-in slots, RPCs or actual notifications. */
internal fun Instrumentation.checkNotificationRestart(restore: Boolean) {
    check(targetContext.packageName == "org.telegram.messenger.beta")
    check((0 until UserConfig.MAX_ACCOUNT_COUNT).none { UserConfig.getInstance(it).isClientActivated })
    val slot = 3
    val storage = MessagesStorage.getInstance(slot)
    val did = -95207L
    val group = -95208L
    val person = 5_000_095_209L
    val state = targetContext.getSharedPreferences("notification-restart-fixture", Context.MODE_PRIVATE)
    val pid = Process.myPid()
    val previous = state.getInt("pid", 0)
    if (restore) check(previous > 0 && pid != previous) { "Expected a separate process after notification-seed" }
    val done = CountDownLatch(1)
    var result = Result.success(Unit)
    check(storage.storageQueue.postRunnable {
        result = runCatching {
            val db = storage.database
            fun clear() {
                db.executeFast("DELETE FROM keyvalue WHERE id IN ('channel_clear:$did','topic_read:$did:$group','topic_read:$did:$person','deleted_mid:$did:0','deleted_mid:$did:1')").stepThis().dispose()
            }
            if (!restore) {
                clear()
                storage.markMessagesAsDeleted(-did, 12, false, false)
                storage.recordServerDeletes(did, listOf(31, 32))
                storage.recordServerDeletes(did, listOf(30, 32))
                storage.updateRepliesMaxReadIdByDialog(did, person, 18, 0, false)
                storage.updateRepliesMaxReadIdByDialog(did, group, 20, 0, false)
                storage.updateRepliesMaxReadIdByDialog(did, group, 13, 0, false)
                check(db.executeInt("SELECT COUNT(*) FROM topics WHERE did = $did") == 0)
                check(state.edit().putInt("pid", pid).commit())
            } else try {
                fun row(mid: Int, topic: Long) = TLRPC.TL_message().apply {
                    id = mid
                    dialog_id = did
                    peer_id = TLRPC.TL_peerChannel().apply { channel_id = -did }
                    saved_peer_id = if (topic < 0) TLRPC.TL_peerChat().apply { chat_id = -topic }
                        else TLRPC.TL_peerUser().apply { user_id = topic }
                    flags = 1 shl 28
                    message = "restart fixture"
                    unread = true
                }
                check(storage.isClearedChannelMessage(row(12, person)))
                check(!storage.isClearedChannelMessage(row(13, person)))
                for (mid in 29..33) check(storage.isRemovedMessage(row(mid, person)) == (mid in 30..32))
                check(!storage.isRemovedMessage(row(31, person).apply {
                    dialog_id = group; peer_id = TLRPC.TL_peerChannel().apply { channel_id = -group }
                }))
                val rows = arrayListOf(row(18, person), row(19, person), row(19, group), row(21, group))
                for (message in rows) storage.applyTopicRead(message, 0)
                check(rows.map { it.unread } == listOf(false, true, false, true))
                fun preview(mid: Int, topic: Long, reaction: Boolean = false, scheduled: Boolean = false) =
                    MessageObject(slot, row(mid, topic).apply { from_scheduled = scheduled }, "local", "fixture", null, false, false, true, false)
                        .apply { isReactionPush = reaction }
                val pushes = arrayListOf(preview(12, person, reaction = true), preview(18, person), preview(19, group),
                    preview(19, person), preview(17, group, reaction = true), preview(16, group, scheduled = true))
                storage.filterReadNotifications(pushes)
                check(pushes.map { it.id } == listOf(19, 17, 16)) { "Unexpected restored IDs ${pushes.map { it.id }}" }
            } finally {
                clear()
                check(state.edit().clear().commit())
            }
        }
        done.countDown()
    })
    check(done.await(10, TimeUnit.SECONDS)) { "Storage timed out during notification restart" }
    result.getOrThrow()
    sendStatus(0, Bundle().apply {
        putString("stream", if (restore) "Notification restore in PID $pid after PID $previous verified channel, deleted IDs, signed topic cursors, reactions and scheduled previews\n"
            else "Notification seed in PID $pid stored channel and signed topic cursors without topic metadata\n")
    })
}
