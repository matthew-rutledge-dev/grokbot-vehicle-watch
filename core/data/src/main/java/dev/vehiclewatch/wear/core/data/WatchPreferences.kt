package dev.vehiclewatch.wear.core.data

/** How high-risk actions (unlock, rear trunk) are confirmed on the watch. */
enum class ConfirmGuardMode {
    HOLD_TO_CONFIRM,
    TWO_TAP,
}

/** Manual near/away layout override. [AUTO] follows live proximity. */
enum class ProximityOverride {
    AUTO,
    NEAR,
    AWAY,
}

/** Non-secret watch-local UI preferences. */
data class WatchPreferenceSnapshot(
    val confirmGuardMode: ConfirmGuardMode = ConfirmGuardMode.HOLD_TO_CONFIRM,
    val ttsConfirmationsEnabled: Boolean = true,
    val proximityOverride: ProximityOverride = ProximityOverride.AUTO,
)

interface WatchPreferences {
    suspend fun read(): WatchPreferenceSnapshot
    suspend fun writeConfirmGuardMode(mode: ConfirmGuardMode)
    suspend fun writeTtsConfirmationsEnabled(enabled: Boolean)
    suspend fun writeProximityOverride(override: ProximityOverride)
}

class InMemoryWatchPreferences(
    initial: WatchPreferenceSnapshot = WatchPreferenceSnapshot(),
) : WatchPreferences {
    private var snapshot: WatchPreferenceSnapshot = initial

    override suspend fun read(): WatchPreferenceSnapshot = snapshot

    override suspend fun writeConfirmGuardMode(mode: ConfirmGuardMode) {
        snapshot = snapshot.copy(confirmGuardMode = mode)
    }

    override suspend fun writeTtsConfirmationsEnabled(enabled: Boolean) {
        snapshot = snapshot.copy(ttsConfirmationsEnabled = enabled)
    }

    override suspend fun writeProximityOverride(override: ProximityOverride) {
        snapshot = snapshot.copy(proximityOverride = override)
    }
}
