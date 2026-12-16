package org.telegram.ui.expressive

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Pictures closer together than this are thinned out: some 30 a second look smooth in a chat, and each one costs time. */
internal const val MIN_PICTURE_MS = 24L

/** This far behind its clock, an animation goes on from where it is instead of racing after it. */
private const val MAX_BEHIND_MS = 400L

/** No picture stays longer than this, whatever the file says. */
private const val MAX_PICTURE_MS = 10_000L

/** The picture on screen, the one it replaced, which may still be drawn, and two that wait their turn. */
internal const val VIDEO_BUFFERS = 4

/**
 * Plays a looping video by the times written in it. A fixed wait after every frame came on top of the time that frame took:
 * everything ran slow, and a GIF of 60 frames a second at a third of its speed.
 *
 * [decode] puts the next frame into one of [VIDEO_BUFFERS] buffers and returns its time in the video, or null when there is
 * none; [show] puts a buffer on the screen. A frame waits until the one after it is known, because only that tells how long
 * it stays: a short one can be left out, but not the last one before the picture stands still for a while.
 */
internal suspend fun playVideoFrames(
    frameMs: Long,
    durationMs: Long,
    now: () -> Long,
    wait: suspend (Long) -> Unit,
    decode: (buffer: Int) -> Long?,
    show: suspend (buffer: Int, time: Long) -> Unit
) {
    class Frame(val buffer: Int, val time: Long, var due: Long)

    var onScreen = 0
    var replaced = -1
    fun after(last: Frame): Frame? {
        val buffer = (0 until VIDEO_BUFFERS).first { it != onScreen && it != replaced && it != last.buffer }
        val time = decode(buffer) ?: return null
        val stays = if (time > last.time) time - last.time
        else (durationMs - last.time).takeIf { it > 0 } ?: frameMs // The video starts over.
        return Frame(buffer, time, last.due + stays.coerceAtMost(MAX_PICTURE_MS))
    }

    val first = Frame(0, decode(0) ?: return, 0)
    show(first.buffer, first.time)
    var shownAt = now()
    var shownDue = shownAt
    first.due = shownAt
    var frame = after(first) ?: return
    while (true) {
        currentCoroutineContext().ensureActive()
        val next = after(frame)
        val behind = now() - frame.due
        if (behind > MAX_BEHIND_MS) {
            frame.due += behind
            if (next != null) next.due += behind
        }
        val inBetween = next != null && frame.due - shownDue < MIN_PICTURE_MS && next.due - frame.due < MIN_PICTURE_MS
        val overAlready = next != null && now() >= next.due && now() - shownAt < MIN_PICTURE_MS
        if (!inBetween && !overAlready) {
            val early = frame.due - now()
            if (early > 0) wait(early)
            show(frame.buffer, frame.time)
            replaced = onScreen
            onScreen = frame.buffer
            shownAt = now()
            shownDue = frame.due
        }
        frame = next ?: return
    }
}

/**
 * Which picture of a vector animation is due when. It can be drawn at any point in time, so one of 60 frames a second shows
 * every other frame; showing each of them, 30 a second, ran at half speed.
 */
internal class LottieClock(fps: Int, private val frames: Int) {
    private val fps = if (fps in 1..240) fps.toLong() else 30L
    private val step = (MIN_PICTURE_MS * this.fps + 999) / 1000

    fun dueMs(picture: Long): Long = picture * step * 1000 / fps

    fun frame(picture: Long): Int = (picture * step % frames.coerceAtLeast(1)).toInt()

    /** The picture after [last] at [elapsedMs] since the start: the following one, unless its time is over already. */
    fun after(last: Long, elapsedMs: Long): Long = maxOf(last + 1, elapsedMs * fps / 1000 / step)
}
