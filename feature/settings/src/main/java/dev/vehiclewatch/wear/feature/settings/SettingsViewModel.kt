package dev.vehiclewatch.wear.feature.settings

import dev.vehiclewatch.wear.core.crypto.WatchKeyManager
import dev.vehiclewatch.wear.core.data.ConfirmGuardMode
import dev.vehiclewatch.wear.core.data.EnrollmentStore
import dev.vehiclewatch.wear.core.data.ParkingFix
import dev.vehiclewatch.wear.core.data.ParkingSource
import dev.vehiclewatch.wear.core.data.ParkingStore
import dev.vehiclewatch.wear.core.data.ProximityOverride
import dev.vehiclewatch.wear.core.data.WatchPreferences
import dev.vehiclewatch.wear.core.proximity.ProximitySnapshot
import dev.vehiclewatch.wear.core.proximity.WatchLocationSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsUiState(
    val vehicleAlias: String = "",
    val maskedDeviceId: String = "",
    val gatewayUrl: String = "",
    val proximityLabel: String = "AWAY",
    val proximitySource: String = "NONE",
    val override: ProximityOverride = ProximityOverride.AUTO,
    val confirmGuardMode: ConfirmGuardMode = ConfirmGuardMode.HOLD_TO_CONFIRM,
    val ttsConfirmationsEnabled: Boolean = true,
    val hasParkedSpot: Boolean = false,
    val confirmUnenroll: Boolean = false,
    val unenrolled: Boolean = false,
    val banner: String? = null,
)

class SettingsViewModel(
    private val enrollmentStore: EnrollmentStore,
    private val parkingStore: ParkingStore,
    private val preferences: WatchPreferences,
    private val keyManager: WatchKeyManager,
    private val locationSource: WatchLocationSource,
    private val proximity: StateFlow<ProximitySnapshot>,
    private val wipeLocalEnrollment: suspend () -> Unit,
    private val scope: CoroutineScope,
    private val backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val mutableState = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = mutableState.asStateFlow()

    init {
        scope.launch { reload() }
        scope.launch {
            proximity.collect { snapshot ->
                mutableState.update {
                    it.copy(
                        proximityLabel = snapshot.state.name,
                        proximitySource = snapshot.source.name.let { source ->
                            if (source == "GPS_FALLBACK") "GPS" else source
                        },
                    )
                }
            }
        }
    }

    fun setOverride(override: ProximityOverride) {
        scope.launch {
            preferences.writeProximityOverride(override)
            mutableState.update { it.copy(override = override) }
        }
    }

    fun setConfirmGuardMode(mode: ConfirmGuardMode) {
        scope.launch {
            preferences.writeConfirmGuardMode(mode)
            mutableState.update { it.copy(confirmGuardMode = mode) }
        }
    }

    fun setTtsConfirmationsEnabled(enabled: Boolean) {
        scope.launch {
            preferences.writeTtsConfirmationsEnabled(enabled)
            mutableState.update { it.copy(ttsConfirmationsEnabled = enabled) }
        }
    }

    fun saveParkedSpot() {
        scope.launch {
            if (!locationSource.hasLocationPermission()) {
                mutableState.update { it.copy(banner = "Location permission is required to save a parked spot.") }
                return@launch
            }
            val fix = withContext(backgroundDispatcher) { locationSource.lastKnownFix() }
            if (fix == null) {
                mutableState.update { it.copy(banner = "No watch location is available yet.") }
                return@launch
            }
            parkingStore.writeUserPin(
                ParkingFix(
                    latitude = fix.latitude,
                    longitude = fix.longitude,
                    recordedAtEpochMs = clock(),
                    source = ParkingSource.USER_PIN,
                ),
            )
            mutableState.update { it.copy(hasParkedSpot = true, banner = "Parked spot saved on this watch.") }
        }
    }

    fun clearParkedSpot() {
        scope.launch {
            parkingStore.clearUserPin()
            mutableState.update { it.copy(hasParkedSpot = false, banner = "Parked spot cleared.") }
        }
    }

    fun requestUnenroll() {
        mutableState.update { it.copy(confirmUnenroll = true) }
    }

    fun cancelUnenroll() {
        mutableState.update { it.copy(confirmUnenroll = false) }
    }

    fun confirmUnenroll() {
        scope.launch {
            withContext(backgroundDispatcher) { keyManager.deleteKey() }
            wipeLocalEnrollment()
            enrollmentStore.clear()
            mutableState.update {
                it.copy(
                    confirmUnenroll = false,
                    unenrolled = true,
                    vehicleAlias = "",
                    maskedDeviceId = "",
                    gatewayUrl = "",
                    banner = "Watch unpaired and signing key deleted.",
                )
            }
        }
    }

    suspend fun reload() {
        val enrollment = enrollmentStore.read()
        val prefs = preferences.read()
        val snapshot = proximity.value
        mutableState.update {
            it.copy(
                vehicleAlias = enrollment?.vehicleAlias.orEmpty(),
                maskedDeviceId = maskDeviceId(enrollment?.deviceId),
                gatewayUrl = enrollment?.gatewayBaseUrl.orEmpty(),
                proximityLabel = snapshot.state.name,
                proximitySource = if (snapshot.source.name == "GPS_FALLBACK") "GPS" else snapshot.source.name,
                override = prefs.proximityOverride,
                confirmGuardMode = prefs.confirmGuardMode,
                ttsConfirmationsEnabled = prefs.ttsConfirmationsEnabled,
                hasParkedSpot = parkingStore.readUserPin() != null,
            )
        }
    }

    companion object {
        fun maskDeviceId(deviceId: String?): String {
            if (deviceId.isNullOrBlank()) return ""
            if (deviceId.length <= 8) return "••••"
            return deviceId.take(4) + "…" + deviceId.takeLast(4)
        }
    }
}
