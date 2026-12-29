package dev.vehiclewatch.wear.feature.dashboard

import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.ProximityState

enum class DashboardSection(val key: String, val title: String, val actions: List<DashboardAction>) {
    SECURITY(
        "section-security",
        "Security",
        listOf(
            DashboardAction.LOCK,
            DashboardAction.UNLOCK,
            DashboardAction.SENTRY_ON,
            DashboardAction.SENTRY_OFF,
        ),
    ),
    ACCESS(
        "section-access",
        "Access",
        listOf(
            DashboardAction.REAR_TRUNK,
            DashboardAction.FRUNK,
            DashboardAction.GARAGE,
            DashboardAction.CHARGE_PORT_OPEN,
            DashboardAction.CHARGE_PORT_CLOSE,
        ),
    ),
    CLIMATE(
        "section-climate",
        "Climate",
        listOf(
            DashboardAction.CLIMATE,
            DashboardAction.DEFROST,
            DashboardAction.SEAT_HEAT,
            DashboardAction.STEERING_HEAT_ON,
            DashboardAction.STEERING_HEAT_OFF,
            DashboardAction.PET_MODE_ON,
            DashboardAction.PET_MODE_OFF,
            DashboardAction.BIOWEAPON_MODE_ON,
            DashboardAction.BIOWEAPON_MODE_OFF,
            DashboardAction.WINDOWS_VENT,
            DashboardAction.WINDOWS_CLOSE,
        ),
    ),
    CHARGING(
        "section-charging",
        "Charging",
        listOf(DashboardAction.CHARGE_START, DashboardAction.CHARGE_STOP),
    ),
    FIND_CAR(
        "section-find-car",
        "Find car",
        listOf(DashboardAction.FLASH_LIGHTS, DashboardAction.HONK),
    ),
    ;
}

/** Proximity and manual layout selection change order only; every control remains available. */
object DashboardSections {
    val ALL: List<DashboardSection> = DashboardSection.entries.toList()

    private val NEAR = listOf(
        DashboardSection.SECURITY,
        DashboardSection.ACCESS,
        DashboardSection.CLIMATE,
        DashboardSection.CHARGING,
        DashboardSection.FIND_CAR,
    )
    private val AWAY = listOf(
        DashboardSection.CLIMATE,
        DashboardSection.CHARGING,
        DashboardSection.ACCESS,
        DashboardSection.SECURITY,
        DashboardSection.FIND_CAR,
    )

    val ALL_ACTIONS: List<DashboardAction> =
        ALL.flatMap { it.actions } + listOf(DashboardAction.VOICE, DashboardAction.SETTINGS)

    private val ORDERED_SECTIONS: Map<Boolean, List<DashboardSection>> =
        listOf(false, true).associateWith { near ->
            val order = if (near) NEAR else AWAY
            ALL.sortedBy { order.indexOf(it) }
        }

    fun forLayout(layout: ProximityState): List<DashboardSection> =
        ORDERED_SECTIONS.getValue(layout == ProximityState.NEAR)

    private val ORDERED_ACTIONS: Map<ProximityState, List<DashboardAction>> =
        ProximityState.entries.associateWith { layout ->
            val sections = forLayout(layout)
            ALL_ACTIONS.sortedBy { action ->
                val orderedSections = sections.flatMap { it.actions }
                val index = orderedSections.indexOf(action)
                if (index >= 0) index else orderedSections.size + ALL_ACTIONS.indexOf(action)
            }
        }

    fun actionsFor(layout: ProximityState): List<DashboardAction> =
        ORDERED_ACTIONS.getValue(layout)
}

internal fun dashboardActionFor(action: CommandAction): DashboardAction = when (action) {
    CommandAction.LOCK -> DashboardAction.LOCK
    CommandAction.UNLOCK -> DashboardAction.UNLOCK
    CommandAction.TRUNK_TOGGLE -> DashboardAction.REAR_TRUNK
    CommandAction.FRUNK_OPEN -> DashboardAction.FRUNK
    CommandAction.GARAGE_HOMELINK -> DashboardAction.GARAGE
    CommandAction.CLIMATE_ON, CommandAction.CLIMATE_OFF -> DashboardAction.CLIMATE
    CommandAction.DEFROST_ON, CommandAction.DEFROST_OFF -> DashboardAction.DEFROST
    CommandAction.FLASH_LIGHTS -> DashboardAction.FLASH_LIGHTS
    CommandAction.HONK_HORN -> DashboardAction.HONK
    CommandAction.CHARGE_PORT_OPEN -> DashboardAction.CHARGE_PORT_OPEN
    CommandAction.CHARGE_PORT_CLOSE -> DashboardAction.CHARGE_PORT_CLOSE
    CommandAction.CHARGE_START -> DashboardAction.CHARGE_START
    CommandAction.CHARGE_STOP -> DashboardAction.CHARGE_STOP
    CommandAction.SENTRY_ON -> DashboardAction.SENTRY_ON
    CommandAction.SENTRY_OFF -> DashboardAction.SENTRY_OFF
    CommandAction.WINDOWS_VENT -> DashboardAction.WINDOWS_VENT
    CommandAction.WINDOWS_CLOSE -> DashboardAction.WINDOWS_CLOSE
    CommandAction.SEAT_HEAT_DRIVER -> DashboardAction.SEAT_HEAT
    CommandAction.STEERING_WHEEL_HEAT_ON -> DashboardAction.STEERING_HEAT_ON
    CommandAction.STEERING_WHEEL_HEAT_OFF -> DashboardAction.STEERING_HEAT_OFF
    CommandAction.PET_MODE_ON -> DashboardAction.PET_MODE_ON
    CommandAction.PET_MODE_OFF -> DashboardAction.PET_MODE_OFF
    CommandAction.BIOWEAPON_MODE_ON -> DashboardAction.BIOWEAPON_MODE_ON
    CommandAction.BIOWEAPON_MODE_OFF -> DashboardAction.BIOWEAPON_MODE_OFF
}
