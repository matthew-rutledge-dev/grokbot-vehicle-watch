package dev.vehiclewatch.wear.core.model

/**
 * v1 command allowlist for `POST /v1/commands/{action}`.
 * Any other action is rejected by the gateway as `command_not_allowed`.
 */
enum class CommandAction(val pathSegment: String) {
    CLIMATE_ON("climate_on"),
    CLIMATE_OFF("climate_off"),
    DEFROST_ON("defrost_on"),
    DEFROST_OFF("defrost_off"),
    LOCK("lock"),
    UNLOCK("unlock"),
    TRUNK_TOGGLE("trunk_toggle"),
    FRUNK_OPEN("frunk_open"),
    GARAGE_HOMELINK("garage_homelink"),
    FLASH_LIGHTS("flash_lights"),
    HONK_HORN("honk_horn"),
    CHARGE_PORT_OPEN("charge_port_open"),
    CHARGE_PORT_CLOSE("charge_port_close"),
    CHARGE_START("charge_start"),
    CHARGE_STOP("charge_stop"),
    SENTRY_ON("sentry_on"),
    SENTRY_OFF("sentry_off"),
    WINDOWS_VENT("windows_vent"),
    WINDOWS_CLOSE("windows_close"),
    SEAT_HEAT_DRIVER("seat_heat_driver"),
    STEERING_WHEEL_HEAT_ON("steering_wheel_heat_on"),
    STEERING_WHEEL_HEAT_OFF("steering_wheel_heat_off"),
    PET_MODE_ON("pet_mode_on"),
    PET_MODE_OFF("pet_mode_off"),
    BIOWEAPON_MODE_ON("bioweapon_mode_on"),
    BIOWEAPON_MODE_OFF("bioweapon_mode_off"),
    ;

    companion object {
        val ALLOWLIST: Set<String> = entries.map { it.pathSegment }.toSet()

        fun fromPathSegment(value: String): CommandAction? =
            entries.firstOrNull { it.pathSegment == value }
    }
}
