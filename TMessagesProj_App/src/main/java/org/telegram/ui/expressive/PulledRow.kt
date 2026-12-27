package org.telegram.ui.expressive

import android.os.SystemClock
import androidx.compose.animation.core.animate
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** How long after one pull the next still counts as following it. */
private const val NEXT_PULL_MS = 1500L

/**
 * A row above a list that comes into view when the list is pulled down at its top, and goes when the list moves on.
 *
 * With more than one of [pulls] the row is hidden: only that many in a row, each begun at the top, bring it. The first is
 * left to whatever else a pull does, those between it and the last do nothing at all. [onTaken]
 * tells that a pull after the first began, and [onOut] that the row is out.
 */
@Stable
internal class PulledRowState(
    private val list: LazyListState, private val scope: CoroutineScope, val pulls: Int = 1,
    private val onTaken: () -> Unit = {}, private val onOut: () -> Unit = {}
) : NestedScrollConnection {
    /** How much of the row is in view, in pixels. */
    var shown by mutableFloatStateOf(0f)
        private set
    /** What all of it takes, known once it was measured. */
    var height = 0
    /** While something in the row is on, the row has to be seen. */
    var held by mutableStateOf(false)
        private set
    private var settling: Job? = null
    /** Which pull in a row this is, or the last one was. */
    private var count = 0
    private var lastEnd = 0L
    /** A finger came down and has moved nothing yet. */
    private var fresh = false
    /** The pull under way is one that the row answers to, and nothing else does. */
    private var bringing = false

    /** The next pull is the first again. */
    fun startOver() { count = 0 }

    /**
     * Pulls are told apart by the finger itself. The end of a drag comes here only after refreshing has put its indicator
     * away, and never when the next pull begins before that.
     */
    fun touched() { fresh = true }

    fun released() { if (!fresh) lastEnd = SystemClock.uptimeMillis() }

    private fun begin(down: Boolean) {
        fresh = false
        val follows = SystemClock.uptimeMillis() - lastEnd <= NEXT_PULL_MS
        count = if (!down || held || shown > 0f || list.canScrollBackward) 0 else if (follows) count + 1 else 1
        bringing = count >= pulls
        if (count > 1) onTaken()
    }

    fun hold(on: Boolean) {
        if (held == on) return
        held = on
        startOver()
        if (on) return
        // Turned off, it stays at the top of the list until that moves. Further down it has no place.
        shown = height.toFloat()
        if (list.canScrollBackward) settle(0f)
    }

    private fun settle(target: Float) {
        settling?.cancel()
        settling = scope.launch { animate(shown, target) { value, _ -> shown = value } }
    }

    private fun move(by: Float): Offset {
        settling?.cancel()
        val before = shown
        shown = (before + by).coerceIn(0f, height.toFloat())
        return Offset(0f, shown - before)
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (pulls > 1 && fresh && source == NestedScrollSource.UserInput && available.y != 0f) begin(available.y > 0f)
        return if (!held && shown > 0f && available.y < 0f) move(available.y) else Offset.Zero
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        // A list that moves is read, not pulled.
        if (consumed.y != 0f) startOver()
        // A list that arrives at its top by itself was not pulled.
        if (held || available.y <= 0f || source != NestedScrollSource.UserInput) return Offset.Zero
        if (pulls == 1) return move(available.y)
        if (bringing) {
            val before = shown
            move(available.y)
            if (before < height && shown >= height) onOut()
        }
        // Taken whole, so that neither refreshing nor the stretch at the end of a list shows.
        return if (bringing || count > 1) Offset(0f, available.y) else Offset.Zero
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        val out = available.y >= 0f && shown * 2 >= height
        if (!held && shown > 0f && shown < height) {
            settle(if (out) height.toFloat() else 0f)
            if (out && pulls > 1) onOut()
        }
        // What is left of a pull that was taken would still stretch the list.
        val taken = !held && available.y > 0f && (bringing || count > 1)
        bringing = false
        return if (taken) available else Velocity.Zero
    }
}

@Composable
internal fun rememberPulledRow(list: LazyListState, held: Boolean, pulls: Int = 1, onTaken: () -> Unit = {}): PulledRowState {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val taken by rememberUpdatedState(onTaken)
    val state = remember(list) { PulledRowState(list, scope, pulls, { taken() }) { haptic.performHapticFeedback(HapticFeedbackType.LongPress) } }
    SideEffect { state.hold(held) }
    return state
}

/** The [list] with the [row] above it, as far as that is in view. The list has to have [state] as its nested scroll connection. */
@Composable
internal fun PulledRow(state: PulledRowState, row: @Composable () -> Unit, list: @Composable () -> Unit) {
    val fingers = if (state.pulls == 1) Modifier else Modifier.pointerInput(state) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            state.touched()
            do { val event = awaitPointerEvent(PointerEventPass.Initial) } while (event.changes.any { it.pressed })
            state.released()
        }
    }
    Layout(contents = listOf(row, list), modifier = Modifier.fillMaxSize().clipToBounds().then(fingers)) { (rows, lists), constraints ->
        val above = rows.map { it.measure(Constraints(minWidth = constraints.maxWidth, maxWidth = constraints.maxWidth)) }
        state.height = above.maxOfOrNull { it.height } ?: 0
        val shown = if (state.held) state.height else state.shown.roundToInt().coerceAtMost(state.height)
        // Above a keyboard in a low window there may be less room than the row alone takes.
        val below = lists.map { it.measure(Constraints.fixed(constraints.maxWidth, (constraints.maxHeight - shown).coerceAtLeast(0))) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            // Out of view it is not there at all, for a screen reader either.
            if (shown > 0) above.forEach { it.place(0, shown - state.height) }
            below.forEach { it.place(0, shown) }
        }
    }
}
