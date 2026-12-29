package dev.vehiclewatch.wear.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class GatewayErrorResponse(
    val ok: Boolean,
    val error: String,
    val message: String,
    @SerialName("request_id") val requestId: String? = null,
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
    UPSTREAM_ERROR("upstream_error"),
    ;

    companion object {
        fun fromWireValue(value: String): GatewayErrorCode? =
            entries.firstOrNull { it.wireValue == value }
    }
}
