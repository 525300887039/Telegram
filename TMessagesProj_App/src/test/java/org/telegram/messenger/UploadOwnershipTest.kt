package org.telegram.messenger

import org.junit.Assert.*
import org.junit.Test
import org.telegram.tgnet.TLRPC
import java.util.concurrent.ConcurrentHashMap

class UploadOwnershipTest {
    @Test fun onlyWaitersJoinedToTheSameOperationAcceptItsLateEvents() {
        val old = FileLoader.UploadTicket(false)
        val retry = FileLoader.UploadTicket(false)
        val other = FileLoader.UploadTicket(false)
        val encrypted = FileLoader.UploadTicket(true)
        assertFalse(retry.accepts(old))
        assertFalse(other.accepts(retry))
        other.join(retry, null)
        assertTrue(other.accepts(retry))
        assertFalse(other.accepts(old))
        assertFalse(other.accepts(encrypted))
    }

    @Test fun lastReleaseUsesTheJoinedOperationEvenWhenTheOldWaiterIsStillPresent() {
        val old = FileLoader.UploadTicket(false)
        val oldWaiter = FileLoader.UploadTicket(false).apply { join(old, null) }
        val active = FileLoader.UploadTicket(false)
        val replacement = FileLoader.UploadTicket(false).apply { join(active, null) }
        assertFalse(oldWaiter.releaseLast(active))
        assertTrue(replacement.releaseLast(active))
        assertFalse(replacement.releaseLast(active))
        assertTrue(oldWaiter.accepts(old))
        assertFalse(replacement.accepts(old))
    }

    @Test fun sharedUploadSurvivesUntilBothConsumersLeave() {
        val active = FileLoader.UploadTicket(true)
        val first = FileLoader.UploadTicket(true)
        val second = FileLoader.UploadTicket(true)
        // Both registration tasks run before the cancellation queued by the UI.
        first.join(active, null)
        second.join(active, null)
        assertFalse(first.releaseLast(active))
        assertFalse(first.releaseLast(active))
        assertFalse(second.releaseLast(FileLoader.UploadTicket(false)))
        assertTrue(second.releaseLast(active))
        assertFalse(second.releaseLast(active))
    }

    @Test fun callbackUploadsFollowTheOperationWhenAnEqualPathIsReused() {
        val path = "avatar.jpg"
        val newPath = String(path.toCharArray())
        assertNotSame(path, newPath)
        val paths = ConcurrentHashMap<String, FileLoader.UploadTicket>()
        val queue = FileLoader.UploadQueue<FileLoader.UploadTicket> {}
        val old = FileLoader.UploadTicket(false)
        val retry = FileLoader.UploadTicket(false)
        val oldResults = mutableListOf<TLRPC.InputFile?>()
        val newResults = mutableListOf<TLRPC.InputFile?>()
        val sharedResults = mutableListOf<TLRPC.InputFile?>()
        paths[path] = old
        queue.add(old)
        FileLoader.UploadTicket(false).join(old) { oldResults.add(it) }
        paths[newPath] = retry
        queue.add(retry)
        FileLoader.UploadTicket(false).join(retry) { newResults.add(it) }
        FileLoader.UploadTicket(false).join(paths.getValue(path)) { sharedResults.add(it) }

        assertTrue(queue.finish(paths, path, old))
        old.complete(null)
        val file = TLRPC.TL_inputFile()
        old.complete(file)
        assertEquals(listOf(null), oldResults)
        assertTrue(newResults.isEmpty() && sharedResults.isEmpty())
        assertSame(retry, paths[path])
        assertTrue(queue.finish(paths, newPath, retry))
        retry.complete(file)
        retry.complete(null)
        assertSame(file, newResults.single())
        assertSame(file, sharedResults.single())
        assertEquals(listOf(null), oldResults)
    }

    @Test fun onlyTheFirstTerminalEventWins() {
        val failed = FileUploadOperation.State()
        assertTrue(failed.start())
        assertTrue(failed.fail())
        assertTrue(failed.failed())
        assertFalse(failed.fail())
        assertFalse(failed.cancel())
        assertFalse(failed.succeed())
        assertFalse(failed.start())

        val cancelled = FileUploadOperation.State()
        assertTrue(cancelled.start())
        assertTrue(cancelled.cancel())
        assertTrue(cancelled.failed())
        assertFalse(cancelled.running())
        assertFalse(cancelled.cancel())
        assertFalse(cancelled.fail())
        assertFalse(cancelled.succeed())

        val completed = FileUploadOperation.State()
        assertTrue(completed.start())
        assertTrue(completed.succeed())
        assertTrue(completed.terminal())
        assertFalse(completed.failed())
        assertFalse(completed.cancel())
        assertFalse(completed.fail())
    }

    @Test fun cancelledWaiterDoesNotReleaseTheActiveSlot() {
        val starts = mutableListOf<FileUploadOperation.State>()
        val queue = FileLoader.UploadQueue<FileUploadOperation.State> { if (it.start()) starts.add(it) }
        val paths = ConcurrentHashMap<String, FileUploadOperation.State>()
        val first = FileUploadOperation.State()
        val waiter = FileUploadOperation.State()
        val next = FileUploadOperation.State()
        paths["first"] = first
        paths["waiting"] = waiter
        paths["next"] = next
        queue.add(first)
        queue.add(waiter)
        queue.add(next)

        assertTrue(waiter.cancel())
        assertFalse(waiter.start())
        assertTrue(queue.finish(paths, "waiting", waiter))
        assertFalse(queue.finish(paths, "waiting", waiter))
        assertEquals(listOf(first), starts)
        assertTrue(first.succeed())
        assertTrue(queue.finish(paths, "first", first))
        assertEquals(listOf(first, next), starts)
        assertSame(next, paths["next"])
    }

    @Test fun cancelledWaiterReachingTheHeadBeforeItsCallbackCannotStart() {
        val starts = mutableListOf<FileUploadOperation.State>()
        val queue = FileLoader.UploadQueue<FileUploadOperation.State> { if (it.start()) starts.add(it) }
        val paths = ConcurrentHashMap<String, FileUploadOperation.State>()
        val first = FileUploadOperation.State()
        val waiter = FileUploadOperation.State()
        val next = FileUploadOperation.State()
        paths["first"] = first
        paths["waiting"] = waiter
        paths["next"] = next
        queue.add(first)
        queue.add(waiter)
        queue.add(next)

        assertTrue(first.fail())
        assertTrue(waiter.cancel())
        assertTrue(queue.finish(paths, "first", first))
        assertEquals(listOf(first), starts)
        assertTrue(queue.finish(paths, "waiting", waiter))
        assertEquals(listOf(first, next), starts)
        assertTrue(next.cancel())
        assertTrue(queue.finish(paths, "next", next))
        assertFalse(queue.finish(paths, "next", next))
        assertTrue(paths.isEmpty())
    }

    @Test fun supersededAttemptReportsItsOwnFailureOnceAndPreservesTheRetry() {
        val starts = mutableListOf<FileLoader.UploadTicket>()
        val queue = FileLoader.UploadQueue<FileLoader.UploadTicket> { starts.add(it) }
        val plain = ConcurrentHashMap<String, FileLoader.UploadTicket>()
        val encrypted = ConcurrentHashMap<String, FileLoader.UploadTicket>()
        val old = FileLoader.UploadTicket(false)
        val retry = FileLoader.UploadTicket(false)
        val secret = FileLoader.UploadTicket(true)
        val oldWaiter = FileLoader.UploadTicket(false).apply { join(old, null) }
        val retryWaiter = FileLoader.UploadTicket(false).apply { join(retry, null) }
        plain["file"] = old
        encrypted["file"] = secret
        queue.add(old)
        plain["file"] = retry
        queue.add(retry)
        queue.add(secret)

        assertTrue("Lost the superseded upload's failure", queue.finish(plain, "file", old))
        assertFalse(queue.finish(plain, "file", old))
        assertTrue(oldWaiter.accepts(old))
        assertFalse(retryWaiter.accepts(old))
        assertEquals(listOf(old, retry), starts)
        assertSame(retry, plain["file"])
        assertSame(secret, encrypted["file"])
        assertTrue(queue.finish(plain, "file", retry))
        assertEquals(listOf(old, retry, secret), starts)
        assertTrue(queue.finish(encrypted, "file", secret))
        assertTrue(plain.isEmpty())
        assertTrue(encrypted.isEmpty())
    }
}
