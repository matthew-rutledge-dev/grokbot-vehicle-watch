package dev.vehiclewatch.wear.core.proximity

import android.util.Log

internal object BleScanLog {
    const val TAG = "VehicleWatchBle"

    /** Logs only the operation and exception type; exception messages may contain identifiers. */
    fun warn(operation: String, error: Throwable) {
        Log.w(TAG, "BLE scan $operation failed (" + error.javaClass.simpleName + ")")
    }
}
