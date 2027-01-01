package org.telegram.debug

import kotlinx.coroutines.*
import org.telegram.ui.expressive.CacheQuery
import org.telegram.ui.expressive.CachedHistory
import org.telegram.ui.expressive.CachedMessage
import org.telegram.ui.expressive.HISTORY_PAGE_SIZE
import org.telegram.ui.expressive.HistoryPage

/** In-memory only. The runner checks that every account is signed out before invoking this fixture. */
internal fun ReadOnlyDialogsCheck.checkHistoryRaces() = runBlocking {
    withTimeout(10_000L) {
        for (outcome in JumpOutcome.values()) unreadDuringJump(outcome)
        firstReadDuringJump(cancel = true)
        firstReadDuringJump(cancel = false)
        syncQueuedBehindJump()
        syncAcrossSameAnchor()
        for (change in FollowChange.values()) syncDuringRead(change)
    }
}

// Simulate an optional gap between message 300 and a newly fetched message 500.
private fun historyRows(query: CacheQuery, newest: Int = 300, gap: Boolean = false): List<CachedMessage> {
    val ids = if (gap) (1..newest) + 500 else (1..newest).toList()
    val anchor = query.anchorId.takeIf { it in ids }
    val before = anchor ?: query.before?.id
    val after = query.after?.id
    val newerThan = query.newerThan
    val rows = ids.filter { id ->
        (before == null || id < before || id == before && (query.inclusive || anchor != null)) &&
            (after == null || id > after || id == after && query.inclusive) &&
            (newerThan == null || id > newerThan)
    }
    return (if (query.ascending) rows else rows.asReversed()).take(query.limit ?: rows.size).map { id ->
        CachedMessage(id, "消息 $id", id, false, true, olderGap = id == 500)
    }
}

private enum class JumpOutcome { Cancelled, Missing, Committed }

private suspend fun unreadDuringJump(outcome: JumpOutcome) = coroutineScope {
    val around = CompletableDeferred<Unit>()
    val delivered = CompletableDeferred<Unit>()
    val targetRead = CompletableDeferred<Unit>()
    val target = if (outcome == JumpOutcome.Missing) 999 else 25
    val history = CachedHistory({ query ->
        if (query.anchorId == target) targetRead.await()
        historyRows(query, newest = if (around.isCompleted) 300 else 100)
    }, { from, page ->
        check(from == 100 && page == HistoryPage.Around)
        around.await()
        delivered.complete(Unit)
        true
    })
    val initial = launch(start = CoroutineStart.UNDISPATCHED) { history.openAfter(100) }
    check(history.filling == HistoryPage.Around)
    val jump = launch(start = CoroutineStart.UNDISPATCHED) {
        if (outcome == JumpOutcome.Missing) {
            val error = runCatching { history.openForJump(target) }.exceptionOrNull()
            check(error is IllegalStateException && error !is CancellationException)
        } else history.openForJump(target)
    }
    check(!jump.isCompleted)
    if (outcome == JumpOutcome.Cancelled) jump.cancelAndJoin()
    around.complete(Unit)
    delivered.await() // The successful jump still owns the mutex when the unread page comes back.
    targetRead.complete(Unit)
    jump.join()
    initial.join()
    check(history.initialized && history.failure == null && !history.loading && history.filling == null) { "$outcome left the initial window unavailable" }
    val first = if (outcome == JumpOutcome.Committed) 25 else 200
    check(history.hasNewer && history.messages.map { it.id } == (first downTo 1).toList()) { "Wrong window after $outcome" }
}

private suspend fun firstReadDuringJump(cancel: Boolean) = coroutineScope {
    val targetRead = CompletableDeferred<Unit>()
    val history = CachedHistory({ query ->
        if (query.anchorId == 25) targetRead.await()
        historyRows(query)
    })
    val jump = launch(start = CoroutineStart.UNDISPATCHED) { history.openForJump(25) }
    check(!history.initialized && !history.loading) // rememberChatOpening must still be able to start.
    val initial = launch(start = CoroutineStart.UNDISPATCHED) { history.open() }
    if (cancel) jump.cancelAndJoin() else targetRead.complete(Unit)
    jump.join()
    initial.join()
    check(history.initialized && history.messages.first().id == (if (cancel) 300 else 25))
}

private suspend fun syncQueuedBehindJump() = coroutineScope {
    val targetRead = CompletableDeferred<Unit>()
    val history = CachedHistory({ query ->
        if (query.anchorId == 25) targetRead.await()
        historyRows(query)
    }, { _, page -> page == HistoryPage.Latest })
    history.open()
    val jump = launch(start = CoroutineStart.UNDISPATCHED) { history.openForJump(25) }
    check(history.loading)
    val sync = launch(start = CoroutineStart.UNDISPATCHED) {
        check(history.sync { history.messages.first().id == 300 })
    }
    check(!sync.isCompleted)
    targetRead.complete(Unit)
    jump.join()
    sync.join()
    check(history.failure == null && history.hasNewer && history.messages.first().id == 25) { "Queued sync replaced a jump" }
}

// A replacement can start at the very same id. Comparing only the first row would still follow the gap.
private suspend fun syncAcrossSameAnchor() = coroutineScope {
    val answer = CompletableDeferred<Unit>()
    val history = CachedHistory({ query -> historyRows(query, gap = answer.isCompleted) }, { _, page ->
        check(page == HistoryPage.Latest)
        answer.await()
        true
    })
    history.open()
    val sync = launch(start = CoroutineStart.UNDISPATCHED) { check(history.sync { history.messages.first().id == 300 }) }
    check(history.filling == HistoryPage.Latest)
    history.openForJump(300)
    answer.complete(Unit)
    sync.join()
    check(history.failure == null && history.messages.first().id == 300) { "An older sync followed a new window" }
}

private enum class FollowChange { JumpDuringRefresh, ScrollDuringLatestRead, StayAtEnd }

private suspend fun syncDuringRead(change: FollowChange) = coroutineScope {
    var gap = false
    var follows = true
    val resumeRead = CompletableDeferred<Unit>()
    val history = CachedHistory({ query ->
        val pause = if (change == FollowChange.JumpDuringRefresh) query.limit == HISTORY_PAGE_SIZE else query == CacheQuery(limit = 101)
        if (gap && pause) resumeRead.await()
        historyRows(query, gap = gap)
    }, { _, page ->
        check(page == HistoryPage.Latest)
        gap = true
        true
    })
    history.open()
    val sync = launch(start = CoroutineStart.UNDISPATCHED) { check(history.sync { follows }) }
    check(!sync.isCompleted)
    val jump = if (change == FollowChange.JumpDuringRefresh) {
        launch(start = CoroutineStart.UNDISPATCHED) { history.openForJump(25) }
    } else null
    if (change == FollowChange.ScrollDuringLatestRead) follows = false
    resumeRead.complete(Unit)
    sync.join()
    jump?.join()
    val expected = when (change) {
        FollowChange.JumpDuringRefresh -> 25
        FollowChange.ScrollDuringLatestRead -> 300
        FollowChange.StayAtEnd -> 500
    }
    check(history.failure == null && history.messages.first().id == expected && history.hasNewer == (expected != 500)) { "Wrong window after $change" }
}
