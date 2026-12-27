package dev.vehiclewatch.wear.core.proximity

import dev.vehiclewatch.wear.core.data.ParkingFix
import dev.vehiclewatch.wear.core.model.ProximityState

data class GpsFallbackConfig(
    val nearRadiusMeters: Double = 25.0,
    val maxAccuracyMeters: Float = 25f,
    val maxFixAgeMs: Long = 30_000L,
)

enum class GpsFallbackDecision {
    NEAR,
    AWAY,
    UNAVAILABLE,
}

data class GpsFallbackResult(
    val decision: GpsFallbackDecision,
    val distanceMeters: Double? = null,
    val reason: String,
) {
    val state: ProximityState
        get() = if (decision == GpsFallbackDecision.NEAR) ProximityState.NEAR else ProximityState.AWAY
}

/**
 * Watch-local GPS fallback. Coordinates stay on the watch and are never sent to the gateway.
 * Uncertain inputs (missing pin, stale/poor fix, outside radius) default to [ProximityState.AWAY].
 */
class GpsProximityFallback(
    private val clock: () -> Long,
    private val config: GpsFallbackConfig = GpsFallbackConfig(),
) {
    fun evaluate(
        currentFix: WatchFix?,
        parkingPin: ParkingFix?,
        locationPermissionGranted: Boolean,
    ): GpsFallbackResult {
        if (!locationPermissionGranted) {
            return GpsFallbackResult(GpsFallbackDecision.UNAVAILABLE, reason = "location_permission_denied")
        }
        if (parkingPin == null) {
            return GpsFallbackResult(GpsFallbackDecision.AWAY, reason = "missing_parking_pin")
        }
        if (currentFix == null) {
            return GpsFallbackResult(GpsFallbackDecision.AWAY, reason = "missing_watch_fix")
        }
        val ageMs = clock() - currentFix.recordedAtEpochMs
        if (ageMs > config.maxFixAgeMs || ageMs < 0) {
            return GpsFallbackResult(GpsFallbackDecision.AWAY, reason = "stale_watch_fix")
        }
        if (currentFix.accuracyMeters <= 0f || currentFix.accuracyMeters > config.maxAccuracyMeters) {
            return GpsFallbackResult(GpsFallbackDecision.AWAY, reason = "poor_gps_accuracy")
        }
        val distance = Haversine.distanceMeters(
            currentFix.latitude,
            currentFix.longitude,
            parkingPin.latitude,
            parkingPin.longitude,
        )
        return if (distance <= config.nearRadiusMeters) {
            GpsFallbackResult(GpsFallbackDecision.NEAR, distance, "within_radius")
        } else {
            GpsFallbackResult(GpsFallbackDecision.AWAY, distance, "outside_radius")
        }
    }

    fun isFreshAccurateFix(fix: WatchFix?): Boolean {
        if (fix == null) return false
        val ageMs = clock() - fix.recordedAtEpochMs
        return ageMs in 0..config.maxFixAgeMs &&
            fix.accuracyMeters > 0f &&
            fix.accuracyMeters <= config.maxAccuracyMeters
    }
}
