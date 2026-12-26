package dev.vehiclewatch.wear.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class CommandRequest(
    @SerialName("allow_wake") val allowWake: Boolean = true,
    @SerialName("idempotency_key") val idempotencyKey: String,
    /** Optional cabin setpoint for [CommandAction.CLIMATE_ON]. Gateway clamps to 15.0–28.0 °C. */
    @SerialName("temp_c") val tempC: Double? = null,
)

@Serializable
data class CommandResponse(
    val ok: Boolean,
    val action: String,
    @SerialName("request_id") val requestId: String,
    @SerialName("woke_car") val wokeCar: Boolean,
    @SerialName("executed_at") val executedAt: String,
)
