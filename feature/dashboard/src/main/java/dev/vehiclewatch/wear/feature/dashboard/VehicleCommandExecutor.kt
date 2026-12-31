package dev.vehiclewatch.wear.feature.dashboard

import dev.vehiclewatch.wear.core.crypto.DeviceLockedException
import dev.vehiclewatch.wear.core.crypto.DeviceSecurity
import dev.vehiclewatch.wear.core.crypto.WatchKeyManager
import dev.vehiclewatch.wear.core.crypto.WatchKeyUnavailableException
import dev.vehiclewatch.wear.core.data.EnrollmentStore
import dev.vehiclewatch.wear.core.data.StatusCache
import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.CommandRequest
import dev.vehiclewatch.wear.core.model.CommandResponse
import dev.vehiclewatch.wear.core.model.GatewayErrorCode
import dev.vehiclewatch.wear.core.model.SeatHeatLevel
import dev.vehiclewatch.wear.core.model.StatusResponse
import dev.vehiclewatch.wear.core.network.GatewayApi
import dev.vehiclewatch.wear.core.network.GatewayFailureKind
import dev.vehiclewatch.wear.core.network.GatewayResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

sealed interface CommandOutcome {
    data class Success(val response: CommandResponse, val message: String) : CommandOutcome
    data class StatusSuccess(val status: StatusResponse, val message: String) : CommandOutcome
    data class Failed(
        val message: String,
        val revoked: Boolean = false,
        val asleep: Boolean = false,
        val wokeCar: Boolean = false,
    ) : CommandOutcome
    data object BlockedWatchLocked : CommandOutcome
    data object BlockedWristLockMissing : CommandOutcome
    data object DuplicateIgnored : CommandOutcome
}

/**
 * Shared signed command / cached-status path used by dashboard and voice.
 * Glance status uses `GET /v1/status` only and never sends a wake command.
 */
class VehicleCommandExecutor(
    private val deviceSecurity: DeviceSecurity,
    private val keyManager: WatchKeyManager,
    private val enrollmentStore: EnrollmentStore,
    private val statusCache: StatusCache,
    private val gatewayProvider: suspend () -> GatewayApi?,
    private val wipeLocalEnrollment: suspend () -> Unit,
    private val uuidFactory: () -> String = { UUID.randomUUID().toString() },
    private val keystoreDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val inFlight = AtomicBoolean(false)

    fun isInFlight(): Boolean = inFlight.get()

    suspend fun refreshCachedStatus(): CommandOutcome {
        val gateway = gatewayProvider()
            ?: return CommandOutcome.Failed("Watch is not enrolled.")
        return when (val result = gateway.status()) {
            is GatewayResult.Success -> {
                statusCache.write(result.value)
                CommandOutcome.StatusSuccess(result.value, statusSummary(result.value))
            }
            is GatewayResult.Failure -> mapFailure(result, action = null)
        }
    }

    suspend fun execute(
        action: CommandAction,
        allowWake: Boolean = true,
        level: Int? = null,
    ): CommandOutcome {
        if (!deviceSecurity.isDeviceSecure()) {
            VehicleWatchLog.info("guard_blocked action=${action.pathSegment} reason=wrist_lock_missing")
            return CommandOutcome.BlockedWristLockMissing
        }
        if (deviceSecurity.isDeviceLocked()) {
            VehicleWatchLog.info("guard_blocked action=${action.pathSegment} reason=watch_locked")
            return CommandOutcome.BlockedWatchLocked
        }
        if (!inFlight.compareAndSet(false, true)) {
            VehicleWatchLog.info("guard_blocked action=${action.pathSegment} reason=busy")
            return CommandOutcome.DuplicateIgnored
        }
        return try {
            val gateway = gatewayProvider()
            if (gateway == null) {
                VehicleWatchLog.info("guard_blocked action=${action.pathSegment} reason=not_enrolled")
                return CommandOutcome.Failed("Watch is not enrolled.")
            }
            val request = CommandRequest(
                allowWake = allowWake,
                idempotencyKey = uuidFactory(),
                level = level,
            )
            VehicleWatchLog.info("command_sending action=${action.pathSegment}")
            when (val result = gateway.command(action, request)) {
                is GatewayResult.Success -> {
                    VehicleWatchLog.info(
                        "command_sent action=${action.pathSegment} request_id=${result.value.requestId} " +
                            "status=ok woke_car=${result.value.wokeCar}",
                    )
                    val woke = result.value.wokeCar
                    val seat = SeatHeatLevel.fromWireValue(level)
                    val base = if (action == CommandAction.SEAT_HEAT_DRIVER && seat != null) {
                        "Seat heat " + seat.label.lowercase() + "."
                    } else {
                        successMessage(action)
                    }
                    val message = if (woke) "$base Car was woken." else base
                    CommandOutcome.Success(result.value, message)
                }
                is GatewayResult.Failure -> {
                    VehicleWatchLog.info(
                        "command_result action=${action.pathSegment} status=error " +
                            "kind=${result.kind.name.lowercase()} " +
                            "error_code=${result.errorCode?.wireValue ?: "none"} " +
                            "http=${result.httpStatus ?: 0}",
                    )
                    mapFailure(result, action = action, level = level)
                }
            }
        } catch (_: DeviceLockedException) {
            VehicleWatchLog.info("guard_blocked action=${action.pathSegment} reason=device_locked_exception")
            CommandOutcome.BlockedWatchLocked
        } catch (_: WatchKeyUnavailableException) {
            VehicleWatchLog.info("command_result action=${action.pathSegment} status=error error_code=key_unavailable")
            wipeEnrollment()
            CommandOutcome.Failed(
                message = "Watch signing key is unavailable. Pair again.",
                revoked = true,
            )
        } finally {
            inFlight.set(false)
        }
    }

    suspend fun wipeEnrollment() {
        withContext(keystoreDispatcher) { keyManager.deleteKey() }
        wipeLocalEnrollment()
        enrollmentStore.clear()
        statusCache.clear()
    }

    private suspend fun mapFailure(
        failure: GatewayResult.Failure,
        action: CommandAction?,
        level: Int? = null,
    ): CommandOutcome {
        if (failure.errorCode == GatewayErrorCode.DEVICE_REVOKED || failure.httpStatus == 401) {
            wipeEnrollment()
            return CommandOutcome.Failed(
                message = "This watch was revoked. Pair again to continue.",
                revoked = true,
            )
        }
        if (
            failure.errorCode == GatewayErrorCode.VEHICLE_REFUSED ||
            failure.errorWireValue == GatewayErrorCode.VEHICLE_REFUSED.wireValue
        ) {
            return CommandOutcome.Failed(
                message = refusedMessage(failure, action, level),
            )
        }
        if (action == CommandAction.GARAGE_HOMELINK) {
            when (failure.errorCode) {
                GatewayErrorCode.HOMELINK_UNAVAILABLE -> return CommandOutcome.Failed(
                    message = "HomeLink isn't available right now.",
                )
                GatewayErrorCode.VEHICLE_ASLEEP -> return CommandOutcome.Failed(
                    message = "Car is asleep.",
                    asleep = true,
                )
                GatewayErrorCode.UPSTREAM_ERROR -> return CommandOutcome.Failed(
                    message = "Car must be home and awake for HomeLink.",
                )
                else -> Unit
            }
        }
        if (
            action == CommandAction.FRUNK_OPEN &&
            (failure.errorCode == GatewayErrorCode.COMMAND_NOT_ALLOWED || failure.httpStatus == 403)
        ) {
            return CommandOutcome.Failed(
                message = "Frunk isn't enabled on the gateway yet.",
            )
        }
        if (
            (action in ADDITIONAL_CONTROLS) &&
            (failure.errorCode == GatewayErrorCode.COMMAND_NOT_ALLOWED || failure.httpStatus == 403)
        ) {
            return CommandOutcome.Failed(message = "Not enabled on the server yet")
        }
        if (action == CommandAction.FRUNK_OPEN) {
            when {
                failure.httpStatus == 409 && failure.errorCode == GatewayErrorCode.FRUNK_UNAVAILABLE ->
                    return CommandOutcome.Failed(message = "Frunk isn't available right now.")
                failure.httpStatus == 409 && failure.errorCode == GatewayErrorCode.VEHICLE_ASLEEP ->
                    return CommandOutcome.Failed(message = "Car is asleep.", asleep = true)
                failure.httpStatus == 502 && failure.errorCode == GatewayErrorCode.UPSTREAM_ERROR ->
                    return CommandOutcome.Failed(message = "Couldn't reach the car.")
            }
        }
        val unavailable = failure.errorCode?.unavailableMessage
        if (unavailable != null) return CommandOutcome.Failed(message = unavailable)
        if (action != null && failure.httpStatus != null) {
            val newControl = action in ADDITIONAL_CONTROLS
            if (newControl) {
                if (
                    action == CommandAction.SEAT_HEAT_DRIVER &&
                    failure.httpStatus == 400 &&
                    failure.errorCode in setOf(
                        GatewayErrorCode.UPSTREAM_ERROR,
                        GatewayErrorCode.INVALID_REQUEST,
                    )
                ) {
                    return CommandOutcome.Failed(message = "Invalid seat heat level.")
                }
                when (failure.errorCode) {
                    GatewayErrorCode.VEHICLE_ASLEEP ->
                        return CommandOutcome.Failed(message = "Car is asleep.", asleep = true)
                    GatewayErrorCode.UPSTREAM_ERROR ->
                        return CommandOutcome.Failed(message = "Couldn't reach the car. Try again.")
                    else -> Unit
                }
            }
        }
        val message = when (failure.errorCode) {
            GatewayErrorCode.RATE_LIMITED -> "Too many requests, wait a moment."
            GatewayErrorCode.VEHICLE_ASLEEP -> "Car is asleep. Confirm again to wake and retry."
            GatewayErrorCode.HOMELINK_UNAVAILABLE -> "HomeLink isn't available right now."
            GatewayErrorCode.FRUNK_UNAVAILABLE -> "Frunk isn't available right now."
            GatewayErrorCode.UPSTREAM_ERROR -> "Car or gateway error, try again."
            GatewayErrorCode.COMMAND_NOT_ALLOWED -> "That command is not allowed."
            GatewayErrorCode.VEHICLE_REFUSED -> refusedMessage(failure, action, level)
            else -> when (failure.kind) {
                GatewayFailureKind.NETWORK, GatewayFailureKind.TLS ->
                    "Network error while contacting the gateway."
                else -> failure.message.ifBlank { "Command failed. Try again." }
            }
        }
        return CommandOutcome.Failed(
            message = message,
            asleep = failure.errorCode == GatewayErrorCode.VEHICLE_ASLEEP,
        )
    }

    companion object {
        const val TURN_CLIMATE_ON_FIRST = "Turn climate on first."

        /**
         * Seat heat (levels 1-3) and steering wheel heat on need cabin climate running.
         * Turning them off (steering wheel heat off, seat level 0) does not.
         */
        internal fun refusedMessage(
            failure: GatewayResult.Failure,
            action: CommandAction?,
            level: Int?,
        ): String {
            val reason = failure.reason.orEmpty()
                .filterNot { it.isISOControl() }
                .trim()
                .lowercase()
                .replace('-', '_')
                .replace(' ', '_')
            val needsClimate = action == CommandAction.STEERING_WHEEL_HEAT_ON ||
                (action == CommandAction.SEAT_HEAT_DRIVER && level != SeatHeatLevel.OFF.wireValue)
            if (reason == "climate_off" && needsClimate) return TURN_CLIMATE_ON_FIRST
            return dev.vehiclewatch.wear.core.model.vehicleRefusedMessage(failure.reason)
        }

        private val ADDITIONAL_CONTROLS = setOf(
            CommandAction.FLASH_LIGHTS,
            CommandAction.HONK_HORN,
            CommandAction.CHARGE_PORT_OPEN,
            CommandAction.CHARGE_PORT_CLOSE,
            CommandAction.CHARGE_START,
            CommandAction.CHARGE_STOP,
            CommandAction.SENTRY_ON,
            CommandAction.SENTRY_OFF,
            CommandAction.WINDOWS_VENT,
            CommandAction.WINDOWS_CLOSE,
            CommandAction.SEAT_HEAT_DRIVER,
            CommandAction.STEERING_WHEEL_HEAT_ON,
            CommandAction.STEERING_WHEEL_HEAT_OFF,
            CommandAction.PET_MODE_ON,
            CommandAction.PET_MODE_OFF,
            CommandAction.BIOWEAPON_MODE_ON,
            CommandAction.BIOWEAPON_MODE_OFF,
        )

        fun isHighRisk(action: CommandAction): Boolean =
            action == CommandAction.UNLOCK ||
                action == CommandAction.TRUNK_TOGGLE ||
                action == CommandAction.FRUNK_OPEN ||
                action == CommandAction.GARAGE_HOMELINK ||
                action == CommandAction.SENTRY_OFF ||
                action == CommandAction.WINDOWS_VENT ||
                action == CommandAction.CHARGE_PORT_OPEN ||
                action == CommandAction.HONK_HORN ||
                action == CommandAction.PET_MODE_OFF

        fun successMessage(action: CommandAction): String = when (action) {
            CommandAction.CLIMATE_ON -> "Climate on."
            CommandAction.CLIMATE_OFF -> "Climate off."
            CommandAction.DEFROST_ON -> "Defrost on."
            CommandAction.DEFROST_OFF -> "Defrost off."
            CommandAction.LOCK -> "Car locked."
            CommandAction.UNLOCK -> "Car unlocked."
            CommandAction.TRUNK_TOGGLE -> "Rear trunk command sent."
            CommandAction.FRUNK_OPEN -> "Frunk open command sent."
            CommandAction.GARAGE_HOMELINK -> "Garage HomeLink triggered."
            CommandAction.FLASH_LIGHTS -> "Lights flashed."
            CommandAction.HONK_HORN -> "Horn honked."
            CommandAction.CHARGE_PORT_OPEN -> "Charge port open command sent."
            CommandAction.CHARGE_PORT_CLOSE -> "Charge port close command sent."
            CommandAction.CHARGE_START -> "Start charging command sent."
            CommandAction.CHARGE_STOP -> "Stop charging command sent."
            CommandAction.SENTRY_ON -> "Sentry mode on."
            CommandAction.SENTRY_OFF -> "Sentry mode off."
            CommandAction.WINDOWS_VENT -> "Vent windows command sent."
            CommandAction.WINDOWS_CLOSE -> "Close windows command sent."
            CommandAction.SEAT_HEAT_DRIVER -> "Seat heat command sent."
            CommandAction.STEERING_WHEEL_HEAT_ON -> "Steering wheel heat on."
            CommandAction.STEERING_WHEEL_HEAT_OFF -> "Steering wheel heat off."
            CommandAction.PET_MODE_ON -> "Pet Mode on."
            CommandAction.PET_MODE_OFF -> "Pet Mode off."
            CommandAction.BIOWEAPON_MODE_ON -> "Bioweapon Defense Mode on."
            CommandAction.BIOWEAPON_MODE_OFF -> "Bioweapon Defense Mode off."
        }

        fun statusSummary(status: StatusResponse): String {
            val lock = if (status.locked) "locked" else "unlocked"
            val sleep = if (status.asleep) "asleep" else "awake"
            return "Battery ${status.batteryPct} percent, range ${status.rangeMi} miles, car $lock, $sleep."
        }
    }
}
