package dev.vehiclewatch.wear.core.proximity

import dev.vehiclewatch.wear.core.data.ParkingFix
import dev.vehiclewatch.wear.core.data.ParkingSource
import dev.vehiclewatch.wear.core.model.ProximityState
import org.junit.Assert.assertEquals
import org.junit.Test

class GpsProximityFallbackTest {
    private val clock = FakeClock()
    private val fallback = GpsProximityFallback(clock = clock::now)
    private val parking = ParkingFix(
        latitude = 0.0,
        longitude = 0.0,
        recordedAtEpochMs = clock.now(),
        source = ParkingSource.USER_PIN,
    )

    @Test
    fun withinRadiusAndGoodAccuracyIsNear() {
        val result = fallback.evaluate(
            currentFix = WatchFix(0.0001, 0.0, accuracyMeters = 8f, recordedAtEpochMs = clock.now()),
            parkingPin = parking,
            locationPermissionGranted = true,
        )
        assertEquals(GpsFallbackDecision.NEAR, result.decision)
        assertEquals(ProximityState.NEAR, result.state)
    }

    @Test
    fun outsideRadiusIsAway() {
        val result = fallback.evaluate(
            currentFix = WatchFix(0.001, 0.0, accuracyMeters = 8f, recordedAtEpochMs = clock.now()),
            parkingPin = parking,
            locationPermissionGranted = true,
        )
        assertEquals(GpsFallbackDecision.AWAY, result.decision)
        assertEquals(ProximityState.AWAY, result.state)
    }

    @Test
    fun poorAccuracyIsRejectedAsAway() {
        val result = fallback.evaluate(
            currentFix = WatchFix(0.0, 0.0, accuracyMeters = 40f, recordedAtEpochMs = clock.now()),
            parkingPin = parking,
            locationPermissionGranted = true,
        )
        assertEquals(GpsFallbackDecision.AWAY, result.decision)
        assertEquals("poor_gps_accuracy", result.reason)
    }

    @Test
    fun missingPinDefaultsToAway() {
        val result = fallback.evaluate(
            currentFix = WatchFix(0.0, 0.0, accuracyMeters = 8f, recordedAtEpochMs = clock.now()),
            parkingPin = null,
            locationPermissionGranted = true,
        )
        assertEquals(GpsFallbackDecision.AWAY, result.decision)
        assertEquals("missing_parking_pin", result.reason)
    }

    @Test
    fun deniedLocationPermissionIsUnavailable() {
        val result = fallback.evaluate(
            currentFix = WatchFix(0.0, 0.0, accuracyMeters = 8f, recordedAtEpochMs = clock.now()),
            parkingPin = parking,
            locationPermissionGranted = false,
        )
        assertEquals(GpsFallbackDecision.UNAVAILABLE, result.decision)
        assertEquals(ProximityState.AWAY, result.state)
    }
}
