package org.telegram.ui.expressive

import androidx.compose.animation.core.animate
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * A row above a list that can be revealed programmatically ([open], [close], [toggle]) and, when [pullToReveal] is true,
 * by pulling down at the top of the list. It collapses again when the list scrolls onward unless [held].
 */
@Stable
internal class PulledRowState(
    private val list: LazyListState,
    private val scope: CoroutineScope,
    val pullToReveal: Boolean = true
) : NestedScrollConnection {
    /** How much of the row is in view, in pixels. */
    var shown by mutableFloatStateOf(0f)
        private set
    /** What all of it takes, known once it was measured. */
    var height = 0
        internal set
    /** While something in the row is on, the row has to be seen. */
    var held by mutableStateOf(false)
        private set
    private var settling: Job? = null
    private var settlingTo by mutableStateOf<Float?>(null)
    private var pendingOpen by mutableStateOf(false)

    /** Whether the row is currently open or animating open. */
    val isOpen: Boolean
        get() = held || pendingOpen || (settlingTo?.let { it > 0f } ?: (shown > 0f))

    fun open() {
        if (height <= 0) {
            pendingOpen = true
            return
        }
        pendingOpen = false
        settle(height.toFloat())
    }

    fun close() {
        pendingOpen = false
        if (held) return
        settle(0f)
    }

    fun toggle() {
        if (isOpen) close() else open()
    }

    internal fun onMeasured(measuredHeight: Int) {
        height = measuredHeight
        if (pendingOpen && measuredHeight > 0) {
            pendingOpen = false
            settle(measuredHeight.toFloat())
        }
    }

    fun hold(on: Boolean) {
        if (held == on) return
        held = on
        if (on) {
            pendingOpen = false
            return
        }
        // Turned off, it stays at the top of the list until that moves. Further down it has no place.
        shown = height.toFloat()
        if (list.canScrollBackward) settle(0f)
    }

    private fun settle(target: Float) {
        settling?.cancel()
        if (shown == target) {
            settlingTo = null
            return
        }
        settlingTo = target
        settling = scope.launch {
            try {
                animate(shown, target) { value, _ -> shown = value }
            } finally {
                if (settlingTo == target) settlingTo = null
            }
        }
    }

    private fun move(by: Float): Offset {
        settling?.cancel()
        settlingTo = null
        pendingOpen = false
        val before = shown
        shown = (before + by).coerceIn(0f, height.toFloat())
        return Offset(0f, shown - before)
    }

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
        if (!held && shown > 0f && available.y < 0f) move(available.y) else Offset.Zero

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        // A list that arrives at its top by itself was not pulled.
        if (!pullToReveal || held || available.y <= 0f || source != NestedScrollSource.UserInput) return Offset.Zero
        return move(available.y)
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        val out = available.y >= 0f && shown * 2 >= height
        if (!held && shown > 0f && shown < height) {
            settle(if (out) height.toFloat() else 0f)
        }
        return Velocity.Zero
    }
}

@Composable
internal fun rememberPulledRow(list: LazyListState, held: Boolean, pullToReveal: Boolean = true): PulledRowState {
    val scope = rememberCoroutineScope()
    val state = remember(list, pullToReveal) { PulledRowState(list, scope, pullToReveal) }
    SideEffect { state.hold(held) }
    return state
}

/** The [list] with the [row] above it, as far as that is in view. The list has to have [state] as its nested scroll connection. */
@Composable
internal fun PulledRow(state: PulledRowState, row: @Composable () -> Unit, list: @Composable () -> Unit) {
    Layout(contents = listOf(row, list), modifier = Modifier.fillMaxSize().clipToBounds()) { (rows, lists), constraints ->
        val above = rows.map { it.measure(Constraints(minWidth = constraints.maxWidth, maxWidth = constraints.maxWidth)) }
        state.onMeasured(above.maxOfOrNull { it.height } ?: 0)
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
