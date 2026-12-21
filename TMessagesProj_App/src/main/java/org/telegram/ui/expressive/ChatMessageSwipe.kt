package org.telegram.ui.expressive

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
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
