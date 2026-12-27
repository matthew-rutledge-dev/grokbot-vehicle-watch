package dev.vehiclewatch.wear.feature.voice

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import dev.vehiclewatch.wear.core.data.ConfirmGuardMode
import dev.vehiclewatch.wear.feature.dashboard.HoldToConfirmButton
import dev.vehiclewatch.wear.feature.dashboard.TwoTapConfirmButton

@Composable
fun VoiceScreen(
    viewModel: VoiceViewModel,
    onRequestAudioPermission: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val scrollState = rememberTransformingLazyColumnState()
    ScreenScaffold(scrollState = scrollState, modifier = modifier) { contentPadding ->
        TransformingLazyColumn(
            state = scrollState,
            contentPadding = contentPadding,
        ) {
            item {
                ListHeader(modifier = Modifier.fillMaxWidth()) {
                    Text("Tap to speak", textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                }
            }
            item {
                Text(
                    text = "Optional voice commands. Wrist-lock and the Keystore key remain the only auth.",
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (state.audioPermissionDenied) {
                item {
                    Button(onClick = onRequestAudioPermission, modifier = Modifier.fillMaxWidth()) {
                        Text("Allow microphone")
                    }
                }
            }
            item {
                Button(
                    onClick = viewModel::startTapToSpeak,
                    enabled = !state.listening && !state.inFlight,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (state.listening) "Listening…" else "Tap to speak")
                }
            }
            state.transcript?.let { transcript ->
                item {
                    Text(text = transcript, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                }
            }
            state.pendingConfirmation?.let { pending ->
                item {
                    Text(
                        text = "Confirm ${pending.label} on watch",
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item {
                    if (state.confirmGuardMode == ConfirmGuardMode.HOLD_TO_CONFIRM) {
                        HoldToConfirmButton(
                            label = pending.label,
                            onConfirmed = viewModel::confirmPendingHold,
                            enabled = !state.inFlight,
                        )
                    } else {
                        TwoTapConfirmButton(
                            label = pending.label,
                            armed = pending.twoTapArmed,
                            onTap = viewModel::confirmPendingTwoTap,
                            enabled = !state.inFlight,
                        )
                    }
                }
                item {
                    FilledTonalButton(onClick = viewModel::cancelPending, modifier = Modifier.fillMaxWidth()) {
                        Text("Cancel")
                    }
                }
            }
            state.banner?.let { banner ->
                item {
                    Text(text = banner, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}
