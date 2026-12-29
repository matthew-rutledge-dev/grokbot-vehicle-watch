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
            is GatewayResult.Failure -> mapFailure(result)
        }
    }

    suspend fun execute(action: CommandAction, allowWake: Boolean = true): CommandOutcome {
        if (!deviceSecurity.isDeviceSecure()) {
            return CommandOutcome.BlockedWristLockMissing
        }
        if (deviceSecurity.isDeviceLocked()) {
            return CommandOutcome.BlockedWatchLocked
        }
        if (!inFlight.compareAndSet(false, true)) {
            return CommandOutcome.DuplicateIgnored
        }
        return try {
            val gateway = gatewayProvider()
                ?: return CommandOutcome.Failed("Watch is not enrolled.")
            val request = CommandRequest(
                allowWake = allowWake,
                idempotencyKey = uuidFactory(),
            )
            when (val result = gateway.command(action, request)) {
                is GatewayResult.Success -> {
                    val woke = result.value.wokeCar
                    val base = successMessage(action)
                    val message = if (woke) "$base Car was woken." else base
                    CommandOutcome.Success(result.value, message)
                }
                is GatewayResult.Failure -> mapFailure(result)
            }
        } catch (_: DeviceLockedException) {
            CommandOutcome.BlockedWatchLocked
        } catch (_: WatchKeyUnavailableException) {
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

    private suspend fun mapFailure(failure: GatewayResult.Failure): CommandOutcome {
        if (failure.errorCode == GatewayErrorCode.DEVICE_REVOKED || failure.httpStatus == 401) {
            wipeEnrollment()
            return CommandOutcome.Failed(
                message = "This watch was revoked. Pair again to continue.",
                revoked = true,
            )
        }
        val message = when (failure.errorCode) {
            GatewayErrorCode.RATE_LIMITED -> "Too many requests, wait a moment."
            GatewayErrorCode.VEHICLE_ASLEEP -> "Car is asleep. Confirm again to wake and retry."
            GatewayErrorCode.UPSTREAM_ERROR -> "Car or gateway error, try again."
            GatewayErrorCode.COMMAND_NOT_ALLOWED -> "That command is not allowed."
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
        fun isHighRisk(action: CommandAction): Boolean =
            action == CommandAction.UNLOCK || action == CommandAction.TRUNK_TOGGLE

        fun successMessage(action: CommandAction): String = when (action) {
            CommandAction.CLIMATE_ON -> "Climate on."
            CommandAction.CLIMATE_OFF -> "Climate off."
            CommandAction.DEFROST_ON -> "Defrost on."
            CommandAction.DEFROST_OFF -> "Defrost off."
            CommandAction.LOCK -> "Car locked."
            CommandAction.UNLOCK -> "Car unlocked."
            CommandAction.TRUNK_TOGGLE -> "Rear trunk command sent."
        }

        fun statusSummary(status: StatusResponse): String {
            val lock = if (status.locked) "locked" else "unlocked"
            val sleep = if (status.asleep) "asleep" else "awake"
            return "Battery ${status.batteryPct} percent, range ${status.rangeMi} miles, car $lock, $sleep."
        }
    }
}
