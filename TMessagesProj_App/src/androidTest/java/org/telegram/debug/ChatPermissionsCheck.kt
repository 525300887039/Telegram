package org.telegram.debug

import org.telegram.ui.expressive.*

import android.os.Bundle
import kotlinx.coroutines.*
import org.telegram.tgnet.TLRPC

/** Signed-out only; no requests or shared controller mutations. Exercises production state and restriction rules. */
internal fun ReadOnlyDialogsCheck.checkChatPermissions() {
    runBlocking {
        withContext(Dispatchers.Main) {
            var current = true
            var calls = 0
            var fail = true
            val state = ChatPermissions({ current }) { calls++; if (fail) error("isolated failure") }
            state.load()
            check(!state.ready && !state.loading && state.error == "isolated failure")
            fail = false; state.load()
            check(state.ready && state.error == null && calls == 2)
            val waiting = CompletableDeferred<Unit>()
            val stale = ChatPermissions({ current }) { waiting.await() }
            val job = launch { stale.load() }
            yield(); current = false; waiting.complete(Unit); job.join()
            check(!stale.ready && stale.error == null)
            current = true
            val closed = ChatPermissions({ current }) { delay(20) }
            val closedJob = launch { closed.load() }; yield(); closed.close(); closedJob.join()
            check(!closed.ready); closed.load(); check(!closed.ready)
            val timeout = ChatPermissions({ true }) { delay(1000) }
            timeout.load(5); check(!timeout.ready && timeout.error?.contains("超时") == true)
            val pending = ChatPermissions({ true }) { delay(1000) }
            val cancelled = launch { pending.load() }; yield(); cancelled.cancelAndJoin()
            check(!pending.ready && !pending.loading && pending.error == null)
            var parallelCalls = 0
            val once = ChatPermissions({ true }) { parallelCalls++; delay(20) }
            val first = launch { once.load() }; yield(); once.load(); first.join(); check(parallelCalls == 1)
            fun full() = TLRPC.TL_userFull()
            val allowed = full()
            check(userFullRestriction(allowed, allowed, false) == null)
            check(userFullRestriction(full().apply { blocked = true }, allowed, false) != null)
            check(userFullRestriction(allowed, full().apply { blocked = true }, false) != null)
            check(userFullRestriction(full().apply { send_paid_messages_stars = 1 }, allowed, true) != null)
            check(userFullRestriction(allowed, full().apply { send_paid_messages_stars = 1 }, true) != null)
            check(userFullRestriction(full().apply { contact_require_premium = true }, allowed, false) != null)
            check(userFullRestriction(full().apply { contact_require_premium = true }, allowed, true) == null)
        }
    }
    sendStatus(0, Bundle().apply { putString("stream", "Permissions: PASS isolated success/error/retry/timeout/cancellation/stale identity/disposal/deduplication; conflicting full-user blocked/premium/payment restrictions retained. No requests or sends.\n") })
}
