package dev.vehiclewatch.wear.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class GatewayErrorResponse(
    val ok: Boolean,
    val error: String,
    val message: String,
    @SerialName("request_id") val requestId: String? = null,
    val reason: String? = null,
)

enum class GatewayErrorCode(val wireValue: String) {
    INVALID_SIGNATURE("invalid_signature"),
    TIMESTAMP_SKEW("timestamp_skew"),
    REPLAY_DETECTED("replay_detected"),
    DEVICE_REVOKED("device_revoked"),
    COMMAND_NOT_ALLOWED("command_not_allowed"),
    RATE_LIMITED("rate_limited"),
    VEHICLE_ASLEEP("vehicle_asleep"),
    HOMELINK_UNAVAILABLE("homelink_unavailable"),
    FRUNK_UNAVAILABLE("frunk_unavailable"),
    FLASH_LIGHTS_UNAVAILABLE("flash_lights_unavailable"),
    HONK_HORN_UNAVAILABLE("honk_horn_unavailable"),
    CHARGE_PORT_UNAVAILABLE("charge_port_unavailable"),
    CHARGE_UNAVAILABLE("charge_unavailable"),
    SENTRY_UNAVAILABLE("sentry_unavailable"),
    WINDOWS_UNAVAILABLE("windows_unavailable"),
    SEAT_HEAT_UNAVAILABLE("seat_heat_unavailable"),
    STEERING_WHEEL_HEAT_UNAVAILABLE("steering_wheel_heat_unavailable"),
    PET_MODE_UNAVAILABLE("pet_mode_unavailable"),
    BIOWEAPON_MODE_UNAVAILABLE("bioweapon_mode_unavailable"),
    INVALID_REQUEST("invalid_request"),
    UPSTREAM_ERROR("upstream_error"),
    VEHICLE_REFUSED("vehicle_refused"),
    ;

    /** Friendly message for controls whose Home Assistant entity is unavailable. */
    val unavailableMessage: String?
        get() = when (this) {
            FLASH_LIGHTS_UNAVAILABLE -> "Flash lights isn't available right now."
            HONK_HORN_UNAVAILABLE -> "Horn isn't available right now."
            CHARGE_PORT_UNAVAILABLE -> "Charge port isn't available right now."
            CHARGE_UNAVAILABLE -> "Charging isn't available right now."
            SENTRY_UNAVAILABLE -> "Sentry mode isn't available right now."
            WINDOWS_UNAVAILABLE -> "Windows aren't available right now."
            SEAT_HEAT_UNAVAILABLE -> "Seat heat isn't available right now."
            STEERING_WHEEL_HEAT_UNAVAILABLE -> "Steering wheel heat isn't available right now."
            PET_MODE_UNAVAILABLE -> "Pet Mode isn't available right now."
            BIOWEAPON_MODE_UNAVAILABLE -> "Bioweapon Defense Mode isn't available right now."
            else -> null
        }

    companion object {
        fun fromWireValue(value: String): GatewayErrorCode? =
            entries.firstOrNull { it.wireValue == value }
    }
}

fun vehicleRefusedMessage(reason: String?): String {
    val cleaned = reason.orEmpty()
        .filterNot { it.isISOControl() }
        .trim()
        .take(120)
    if (cleaned.isEmpty()) return "Car refused: no reason given"
    val key = cleaned.lowercase().replace('-', '_').replace(' ', '_')
    val plain = when (key) {
        "door_open" -> "a door is open"
        "doors_open" -> "doors are open"
        "trunk_open" -> "the trunk is open"
        "frunk_open" -> "the front trunk is open"
        "not_in_park", "vehicle_not_in_park" -> "the car is not in park"
        "already_locked" -> "the car is already locked"
        "already_unlocked" -> "the car is already unlocked"
        "disconnected", "not_connected" -> "the charging cable is not connected"
        "charging" -> "the car is charging"
        "valet_mode" -> "the car is in valet mode"
        "vehicle_in_motion", "moving" -> "the car is moving"
        else -> cleaned.replace('_', ' ')
    }
    return "Car refused: " + plain
}
