package org.telegram.ui.expressive

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

internal fun swipeReplyTriggered(distancePx: Float, thresholdPx: Float, rtl: Boolean): Boolean =
    thresholdPx > 0f && (if (rtl) distancePx else -distancePx) >= thresholdPx

/** Drag towards the start edge. Only release commits, so reversing or cancelling leaves the draft alone. */
@Composable
internal fun Modifier.swipeToReply(enabled: Boolean, consumeOnly: Boolean, key: Any, onReply: () -> Unit): Modifier {
    // A horizontal drag over a selected bubble is neither a reply nor a tap to deselect it.
    if (consumeOnly) return pointerInput(key, consumeOnly) { detectHorizontalDragGestures { _, _ -> } }
    if (!enabled) return this
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val haptic = LocalHapticFeedback.current
    val latestReply by rememberUpdatedState(onReply)
    var translation by remember(key, rtl) { mutableFloatStateOf(0f) }
    return pointerInput(key, rtl) {
        val threshold = 64.dp.toPx()
        var distance = 0f
        var armed = false
        try {
            detectHorizontalDragGestures(
                onDragStart = { distance = 0f; armed = false },
                onHorizontalDrag = { _, amount ->
                    distance += amount
                    val next = swipeReplyTriggered(distance, threshold, rtl)
                    if (!armed && next) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    armed = next
                    translation = if (rtl) distance.coerceIn(0f, threshold) else distance.coerceIn(-threshold, 0f)
                },
                onDragCancel = { translation = 0f },
                onDragEnd = {
                    translation = 0f
                    if (armed) latestReply()
                }
            )
        } finally { translation = 0f }
    }.graphicsLayer { translationX = translation }
}

/**
 * For what can be tapped close to the words of a message. The system gives a finger 48 dp for everything smaller than that, which would be half of
 * the lines above and below, where a tap is meant for the message. What is in here gets no more than the gaps around it.
 */
@Composable
internal fun TouchBesideWords(content: @Composable () -> Unit) {
    val usual = LocalViewConfiguration.current
    val close = remember(usual) {
        object : ViewConfiguration by usual {
            override val minimumTouchTargetSize = DpSize(usual.minimumTouchTargetSize.width, 30.dp)
        }
    }
    CompositionLocalProvider(LocalViewConfiguration provides close, content = content)
}

/** For parts of a message that only know a tap, like links: held down, they are the message, as everything else in it is. */
@Composable
internal fun Modifier.heldAsMessage(onHold: (() -> Unit)?): Modifier {
    if (onHold == null) return this
    val haptic = LocalHapticFeedback.current
    val latestHold by rememberUpdatedState(onHold)
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            // If no part of it took the finger, the message is waiting for this already.
            if (!down.isConsumed || awaitLongPressOrCancellation(down.id) == null) return@awaitEachGesture
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            latestHold()
            // The part that took the finger must not see a tap in the end of this.
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }
}
