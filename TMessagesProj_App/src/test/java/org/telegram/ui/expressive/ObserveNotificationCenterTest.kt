package org.telegram.ui.expressive

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.telegram.messenger.NotificationCenter

class ObserveNotificationCenterTest {

    private class RecordingNotificationCenter(private val slot: Int = 0) : NotificationCenter(slot) {
        val addCalls = mutableListOf<Int>()
        val removeCalls = mutableListOf<Int>()
        private val active = LinkedHashMap<Int, MutableList<NotificationCenterDelegate>>()

        @Suppress("OVERRIDE_DEPRECATION")
        override fun addObserver(observer: NotificationCenterDelegate, id: Int) {
            addCalls += id
            active.getOrPut(id) { mutableListOf() }.add(observer)
        }

        override fun removeObserver(observer: NotificationCenterDelegate, id: Int) {
            removeCalls += id
            val list = active[id] ?: return
            list.remove(observer)
            if (list.isEmpty()) active.remove(id)
        }

        fun post(id: Int, vararg args: Any?) {
            active[id]?.toList()?.forEach { it.didReceivedNotification(id, slot, *args) }
        }

        fun totalActive(): Int = active.values.sumOf { it.size }
        fun activeEvents(): Set<Int> = active.keys.toSet()
    }

    private class TestCompositionHost(
        private val recomposer: Recomposer,
        private val composition: Composition,
        private val job: Job
    ) {
        suspend fun settle() {
            Snapshot.sendApplyNotifications()
            repeat(4) { yield() }
        }

        suspend fun dispose() {
            composition.dispose()
            recomposer.cancel()
            job.join()
        }
    }

    private fun runComposeTest(block: suspend CoroutineScope.(setContent: (@Composable () -> Unit) -> Unit, host: TestCompositionHost) -> Unit) =
        runBlocking {
            val clock = object : MonotonicFrameClock {
                override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = onFrame(0L)
            }
            val recomposer = Recomposer(coroutineContext + clock)
            val applier = object : AbstractApplier<Unit>(Unit) {
                override fun insertBottomUp(index: Int, instance: Unit) {}
                override fun insertTopDown(index: Int, instance: Unit) {}
                override fun move(from: Int, to: Int, count: Int) {}
                override fun onClear() {}
                override fun remove(index: Int, count: Int) {}
            }
            val composition = Composition(applier, recomposer)
            val job = launch(clock, start = CoroutineStart.UNDISPATCHED) {
                recomposer.runRecomposeAndApplyChanges()
            }
            val host = TestCompositionHost(recomposer, composition, job)
            try {
                block({ content -> composition.setContent(content) }, host)
            } finally {
                host.dispose()
            }
        }

    @Test
    fun observeNotificationCenter_tracksFreshOnEventWithoutReRegistering() = runComposeTest { setContent, host ->
        val center = RecordingNotificationCenter(slot = 2)
        var tag by mutableStateOf("first")
        val received = mutableListOf<String>()

        setContent {
            val currentTag = tag
            ObserveNotificationCenter(center, NotificationCenter.updateInterfaces, NotificationCenter.dialogsNeedReload) { id, account, args ->
                received += "$currentTag:$id:$account:${args.firstOrNull()}"
            }
        }
        host.settle()

        assertEquals(listOf(NotificationCenter.updateInterfaces, NotificationCenter.dialogsNeedReload), center.addCalls)
        assertTrue(center.removeCalls.isEmpty())

        center.post(NotificationCenter.updateInterfaces, 42)
        assertEquals(listOf("first:${NotificationCenter.updateInterfaces}:2:42"), received)

        tag = "second"
        host.settle()

        // Recomposition must NOT re-register observers, yet callback must see fresh `tag`.
        assertEquals(2, center.addCalls.size)
        assertTrue(center.removeCalls.isEmpty())

        center.post(NotificationCenter.dialogsNeedReload, "ok")
        assertEquals(
            listOf(
                "first:${NotificationCenter.updateInterfaces}:2:42",
                "second:${NotificationCenter.dialogsNeedReload}:2:ok"
            ),
            received
        )

        host.dispose()
        assertEquals(listOf(NotificationCenter.updateInterfaces, NotificationCenter.dialogsNeedReload), center.removeCalls)
        assertEquals(0, center.totalActive())
    }

    @Test
    fun observeNotificationCenter_usesStructuralEqualityForEventListKey() = runComposeTest { setContent, host ->
        val center = RecordingNotificationCenter()
        var tick by mutableIntStateOf(0)
        var includeSecond by mutableStateOf(false)

        setContent {
            val currentTick = tick
            val events = if (includeSecond) {
                intArrayOf(NotificationCenter.fileLoaded, NotificationCenter.fileLoadFailed)
            } else {
                intArrayOf(NotificationCenter.fileLoaded)
            }
            ObserveNotificationCenter(center, *events) { _, _, _ ->
                // read currentTick so recomposition runs when tick changes
                @Suppress("UNUSED_EXPRESSION")
                currentTick
            }
        }
        host.settle()

        assertEquals(listOf(NotificationCenter.fileLoaded), center.addCalls)
        assertTrue(center.removeCalls.isEmpty())

        // Recompose with a fresh IntArray containing the same event ID.
        tick = 1
        host.settle()
        assertEquals(1, center.addCalls.size)
        assertTrue(center.removeCalls.isEmpty())

        // Now change the event list structurally: old observer is disposed and new list is registered.
        includeSecond = true
        host.settle()
        assertEquals(
            listOf(NotificationCenter.fileLoaded, NotificationCenter.fileLoaded, NotificationCenter.fileLoadFailed),
            center.addCalls
        )
        assertEquals(listOf(NotificationCenter.fileLoaded), center.removeCalls)
        assertEquals(setOf(NotificationCenter.fileLoaded, NotificationCenter.fileLoadFailed), center.activeEvents())
    }

    @Test
    fun observeNotificationCenter_handlesNullableCenterAndEnabledToggle() = runComposeTest { setContent, host ->
        val centerA = RecordingNotificationCenter(slot = 0)
        var currentCenter by mutableStateOf<NotificationCenter?>(null)
        var enabled by mutableStateOf(true)
        var count = 0

        setContent {
            ObserveNotificationCenter(currentCenter, NotificationCenter.emojiLoaded, enabled = enabled) { _, _, _ ->
                count++
            }
        }
        host.settle()
        assertEquals(0, centerA.totalActive())

        // Transition null -> non-null center.
        currentCenter = centerA
        host.settle()
        assertEquals(1, centerA.totalActive())
        centerA.post(NotificationCenter.emojiLoaded)
        assertEquals(1, count)

        // Toggle enabled off -> disposes observer.
        enabled = false
        host.settle()
        assertEquals(0, centerA.totalActive())
        centerA.post(NotificationCenter.emojiLoaded)
        assertEquals(1, count)

        // Toggle enabled back on -> re-registers observer.
        enabled = true
        host.settle()
        assertEquals(1, centerA.totalActive())
        centerA.post(NotificationCenter.emojiLoaded)
        assertEquals(2, count)

        // Transition non-null -> null -> disposes observer cleanly.
        currentCenter = null
        host.settle()
        assertEquals(0, centerA.totalActive())
        assertEquals(centerA.addCalls.size, centerA.removeCalls.size)
    }

    @Test
    fun observeNotificationCenters_registersAndDisposesAcrossAllCenters() = runComposeTest { setContent, host ->
        val center0 = RecordingNotificationCenter(slot = 0)
        val center1 = RecordingNotificationCenter(slot = 1)
        val seen = mutableListOf<Pair<Int, Int>>()

        setContent {
            ObserveNotificationCenters(
                listOf(center0, center1),
                NotificationCenter.dialogsNeedReload,
                NotificationCenter.newDraftReceived
            ) { id, account, _ ->
                seen += account to id
            }
        }
        host.settle()

        assertEquals(2, center0.totalActive())
        assertEquals(2, center1.totalActive())

        center0.post(NotificationCenter.dialogsNeedReload)
        center1.post(NotificationCenter.newDraftReceived)
        assertEquals(
            listOf(0 to NotificationCenter.dialogsNeedReload, 1 to NotificationCenter.newDraftReceived),
            seen
        )

        host.dispose()
        assertEquals(0, center0.totalActive())
        assertEquals(0, center1.totalActive())
        assertEquals(center0.addCalls, center0.removeCalls)
        assertEquals(center1.addCalls, center1.removeCalls)
    }

    @Test
    fun rememberNotificationRevision_andGlobalRevision_filterAndDisposeCleanly() = runComposeTest { setContent, host ->
        val accountCenter = RecordingNotificationCenter(slot = 0)
        val globalCenter = RecordingNotificationCenter(slot = -1)

        val instanceField = NotificationCenter::class.java.getDeclaredField("Instance").apply { isAccessible = true }
        val globalField = NotificationCenter::class.java.getDeclaredField("globalInstance").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val instances = instanceField.get(null) as Array<NotificationCenter?>
        val prevAccount = instances[0]
        val prevGlobal = globalField.get(null) as? NotificationCenter
        instances[0] = accountCenter
        globalField.set(null, globalCenter)

        try {
            var accountRev = -1
            var globalRev = -1

            setContent {
                accountRev = rememberNotificationRevision(0, NotificationCenter.privacyRulesUpdated) { _, args ->
                    args.firstOrNull() == true
                }
                globalRev = rememberGlobalNotificationRevision(NotificationCenter.didSetPasscode)
            }
            host.settle()

            assertEquals(0, accountRev)
            assertEquals(0, globalRev)

            accountCenter.post(NotificationCenter.privacyRulesUpdated, false)
            host.settle()
            assertEquals(0, accountRev)

            accountCenter.post(NotificationCenter.privacyRulesUpdated, true)
            globalCenter.post(NotificationCenter.didSetPasscode)
            host.settle()
            assertEquals(1, accountRev)
            assertEquals(1, globalRev)

            host.dispose()
            assertEquals(0, accountCenter.totalActive())
            assertEquals(0, globalCenter.totalActive())
        } finally {
            instances[0] = prevAccount
            globalField.set(null, prevGlobal)
        }
    }
}
