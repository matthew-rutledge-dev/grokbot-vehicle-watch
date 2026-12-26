package dev.vehiclewatch.wear.core.model

/**
 * Watch-to-vehicle proximity used to pick the home layout.
 * [UNKNOWN] falls back to the Away layout so Unlock is not the default action.
 */
enum class ProximityState {
    UNKNOWN,
    NEAR,
    AWAY,
}
