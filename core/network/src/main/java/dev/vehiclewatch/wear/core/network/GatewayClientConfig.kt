package dev.vehiclewatch.wear.core.network

data class GatewayClientConfig(
    val baseUrl: String,
    val connectTimeoutMs: Long = 10_000,
    val readTimeoutMs: Long = 15_000,
)
