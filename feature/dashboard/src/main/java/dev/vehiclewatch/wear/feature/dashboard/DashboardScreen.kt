package dev.vehiclewatch.wear.feature.dashboard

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
import dev.vehiclewatch.wear.core.model.ProximityState

@Composable
fun DashboardScreen(
    viewModel: DashboardViewModel,
    onOpenVoice: () -> Unit,
    onOpenSettings: () -> Unit,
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
                    Text(
                        text = if (state.layout == ProximityState.NEAR) "Near car" else "Away",
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            item { StatusChip(state) }
            item { OverrideRow(state.override, viewModel::setOverride) }
            state.pendingConfirmation?.let { pending ->
                item {
                    Text(
                        text = "Confirm ${pending.label}",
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
            state.primaryActions.forEach { action ->
                item { ActionButton(action, state, viewModel, onOpenVoice, onOpenSettings) }
            }
            state.quickActions.forEach { action ->
                item { ActionButton(action, state, viewModel, onOpenVoice, onOpenSettings, tonal = true) }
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
private fun StatusChip(state: DashboardUiState) {
    val status = state.cachedStatus
    val text = if (status == null) {
        "Cached status unavailable"
    } else {
        val lock = if (status.locked) "Locked" else "Unlocked"
        val stale = if (status.asleep) "Asleep" else "Awake"
        "${status.batteryPct}% · ${status.rangeMi} mi · $lock · $stale · ${status.staleSeconds}s"
    }
    Text(text = text, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun OverrideRow(
    override: ProximityOverride,
    onOverride: (ProximityOverride) -> Unit,
) {
    FilledTonalButton(
        onClick = {
            val next = when (override) {
                ProximityOverride.AUTO -> ProximityOverride.NEAR
                ProximityOverride.NEAR -> ProximityOverride.AWAY
                ProximityOverride.AWAY -> ProximityOverride.AUTO
            }
            onOverride(next)
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("Layout: ${override.name.lowercase().replaceFirstChar { it.titlecase() }}")
    }
}

@Composable
private fun ActionButton(
    action: DashboardAction,
    state: DashboardUiState,
    viewModel: DashboardViewModel,
    onOpenVoice: () -> Unit,
    onOpenSettings: () -> Unit,
    tonal: Boolean = false,
) {
    val enabled = !state.inFlight
    val label = when (action) {
        DashboardAction.LOCK -> "Lock"
        DashboardAction.UNLOCK -> "Unlock"
        DashboardAction.REAR_TRUNK -> "Rear trunk"
        DashboardAction.CACHED_STATUS -> statusDetail(state)
        DashboardAction.CLIMATE -> if (state.climateOn) "Climate off" else "Preheat / Climate"
        DashboardAction.DEFROST -> if (state.defrostOn) "Defrost off" else "Defrost"
        DashboardAction.VOICE -> "Voice"
        DashboardAction.SETTINGS -> "Settings"
    }
    val onClick = {
        when (action) {
            DashboardAction.LOCK -> viewModel.onLock()
            DashboardAction.UNLOCK -> viewModel.onUnlock()
            DashboardAction.REAR_TRUNK -> viewModel.onRearTrunk()
            DashboardAction.CACHED_STATUS -> viewModel.refreshCachedStatus()
            DashboardAction.CLIMATE -> viewModel.onClimateToggle()
            DashboardAction.DEFROST -> viewModel.onDefrostToggle()
            DashboardAction.VOICE -> onOpenVoice()
            DashboardAction.SETTINGS -> onOpenSettings()
        }
    }
    if (tonal) {
        FilledTonalButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text(label)
        }
    } else {
        Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text(label)
        }
    }
}

private fun statusDetail(state: DashboardUiState): String {
    val status = state.cachedStatus ?: return "Cached status"
    val inside = status.insideTempC
    val outside = status.outsideTempC
    return "Status ${status.batteryPct}% · in ${inside}°C · out ${outside}°C"
}
