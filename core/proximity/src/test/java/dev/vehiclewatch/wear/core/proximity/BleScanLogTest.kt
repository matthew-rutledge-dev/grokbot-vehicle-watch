package dev.vehiclewatch.wear.core.proximity

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BleScanLogTest {
    @Test fun scanExceptionsAreLoggedWithoutIdentifiersAndRemainFailSafe() = runTest {
        ShadowLog.clear()
        val env = object : BleEnvironment by FakeBleEnvironment() {
            override fun startScan(mode: BleScanMode, callback: BleScanSink): Boolean =
                throw IllegalStateException("private-device-identifier")
            override fun stopScan(callback: BleScanSink) =
                throw SecurityException("private-device-identifier")
        }
        val scanner = TeslaBleProximityScanner(environment = env, clock = { 1L }, scope = this, onSighting = {})
        scanner.start(burst = false)
        assertFalseScanning(scanner)
        scanner.stop()
        val logs = ShadowLog.getLogsForTag(BleScanLog.TAG)
        assertTrue(logs.any { it.msg.contains("start failed") })
        assertTrue(logs.any { it.msg.contains("stop failed") })
        assertTrue(logs.all { !it.msg.contains("private-device-identifier") && it.throwable == null })
    }

    private fun assertFalseScanning(scanner: TeslaBleProximityScanner) {
        assertEquals(false, scanner.status.value.scanning)
        assertEquals(BleScanMode.STOPPED, scanner.status.value.mode)
    }
}
