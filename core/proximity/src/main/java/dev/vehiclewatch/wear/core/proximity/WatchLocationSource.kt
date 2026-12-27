package dev.vehiclewatch.wear.core.proximity

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import androidx.core.content.ContextCompat

interface WatchLocationSource {
    fun hasLocationPermission(): Boolean
    fun lastKnownFix(): WatchFix?
}

class AndroidWatchLocationSource(
    context: Context,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : WatchLocationSource {
    private val appContext = context.applicationContext
    private val locationManager = appContext.getSystemService(LocationManager::class.java)

    override fun hasLocationPermission(): Boolean {
        val fine = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = granted(Manifest.permission.ACCESS_COARSE_LOCATION)
        return fine || coarse
    }

    @SuppressLint("MissingPermission")
    override fun lastKnownFix(): WatchFix? {
        if (!hasLocationPermission()) return null
        val manager = locationManager ?: return null
        val candidates = listOfNotNull(
            lastKnown(manager, LocationManager.GPS_PROVIDER),
            lastKnown(manager, LocationManager.NETWORK_PROVIDER),
            lastKnown(manager, LocationManager.PASSIVE_PROVIDER),
        )
        val best = candidates.minByOrNull { it.accuracy } ?: return null
        return WatchFix(
            latitude = best.latitude,
            longitude = best.longitude,
            accuracyMeters = if (best.hasAccuracy()) best.accuracy else Float.MAX_VALUE,
            recordedAtEpochMs = if (best.time > 0L) best.time else clock(),
        )
    }

    @SuppressLint("MissingPermission")
    private fun lastKnown(manager: LocationManager, provider: String): Location? {
        return try {
            if (!manager.isProviderEnabled(provider)) null else manager.getLastKnownLocation(provider)
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED
}
