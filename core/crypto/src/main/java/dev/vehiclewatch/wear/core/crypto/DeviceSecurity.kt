package dev.vehiclewatch.wear.core.crypto

import android.app.KeyguardManager
import android.content.Context

/** Watch lock state used to bind signing to a secured, unlocked device. */
interface DeviceSecurity {
    fun isDeviceSecure(): Boolean
    fun isDeviceLocked(): Boolean
}

class AndroidDeviceSecurity(
    context: Context,
) : DeviceSecurity {
    private val keyguardManager =
        context.applicationContext.getSystemService(KeyguardManager::class.java)

    override fun isDeviceSecure(): Boolean = keyguardManager?.isDeviceSecure == true

    override fun isDeviceLocked(): Boolean = keyguardManager?.isDeviceLocked == true
}
