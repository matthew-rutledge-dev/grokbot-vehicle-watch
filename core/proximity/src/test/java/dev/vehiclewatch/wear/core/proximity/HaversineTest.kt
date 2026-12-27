package dev.vehiclewatch.wear.core.proximity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HaversineTest {
    @Test
    fun samePointIsZeroMeters() {
        assertEquals(0.0, Haversine.distanceMeters(0.0, 0.0, 0.0, 0.0), 0.001)
    }

    @Test
    fun oneDegreeLatitudeIsAboutOneHundredElevenKilometers() {
        val meters = Haversine.distanceMeters(0.0, 0.0, 1.0, 0.0)
        assertEquals(111_195.0, meters, 250.0)
    }

    @Test
    fun shortOffsetStaysInsideTwentyFiveMeterRadius() {
        // ~11 m north of the placeholder origin.
        val meters = Haversine.distanceMeters(0.0, 0.0, 0.0001, 0.0)
        assertTrue(meters in 10.0..13.0)
        assertTrue(meters <= 25.0)
    }
}
