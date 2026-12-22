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

/** A row above a list that comes into view when the list is pulled down at its top, and goes when the list moves on. */
@Stable
internal class PulledRowState(private val list: LazyListState, private val scope: CoroutineScope) : NestedScrollConnection {
    /** How much of the row is in view, in pixels. */
    var shown by mutableFloatStateOf(0f)
        private set
    /** What all of it takes, known once it was measured. */
    var height = 0
    /** While something in the row is on, the row has to be seen. */
    var held by mutableStateOf(false)
        private set
    private var settling: Job? = null

    fun hold(on: Boolean) {
        if (held == on) return
        held = on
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

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
        if (!held && shown > 0f && available.y < 0f) move(available.y) else Offset.Zero

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
        // A list that arrives at its top by itself was not pulled.
        if (!held && available.y > 0f && source == NestedScrollSource.UserInput) move(available.y) else Offset.Zero

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (!held && shown > 0f && shown < height) settle(if (available.y >= 0f && shown * 2 >= height) height.toFloat() else 0f)
        return Velocity.Zero
    }
}

@Composable
internal fun rememberPulledRow(list: LazyListState, held: Boolean): PulledRowState {
    val scope = rememberCoroutineScope()
    val state = remember(list) { PulledRowState(list, scope) }
    SideEffect { state.hold(held) }
    return state
}

/** The [list] with the [row] above it, as far as that is in view. The list has to have [state] as its nested scroll connection. */
@Composable
internal fun PulledRow(state: PulledRowState, row: @Composable () -> Unit, list: @Composable () -> Unit) {
    Layout(contents = listOf(row, list), modifier = Modifier.fillMaxSize().clipToBounds()) { (rows, lists), constraints ->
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
