package org.telegram.messenger

import android.net.Uri
import android.os.SystemClock
import org.telegram.debug.ReadOnlyDialogsCheck
import org.telegram.ui.expressive.CacheBucket
import org.telegram.ui.expressive.DialogAccount
import org.telegram.ui.expressive.MediaCacheFiles
import org.telegram.ui.expressive.cacheScopeProblem
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

// Exercise the actual package-private registration. This queue has no running thread and
// always rejects the job, so neither the sender nor an account's storage can be reached.
private class CacheRaceQueue(private val registered: () -> Unit) : DispatchQueue2("cache-race", false) {
    override fun postRunnable(runnable: Runnable): Boolean {
        check(SendMessagesHelper.isPreparingMedia())
        registered()
        return false
    }

    fun register() = SendMessagesHelper.postMediaPreparation(this, null) { error("Unexpected preparation") }
}

private fun expectCacheStop(file: File, operation: () -> Unit) {
    check(runCatching(operation).exceptionOrNull() is IllegalStateException)
    check(file.readText() == "sample")
}

/** A registration during enumeration must succeed immediately and invalidate this scan even after release. */
private fun checkRegistrationFirst(cache: MediaCacheFiles, source: File, queued: File) {
    val revision = SendMessagesHelper.mediaPreparationRevision()
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val queue = CacheRaceQueue {
        entered.countDown()
        check(release.await(10, TimeUnit.SECONDS))
    }
    val task = FutureTask<Unit> { queue.register() }
    val worker = Thread(task, "cache-registration-first")
    try {
        val files = cache.candidates(setOf(CacheBucket.Photos), setOf(queued.canonicalPath)) { file ->
            if (file == source) {
                worker.start()
                check(entered.await(5, TimeUnit.SECONDS))
            }
            false
        }
        check(files == listOf(source))
        check(SendMessagesHelper.mediaPreparationRevision() != revision)
        expectCacheStop(source) { cache.delete(files, SendMessagesHelper.mediaPreparationRevision()) { false } }
        release.countDown()
        task.get(5, TimeUnit.SECONDS)
        check(!SendMessagesHelper.isPreparingMedia())
        expectCacheStop(source) { cache.delete(files, revision) { false } }
    } finally {
        release.countDown()
        worker.join(5000)
        check(!worker.isAlive)
    }
}

/** Start registration in the last in-use callback. It must not see the old file before unlink. */
private fun checkDeletionFirst(cache: MediaCacheFiles, source: File, other: File) {
    val info = SendMessagesHelper.SendingMediaInfo().apply { path = source.path }
    val docs = listOf(other.path, source.path)
    check(SendMessagesHelper.mediaSourcesAvailable(docs, null, null))
    check(SendMessagesHelper.mediaSourcesAvailable(null, null, listOf(info)))
    val entering = CountDownLatch(1)
    val registered = CountDownLatch(1)
    val queue = CacheRaceQueue {
        registered.countDown()
        check(!SendMessagesHelper.mediaSourcesAvailable(docs, null, null))
        check(!SendMessagesHelper.mediaSourcesAvailable(null, null, listOf(info)))
        check(!SendMessagesHelper.mediaSourcesAvailable(null, listOf(Uri.fromFile(source)), null))
    }
    val task = FutureTask<Unit> {
        entering.countDown()
        queue.register()
    }
    val worker = Thread(task, "cache-deletion-first")
    try {
        val missed = cache.delete(listOf(source)) {
            worker.start()
            check(entering.await(5, TimeUnit.SECONDS))
            val limit = SystemClock.elapsedRealtime() + 5000
            while (worker.state != Thread.State.BLOCKED && !task.isDone && SystemClock.elapsedRealtime() < limit) {
                if (registered.await(5, TimeUnit.MILLISECONDS)) break
            }
            check(worker.state == Thread.State.BLOCKED && registered.count == 1L)
            false
        }
        task.get(5, TimeUnit.SECONDS)
        check(missed == 0 && !source.exists() && registered.count == 0L)
        check(!SendMessagesHelper.isPreparingMedia())
    } finally {
        worker.join(5000)
        check(!worker.isAlive)
    }
}

/** Only this new directory is scanned. Never invoke clearCache, a real download, or an actual send. */
internal fun ReadOnlyDialogsCheck.checkCacheRace() {
    check(!SendMessagesHelper.isPreparingMedia())
    val root = File(targetContext.cacheDir, "cache-race-${System.nanoTime()}").canonicalFile
    check(root.mkdir())
    try {
        fun sample(name: String) = File(root, name).apply { check(createNewFile()); writeText("sample") }
        val source = sample("source.jpg")
        val queued = sample("queued.jpg")
        val partial = sample("123_456.temp")
        val cache = MediaCacheFiles(mapOf(CacheBucket.Photos to listOf(root)), setOf(root), emptySet())
        checkRegistrationFirst(cache, source, queued)
        val files = cache.candidates(setOf(CacheBucket.Photos), setOf(queued.path)) { false }
        check(files == listOf(source))
        // The transfer appeared after the scan. Its file is skipped, not a failed unlink.
        check(cache.delete(files) { it.name == source.name } == 0 && source.isFile)
        val owner = DialogAccount(0, 101, 1)
        for (current in listOf(owner, owner.copy(loginTime = 2), DialogAccount(1, 202, 1))) {
            expectCacheStop(source) {
                cache.delete(files) {
                    check(cacheScopeProblem(owner, current.slot, current, otherAccount = current == owner, locked = false) == null)
                    false
                }
            }
        }
        checkDeletionFirst(cache, source, queued)
        check(queued.readText() == "sample" && partial.readText() == "sample")
        check(SendMessagesHelper.mediaSourcesAvailable(null, listOf(Uri.parse("content://fixture/local")), null))
    } finally {
        check(root.deleteRecursively())
    }
}
