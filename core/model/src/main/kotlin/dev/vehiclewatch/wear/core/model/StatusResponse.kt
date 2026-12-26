package dev.vehiclewatch.wear.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Cached vehicle status from `GET /v1/status`. The gateway never wakes the car for this call. */
@Serializable
data class StatusResponse(
    val ok: Boolean,
    val asleep: Boolean,
    @SerialName("updated_at") val updatedAt: String,
    @SerialName("stale_seconds") val staleSeconds: Int,
    @SerialName("battery_pct") val batteryPct: Int,
    @SerialName("range_mi") val rangeMi: Int,
    @SerialName("charging_state") val chargingState: String,
    val locked: Boolean,
    @SerialName("climate_on") val climateOn: Boolean,
    @SerialName("inside_temp_c") val insideTempC: Double,
    @SerialName("outside_temp_c") val outsideTempC: Double,
    @SerialName("defrost_on") val defrostOn: Boolean,
    @SerialName("sentry_on") val sentryOn: Boolean,
    @SerialName("trunk_open") val trunkOpen: Boolean,
    @SerialName("frunk_open") val frunkOpen: Boolean,
)
