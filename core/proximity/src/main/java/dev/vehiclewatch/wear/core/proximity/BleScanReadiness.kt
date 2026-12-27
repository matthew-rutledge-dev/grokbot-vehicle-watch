package dev.vehiclewatch.wear.core.proximity

/** Permission names used by the passive scanner. */
object BlePermissions {
    const val BLUETOOTH_SCAN = "android.permission.BLUETOOTH_SCAN"
    const val ACCESS_FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"
    const val ACCESS_COARSE_LOCATION = "android.permission.ACCESS_COARSE_LOCATION"

    fun scanPermissionForSdk(sdkInt: Int): String =
        if (sdkInt >= 31) BLUETOOTH_SCAN else ACCESS_FINE_LOCATION
}

enum class BleScanReadiness {
    READY,
    PERMISSION_DENIED,
    ADAPTER_OFF,
    ADAPTER_MISSING,
}

/**
 * Pure permission / adapter checks so denied or powered-off Bluetooth never crashes the caller.
 */
object BleScanReadinessChecker {
    fun evaluate(
        sdkInt: Int,
        bluetoothScanGranted: Boolean,
        fineLocationGranted: Boolean,
        adapterPresent: Boolean,
        adapterEnabled: Boolean,
    ): BleScanReadiness {
        if (!adapterPresent) return BleScanReadiness.ADAPTER_MISSING
        val permissionGranted = if (sdkInt >= 31) bluetoothScanGranted else fineLocationGranted
        if (!permissionGranted) return BleScanReadiness.PERMISSION_DENIED
        if (!adapterEnabled) return BleScanReadiness.ADAPTER_OFF
        return BleScanReadiness.READY
    }
}
