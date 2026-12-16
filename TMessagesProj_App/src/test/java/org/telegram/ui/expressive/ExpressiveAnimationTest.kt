package org.telegram.ui.expressive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** GIFs, video stickers and animated stickers run at the speed they were made for, whatever the device takes to draw them. */
class ExpressiveAnimationTest {
    private class Stop : CancellationException("enough")

    /** A video of [times] on a device that needs [decodeMs] for a frame, with a clock of its own. */
    private class Playback(val times: List<Long>, val durationMs: Long, val decodeMs: (Int) -> Long = { 2 }, val loops: Boolean = true) {
        class Picture(val at: Long, val time: Long)

        var clock = 10_000L
        val shown = ArrayList<Picture>()
        private var decoded = 0
        private val held = LongArray(VIDEO_BUFFERS) { -1 }
        private val screen = ArrayList<Int>()

        fun run(forMs: Long) = apply {
            val end = clock + forMs
            fun pass(ms: Long) {
                clock += ms
                if (clock >= end) throw Stop()
            }
            runBlocking {
                try {
                    playVideoFrames(
                        frameMs = 33, durationMs = durationMs, now = { clock }, wait = { pass(it) },
                        decode = { buffer ->
                            assertFalse("The picture on screen was painted over", buffer in screen.takeLast(2))
                            if (!loops && decoded >= times.size) null
                            else {
                                pass(decodeMs(decoded))
                                // As the decoder: counted from the start of the video again in every round.
                                times[decoded++ % times.size].also { held[buffer] = it }
                            }
                        },
                        show = { buffer, time ->
                            assertEquals("The waiting picture was painted over", time, held[buffer])
                            shown.add(Picture(clock, time))
                            screen.add(buffer)
                            pass(1)
                        }
                    )
                } catch (_: Stop) {}
            }
        }

        /** How far the video got, over all its rounds. */
        fun progress(): Long = shown.zipWithNext { a, b -> if (b.time > a.time) b.time - a.time else durationMs - a.time + b.time }.sum()
        fun speed(): Float = progress().toFloat() / (shown.last().at - shown.first().at)
    }

    private fun even(fps: Int, seconds: Int = 1) = List(fps * seconds) { it * 1000L / fps }

    @Test
    fun video_keepsItsOwnSpeed() {
        for (fps in listOf(5, 10, 15, 24, 25, 30, 40, 50, 60, 120)) {
            val playback = Playback(even(fps), 1000).run(5_000)
            assertEquals("$fps frames a second", 1f, playback.speed(), 0.02f)
            val perSecond = playback.shown.size / 5f
            assertTrue("$fps frames a second, shown $perSecond", perSecond in (if (fps <= 40) fps - 1f else 24f)..42f)
        }
    }

    @Test
    fun video_leavesOutOnlyWhatPassesTooQuickly() {
        val fast = Playback(even(60), 1000).run(3_000)
        assertTrue(fast.shown.zipWithNext { a, b -> b.at - a.at }.all { it in 30..36 })
        // The last picture before a pause is the one that is looked at.
        val slides = Playback(listOf(0, 16, 33, 50, 2000, 2016), 4000).run(9_000)
        val still = slides.shown.zipWithNext().first { (a, b) -> b.at - a.at > 1000 }
        assertEquals(50L, still.first.time)
        assertEquals(1950L, still.second.at - still.first.at, 2L)
        assertEquals(1f, slides.speed(), 0.02f)
    }

    @Test
    fun video_catchesUpAfterAHitch_butDoesNotRaceOrFreezeOnASlowDevice() {
        val hitch = Playback(even(30), 1000, decodeMs = { if (it == 20) 250 else 2 }).run(4_000)
        assertEquals(1f, hitch.speed(), 0.02f)
        // 60 ms for a frame of 33: slower than it was made, but every picture that was made for it is seen.
        val slow = Playback(even(30), 1000, decodeMs = { 60 }).run(6_000)
        assertTrue("${slow.shown.size} pictures", slow.shown.size >= 90)
        assertTrue(slow.shown.zipWithNext { a, b -> b.at - a.at }.all { it <= 130 })
    }

    @Test
    fun video_endsWithItsLastPicture() {
        val once = Playback(even(10), 1000, loops = false).run(20_000)
        assertEquals(even(10), once.shown.map { it.time })
        assertEquals(listOf(0L), Playback(listOf(0), 1000, loops = false).run(20_000).shown.map { it.time })
        assertTrue(Playback(emptyList(), 0, loops = false).run(20_000).shown.isEmpty())
    }

    @Test
    fun lottie_showsTheFrameOfItsTime() {
        val sixty = LottieClock(60, 180)
        assertEquals(1000L, sixty.dueMs(30))
        assertEquals(60, sixty.frame(30))
        assertEquals("Starts over", 0, sixty.frame(90))
        val thirty = LottieClock(30, 90)
        assertEquals(1000L, thirty.dueMs(30))
        assertEquals(30, thirty.frame(30))
        assertEquals("One after the other", 8L, thirty.after(7, 240))
        assertEquals("Skips what is over", 30L, thirty.after(7, 1000))
        for (fps in 1..240) {
            val clock = LottieClock(fps, 1_000_000)
            val picture = 600L
            assertEquals("$fps frames a second", clock.frame(picture) * 1000f / fps, clock.dueMs(picture).toFloat(), 1f)
            assertTrue("$fps frames a second", clock.dueMs(picture) / picture in (MIN_PICTURE_MS - 1)..1000)
        }
        assertEquals("No frame rate in the file", 1000L, LottieClock(0, 10).dueMs(30))
        assertEquals(0, LottieClock(60, 0).frame(5))
    }

    private fun assertEquals(expected: Long, actual: Long, tolerance: Long) =
        assertTrue("Expected $expected, was $actual", actual in expected - tolerance..expected + tolerance)
}
