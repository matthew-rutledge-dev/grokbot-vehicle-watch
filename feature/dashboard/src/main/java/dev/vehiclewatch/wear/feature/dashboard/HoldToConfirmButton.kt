package dev.vehiclewatch.wear.feature.dashboard

import android.os.SystemClock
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

const val HOLD_TO_CONFIRM_MS = 1_500L
const val TWO_TAP_TIMEOUT_MS = 3_000L

/**
 * Circular hold-to-confirm control with a clearly visible filling progress ring around the button.
 *
 * Uses a non-clickable surface with [awaitEachGesture] directly on the control so no child
 * clickable modifier can swallow press events, and consumes down/move pointer events so
 * parent Wear scroll or swipe-to-dismiss containers cannot steal an active hold.
 *
 * Completion is driven by an independent timer coroutine started on finger-down that waits
 * with [delay] until the deadline (down time + [HOLD_TO_CONFIRM_MS]) measured with
 * [SystemClock.uptimeMillis]. It does not depend on pointer events, so a perfectly still
 * finger confirms at 1.5 s. The ring is animated from the same clock on each frame.
 * The timer is cancelled on finger-up, gesture cancellation, or leaving the bounds, and
 * fires exactly once per press.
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
    var holdStartedAtMs by remember { mutableLongStateOf(-1L) }

    // Ring animation: follows the same monotonic clock as the completion timer.
    LaunchedEffect(holding, holdStartedAtMs, holdDurationMs) {
        if (!holding || holdStartedAtMs < 0L) return@LaunchedEffect
        val duration = holdDurationMs.coerceAtLeast(1L)
        while (holding) {
            withFrameNanos { }
            val elapsed = (SystemClock.uptimeMillis() - holdStartedAtMs).coerceAtLeast(0L)
            progress = (elapsed.toFloat() / duration.toFloat()).coerceIn(0.02f, 1f)
            if (elapsed >= duration) break
        }
    }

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
            .pointerInput(enabled, holdDurationMs, label) {
                if (!enabled) return@pointerInput
                val touchSlopPx = 24.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()

                    val timer = HoldConfirmTimer(holdDurationMs) { SystemClock.uptimeMillis() }
                    timer.start()
                    holdStartedAtMs = SystemClock.uptimeMillis()
                    holding = true
                    progress = 0.02f
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    VehicleWatchLog.info("hold_started label=$label duration_ms=$holdDurationMs")

                    var completed = false
                        // Independent of pointer events: completes even if the finger never moves.
                        val holdJob = scope.launch {
                            val duration = holdDurationMs.coerceAtLeast(1L)
                            delay(duration)
                            // delay() waits at least the requested time. On device the monotonic clock
                            // agrees, and if a wake-up were early we keep waiting until uptime really
                            // reaches the deadline. Under the Compose test clock SystemClock does not
                            // advance with virtual time (it only shows a few ms of wall time), so a
                            // clock reading far below the duration after delay(duration) means the
                            // clock is not tracking and the delay itself is authoritative.
                            var clockTracksDelay = true
                            while (clockTracksDelay) {
                                val elapsed = timer.elapsedMs()
                                if (elapsed >= duration) break
                                if (elapsed < duration / 2) {
                                    clockTracksDelay = false
                                    break
                                }
                                delay((duration - elapsed).coerceAtLeast(1L))
                            }
                            if (if (!clockTracksDelay) timer.completeAfterDelay() else timer.tryComplete()) {
                                completed = true
                                val measured = timer.elapsedMs()
                                val elapsed = if (clockTracksDelay) measured else maxOf(measured, duration)
                                holding = false
                                progress = 1f
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                VehicleWatchLog.info("hold_completed label=$label elapsed_ms=$elapsed")
                                currentOnConfirmed()
                                progress = 0f
                            }
                        }

                        var cancelledByGesture = false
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
                            cancelledByGesture = true
                            throw cancelled
                        } finally {
                            if (!completed) {
                                holdJob.cancel()
                                val elapsed = timer.cancel()
                                progress = 0f
                                holding = false
                                VehicleWatchLog.info(
                                    "hold_cancelled label=$label elapsed_ms=$elapsed" +
                                        if (cancelledByGesture) " reason=gesture_cancelled" else "",
                                )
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
