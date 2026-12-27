package dev.vehiclewatch.wear.core.proximity

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class TeslaBleProximityScannerTest {
    private val teslaUuid = TeslaBleAdvertisementFilter.SERVICE_UUID
    private val otherUuid = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")

    @Test
    fun ignoresNonTeslaAdvertisementsAndAcceptsTeslaUuid() = runTest {
        val env = FakeBleEnvironment()
        val sightings = mutableListOf<BleSighting>()
        val scanner = TeslaBleProximityScanner(
            environment = env,
            clock = { 1L },
            scope = this,
            onSighting = { sightings += it },
        )

        scanner.onForeground()
        env.emit(listOf(otherUuid), "Beacon", -60, 1L)
        env.emit(listOf(teslaUuid), null, -70, 2L)

        assertEquals(1, sightings.size)
        assertEquals(-70, sightings.single().rssiDbm)
        scanner.stop()
    }

    @Test
    fun foregroundBurstUsesLowLatencyThenLowPower() = runTest {
        val env = FakeBleEnvironment()
        val scanner = TeslaBleProximityScanner(
            environment = env,
            clock = { 1L },
            scope = this,
            burstDurationMs = 9_000L,
            onSighting = {},
        )

        scanner.onForeground()
        assertEquals(BleScanMode.LOW_LATENCY_BURST, scanner.status.value.mode)
        assertEquals(BleScanMode.LOW_LATENCY_BURST, env.lastMode)

        advanceTimeBy(9_000L)
        runCurrent()
        assertEquals(BleScanMode.LOW_POWER, scanner.status.value.mode)
        assertEquals(BleScanMode.LOW_POWER, env.lastMode)

        scanner.onBackground()
        assertEquals(BleScanMode.STOPPED, scanner.status.value.mode)
        assertTrue(env.stopCount >= 1)
    }

    @Test
    fun missingPermissionOrBluetoothOffDoesNotCrash() = runTest {
        val denied = FakeBleEnvironment(sdkInt = 34, bluetoothScanGranted = false)
        val deniedScanner = TeslaBleProximityScanner(
            environment = denied,
            clock = { 1L },
            scope = this,
            onSighting = {},
        )
        deniedScanner.start()
        assertEquals(BleScanReadiness.PERMISSION_DENIED, deniedScanner.status.value.readiness)
        assertEquals(false, deniedScanner.status.value.scanning)
        assertEquals(0, denied.startCount)

        val adapterOff = FakeBleEnvironment(adapterEnabled = false)
        val offScanner = TeslaBleProximityScanner(
            environment = adapterOff,
            clock = { 1L },
            scope = this,
            onSighting = {},
        )
        offScanner.start()
        assertEquals(BleScanReadiness.ADAPTER_OFF, offScanner.status.value.readiness)
        assertEquals(false, offScanner.status.value.scanning)
        assertEquals(0, adapterOff.startCount)
    }
}
