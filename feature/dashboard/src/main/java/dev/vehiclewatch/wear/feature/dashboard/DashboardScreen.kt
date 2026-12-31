package dev.vehiclewatch.wear.feature.dashboard

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material3.TimeText
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import dev.vehiclewatch.wear.core.data.ConfirmGuardMode
import dev.vehiclewatch.wear.core.data.ProximityOverride
import dev.vehiclewatch.wear.core.model.ProximityState
import dev.vehiclewatch.wear.core.model.SeatHeatLevel
import dev.vehiclewatch.wear.core.model.StatusResponse
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private data class DashboardListUi(
    val layout: ProximityState,
    val banner: String? = null,
    val bannerAction: DashboardAction? = null,
    val seatHeatPickerOpen: Boolean = false,
)

private data class ActionUi(
    val enabled: Boolean,
    val label: String,
)

/**
 * Subscribes only to the selected slice, so unrelated changes such as live proximity updates
 * do not recompose the list or its individual buttons.
 */
@Composable
private fun <T> rememberDashboardSlice(
    viewModel: DashboardViewModel,
    key: Any? = null,
    selector: (DashboardUiState) -> T,
): State<T> {
    val flow = remember(viewModel, key) {
        viewModel.state.map(selector).distinctUntilChanged()
    }
    val initial = remember(viewModel, key) { selector(viewModel.state.value) }
    return flow.collectAsStateWithLifecycle(initialValue = initial)
}

@Composable
fun DashboardScreen(
    viewModel: DashboardViewModel,
    onOpenVoice: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    clock: () -> Long = android.os.SystemClock::uptimeMillis,
) {
    val scrollState = rememberTransformingLazyColumnState()
    val hasPending by rememberDashboardSlice(viewModel) { it.pendingConfirmation != null }
    if (hasPending) {
        DashboardConfirmation(viewModel, modifier, clock)
        return
    }

    val list by rememberDashboardSlice(viewModel) {
        DashboardListUi(
            layout = it.layout,
            banner = it.banner,
            bannerAction = it.bannerAction,
            seatHeatPickerOpen = it.seatHeatPickerOpen,
        )
    }
    val sections = DashboardSections.forLayout(list.layout)
    val primaryCount = 2

    ScreenScaffold(
        scrollState = scrollState,
        timeText = { TimeText() },
        modifier = modifier,
    ) { contentPadding ->
        val direction = LocalLayoutDirection.current
        // Reserve room below the curved top edge and the Wear time text.
        val dashboardPadding = remember(contentPadding, direction) {
            PaddingValues(
                start = contentPadding.calculateStartPadding(direction),
                top = maxOf(contentPadding.calculateTopPadding(), 40.dp),
                end = contentPadding.calculateEndPadding(direction),
                bottom = contentPadding.calculateBottomPadding(),
            )
        }
        TransformingLazyColumn(
            state = scrollState,
            contentPadding = dashboardPadding,
        ) {
            item(key = "proximity", contentType = "dashboard-header") {
                DashboardHeader(viewModel)
            }
            list.banner?.takeIf {
                list.bannerAction == null || list.bannerAction == DashboardAction.CACHED_STATUS
            }?.let { banner ->
                item(key = "banner", contentType = "banner") { BannerText(banner) }
            }
            sections.forEachIndexed { index, section ->
                item(key = section.key, contentType = "header") {
                    SectionHeader(section.title, modifier = Modifier.animateItem())
                }
                section.actions.forEach { action ->
                    item(key = action.name, contentType = "action") {
                        ActionButton(
                            action,
                            viewModel,
                            tonal = index >= primaryCount,
                            modifier = Modifier.animateItem(),
                        )
                    }
                    if (action == DashboardAction.SEAT_HEAT && list.seatHeatPickerOpen) {
                        item(key = "seat-heat-low", contentType = "seat-picker") {
                            SeatHeatRow(OFF_LOW, viewModel)
                        }
                        item(key = "seat-heat-high", contentType = "seat-picker") {
                            SeatHeatRow(MEDIUM_HIGH, viewModel)
                        }
                    }
                    if (
                        action == DashboardAction.SEAT_HEAT ||
                        action == DashboardAction.STEERING_HEAT_ON ||
                        action == DashboardAction.STEERING_HEAT_OFF
                    ) {
                        item(key = "climate-hint-" + action.name, contentType = "climate-hint") {
                            ClimateRequiredHint(viewModel)
                        }
                    }
                    if (list.bannerAction == action) {
                        list.banner?.let { banner ->
                            item(key = "banner", contentType = "banner") { BannerText(banner) }
                        }
                    }
                }
            }
            item(key = DashboardAction.VOICE.name, contentType = "action") {
                UtilityButton("Voice", viewModel, onOpenVoice)
            }
            item(key = DashboardAction.SETTINGS.name, contentType = "action") {
                UtilityButton("Settings", viewModel, onOpenSettings)
            }
        }
    }
}

@Composable
private fun DashboardConfirmation(
    viewModel: DashboardViewModel,
    modifier: Modifier,
    clock: () -> Long,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val pending = state.pendingConfirmation ?: return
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
        clock = clock,
    )
}

@Composable
private fun DashboardHeader(viewModel: DashboardViewModel) {
    val header by rememberDashboardSlice(viewModel) {
        DashboardHeaderUi(
            it.layout,
            it.override,
            it.cachedStatus,
            !it.inFlight,
            it.statusReceivedAtMs,
        )
    }
    val near = header.layout == ProximityState.NEAR
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = (if (near) "Near car" else "Away") +
                if (header.override == ProximityOverride.AUTO) "" else " · manual",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .combinedClickable(
                    role = Role.Button,
                    onClickLabel = if (near) "Show away controls" else "Show near car controls",
                    onLongClickLabel = "Use automatic layout",
                    onLongClick = { viewModel.setOverride(ProximityOverride.AUTO) },
                    onClick = {
                        viewModel.setOverride(
                            if (near) ProximityOverride.AWAY else ProximityOverride.NEAR,
                        )
                    },
                )
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .semantics { heading() },
        )
        DashboardStatusText(header.status, header.statusReceivedAtMs, header.enabled, viewModel)
    }
}

@Composable
private fun DashboardStatusText(
    status: StatusResponse?,
    receivedAtMs: Long?,
    enabled: Boolean,
    viewModel: DashboardViewModel,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    var now by remember(status, receivedAtMs) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(lifecycleOwner, status, receivedAtMs) {
        if (status == null) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }
    Text(
        text = statusSummary(status, if (status == null) 0L else statusAgeSeconds(status, receivedAtMs, now)),
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                enabled = enabled,
                onClickLabel = "Refresh cached status",
                onClick = { viewModel.refreshCachedStatus() },
            )
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

private data class DashboardHeaderUi(
    val layout: ProximityState,
    val override: ProximityOverride,
    val status: StatusResponse?,
    val enabled: Boolean,
    val statusReceivedAtMs: Long?,
)

@Composable
private fun SectionHeader(title: String, modifier: Modifier = Modifier) {
    Text(
        text = title,
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 2.dp)
            .semantics { heading() },
    )
}

@Composable
private fun BannerText(banner: String) {
    Text(
        text = banner,
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.labelMedium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
    )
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
    clock: () -> Long = android.os.SystemClock::uptimeMillis,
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
            // Keep the same control in place before, during, and after sending.
            if (confirmGuardMode == ConfirmGuardMode.HOLD_TO_CONFIRM) {
                HoldToConfirmButton(
                    label = pending.label,
                    onConfirmed = onConfirmHold,
                    onHoldCancelled = onHoldCancelled,
                    enabled = !inFlight,
                    clock = clock,
                )
            } else {
                TwoTapConfirmButton(
                    label = pending.label,
                    armed = pending.twoTapArmed,
                    onTap = onConfirmTwoTap,
                    enabled = !inFlight,
                )
            }
            val statusLine = if (inFlight) "Sending…" else banner
            if (!statusLine.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = statusLine,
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

internal fun statusAgeSeconds(status: StatusResponse, receivedAtMs: Long?, nowMs: Long): Long {
    val elapsed = if (receivedAtMs == null) 0L else ((nowMs - receivedAtMs) / 1_000L).coerceAtLeast(0L)
    return status.staleSeconds.coerceAtLeast(0).toLong() + elapsed
}

private fun formatTemperature(value: Double): String =
    if (value.isFinite()) kotlin.math.round(value).toInt().toString() + "°C" else "--"

internal fun statusSummary(
    status: StatusResponse?,
    ageSeconds: Long = status?.staleSeconds?.toLong() ?: 0L,
): String {
    if (status == null) return "Cached status unavailable"
    val lock = if (status.locked) "Locked" else "Unlocked"
    val awake = if (status.asleep) "Asleep" else "Awake"
    val inside = formatTemperature(status.insideTempC)
    val outside = formatTemperature(status.outsideTempC)
    return listOf(
        status.batteryPct.toString() + "%",
        status.rangeMi.toString() + " mi",
        lock,
        awake,
        "in " + inside,
        "out " + outside,
        ageSeconds.toString() + "s",
    ).joinToString(" · ")
}

/**
 * Small hint under the seat heat and steering wheel heat buttons when cached status says
 * climate is off. The buttons stay visible and enabled; turning heat off still works.
 */
@Composable
private fun ClimateRequiredHint(viewModel: DashboardViewModel) {
    val climateOff by rememberDashboardSlice(viewModel) {
        it.cachedStatus != null && !it.climateOn
    }
    if (!climateOff) return
    Text(
        text = NEEDS_CLIMATE_ON,
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 2.dp),
    )
}

internal const val NEEDS_CLIMATE_ON = "Needs climate on"

private val OFF_LOW = listOf(SeatHeatLevel.OFF, SeatHeatLevel.LOW)
private val MEDIUM_HIGH = listOf(SeatHeatLevel.MEDIUM, SeatHeatLevel.HIGH)

@Composable
private fun SeatHeatRow(levels: List<SeatHeatLevel>, viewModel: DashboardViewModel) {
    val enabled by rememberDashboardSlice(viewModel) { !it.inFlight }
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        levels.forEach { level ->
            FilledTonalButton(
                onClick = { viewModel.onSeatHeat(level) },
                enabled = enabled,
                modifier = Modifier.weight(1f),
            ) {
                Text(level.label, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun UtilityButton(label: String, viewModel: DashboardViewModel, onClick: () -> Unit) {
    val enabled by rememberDashboardSlice(viewModel) { !it.inFlight }
    DashboardButton(label, enabled, tonal = true, onClick = onClick)
}

@Composable
private fun ActionButton(
    action: DashboardAction,
    viewModel: DashboardViewModel,
    tonal: Boolean,
    modifier: Modifier = Modifier,
) {
    val ui by rememberDashboardSlice(viewModel, action) {
        ActionUi(enabled = !it.inFlight, label = actionLabel(action, it))
    }
    val onClick = remember(viewModel, action) { { viewModel.onDashboardAction(action) } }
    DashboardButton(ui.label, ui.enabled, tonal, onClick, modifier)
}

@Composable
private fun DashboardButton(
    label: String,
    enabled: Boolean,
    tonal: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (tonal) {
        FilledTonalButton(onClick = onClick, enabled = enabled, modifier = modifier.fillMaxWidth()) {
            Text(label)
        }
    } else {
        Button(onClick = onClick, enabled = enabled, modifier = modifier.fillMaxWidth()) {
            Text(label)
        }
    }
}

private fun actionLabel(action: DashboardAction, state: DashboardUiState): String = when (action) {
    DashboardAction.LOCK -> "Lock"
    DashboardAction.UNLOCK -> "Unlock"
    DashboardAction.REAR_TRUNK -> "Rear trunk"
    DashboardAction.FRUNK -> "Frunk"
    DashboardAction.GARAGE -> "Garage"
    DashboardAction.CACHED_STATUS -> statusDetail(state)
    DashboardAction.CLIMATE -> if (state.climateOn) "Climate off" else "Preheat / Climate"
    DashboardAction.DEFROST -> if (state.defrostOn) "Defrost off" else "Defrost"
    DashboardAction.SENTRY_ON -> "Sentry on"
    DashboardAction.SENTRY_OFF -> "Sentry off"
    DashboardAction.CHARGE_PORT_OPEN -> "Open charge port"
    DashboardAction.CHARGE_PORT_CLOSE -> "Close charge port"
    DashboardAction.SEAT_HEAT -> state.seatHeatLevel?.let { "Seat heat: " + it.label } ?: "Seat heat"
    DashboardAction.STEERING_HEAT_ON -> "Steering wheel heat on"
    DashboardAction.STEERING_HEAT_OFF -> "Steering wheel heat off"
    DashboardAction.PET_MODE_ON -> "Pet Mode on"
    DashboardAction.PET_MODE_OFF -> "Pet Mode off"
    DashboardAction.BIOWEAPON_MODE_ON -> "Bioweapon Defense Mode on"
    DashboardAction.BIOWEAPON_MODE_OFF -> "Bioweapon Defense Mode off"
    DashboardAction.WINDOWS_VENT -> "Vent windows"
    DashboardAction.WINDOWS_CLOSE -> "Close windows"
    DashboardAction.CHARGE_START -> "Start charging"
    DashboardAction.CHARGE_STOP -> "Stop charging"
    DashboardAction.FLASH_LIGHTS -> "Flash lights"
    DashboardAction.HONK -> "Honk"
    DashboardAction.VOICE -> "Voice"
    DashboardAction.SETTINGS -> "Settings"
}

private fun statusDetail(state: DashboardUiState): String {
    val status = state.cachedStatus ?: return "Cached status"
    val inside = status.insideTempC
    val outside = status.outsideTempC
    return "Status ${status.batteryPct}% · in $inside°C · out $outside°C"
}
