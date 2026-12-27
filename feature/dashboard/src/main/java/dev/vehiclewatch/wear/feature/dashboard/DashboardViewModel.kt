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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class DashboardAction {
    LOCK,
    UNLOCK,
    REAR_TRUNK,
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
        val NEAR_PRIMARY = listOf(DashboardAction.LOCK, DashboardAction.UNLOCK, DashboardAction.REAR_TRUNK)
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
) {
    private val mutableState = MutableStateFlow(DashboardUiState())
    val state: StateFlow<DashboardUiState> = mutableState.asStateFlow()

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
        executeConfirmed(pending.action)
    }

    fun confirmPendingTwoTap() {
        val pending = mutableState.value.pendingConfirmation ?: return
        if (!pending.twoTapArmed) {
            mutableState.update {
                it.copy(pendingConfirmation = pending.copy(twoTapArmed = true), banner = "Tap again to confirm ${pending.label}.")
            }
            return
        }
        executeConfirmed(pending.action)
    }

    fun cancelPending() {
        mutableState.update { it.copy(pendingConfirmation = null) }
    }

    fun consumeRevoked(): Boolean = mutableState.value.revoked

    private fun requestAction(action: CommandAction, label: String) {
        if (mutableState.value.inFlight || executor.isInFlight()) {
            mutableState.update { it.copy(banner = "Command already in progress.") }
            return
        }
        if (!deviceSecurity.isDeviceSecure()) {
            mutableState.update { it.copy(banner = "Set a watch screen lock before sending commands.") }
            return
        }
        if (deviceSecurity.isDeviceLocked()) {
            mutableState.update { it.copy(banner = "Unlock the watch before sending commands.") }
            return
        }
        if (VehicleCommandExecutor.isHighRisk(action)) {
            mutableState.update {
                it.copy(
                    pendingConfirmation = PendingConfirmation(action, label),
                    banner = if (it.confirmGuardMode == ConfirmGuardMode.HOLD_TO_CONFIRM) {
                        "Hold to confirm $label."
                    } else {
                        "Tap to confirm $label."
                    },
                )
            }
            return
        }
        executeConfirmed(action)
    }

    private fun executeConfirmed(action: CommandAction) {
        if (mutableState.value.inFlight || executor.isInFlight()) {
            mutableState.update { it.copy(banner = "Command already in progress.") }
            return
        }
        mutableState.update { it.copy(inFlight = true, pendingConfirmation = null) }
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
