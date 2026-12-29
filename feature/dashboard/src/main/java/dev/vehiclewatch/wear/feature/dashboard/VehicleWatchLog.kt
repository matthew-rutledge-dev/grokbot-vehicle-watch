package dev.vehiclewatch.wear.feature.dashboard

import android.util.Log

/**
 * Lightweight operational logging for action, guard, and command lifecycle.
 * Never logs secrets, signatures, device keys, or vehicle identifiers.
 */
object VehicleWatchLog {
    const val TAG = "VehicleWatch"

    fun info(message: String) {
        try {
            Log.i(TAG, message)
        } catch (_: RuntimeException) {
            // Plain JVM unit test without Robolectric.
        }
    }
}
