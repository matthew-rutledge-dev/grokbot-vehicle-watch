package dev.vehiclewatch.wear.core.proximity

import dev.vehiclewatch.wear.core.model.ProximityState

/** How the current near/away decision was produced. */
enum class ProximitySource {
    NONE,
    BLE,
    GPS_FALLBACK,
}

/**
 * Richer proximity snapshot. [state] matches [ProximityState] in `core:model`
 * (`NEAR` is the near-car layout). GPS fallback uses lower [confidence] than BLE.
 */
data class ProximitySnapshot(
    val state: ProximityState,
    val source: ProximitySource,
    val confidence: Float,
    val smoothedRssiDbm: Int? = null,
    val bleAvailable: Boolean = false,
    val gpsFallbackUsed: Boolean = false,
) {
    companion object {
        val Unknown = ProximitySnapshot(
            state = ProximityState.UNKNOWN,
            source = ProximitySource.NONE,
            confidence = 0f,
        )

        val AwaySafeDefault = ProximitySnapshot(
            state = ProximityState.AWAY,
            source = ProximitySource.NONE,
            confidence = 0f,
        )
    }
}

/** One matching Tesla advertisement after UUID / name filtering. */
data class BleSighting(
    val rssiDbm: Int,
    val timestampEpochMs: Long,
    val localName: String? = null,
)

/** Watch GPS / fused fix used only on-device for parking and fallback. */
data class WatchFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val recordedAtEpochMs: Long,
)

enum class BleUnavailableReason {
    PERMISSION_DENIED,
    ADAPTER_OFF,
    ADAPTER_MISSING,
    SCAN_FAILED,
    STALE,
    STOPPED,
}
