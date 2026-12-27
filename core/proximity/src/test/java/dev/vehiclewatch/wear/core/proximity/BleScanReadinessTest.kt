package dev.vehiclewatch.wear.core.proximity

import org.junit.Assert.assertEquals
import org.junit.Test

class BleScanReadinessTest {
    @Test
    fun api31RequiresBluetoothScan() {
        assertEquals(
            BleScanReadiness.PERMISSION_DENIED,
            BleScanReadinessChecker.evaluate(
                sdkInt = 31,
                bluetoothScanGranted = false,
                fineLocationGranted = true,
                adapterPresent = true,
                adapterEnabled = true,
            ),
        )
        assertEquals(
            BleScanReadiness.READY,
            BleScanReadinessChecker.evaluate(
                sdkInt = 31,
                bluetoothScanGranted = true,
                fineLocationGranted = false,
                adapterPresent = true,
                adapterEnabled = true,
            ),
        )
    }

    @Test
    fun api30RequiresFineLocation() {
        assertEquals(
            BlePermissions.ACCESS_FINE_LOCATION,
            BlePermissions.scanPermissionForSdk(30),
        )
        assertEquals(
            BleScanReadiness.PERMISSION_DENIED,
            BleScanReadinessChecker.evaluate(
                sdkInt = 30,
                bluetoothScanGranted = true,
                fineLocationGranted = false,
                adapterPresent = true,
                adapterEnabled = true,
            ),
        )
    }

    @Test
    fun bluetoothOffOrMissingDoesNotReportReady() {
        assertEquals(
            BleScanReadiness.ADAPTER_OFF,
            BleScanReadinessChecker.evaluate(
                sdkInt = 34,
                bluetoothScanGranted = true,
                fineLocationGranted = true,
                adapterPresent = true,
                adapterEnabled = false,
            ),
        )
        assertEquals(
            BleScanReadiness.ADAPTER_MISSING,
            BleScanReadinessChecker.evaluate(
                sdkInt = 34,
                bluetoothScanGranted = true,
                fineLocationGranted = true,
                adapterPresent = false,
                adapterEnabled = false,
            ),
        )
    }
}
