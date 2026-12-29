package dev.vehiclewatch.wear.feature.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HoldConfirmTimerTest {
    private var now = 10_000L

    private fun timer(duration: Long = HOLD_TO_CONFIRM_MS) = HoldConfirmTimer(duration) { now }

    @Test
    fun sharedHoldDurationIs1500Ms() {
        assertEquals(1_500L, HOLD_TO_CONFIRM_MS)
    }

    @Test
    fun completesAt1500MsWithoutAnyPointerMovement() {
        val t = timer()
        t.start()
        now += 1_499L
        assertFalse(t.tryComplete())
        assertEquals(1L, t.remainingMs())
        now += 1L
        assertTrue(t.isDue())
        assertTrue(t.tryComplete())
        assertEquals(1_500L, t.elapsedMs())
    }

    @Test
    fun completesExactlyOnce() {
        val t = timer()
        t.start()
        now += 2_000L
        assertTrue(t.tryComplete())
        assertFalse(t.tryComplete())
        assertFalse(t.tryComplete())
    }

    @Test
    fun cancelBeforeDeadlinePreventsCompletion() {
        val t = timer()
        t.start()
        now += 900L
        assertEquals(900L, t.cancel())
        now += 5_000L
        assertFalse(t.isDue())
        assertFalse(t.tryComplete())
    }

    @Test
    fun progressFollowsTheSameClock() {
        val t = timer()
        t.start()
        assertEquals(0f, t.progress(), 0.0001f)
        now += 750L
        assertEquals(0.5f, t.progress(), 0.0001f)
        now += 750L
        assertEquals(1f, t.progress(), 0.0001f)
    }

    @Test
    fun restartBeginsANewHold() {
        val t = timer()
        t.start()
        now += 1_600L
        assertTrue(t.tryComplete())
        now += 100L
        t.start()
        now += 1_000L
        assertFalse(t.tryComplete())
        now += 500L
        assertTrue(t.tryComplete())
    }
}
