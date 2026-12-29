package dev.vehiclewatch.wear

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EnrollmentPresenceTest {
    @Test
    fun constructionReturnsBeforeStoredEnrollmentIsRead() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Boolean>()
        var reads = 0

        // If construction blocked on the read (as runBlocking did), this would never return
        // because the gate is only opened below.
        val presence = EnrollmentPresence(
            scope = CoroutineScope(io),
            readEnrolled = {
                reads++
                gate.await()
            },
            ioDispatcher = io,
        )

        assertNull("enrollment must be unknown until the read completes", presence.enrolled.value)
        assertEquals(0, reads)

        advanceUntilIdle()
        assertEquals(1, reads)
        assertNull("still unknown while the stored read is pending", presence.enrolled.value)

        gate.complete(true)
        advanceUntilIdle()
        assertEquals(true, presence.enrolled.value)
    }

    @Test
    fun reportsNotEnrolledWhenNothingIsStored() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val presence = EnrollmentPresence(
            scope = CoroutineScope(io),
            readEnrolled = { false },
            ioDispatcher = io,
        )
        advanceUntilIdle()
        assertEquals(false, presence.enrolled.value)
    }

    @Test
    fun failedReadFallsBackToNotEnrolled() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val presence = EnrollmentPresence(
            scope = CoroutineScope(io),
            readEnrolled = { error("store unavailable") },
            ioDispatcher = io,
        )
        advanceUntilIdle()
        assertEquals(false, presence.enrolled.value)
    }

    @Test
    fun localChangeWinsOverSlowStoredRead() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Boolean>()
        val presence = EnrollmentPresence(
            scope = CoroutineScope(io),
            readEnrolled = { gate.await() },
            ioDispatcher = io,
        )
        advanceUntilIdle()
        presence.set(true)
        gate.complete(false)
        advanceUntilIdle()
        assertEquals(true, presence.enrolled.value)
    }
}
