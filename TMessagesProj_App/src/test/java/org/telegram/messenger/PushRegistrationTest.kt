package org.telegram.messenger

import org.junit.Assert.*
import org.junit.Test

class PushRegistrationTest {
    private val owner = 5_000_009_511L
    private val interval = 3L * 60 * 60 * 1000

    @Test fun aRestoredConfirmationGetsItsOwnRefreshDeadline() {
        val state = PushRegistration()
        assertNull(state.begin(owner, 12, 4, true, 100))
        assertNull(state.begin(owner, 12, 4, true, 500))
        assertFalse(state.due(99 + interval))
        assertTrue(state.due(100 + interval))
        val refresh = state.begin(owner, 12, 4, true, 100 + interval)
        assertNotNull(refresh)
        assertNull(state.begin(owner, 12, 4, true, 101 + interval))
        assertTrue(state.finish(refresh))
        assertFalse(state.finish(refresh))
    }

    @Test fun tokenReplacementAndReloginSupersedeTheInFlightRequest() {
        val state = PushRegistration()
        val first = checkNotNull(state.begin(owner, 12, 4, false, 0))
        assertNull(state.begin(owner, 12, 4, false, 1))
        val second = checkNotNull(state.begin(owner, 12, 5, false, 2))
        assertFalse(first.matches(owner, 12, 5))
        assertFalse(state.finish(first))
        val third = checkNotNull(state.begin(owner, 13, 5, false, 3))
        assertFalse(second.matches(owner, 13, 5))
        assertFalse(state.finish(second))
        assertFalse(third.matches(owner + 1, 13, 5))
        assertTrue(third.matches(owner, 13, 5))
        state.reset()
        assertFalse(state.finish(third))
        assertFalse(state.due(Long.MAX_VALUE))
        assertNull(state.begin(0, 12, 5, false, 4))
        assertNull(state.begin(owner, 12, 0, false, 4))
    }

    @Test fun missingAndFailedCallbacksDoNotBlockRetriesOrAffectAnotherAccount() {
        val state = PushRegistration()
        val other = PushRegistration()
        val stalled = checkNotNull(state.begin(owner, 12, 4, false, 0))
        val independent = checkNotNull(other.begin(owner + 1, 12, 4, false, 25))
        assertNull(state.begin(owner, 12, 4, false, interval - 1))
        val retry = checkNotNull(state.begin(owner, 12, 4, false, interval))
        assertFalse(state.finish(stalled))
        assertFalse(other.due(interval))
        assertTrue(other.finish(independent))
        assertTrue(state.finish(retry))
        assertTrue(state.due(2 * interval))
        assertNotNull(state.begin(owner, 12, 4, false, 2 * interval))
    }
}
