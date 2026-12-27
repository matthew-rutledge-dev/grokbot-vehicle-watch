package dev.vehiclewatch.wear.feature.dashboard

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

const val HOLD_TO_CONFIRM_MS = 1_200L

@Composable
fun HoldToConfirmButton(
    label: String,
    onConfirmed: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    holdDurationMs: Long = HOLD_TO_CONFIRM_MS,
) {
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var progress by remember { mutableFloatStateOf(0f) }
    var holding by remember { mutableStateOf(false) }
    var holdJob by remember { mutableStateOf<Job?>(null) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .pointerInput(enabled, holdDurationMs) {
                if (!enabled) return@pointerInput
                detectTapGestures(
                    onPress = {
                        holding = true
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        holdJob = scope.launch {
                            val steps = 24
                            val stepMs = holdDurationMs / steps
                            repeat(steps) { index ->
                                delay(stepMs)
                                progress = (index + 1) / steps.toFloat()
                            }
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onConfirmed()
                            progress = 0f
                            holding = false
                        }
                        tryAwaitRelease()
                        holdJob?.cancel()
                        progress = 0f
                        holding = false
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Button(
            onClick = {},
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (holding) "Hold… $label" else "Hold to $label")
        }
        if (progress > 0f) {
            CircularProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .height(52.dp)
                    .padding(4.dp),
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
        Text(if (armed) "Confirm $label" else "Tap to $label")
    }
}
