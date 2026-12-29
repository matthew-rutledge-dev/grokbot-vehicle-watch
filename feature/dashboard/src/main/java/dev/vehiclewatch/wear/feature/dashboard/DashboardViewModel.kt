package dev.vehiclewatch.wear.feature.dashboard

import dev.vehiclewatch.wear.core.crypto.DeviceSecurity
import dev.vehiclewatch.wear.core.data.ConfirmGuardMode
import dev.vehiclewatch.wear.core.data.ProximityOverride
import dev.vehiclewatch.wear.core.data.StatusCache
import dev.vehiclewatch.wear.core.data.WatchPreferences
import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.ProximityState
import dev.vehiclewatch.wear.core.model.SeatHeatLevel
import dev.vehiclewatch.wear.core.model.StatusResponse
import dev.vehiclewatch.wear.core.proximity.ProximitySnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class DashboardAction {
    LOCK,
    UNLOCK,
    REAR_TRUNK,
    FRUNK,
    GARAGE,
    CACHED_STATUS,
    CLIMATE,
    DEFROST,
    SENTRY_ON,
    SENTRY_OFF,
    CHARGE_PORT_OPEN,
    CHARGE_PORT_CLOSE,
    SEAT_HEAT,
    STEERING_HEAT_ON,
    STEERING_HEAT_OFF,
    PET_MODE_ON,
    PET_MODE_OFF,
    BIOWEAPON_MODE_ON,
    BIOWEAPON_MODE_OFF,
    WINDOWS_VENT,
    WINDOWS_CLOSE,
    CHARGE_START,
    CHARGE_STOP,
    FLASH_LIGHTS,
    HONK,
    VOICE,
    SETTINGS,
}

data class PendingConfirmation(
    val action: CommandAction,
    val label: String,
    val twoTapArmed: Boolean = false,
    /** True once the latest confirmed command has finished; the user can confirm again or go Back. */
    val finished: Boolean = false,
)

data class DashboardUiState(
    val layout: ProximityState = ProximityState.AWAY,
    val liveProximity: ProximitySnapshot = ProximitySnapshot.Unknown,
    val override: ProximityOverride = ProximityOverride.AUTO,
    val cachedStatus: StatusResponse? = null,
    val statusReceivedAtMs: Long? = null,
    val climateOn: Boolean = false,
    val defrostOn: Boolean = false,
    val locked: Boolean? = null,
    val seatHeatPickerOpen: Boolean = false,
    /** Last seat heat level successfully sent during this session; status does not report it. */
    val seatHeatLevel: SeatHeatLevel? = null,
    val confirmGuardMode: ConfirmGuardMode = ConfirmGuardMode.HOLD_TO_CONFIRM,
    val pendingConfirmation: PendingConfirmation? = null,
    val inFlight: Boolean = false,
    val banner: String? = null,
    /** Control next to which the dashboard shows the latest result; null shows it at the top. */
    val bannerAction: DashboardAction? = null,
    val revoked: Boolean = false,
    val lastIdempotencyKey: String? = null,
) {
    val sections: List<DashboardSection>
        get() = DashboardSections.forLayout(layout)

    val actions: List<DashboardAction>
        get() = DashboardSections.actionsFor(layout)
}

class DashboardViewModel(
    private val deviceSecurity: DeviceSecurity,
    private val statusCache: StatusCache,
    private val preferences: WatchPreferences,
    private val executor: VehicleCommandExecutor,
    private val proximity: StateFlow<ProximitySnapshot>,
    private val scope: CoroutineScope,
    private val twoTapTimeoutMs: Long = TWO_TAP_TIMEOUT_MS,
) {
    private val mutableState = MutableStateFlow(DashboardUiState())
    val state: StateFlow<DashboardUiState> = mutableState.asStateFlow()
    private var twoTapTimeoutJob: Job? = null

    init {
        scope.launch {
            val initialStatus = statusCache.read()
            val cachedAt = statusCache.readCachedAtEpochMs()
            applyCachedStatus(initialStatus, receivedAtMs = cachedAt)
            reloadPreferences()
            refreshCachedStatus(showBanner = false)
        }
        scope.launch {
            proximity.collect { snapshot ->
                mutableState.update { current ->
                    current.copy(liveProximity = snapshot).withLayout()
                }
            }
        }
    }

    fun setOverride(override: ProximityOverride) {
        scope.launch {
            preferences.writeProximityOverride(override)
            mutableState.update { it.copy(override = override).withLayout() }
        }
    }

    fun refreshCachedStatus(showBanner: Boolean = true) {
        scope.launch {
            when (val outcome = executor.refreshCachedStatus()) {
                is CommandOutcome.StatusSuccess -> {
                    applyCachedStatus(outcome.status)
                    if (showBanner) {
                        mutableState.update {
                            it.copy(
                                banner = "Cached status updated.",
                                bannerAction = DashboardAction.CACHED_STATUS,
                            )
                        }
                    }
                }
                is CommandOutcome.Failed -> {
                    if (mutableState.value.pendingConfirmation == null && !mutableState.value.inFlight) {
                        mutableState.update { it.copy(bannerAction = DashboardAction.CACHED_STATUS) }
                    }
                    handleFailure(outcome)
                }
                else -> Unit
            }
        }
    }

    fun onLock() = requestAction(CommandAction.LOCK, "Lock")

    fun onUnlock() = requestAction(CommandAction.UNLOCK, "Unlock")

    fun onRearTrunk() = requestAction(CommandAction.TRUNK_TOGGLE, "Rear trunk")

    fun onFrunk() = requestAction(CommandAction.FRUNK_OPEN, "Frunk")

    fun onGarage() = requestAction(CommandAction.GARAGE_HOMELINK, "Garage")

    fun onClimateToggle() {
        val action = if (mutableState.value.climateOn) CommandAction.CLIMATE_OFF else CommandAction.CLIMATE_ON
        requestAction(action, "Climate")
    }

    fun onDashboardAction(action: DashboardAction) {
        when (action) {
            DashboardAction.LOCK -> onLock()
            DashboardAction.UNLOCK -> onUnlock()
            DashboardAction.REAR_TRUNK -> onRearTrunk()
            DashboardAction.FRUNK -> onFrunk()
            DashboardAction.GARAGE -> onGarage()
            DashboardAction.CACHED_STATUS -> refreshCachedStatus()
            DashboardAction.CLIMATE -> onClimateToggle()
            DashboardAction.DEFROST -> onDefrostToggle()
            DashboardAction.SENTRY_ON -> requestAction(CommandAction.SENTRY_ON, "Sentry on")
            DashboardAction.SENTRY_OFF -> requestAction(CommandAction.SENTRY_OFF, "Sentry off")
            DashboardAction.CHARGE_PORT_OPEN ->
                requestAction(CommandAction.CHARGE_PORT_OPEN, "Open charge port")
            DashboardAction.CHARGE_PORT_CLOSE ->
                requestAction(CommandAction.CHARGE_PORT_CLOSE, "Close charge port")
            DashboardAction.SEAT_HEAT -> openSeatHeatPicker()
            DashboardAction.STEERING_HEAT_ON ->
                requestAction(CommandAction.STEERING_WHEEL_HEAT_ON, "Steering wheel heat on")
            DashboardAction.STEERING_HEAT_OFF ->
                requestAction(CommandAction.STEERING_WHEEL_HEAT_OFF, "Steering wheel heat off")
            DashboardAction.PET_MODE_ON -> requestAction(CommandAction.PET_MODE_ON, "Pet Mode on")
            DashboardAction.PET_MODE_OFF -> requestAction(CommandAction.PET_MODE_OFF, "Pet Mode off")
            DashboardAction.BIOWEAPON_MODE_ON ->
                requestAction(CommandAction.BIOWEAPON_MODE_ON, "Bioweapon Defense Mode on")
            DashboardAction.BIOWEAPON_MODE_OFF ->
                requestAction(CommandAction.BIOWEAPON_MODE_OFF, "Bioweapon Defense Mode off")
            DashboardAction.WINDOWS_VENT -> requestAction(CommandAction.WINDOWS_VENT, "Vent windows")
            DashboardAction.WINDOWS_CLOSE -> requestAction(CommandAction.WINDOWS_CLOSE, "Close windows")
            DashboardAction.CHARGE_START -> requestAction(CommandAction.CHARGE_START, "Start charging")
            DashboardAction.CHARGE_STOP -> requestAction(CommandAction.CHARGE_STOP, "Stop charging")
            DashboardAction.FLASH_LIGHTS -> requestAction(CommandAction.FLASH_LIGHTS, "Flash lights")
            DashboardAction.HONK -> requestAction(CommandAction.HONK_HORN, "Honk")
            DashboardAction.VOICE, DashboardAction.SETTINGS -> Unit
        }
    }

    private fun openSeatHeatPicker() {
        mutableState.update { it.copy(seatHeatPickerOpen = !it.seatHeatPickerOpen) }
    }

    fun onSeatHeat(level: SeatHeatLevel) {
        mutableState.update { it.copy(seatHeatPickerOpen = false) }
        requestAction(CommandAction.SEAT_HEAT_DRIVER, "Seat heat", level.wireValue)
    }

    fun onDefrostToggle() {
        val action = if (mutableState.value.defrostOn) CommandAction.DEFROST_OFF else CommandAction.DEFROST_ON
        requestAction(action, "Defrost")
    }

    fun confirmPendingHold() {
        val pending = mutableState.value.pendingConfirmation ?: return
        if (mutableState.value.inFlight) return
        twoTapTimeoutJob?.cancel()
        twoTapTimeoutJob = null
        VehicleWatchLog.info("guard_completed action=${pending.action.pathSegment} mode=hold")
        executeConfirmed(pending.action)
    }

    fun onPendingHoldCancelled() {
        val pending = mutableState.value.pendingConfirmation ?: return
        // Releasing the finger after the hold already confirmed must not overwrite the result.
        if (mutableState.value.inFlight) return
        VehicleWatchLog.info("guard_cancelled action=${pending.action.pathSegment} reason=released_early")
        mutableState.update {
            it.copy(banner = "Hold longer to confirm ${pending.label}.")
        }
    }

    fun confirmPendingTwoTap() {
        val pending = mutableState.value.pendingConfirmation ?: return
        if (mutableState.value.inFlight) return
        if (!pending.twoTapArmed) {
            VehicleWatchLog.info("guard_armed action=${pending.action.pathSegment} mode=two_tap")
            mutableState.update {
                it.copy(
                    pendingConfirmation = pending.copy(twoTapArmed = true),
                    banner = "Tap again to confirm ${pending.label}.",
                )
            }
            twoTapTimeoutJob?.cancel()
            twoTapTimeoutJob = scope.launch {
                delay(twoTapTimeoutMs)
                val current = mutableState.value.pendingConfirmation
                if (current != null && current.action == pending.action && current.twoTapArmed) {
                    VehicleWatchLog.info("guard_cancelled action=${pending.action.pathSegment} reason=two_tap_timeout")
                    mutableState.update {
                        it.copy(
                            pendingConfirmation = current.copy(twoTapArmed = false),
                            banner = "${pending.label} confirmation timed out. Tap again.",
                        )
                    }
                }
            }
            return
        }
        twoTapTimeoutJob?.cancel()
        twoTapTimeoutJob = null
        VehicleWatchLog.info("guard_completed action=${pending.action.pathSegment} mode=two_tap")
        executeConfirmed(pending.action)
    }

    fun cancelPending() {
        twoTapTimeoutJob?.cancel()
        twoTapTimeoutJob = null
        val pending = mutableState.value.pendingConfirmation
        if (pending != null) {
            VehicleWatchLog.info("guard_cancelled action=${pending.action.pathSegment} reason=user_cancelled")
        }
        mutableState.update { it.copy(pendingConfirmation = null, banner = null) }
    }

    fun consumeRevoked(): Boolean = mutableState.value.revoked

    private fun requestAction(action: CommandAction, label: String, level: Int? = null) {
        mutableState.update { it.copy(bannerAction = dashboardActionFor(action)) }
        VehicleWatchLog.info("action_requested action=${action.pathSegment}")
        if (mutableState.value.inFlight || executor.isInFlight()) {
            VehicleWatchLog.info("guard_cancelled action=${action.pathSegment} reason=busy")
            mutableState.update { it.copy(banner = "Command already in progress.") }
            return
        }
        if (!deviceSecurity.isDeviceSecure()) {
            VehicleWatchLog.info("guard_cancelled action=${action.pathSegment} reason=wrist_lock_missing")
            mutableState.update { it.copy(banner = "Set a watch screen lock before sending commands.") }
            return
        }
        if (deviceSecurity.isDeviceLocked()) {
            VehicleWatchLog.info("guard_cancelled action=${action.pathSegment} reason=watch_locked")
            mutableState.update { it.copy(banner = "Unlock the watch before sending commands.") }
            return
        }
        if (VehicleCommandExecutor.isHighRisk(action)) {
            twoTapTimeoutJob?.cancel()
            twoTapTimeoutJob = null
            val mode = mutableState.value.confirmGuardMode
            VehicleWatchLog.info("guard_armed action=${action.pathSegment} mode=${mode.name.lowercase()}")
            mutableState.update {
                it.copy(
                    pendingConfirmation = PendingConfirmation(action, label),
                    banner = if (it.confirmGuardMode == ConfirmGuardMode.HOLD_TO_CONFIRM) {
                        "Hold to confirm $label."
                    } else {
                        "Tap twice to confirm $label."
                    },
                )
            }
            return
        }
        executeConfirmed(action, level)
    }

    private fun executeConfirmed(action: CommandAction, level: Int? = null) {
        if (mutableState.value.inFlight || executor.isInFlight()) {
            VehicleWatchLog.info("guard_cancelled action=${action.pathSegment} reason=busy")
            mutableState.update { it.copy(banner = "Command already in progress.") }
            return
        }
        // Keep the confirmation overlay (when there is one) on screen while the command runs and
        // after it finishes, so the result is shown where the user confirmed. Only Back leaves it.
        val keepOverlay = mutableState.value.pendingConfirmation?.action == action
        mutableState.update {
            it.copy(
                inFlight = true,
                pendingConfirmation = if (keepOverlay) {
                    it.pendingConfirmation?.copy(finished = false, twoTapArmed = false)
                } else {
                    null
                },
            )
        }
        scope.launch {
            when (val outcome = executor.execute(action, level = level)) {
                is CommandOutcome.Success -> {
                    val current = mutableState.value.cachedStatus
                    val updated = current?.let { status ->
                        when (action) {
                            CommandAction.LOCK -> status.copy(locked = true)
                            CommandAction.UNLOCK -> status.copy(locked = false)
                            CommandAction.CLIMATE_ON -> status.copy(climateOn = true)
                            CommandAction.CLIMATE_OFF -> status.copy(climateOn = false)
                            CommandAction.DEFROST_ON -> status.copy(defrostOn = true)
                            CommandAction.DEFROST_OFF -> status.copy(defrostOn = false)
                            CommandAction.TRUNK_TOGGLE -> status.copy(trunkOpen = !status.trunkOpen)
                            CommandAction.FRUNK_OPEN -> status.copy(frunkOpen = true)
                            CommandAction.SENTRY_ON -> status.copy(sentryOn = true)
                            CommandAction.SENTRY_OFF -> status.copy(sentryOn = false)
                            CommandAction.GARAGE_HOMELINK,
                            CommandAction.FLASH_LIGHTS,
                            CommandAction.HONK_HORN,
                            CommandAction.CHARGE_PORT_OPEN,
                            CommandAction.CHARGE_PORT_CLOSE,
                            CommandAction.CHARGE_START,
                            CommandAction.CHARGE_STOP,
                            CommandAction.WINDOWS_VENT,
                            CommandAction.WINDOWS_CLOSE,
                            CommandAction.SEAT_HEAT_DRIVER,
                            CommandAction.STEERING_WHEEL_HEAT_ON,
                            CommandAction.STEERING_WHEEL_HEAT_OFF,
                            CommandAction.PET_MODE_ON,
                            CommandAction.PET_MODE_OFF,
                            CommandAction.BIOWEAPON_MODE_ON,
                            CommandAction.BIOWEAPON_MODE_OFF -> status
                        }
                    }
                    if (updated != null) statusCache.write(updated)
                    applyCachedStatus(updated ?: current, preserveAge = true)
                    mutableState.update {
                        it.copy(
                            inFlight = false,
                            banner = outcome.message,
                            seatHeatLevel = if (action == CommandAction.SEAT_HEAT_DRIVER) {
                                SeatHeatLevel.fromWireValue(level)
                            } else {
                                it.seatHeatLevel
                            },
                            lastIdempotencyKey = outcome.response.requestId,
                        )
                    }
                }
                is CommandOutcome.Failed -> {
                    mutableState.update { it.copy(inFlight = false) }
                    handleFailure(outcome)
                }
                CommandOutcome.BlockedWatchLocked -> mutableState.update {
                    it.copy(inFlight = false, banner = "Unlock the watch before sending commands.")
                }
                CommandOutcome.BlockedWristLockMissing -> mutableState.update {
                    it.copy(inFlight = false, banner = "Set a watch screen lock before sending commands.")
                }
                CommandOutcome.DuplicateIgnored -> mutableState.update {
                    it.copy(inFlight = false, banner = "Command already in progress.")
                }
                is CommandOutcome.StatusSuccess -> mutableState.update { it.copy(inFlight = false) }
            }
            if (keepOverlay) {
                mutableState.update { current ->
                    val pending = current.pendingConfirmation
                    if (pending != null && pending.action == action) {
                        current.copy(pendingConfirmation = pending.copy(finished = true))
                    } else {
                        current
                    }
                }
            }
        }
    }

    private suspend fun reloadPreferences() {
        val snapshot = preferences.read()
        mutableState.update {
            it.copy(
                confirmGuardMode = snapshot.confirmGuardMode,
                override = snapshot.proximityOverride,
            ).withLayout()
        }
    }

    private fun applyCachedStatus(
        status: StatusResponse?,
        receivedAtMs: Long? = null,
        preserveAge: Boolean = false,
    ) {
        val now = System.currentTimeMillis()
        mutableState.update {
            val receivedAt = when {
                status == null -> null
                preserveAge && it.statusReceivedAtMs != null -> it.statusReceivedAtMs
                receivedAtMs != null -> receivedAtMs
                else -> now
            }
            it.copy(
                cachedStatus = status,
                statusReceivedAtMs = receivedAt,
                climateOn = status?.climateOn == true,
                defrostOn = status?.defrostOn == true,
                locked = status?.locked,
            )
        }
    }

    private fun handleFailure(outcome: CommandOutcome.Failed) {
        mutableState.update {
            it.copy(
                banner = outcome.message,
                revoked = outcome.revoked,
            )
        }
    }

    private fun DashboardUiState.withLayout(): DashboardUiState {
        val layout = when (override) {
            ProximityOverride.NEAR -> ProximityState.NEAR
            ProximityOverride.AWAY -> ProximityState.AWAY
            ProximityOverride.AUTO -> when (liveProximity.state) {
                ProximityState.NEAR -> ProximityState.NEAR
                ProximityState.AWAY, ProximityState.UNKNOWN -> ProximityState.AWAY
            }
        }
        return copy(layout = layout)
    }
}
