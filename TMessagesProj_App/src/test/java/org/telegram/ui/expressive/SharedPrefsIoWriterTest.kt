package org.telegram.ui.expressive

import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.tgnet.TLRPC
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SharedPrefsIoWriterTest {

    /**
     * Thread-safe fake SharedPreferences that mimics Android's SharedPreferencesImpl behavior
     * (in-memory mutations happen before commit() returns, even when disk flush returns false),
     * tracks commit thread identity, and lets tests inject failures or latency.
     */
    private class RecordingSharedPreferences(
        private val forbiddenCommitThread: Thread? = null,
        private val beforeCommitApply: (attempt: Int) -> Unit = {},
        private val onCommit: (attempt: Int, snapshot: Map<String, Any?>) -> Boolean = { _, _ -> true }
    ) : SharedPreferences {
        private val data = ConcurrentHashMap<String, Any>()
        val commitThreads = Collections.synchronizedList(mutableListOf<Thread>())
        val commitSnapshots = Collections.synchronizedList(mutableListOf<Map<String, Any?>>())
        val commitCount = AtomicInteger(0)

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = key?.let { data[it] as? String } ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            key?.let { (data[it] as? Set<String>)?.toMutableSet() } ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = key?.let { data[it] as? Int } ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = key?.let { data[it] as? Long } ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = key?.let { data[it] as? Float } ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = key?.let { data[it] as? Boolean } ?: defValue
        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = null
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

            private fun applyInMemory() {
                synchronized(data) {
                    if (clearAll) data.clear()
                    updates.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                }
            }

            override fun commit(): Boolean {
                val thread = Thread.currentThread()
                if (forbiddenCommitThread != null && thread === forbiddenCommitThread) {
                    throw AssertionError("SharedPreferences.Editor.commit() ran on caller thread ${thread.name}")
                }
                commitThreads.add(thread)
                val attempt = commitCount.incrementAndGet()
                beforeCommitApply(attempt)
                applyInMemory()
                val snap = synchronized(data) { HashMap<String, Any?>(data) }
                commitSnapshots.add(snap)
                return onCommit(attempt, snap)
            }

            override fun apply() {
                applyInMemory()
            }
        }
    }

    private fun testKey(dialogId: Long = 1001L): ChatKey =
        ChatKey(DialogAccount(slot = 0, userId = 42L), dialogId = dialogId)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun newStore(prefs: SharedPreferences): ChatDraftStore = ChatDraftStore(
        prefs = prefs,
        ioDispatcher = Dispatchers.IO.limitedParallelism(1),
        mainDispatcher = Dispatchers.Unconfined
    )

    @Test
    fun chatDraftStore_serializedFifoAndNeverCommitsOnCallerThread() = runBlocking {
        val callerThread = Thread.currentThread()
        val observedOrder = Collections.synchronizedList(mutableListOf<String>())
        val prefs = RecordingSharedPreferences(
            forbiddenCommitThread = callerThread,
            onCommit = { attempt, snapshot ->
                if (attempt == 1) Thread.sleep(25)
                val raw = snapshot["0:42:0:1001:0"] as? String
                if (raw != null) {
                    observedOrder.add(raw)
                }
                true
            }
        )
        val store = newStore(prefs)
        val key = testKey()

        // Enqueue multiple writes + flushes; strict FIFO means earlier slow commit finishes before later ones start.
        store.write(key, LocalChatDraft(text = "first"))
        val job1 = store.flushAsync()
        store.write(key, LocalChatDraft(text = "second"))
        val job2 = store.flushAsync()
        store.write(key, LocalChatDraft(text = "third"))
        val flushed = store.flushSuspend()

        job1.join()
        job2.join()

        assertTrue(flushed)
        assertFalse(store.writeFailed)
        assertEquals(3, prefs.commitCount.get())
        assertTrue(prefs.commitThreads.all { it !== callerThread })
        // Because all commits share the same limitedParallelism(1) dispatcher, the final commit always observes "third".
        assertTrue(observedOrder.last().contains("\"text\":\"third\""))
    }

    @Test
    fun chatDraftStore_beginAndEndSubmissionRollbackOnFailedCommit() = runBlocking {
        val callerThread = Thread.currentThread()
        var failNext = true
        val prefs = RecordingSharedPreferences(
            forbiddenCommitThread = callerThread,
            onCommit = { _, _ ->
                if (failNext) {
                    failNext = false
                    false
                } else {
                    true
                }
            }
        )
        val store = newStore(prefs)
        val key = testKey(dialogId = 2002L)
        val initial = LocalChatDraft(text = "hello world")
        store.write(key, initial)

        // Failed beginSubmission must roll back draft & dispatch journal and set writeFailed = true.
        val pending = initial.copy(submission = "sub-fail-1")
        val beginError = runCatching { store.beginSubmission(key, pending) }.exceptionOrNull()
        assertNotNull(beginError)
        assertTrue(store.writeFailed)
        assertEquals("", store.read(key).submission)
        assertEquals("hello world", store.read(key).text)
        assertNull(prefs.getString("${key.storageKey}:dispatch", null))

        // Retry succeeds now that commit returns true.
        store.beginSubmission(key, pending)
        assertEquals("sub-fail-1", store.read(key).submission)
        assertEquals(1, store.dispatchEntries(key, "sub-fail-1").size)

        // Failed nextDraft must roll back draft, dispatch journal, and sent copy key.
        failNext = true
        val nextDraftErr = runCatching { store.nextDraft(key, "sub-fail-1", now = 1_000_000L, allowHistory = true) }.exceptionOrNull()
        assertNotNull(nextDraftErr)
        assertTrue(store.writeFailed)
        assertEquals("sub-fail-1", store.read(key).submission)
        assertNull(prefs.getString("${key.storageKey}:sent:sub-fail-1", null))

        // Failed endSubmission must roll back and keep submission intact.
        failNext = true
        val endError = runCatching { store.endSubmission(key, "sub-fail-1", failed = false) }.exceptionOrNull()
        assertNotNull(endError)
        assertTrue(store.writeFailed)
        assertEquals("sub-fail-1", store.read(key).submission)

        // Concurrent endSubmission calls: only one returns true, the second returns false.
        val first = async { store.endSubmission(key, "sub-fail-1", failed = false) }
        val second = async { store.endSubmission(key, "sub-fail-1", failed = false) }
        val results = listOf(first.await(), second.await())
        assertEquals(1, results.count { it })
        assertEquals(1, results.count { !it })
        assertEquals("", store.read(key).submission)
        assertTrue(prefs.commitThreads.all { it !== callerThread })
    }

    @Test
    fun chatDraftStore_commitCaptureRollbackAndUnconfirmedCapturesCleanup() = runBlocking {
        val callerThread = Thread.currentThread()
        val key = testKey(dialogId = 3003L)
        val attachment = DraftAttachment(
            path = "/tmp/fake-capture.jpg",
            name = "camera_1.jpg",
            mime = "image/jpeg",
            kind = MediaKind.Photo,
            bytes = 1234L
        )

        // Case 1: commit fails, rollback succeeds -> draft rolled back, unconfirmedCaptures cleaned up, retry works.
        var failCommit = true
        val prefs1 = RecordingSharedPreferences(
            forbiddenCommitThread = callerThread,
            onCommit = { _, _ ->
                if (failCommit) {
                    failCommit = false
                    false
                } else {
                    true
                }
            }
        )
        val store1 = newStore(prefs1)
        val initial = LocalChatDraft(text = "photo caption")
        store1.write(key, initial)

        val err1 = runCatching {
            store1.commitCapture(key, initial, "camera_1.jpg", attachment)
        }.exceptionOrNull()
        assertNotNull(err1)
        assertTrue(store1.writeFailed)
        assertFalse(store1.hasCaptureReceipt(key.cameraTarget, "camera_1.jpg"))
        assertTrue(store1.read(key).allAttachments.isEmpty())

        // Subsequent retry with the same capture name succeeds because unconfirmedCaptures was cleaned up.
        val committed = store1.commitCapture(key, initial, "camera_1.jpg", attachment)
        assertFalse(store1.writeFailed)
        assertEquals(1, committed.allAttachments.size)
        assertTrue(store1.hasCaptureReceipt(key.cameraTarget, "camera_1.jpg"))
        assertTrue(prefs1.commitThreads.all { it !== callerThread })

        // Case 2: commit fails AND rollback throws before clearing memory -> unconfirmedCaptures keeps receipt untrusted.
        val receiptKey = "${key.cameraTarget}:camera:camera_stuck.jpg"
        val prefs2 = RecordingSharedPreferences(
            forbiddenCommitThread = callerThread,
            beforeCommitApply = { attempt ->
                if (attempt == 2) throw RuntimeException("restore failed before memory update")
            },
            onCommit = { _, _ -> false }
        )
        val store2 = newStore(prefs2)
        store2.write(key, initial)

        val err2 = runCatching {
            store2.commitCapture(key, initial, "camera_stuck.jpg", attachment.copy(name = "camera_stuck.jpg"))
        }.exceptionOrNull()
        assertNotNull(err2)
        assertTrue(store2.writeFailed)
        // Receipt still exists in prefs2 memory because restore threw, yet hasCaptureReceipt MUST return false.
        assertTrue(prefs2.contains(receiptKey))
        assertFalse(store2.hasCaptureReceipt(key.cameraTarget, "camera_stuck.jpg"))
        store2.forgetCapture(key.cameraTarget, "camera_stuck.jpg")
        assertTrue(prefs2.commitThreads.all { it !== callerThread })
    }

    @Test
    fun chatDraftStore_checkpointAndHandoffDoNotBlockCallerThreadWithPopulatedPrefs() = runBlocking {
        val callerThread = Thread.currentThread()
        val releaseIo = java.util.concurrent.CountDownLatch(1)
        var blockOnIo = false
        val prefs = RecordingSharedPreferences(
            forbiddenCommitThread = callerThread,
            onCommit = { _, _ ->
                if (blockOnIo) releaseIo.await()
                true
            }
        )
        val store = newStore(prefs)
        // Populate store with active drafts and submitted copies.
        for (i in 1..40) {
            val k = testKey(dialogId = 5000L + i)
            store.write(k, LocalChatDraft(text = "Active draft payload #$i " + "x".repeat(200)))
            prefs.edit().putString("${k.storageKey}:sent:sub-$i", "{\"created\":${System.currentTimeMillis()},\"text\":\"sent $i\",\"names\":[]}").apply()
        }

        val key = testKey(dialogId = 6001L)
        val pending = LocalChatDraft(text = "send me", submission = "sub-bench-1")
        store.beginSubmission(key, pending)

        val msg = TLRPC.TL_message().apply {
            out = true
            dialog_id = key.dialogId
            id = -101
            random_id = 987654321L
            params = hashMapOf("expressive_submission" to "sub-bench-1")
        }

        // Block the IO writer completely; synchronous commit() on the caller thread would deadlock here.
        blockOnIo = true
        assertTrue(store.checkpoint(key, "sub-bench-1", listOf(msg)))
        store.noteHandoff(key, "sub-bench-1")
        val flushJob = store.flushAsync()

        // Unblock the IO writer and wait for all queued commits to finish in FIFO order.
        releaseIo.countDown()
        flushJob.join()
        assertFalse(store.writeFailed)
        assertTrue(store.recovery(key, "sub-bench-1").handoff)
        assertEquals(1, store.recovery(key, "sub-bench-1").attempted)
        assertTrue(prefs.commitThreads.all { it !== callerThread })
    }

    @Test
    fun saveBackgroundSetting_runsOnIoAndRollsBackOnFailedCommit() = runBlocking {
        val callerThread = Thread.currentThread()
        val prefs = RecordingSharedPreferences(
            forbiddenCommitThread = callerThread,
            onCommit = { _, _ -> false }
        )
        // Case 1: existing boolean value is restored on failed commit.
        prefs.edit().putBoolean("pushService", false).apply()
        var effectCalled = false
        val note1 = saveBackgroundSetting(
            key = "pushService",
            on = true,
            prefs = prefs,
            ioDispatcher = Dispatchers.IO,
            mainDispatcher = Dispatchers.Unconfined,
            applyEffect = { effectCalled = true }
        )
        assertNotNull(note1)
        assertTrue(note1!!.failed)
        assertEquals("后台设置保存失败，请重试。", note1.text)
        assertFalse(effectCalled)
        assertEquals(false, prefs.getBoolean("pushService", true))
        assertTrue(prefs.commitThreads.all { it !== callerThread })

        // Case 2: previously absent key is removed on failed commit.
        val note2 = saveBackgroundSetting(
            key = "pushConnection",
            on = true,
            prefs = prefs,
            ioDispatcher = Dispatchers.IO,
            mainDispatcher = Dispatchers.Unconfined,
            applyEffect = { effectCalled = true }
        )
        assertNotNull(note2)
        assertTrue(note2!!.failed)
        assertFalse(prefs.contains("pushConnection"))
        assertFalse(effectCalled)

        // Case 3: successful commit invokes applyEffect on mainDispatcher and returns null.
        val okPrefs = RecordingSharedPreferences(
            forbiddenCommitThread = callerThread,
            onCommit = { _, _ -> true }
        )
        var appliedKey: String? = null
        val note3 = saveBackgroundSetting(
            key = "pushService",
            on = true,
            prefs = okPrefs,
            ioDispatcher = Dispatchers.IO,
            mainDispatcher = Dispatchers.Unconfined,
            applyEffect = { appliedKey = it }
        )
        assertNull(note3)
        assertEquals("pushService", appliedKey)
        assertTrue(okPrefs.getBoolean("pushService", false))
        assertTrue(okPrefs.commitThreads.all { it !== callerThread })
    }
}
