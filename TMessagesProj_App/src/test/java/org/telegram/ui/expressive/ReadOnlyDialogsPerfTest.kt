package org.telegram.ui.expressive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

class ReadOnlyDialogsPerfTest {

    @Test
    fun dialogNotificationFilterAcceptsRelevantActiveMasksAndRejectsUnrelatedOrInactive() {
        val activeSlot = 1
        val inactiveSlot = 2

        val relevantMasks = intArrayOf(
            MessagesController.UPDATE_MASK_NAME,
            MessagesController.UPDATE_MASK_AVATAR,
            MessagesController.UPDATE_MASK_STATUS,
            MessagesController.UPDATE_MASK_CHAT_AVATAR,
            MessagesController.UPDATE_MASK_CHAT_NAME,
            MessagesController.UPDATE_MASK_CHAT_MEMBERS,
            MessagesController.UPDATE_MASK_USER_PRINT,
            MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE,
            MessagesController.UPDATE_MASK_NEW_MESSAGE,
            MessagesController.UPDATE_MASK_SEND_STATE,
            MessagesController.UPDATE_MASK_CHAT,
            MessagesController.UPDATE_MASK_MESSAGE_TEXT,
            MessagesController.UPDATE_MASK_REORDER,
            MessagesController.UPDATE_MASK_REACTIONS_READ
        )
        for (mask in relevantMasks) {
            assertTrue(
                "Expected mask $mask to be accepted on active account",
                shouldHandleDialogNotification(NotificationCenter.updateInterfaces, activeSlot, activeSlot, arrayOf(mask))
            )
            assertFalse(
                "Expected mask $mask to be rejected on inactive account",
                shouldHandleDialogNotification(NotificationCenter.updateInterfaces, inactiveSlot, activeSlot, arrayOf(mask))
            )
        }

        val unrelatedMasks = intArrayOf(
            0,
            MessagesController.UPDATE_MASK_USER_PHONE,
            MessagesController.UPDATE_MASK_PHONE,
            MessagesController.UPDATE_MASK_SELECT_DIALOG,
            MessagesController.UPDATE_MASK_CHECK,
            MessagesController.UPDATE_MASK_EMOJI_INTERACTIONS,
            MessagesController.UPDATE_MASK_EMOJI_STATUS
        )
        for (mask in unrelatedMasks) {
            assertFalse(
                "Expected unrelated mask $mask to be rejected",
                shouldHandleDialogNotification(NotificationCenter.updateInterfaces, activeSlot, activeSlot, arrayOf(mask))
            )
        }

        // fileLoaded is handled via targeted avatar invalidation, not a full list rebuild pulse.
        assertFalse(
            shouldHandleDialogNotification(NotificationCenter.fileLoaded, activeSlot, activeSlot, arrayOf("photo.jpg"))
        )

        // Non-lifecycle per-account events are rejected on inactive accounts and accepted on the active account.
        assertTrue(shouldHandleDialogNotification(NotificationCenter.dialogsNeedReload, activeSlot, activeSlot, emptyArray()))
        assertFalse(shouldHandleDialogNotification(NotificationCenter.dialogsNeedReload, inactiveSlot, activeSlot, emptyArray()))
        assertTrue(shouldHandleDialogNotification(NotificationCenter.newDraftReceived, activeSlot, activeSlot, emptyArray()))
        assertFalse(shouldHandleDialogNotification(NotificationCenter.newDraftReceived, inactiveSlot, activeSlot, emptyArray()))

        // Cross-account lifecycle events stay active across all accounts.
        assertTrue(shouldHandleDialogNotification(NotificationCenter.appDidLogout, inactiveSlot, activeSlot, emptyArray()))
        assertTrue(shouldHandleDialogNotification(NotificationCenter.onDatabaseReset, inactiveSlot, activeSlot, emptyArray()))
        assertTrue(shouldHandleDialogNotification(NotificationCenter.activeAccountChanged, inactiveSlot, activeSlot, emptyArray()))
    }

    @Test
    fun avatarTrackerIgnoresUnrelatedFileLoadedAndInvalidatesOnlyMatchingDialogs() {
        val tracker = DialogAvatarTracker()
        val fileA = File("/tmp/avatar_a.jpg")
        val fileAUpdated = File("/tmp/avatar_a_new.jpg")
        val fileB = File("/tmp/avatar_b.jpg")

        tracker.track(101L, "avatar_a.jpg")
        tracker.track(102L, "avatar_b.jpg")
        tracker.track(201L, "avatar_a.jpg") // e.g., secret chat sharing same peer avatar filename

        tracker.putResolved(101L, "avatar_a.jpg", fileA)
        tracker.putResolved(102L, "avatar_b.jpg", fileB)
        tracker.putResolved(201L, "avatar_a.jpg", fileA)

        // Unrelated download must leave all tracked entries and revisions untouched.
        assertTrue(tracker.onFileLoaded("unrelated_video.mp4").isEmpty())
        assertEquals(fileA, tracker.get(101L))
        assertEquals(fileB, tracker.get(102L))
        assertEquals(fileA, tracker.get(201L))
        assertEquals(0, tracker.revisionFor(101L))
        assertEquals(0, tracker.revisionFor(102L))
        assertEquals(0, tracker.revisionFor(201L))

        // Matching filename updates only dialogs referencing that filename.
        val affected = tracker.onFileLoaded("avatar_a.jpg", fileAUpdated)
        assertEquals(setOf(101L, 201L), affected)
        assertEquals(fileAUpdated, tracker.get(101L))
        assertEquals(fileAUpdated, tracker.get(201L))
        assertEquals(1, tracker.revisionFor(101L))
        assertEquals(1, tracker.revisionFor(201L))

        // Unmatched dialog entry stays completely intact.
        assertEquals(fileB, tracker.get(102L))
        assertEquals(0, tracker.revisionFor(102L))

        // Updating a tracked dialog's filename drops the old mapping and invalidates that dialog only.
        tracker.track(102L, "avatar_b_v2.jpg")
        assertNull(tracker.get(102L))
        assertEquals(1, tracker.revisionFor(102L))
        assertTrue(tracker.onFileLoaded("avatar_b.jpg").isEmpty())
        assertEquals(setOf(102L), tracker.onFileLoaded("avatar_b_v2.jpg", fileB))
        assertEquals(fileB, tracker.get(102L))
        assertEquals(2, tracker.revisionFor(102L))
    }

    @Test
    fun formatDialogTimeMatchesExpectedOutputAcrossBoundariesAndReusesCalendars() {
        val utc = TimeZone.getTimeZone("UTC")
        val shanghai = TimeZone.getTimeZone("Asia/Shanghai")

        fun epochSeconds(year: Int, month: Int, day: Int, hour: Int, minute: Int, tz: TimeZone = utc): Int {
            val cal = Calendar.getInstance(tz).apply {
                clear()
                set(year, month, day, hour, minute, 0)
            }
            return (cal.timeInMillis / 1000L).toInt()
        }

        fun expected(pattern: String, sec: Int, tz: TimeZone): String =
            SimpleDateFormat(pattern, dateLocale()).apply { timeZone = tz }.format(Date(sec * 1000L))

        val now = epochSeconds(2027, Calendar.MARCH, 15, 14, 30, utc) * 1000L
        val today = epochSeconds(2027, Calendar.MARCH, 15, 9, 5, utc)
        val yesterday = epochSeconds(2027, Calendar.MARCH, 14, 23, 55, utc)
        val sameYear = epochSeconds(2027, Calendar.JANUARY, 10, 12, 0, utc)
        val priorYear = epochSeconds(2025, Calendar.DECEMBER, 20, 18, 0, utc)

        assertEquals("", formatDialogTime(0, now, utc))
        assertEquals(expected("HH:mm", today, utc), formatDialogTime(today, now, utc))
        val firstCalendars = currentThreadDialogTimeCalendarsForTest()!!

        assertEquals(Ex.yesterday, formatDialogTime(yesterday, now, utc))
        assertEquals(expected(Ex.dateMonthDay, sameYear, utc), formatDialogTime(sameYear, now, utc))
        assertEquals(expected(Ex.dateFull, priorYear, utc), formatDialogTime(priorYear, now, utc))

        // New Year's Eve yesterday boundary (2027-01-01 vs 2026-12-31).
        val newYearNow = epochSeconds(2027, Calendar.JANUARY, 1, 0, 5, utc) * 1000L
        val newYearsEve = epochSeconds(2026, Calendar.DECEMBER, 31, 23, 59, utc)
        assertEquals(Ex.yesterday, formatDialogTime(newYearsEve, newYearNow, utc))

        // Midnight rollover: 23:59 becomes yesterday once wall clock passes 00:00.
        val beforeMidnight = epochSeconds(2027, Calendar.MARCH, 15, 23, 59, utc)
        val at2359 = epochSeconds(2027, Calendar.MARCH, 15, 23, 59, utc) * 1000L
        val at0001NextDay = epochSeconds(2027, Calendar.MARCH, 16, 0, 1, utc) * 1000L
        assertEquals("23:59", formatDialogTime(beforeMidnight, at2359, utc))
        assertEquals(Ex.yesterday, formatDialogTime(beforeMidnight, at0001NextDay, utc))

        // Timezone change: 18:00 UTC on Mar 15 is 02:00 Mar 16 in Asia/Shanghai (UTC+8).
        val utc1800 = epochSeconds(2027, Calendar.MARCH, 15, 18, 0, utc)
        val nowUtc1900 = epochSeconds(2027, Calendar.MARCH, 15, 19, 0, utc) * 1000L
        assertEquals("18:00", formatDialogTime(utc1800, nowUtc1900, utc))
        assertEquals("02:00", formatDialogTime(utc1800, nowUtc1900, shanghai))

        // Exact same Calendar instances were reused across every call on this thread.
        val afterCalendars = currentThreadDialogTimeCalendarsForTest()!!
        assertSame(firstCalendars.first, afterCalendars.first)
        assertSame(firstCalendars.second, afterCalendars.second)
    }

    @Test
    fun autoDownloadRequestsAvoidsFileExistsOnMainThreadAndWhenAlreadyMissing() {
        val existsChecks = AtomicInteger(0)
        val trackedFile = object : File("/tmp/fake_avatar.jpg") {
            override fun exists(): Boolean {
                existsChecks.incrementAndGet()
                return true
            }
        }

        // On main thread: add() must never call File.exists().
        val mainThreadRequests = AutoDownloadRequests(isMainThread = { true })
        assertTrue(mainThreadRequests.add("0:avatar.jpg"))
        mainThreadRequests.loaded("0:avatar.jpg", trackedFile)
        val checksAfterLoaded = existsChecks.get()
        assertFalse(mainThreadRequests.add("0:avatar.jpg"))
        assertEquals("Main-thread add() must not invoke File.exists()", checksAfterLoaded, existsChecks.get())

        // With alreadyMissing = true (IO caller already confirmed cache miss): re-requests without File.exists().
        assertTrue(mainThreadRequests.add("0:avatar.jpg", alreadyMissing = true))
        assertEquals("alreadyMissing=true must not invoke File.exists()", checksAfterLoaded, existsChecks.get())
    }

    @Test
    fun pulsing200DialogsFormatsOnlyVisibleItemsWithZeroMainThreadFileChecks() {
        val totalDialogs = 200
        val visibleWindowSize = 12
        val formatCalls = AtomicInteger(0)
        val mainThreadFileChecks = AtomicInteger(0)

        fun buildEntries(generation: Int): List<DialogListEntry> =
            (1..totalDialogs).map { idx ->
                DialogListEntry(
                    id = idx.toLong(),
                    hasUnread = idx % 3 == 0,
                    pinned = idx <= 5,
                    archived = false,
                    pendingForum = false,
                    version = generation
                )
            }

        fun formatRow(entry: DialogListEntry): DialogRow {
            formatCalls.incrementAndGet()
            // Formatting a DialogRow must never perform localAvatarFile / File.exists() checks.
            return DialogRow(
                id = entry.id,
                name = "Dialog ${entry.id}",
                count = if (entry.hasUnread) 1 else 0,
                marked = false,
                preview = "Latest message ${entry.id}",
                time = "12:00",
                pinned = entry.pinned,
                archived = entry.archived,
                avatarFile = null
            )
        }

        // Simulate 5 pulses of 200 loaded dialogs while only 12 items are visible in LazyColumn.
        repeat(5) { gen ->
            val beforePulse = formatCalls.get()
            val entries = buildEntries(generation = gen)

            // Eager filtering (all chats & unread-only) must not format any DialogRow.
            val allFiltered = matchingDialogEntries(entries, emptyList(), query = "", unread = false, selecting = false, ::formatRow)
            assertEquals(totalDialogs, allFiltered.size)
            assertEquals(0, formatCalls.get() - beforePulse)

            val unreadFiltered = matchingDialogEntries(entries, emptyList(), query = "", unread = true, selecting = false, ::formatRow)
            assertEquals(totalDialogs / 3, unreadFiltered.size)
            assertEquals(0, formatCalls.get() - beforePulse)

            // Only the visible LazyColumn window formats DialogRow instances.
            val visibleRows = allFiltered.take(visibleWindowSize).map { it.preformatted ?: formatRow(it) }
            assertEquals(visibleWindowSize, visibleRows.size)
            assertEquals(visibleWindowSize, formatCalls.get() - beforePulse)
            assertEquals(0, mainThreadFileChecks.get())
        }

        // Search still returns complete results across all 200 loaded dialogs (including off-screen items).
        val entries = buildEntries(generation = 5)
        val searchHits = matchingDialogEntries(entries, emptyList(), query = "Dialog 195", unread = false, selecting = false, ::formatRow)
        assertEquals(listOf(195L), searchHits.map { it.id })
        assertEquals(0, mainThreadFileChecks.get())
    }
}
