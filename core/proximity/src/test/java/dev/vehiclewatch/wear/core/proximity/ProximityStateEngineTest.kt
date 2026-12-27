package dev.vehiclewatch.wear.core.proximity

import dev.vehiclewatch.wear.core.model.ProximityState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProximityStateEngineTest {
    private val clock = FakeClock()
    private val engine = ProximityStateEngine(clock = clock::now)

    @Test
    fun entersNearAfterStrongRssiSustainedAcrossDebounce() {
        feed(-70, samples = 3, stepMs = 1_000L)
        assertEquals(ProximityState.AWAY, engine.state.value)

        clock.advance(3_000L)
        engine.onTick()
        assertEquals(ProximityState.NEAR, engine.state.value)
    }

    @Test
    fun hysteresisAndDebouncePreventFlappingAroundThreshold() {
        enterNear()
        assertEquals(ProximityState.NEAR, engine.state.value)

        // Oscillate inside the hysteresis band (-78 enter, -88 exit).
        repeat(8) { index ->
            val rssi = if (index % 2 == 0) -80 else -86
            engine.onAdvertisement(rssi, clock.now())
            clock.advance(500L)
            engine.onTick()
        }
        assertEquals(ProximityState.NEAR, engine.state.value)

        // Brief dip below the exit threshold must not flip immediately.
        engine.onAdvertisement(-92, clock.now())
        clock.advance(1_000L)
        engine.onTick()
        assertEquals(ProximityState.NEAR, engine.state.value)
    }

    @Test
    fun exitsNearWhenWeakRssiSustainedAcrossDebounce() {
        enterNear()
        repeat(5) {
            engine.onAdvertisement(-92, clock.now())
            clock.advance(800L)
        }
        engine.onTick()
        assertEquals(ProximityState.NEAR, engine.state.value)

        clock.advance(3_000L)
        engine.onTick()
        assertEquals(ProximityState.AWAY, engine.state.value)
    }

    @Test
    fun staleSightingsTransitionNearToAway() {
        enterNear()
        assertEquals(ProximityState.NEAR, engine.state.value)

        clock.advance(26_000L)
        engine.onTick()
        assertEquals(ProximityState.AWAY, engine.state.value)
        assertTrue(engine.isStale())
    }

    private fun enterNear() {
        feed(-70, samples = 3, stepMs = 1_000L)
        clock.advance(3_000L)
        engine.onTick()
        assertEquals(ProximityState.NEAR, engine.state.value)
    }

    private fun feed(rssi: Int, samples: Int, stepMs: Long) {
        repeat(samples) {
            engine.onAdvertisement(rssi, clock.now())
            clock.advance(stepMs)
        }
    }
}
