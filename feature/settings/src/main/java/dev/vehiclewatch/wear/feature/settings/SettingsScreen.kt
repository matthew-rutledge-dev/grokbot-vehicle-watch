package dev.vehiclewatch.wear.feature.settings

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
import dev.vehiclewatch.wear.core.data.ProximityOverride

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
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
                    Text("Settings", textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                }
            }
            item { Line("Vehicle", state.vehicleAlias.ifBlank { "—" }) }
            item { Line("Device", state.maskedDeviceId.ifBlank { "—" }) }
            item { Line("Gateway", state.gatewayUrl.ifBlank { "—" }) }
            item { Line("Proximity", "${state.proximityLabel} · ${state.proximitySource}") }
            item {
                FilledTonalButton(
                    onClick = {
                        val next = when (state.override) {
                            ProximityOverride.AUTO -> ProximityOverride.NEAR
                            ProximityOverride.NEAR -> ProximityOverride.AWAY
                            ProximityOverride.AWAY -> ProximityOverride.AUTO
                        }
                        viewModel.setOverride(next)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Override: ${state.override.name}")
                }
            }
            item {
                Button(onClick = viewModel::saveParkedSpot, modifier = Modifier.fillMaxWidth()) {
                    Text("Save parked spot")
                }
            }
            item {
                FilledTonalButton(onClick = viewModel::clearParkedSpot, modifier = Modifier.fillMaxWidth()) {
                    Text(if (state.hasParkedSpot) "Clear parked spot" else "No parked spot")
                }
            }
            item {
                FilledTonalButton(
                    onClick = {
                        val next = if (state.confirmGuardMode == ConfirmGuardMode.HOLD_TO_CONFIRM) {
                            ConfirmGuardMode.TWO_TAP
                        } else {
                            ConfirmGuardMode.HOLD_TO_CONFIRM
                        }
                        viewModel.setConfirmGuardMode(next)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (state.confirmGuardMode == ConfirmGuardMode.HOLD_TO_CONFIRM) {
                            "Guard: Hold to confirm"
                        } else {
                            "Guard: Two-tap confirm"
                        },
                    )
                }
            }
            item {
                FilledTonalButton(
                    onClick = { viewModel.setTtsConfirmationsEnabled(!state.ttsConfirmationsEnabled) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (state.ttsConfirmationsEnabled) "Spoken confirmations: On" else "Spoken confirmations: Off")
                }
            }
            if (state.confirmUnenroll) {
                item {
                    Text(
                        text = "Unenroll and wipe the Keystore key?",
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item {
                    Button(onClick = viewModel::confirmUnenroll, modifier = Modifier.fillMaxWidth()) {
                        Text("Confirm wipe")
                    }
                }
                item {
                    FilledTonalButton(onClick = viewModel::cancelUnenroll, modifier = Modifier.fillMaxWidth()) {
                        Text("Cancel")
                    }
                }
            } else {
                item {
                    Button(onClick = viewModel::requestUnenroll, modifier = Modifier.fillMaxWidth()) {
                        Text("Unenroll & wipe key")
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

@Composable
private fun Line(label: String, value: String) {
    Text(
        text = "$label: $value",
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}
