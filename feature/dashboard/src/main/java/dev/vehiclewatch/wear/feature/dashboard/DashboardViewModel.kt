package dev.vehiclewatch.wear.feature.dashboard

import dev.vehiclewatch.wear.core.crypto.DeviceSecurity
import dev.vehiclewatch.wear.core.data.ConfirmGuardMode
import dev.vehiclewatch.wear.core.data.ProximityOverride
import dev.vehiclewatch.wear.core.data.StatusCache
import dev.vehiclewatch.wear.core.data.WatchPreferences
import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.ProximityState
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
    VOICE,
    SETTINGS,
}

data class PendingConfirmation(
    val action: CommandAction,
    val label: String,
    val twoTapArmed: Boolean = false,
    /** True once the confirmed command has finished (success or error); the overlay stays until Back. */
    val finished: Boolean = false,
)

data class DashboardUiState(
    val layout: ProximityState = ProximityState.AWAY,
    val liveProximity: ProximitySnapshot = ProximitySnapshot.Unknown,
    val override: ProximityOverride = ProximityOverride.AUTO,
    val primaryActions: List<DashboardAction> = AWAY_PRIMARY,
    val quickActions: List<DashboardAction> = AWAY_QUICK,
    val cachedStatus: StatusResponse? = null,
    val climateOn: Boolean = false,
    val defrostOn: Boolean = false,
    val locked: Boolean? = null,
    val confirmGuardMode: ConfirmGuardMode = ConfirmGuardMode.HOLD_TO_CONFIRM,
    val pendingConfirmation: PendingConfirmation? = null,
    val inFlight: Boolean = false,
    val banner: String? = null,
    val revoked: Boolean = false,
    val lastIdempotencyKey: String? = null,
) {
    companion object {
        val NEAR_PRIMARY = listOf(
            DashboardAction.LOCK,
            DashboardAction.UNLOCK,
            DashboardAction.REAR_TRUNK,
            DashboardAction.FRUNK,
            DashboardAction.GARAGE,
        )
        val NEAR_QUICK = listOf(
            DashboardAction.CACHED_STATUS,
            DashboardAction.CLIMATE,
            DashboardAction.DEFROST,
            DashboardAction.VOICE,
            DashboardAction.SETTINGS,
        )
        val AWAY_PRIMARY = listOf(DashboardAction.CACHED_STATUS, DashboardAction.CLIMATE, DashboardAction.DEFROST)
        val AWAY_QUICK = listOf(
            DashboardAction.LOCK,
            DashboardAction.UNLOCK,
            DashboardAction.FRUNK,
            DashboardAction.GARAGE,
            DashboardAction.VOICE,
            DashboardAction.SETTINGS,
        )
    }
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
            applyCachedStatus(statusCache.read())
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
                        mutableState.update { it.copy(banner = "Cached status updated.") }
                    }
                }
                is CommandOutcome.Failed -> handleFailure(outcome)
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

    fun onDefrostToggle() {
        val action = if (mutableState.value.defrostOn) CommandAction.DEFROST_OFF else CommandAction.DEFROST_ON
        requestAction(action, "Defrost")
    }

    fun confirmPendingHold() {
        val pending = mutableState.value.pendingConfirmation ?: return
        if (pending.finished || mutableState.value.inFlight) return
        twoTapTimeoutJob?.cancel()
        twoTapTimeoutJob = null
        VehicleWatchLog.info("guard_completed action=${pending.action.pathSegment} mode=hold")
        executeConfirmed(pending.action)
    }

    fun onPendingHoldCancelled() {
        val pending = mutableState.value.pendingConfirmation ?: return
        // Releasing the finger after the hold already confirmed must not overwrite the result.
        if (pending.finished || mutableState.value.inFlight) return
        VehicleWatchLog.info("guard_cancelled action=${pending.action.pathSegment} reason=released_early")
        mutableState.update {
            it.copy(banner = "Hold longer to confirm ${pending.label}.")
        }
    }

    fun confirmPendingTwoTap() {
        val pending = mutableState.value.pendingConfirmation ?: return
        if (pending.finished || mutableState.value.inFlight) return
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

    private fun requestAction(action: CommandAction, label: String) {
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
        executeConfirmed(action)
    }

    private fun executeConfirmed(action: CommandAction) {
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
                pendingConfirmation = if (keepOverlay) it.pendingConfirmation else null,
            )
        }
        scope.launch {
            when (val outcome = executor.execute(action)) {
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
                            CommandAction.GARAGE_HOMELINK -> status
                        }
                    }
                    if (updated != null) statusCache.write(updated)
                    applyCachedStatus(updated ?: current)
                    mutableState.update {
                        it.copy(
                            inFlight = false,
                            banner = outcome.message,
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

    private fun applyCachedStatus(status: StatusResponse?) {
        mutableState.update {
            it.copy(
                cachedStatus = status,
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
        return if (layout == ProximityState.NEAR) {
            copy(
                layout = layout,
                primaryActions = DashboardUiState.NEAR_PRIMARY,
                quickActions = DashboardUiState.NEAR_QUICK,
            )
        } else {
            copy(
                layout = layout,
                primaryActions = DashboardUiState.AWAY_PRIMARY,
                quickActions = DashboardUiState.AWAY_QUICK,
            )
        }
    }
}
