package com.filmcamera.ui.viewer

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.round

/**
 * The one slider used everywhere in the re-develop sheet, drawn to Apple HIG /
 * UISlider geometry:
 *  - the track spans the full content width, so its left/right edges line up
 *    exactly with the row label's left edge and the value label's right edge;
 *  - the 28dp thumb's centre travels from trackStart+radius to trackEnd-radius
 *    (travel = trackWidth - thumbDiameter): at min its left edge is flush with
 *    the track start, at max its right edge is flush with the track end — it
 *    never crosses the content margins;
 *  - 4dp track, fully rounded caps, accent filled portion up to the thumb,
 *    muted tertiary unfilled portion;
 *  - 44dp tall touch target (minimum 44pt).
 *
 * [steps] is the number of quantised intervals (0 = continuous). [bipolar]
 * fills from the centre (EV / balance style) and draws a centre notch.
 */
@Composable
internal fun AppleSlider(
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValue: (Float) -> Unit,
    accent: Color,
    hapticsOn: Boolean,
    description: String,
    modifier: Modifier = Modifier,
    steps: Int = 0,
    bipolar: Boolean = false,
    reduceMotion: Boolean = false,
) {
    val haptic = LocalHapticFeedback.current
    // pointerInput(Unit) never relaunches: always read the latest value/callback,
    // or returning a slider to its initial value compares against the stale
    // first-composition value and never fires.
    val currentValue by rememberUpdatedState(value)
    val currentOnValue by rememberUpdatedState(onValue)
    var dragging by remember { mutableStateOf(false) }

    val start = valueRange.start
    val end = valueRange.endInclusive
    val range = (end - start).takeIf { it > 0f } ?: 1f
    val intervals = steps.coerceAtLeast(0)

    fun quantize(fraction: Float): Float {
        val f = fraction.coerceIn(0f, 1f)
        return if (intervals <= 0) start + range * f
        else start + range * round(f * intervals) / intervals
    }

    fun emit(newValue: Float) {
        if (newValue != currentValue) {
            currentOnValue(newValue)
            if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }

    fun applyFraction(fraction: Float) = emit(quantize(fraction))

    fun step(delta: Int) {
        if (intervals > 0) {
            val currentStep = round(((currentValue - start) / range).coerceIn(0f, 1f) * intervals).toInt()
            val newStep = (currentStep + delta).coerceIn(0, intervals)
            emit(start + range * newStep / intervals)
        } else {
            emit((currentValue + delta * range / 20f).coerceIn(start, end))
        }
    }

    val targetFraction = ((value - start) / range).coerceIn(0f, 1f)
    val fraction by animateFloatAsState(
        targetValue = targetFraction,
        // While a finger is down the thumb must track it exactly; only taps and
        // programmatic resets animate.
        animationSpec = if (dragging || reduceMotion) snap() else spring(dampingRatio = 0.9f, stiffness = 700f),
        label = "appleSliderFraction",
    )

    val thumbDiameter = 28.dp
    val thumbRadius = thumbDiameter / 2
    val trackHeight = 4.dp
    val unfilled = Color(0xFF48484A)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .semantics {
                contentDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(value, valueRange, intervals)
                customActions = listOf(
                    CustomAccessibilityAction("Increase") { step(1); true },
                    CustomAccessibilityAction("Decrease") { step(-1); true },
                )
            },
    ) {
        // Thumb centre travel: [thumbRadius, maxWidth - thumbRadius]. At the
        // extremes the thumb is flush with the track edges, never outside.
        val travel = (maxWidth - thumbDiameter).coerceAtLeast(0.dp)
        val thumbCenterX: Dp = thumbRadius + travel * fraction

        // Unfilled track (muted tertiary fill), full content width.
        Box(
            Modifier.align(Alignment.CenterStart)
                .fillMaxWidth()
                .height(trackHeight)
                .background(unfilled, RoundedCornerShape(50)),
        )
        // Filled portion: from the track start (unipolar) or centre (bipolar)
        // to the thumb centre.
        val fillStartX: Dp
        val fillWidth: Dp
        if (bipolar) {
            val centerX = maxWidth * 0.5f
            fillStartX = minOf(centerX, thumbCenterX)
            fillWidth = if (thumbCenterX >= centerX) thumbCenterX - centerX else centerX - thumbCenterX
        } else {
            fillStartX = 0.dp
            fillWidth = thumbCenterX
        }
        Box(
            Modifier.align(Alignment.CenterStart)
                .offset(x = fillStartX)
                .width(fillWidth)
                .height(trackHeight)
                .background(accent, RoundedCornerShape(50)),
        )
        // Centre-zero notch (bipolar only)
        if (bipolar) {
            Box(
                Modifier.align(Alignment.CenterStart)
                    .offset(x = maxWidth * 0.5f - 1.dp)
                    .width(2.dp)
                    .height(10.dp)
                    .background(Color.White.copy(alpha = 0.55f), RoundedCornerShape(50)),
            )
        }
        // Thumb: 28dp white circle, soft subtle shadow, hairline edge. No
        // scale-up while dragging so it always stays inside the content margins.
        Box(
            Modifier.align(Alignment.CenterStart)
                .offset(x = thumbCenterX - thumbRadius)
                .size(thumbDiameter)
                .shadow(4.dp, CircleShape, clip = false)
                .background(Color.White, CircleShape)
                .border(0.5.dp, Color.Black.copy(alpha = 0.08f), CircleShape),
        )
        // Gesture surface: the finger sits under the thumb centre, so the usable
        // gesture range is the same [thumbRadius, width - thumbRadius] travel
        // (taps near the edges clamp to min/max).
        Box(
            Modifier.matchParentSize()
                .pointerInput(Unit) {
                    val radius = 14.dp.toPx()
                    fun fractionForX(x: Float): Float {
                        val travelPx = (size.width.toFloat() - 2f * radius).coerceAtLeast(1f)
                        return ((x - radius) / travelPx).coerceIn(0f, 1f)
                    }
                    detectHorizontalDragGestures(
                        onDragStart = {
                            dragging = true
                            applyFraction(fractionForX(it.x))
                        },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            applyFraction(fractionForX(change.position.x))
                        },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false },
                    )
                }
                .pointerInput(Unit) {
                    val radius = 14.dp.toPx()
                    detectTapGestures { offset ->
                        val travelPx = (size.width.toFloat() - 2f * radius).coerceAtLeast(1f)
                        applyFraction(((offset.x - radius) / travelPx).coerceIn(0f, 1f))
                    }
                },
        )
    }
}
