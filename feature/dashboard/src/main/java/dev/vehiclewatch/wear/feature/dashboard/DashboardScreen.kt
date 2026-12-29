package dev.vehiclewatch.wear.feature.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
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
    val pending = state.pendingConfirmation
    if (pending != null) {
        ConfirmGuardOverlay(
            pending = pending,
            confirmGuardMode = state.confirmGuardMode,
            inFlight = state.inFlight,
            banner = state.banner,
            onConfirmHold = viewModel::confirmPendingHold,
            onHoldCancelled = viewModel::onPendingHoldCancelled,
            onConfirmTwoTap = viewModel::confirmPendingTwoTap,
            onBack = viewModel::cancelPending,
            modifier = modifier,
        )
        return
    }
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
            state.banner?.let { banner ->
                item {
                    Text(
                        text = banner,
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                    )
                }
            }
            item { OverrideRow(state.override, viewModel::setOverride) }
            state.primaryActions.forEach { action ->
                item { ActionButton(action, state, viewModel, onOpenVoice, onOpenSettings) }
            }
            state.quickActions.forEach { action ->
                item { ActionButton(action, state, viewModel, onOpenVoice, onOpenSettings, tonal = true) }
            }
        }
    }
}

@Composable
fun ConfirmGuardOverlay(
    pending: PendingConfirmation,
    confirmGuardMode: ConfirmGuardMode,
    inFlight: Boolean,
    banner: String?,
    onConfirmHold: () -> Unit,
    onHoldCancelled: () -> Unit,
    onConfirmTwoTap: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = "Confirm ${pending.label}",
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(6.dp))
            if (pending.finished) {
                // Command finished: stay on this confirmation screen and show the result until Back.
                Text(
                    text = pending.label,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (inFlight) {
                Text(
                    text = "Sending…",
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (confirmGuardMode == ConfirmGuardMode.HOLD_TO_CONFIRM) {
                HoldToConfirmButton(
                    label = pending.label,
                    onConfirmed = onConfirmHold,
                    onHoldCancelled = onHoldCancelled,
                    enabled = true,
                )
            } else {
                TwoTapConfirmButton(
                    label = pending.label,
                    armed = pending.twoTapArmed,
                    onTap = onConfirmTwoTap,
                    enabled = true,
                )
            }
            if (!banner.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = banner,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            FilledTonalButton(
                onClick = onBack,
                modifier = Modifier.fillMaxWidth(0.7f),
            ) {
                Text("Back")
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
        DashboardAction.FRUNK -> "Frunk"
        DashboardAction.GARAGE -> "Garage"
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
            DashboardAction.FRUNK -> viewModel.onFrunk()
            DashboardAction.GARAGE -> viewModel.onGarage()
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
