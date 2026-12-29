package dev.vehiclewatch.wear.feature.dashboard

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

const val HOLD_TO_CONFIRM_MS = 1_500L
const val TWO_TAP_TIMEOUT_MS = 3_000L

/**
 * Circular hold-to-confirm control with a clearly visible filling progress ring around the button.
 *
 * Uses a non-clickable surface with [awaitEachGesture] directly on the control so no child
 * `clickable` modifier can swallow press events, and consumes down/move pointer events so
 * parent Wear scroll or swipe-to-dismiss containers cannot steal an active hold.
 *
 * Hold duration is measured against real monotonic frame timestamps via [withFrameNanos]
 * rather than sequential `delay()` calls or Compose animation APIs, so it has no cumulative
 * Looper/frame drift and is completely unaffected by system animator duration scale.
 */
@Composable
fun HoldToConfirmButton(
    label: String,
    onConfirmed: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    holdDurationMs: Long = HOLD_TO_CONFIRM_MS,
    onHoldCancelled: () -> Unit = {},
) {
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val currentOnConfirmed by rememberUpdatedState(onConfirmed)
    val currentOnHoldCancelled by rememberUpdatedState(onHoldCancelled)

    var progress by remember { mutableFloatStateOf(0f) }
    var holding by remember { mutableStateOf(false) }

    val containerColor = if (enabled) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val contentColor = if (enabled) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    }
    val ringTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)
    val ringProgressColor = MaterialTheme.colorScheme.primary

    Box(
        modifier = modifier
            .size(116.dp)
            .clip(CircleShape)
            .background(containerColor)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = "Hold to $label"
                stateDescription = if (holding) "Holding" else "Ready"
                progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
            }
            .pointerInput(enabled, holdDurationMs) {
                if (!enabled) return@pointerInput
                val touchSlopPx = 24.dp.toPx()
                val durationNanos = holdDurationMs.coerceAtLeast(1L) * 1_000_000L
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()

                    holding = true
                    progress = 0.02f
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)

                    var completed = false
                    val holdJob = scope.launch {
                        var startNanos = -1L
                        while (true) {
                            val frameNanos = withFrameNanos { it }
                            if (startNanos < 0L) {
                                startNanos = frameNanos
                            }
                            val elapsedNanos = (frameNanos - startNanos).coerceAtLeast(0L)
                            if (elapsedNanos >= durationNanos) {
                                progress = 1f
                                break
                            }
                            val fraction = (elapsedNanos.toDouble() / durationNanos.toDouble())
                                .toFloat()
                                .coerceIn(0.02f, 1f)
                            progress = fraction
                        }
                        completed = true
                        holding = false
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        currentOnConfirmed()
                        progress = 0f
                    }

                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull()
                            if (change == null || !change.pressed) {
                                break
                            }
                            val pos = change.position
                            val insideBounds = pos.x >= -touchSlopPx &&
                                pos.x <= size.width + touchSlopPx &&
                                pos.y >= -touchSlopPx &&
                                pos.y <= size.height + touchSlopPx
                            if (!insideBounds) {
                                break
                            }
                            // Consume move events while holding so parent scroll / swipe-dismiss cannot hijack.
                            change.consume()
                        }
                    } catch (cancelled: CancellationException) {
                        holdJob.cancel()
                        progress = 0f
                        holding = false
                        throw cancelled
                    } finally {
                        if (!completed) {
                            holdJob.cancel()
                            progress = 0f
                            holding = false
                            currentOnHoldCancelled()
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokeWidth = 8.dp.toPx()
            val inset = strokeWidth / 2f + 2.dp.toPx()
            val arcSize = Size(size.width - inset * 2f, size.height - inset * 2f)
            val topLeft = Offset(inset, inset)
            drawArc(
                color = ringTrackColor,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
            )
            if (progress > 0f) {
                drawArc(
                    color = ringProgressColor,
                    startAngle = -90f,
                    sweepAngle = 360f * progress.coerceIn(0f, 1f),
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
                )
            }
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 14.dp),
        ) {
            Text(
                text = if (holding) "Hold…" else "Hold",
                color = contentColor,
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center,
            )
            Text(
                text = label,
                color = contentColor,
                style = MaterialTheme.typography.titleSmall,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
fun TwoTapConfirmButton(
    label: String,
    armed: Boolean,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val haptics = LocalHapticFeedback.current
    Button(
        onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            onTap()
        },
        enabled = enabled,
        modifier = modifier.fillMaxWidth(),
    ) {
        Text(
            text = if (armed) "Tap again to confirm" else "Tap to $label",
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
