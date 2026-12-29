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
    ;

    companion object {
        val ALLOWLIST: Set<String> = entries.map { it.pathSegment }.toSet()

        fun fromPathSegment(value: String): CommandAction? =
            entries.firstOrNull { it.pathSegment == value }
    }
}
