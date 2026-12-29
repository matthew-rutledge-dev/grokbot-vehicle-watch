package dev.vehiclewatch.wear.core.network

import dev.vehiclewatch.wear.core.model.GatewayErrorCode

sealed interface GatewayResult<out T> {
    data class Success<T>(
        val value: T,
        val httpStatus: Int,
        val httpDate: String? = null,
        val serverTime: String? = null,
    ) : GatewayResult<T>

    data class Failure(
        val kind: GatewayFailureKind,
        val message: String,
        val httpStatus: Int? = null,
        val errorCode: GatewayErrorCode? = null,
        val errorWireValue: String? = null,
        val requestId: String? = null,
        val retryAfterSeconds: Long? = null,
        val httpDate: String? = null,
        val serverTime: String? = null,
        val reason: String? = null,
    ) : GatewayResult<Nothing>
}

enum class GatewayFailureKind {
    GATEWAY_ERROR,
    NETWORK,
    TLS,
    HTTP,
    PARSE,
    CLIENT,
}
