package dev.vehiclewatch.wear.core.network

data class GatewayClientConfig(
    val baseUrl: String,
    val connectTimeoutMs: Long = 10_000,
    val readTimeoutMs: Long = 15_000,
    /**
     * Production builds keep this false. Unit tests may enable it so MockWebServer
     * can bind to localhost over HTTP without weakening HTTPS for real gateways.
     */
    val allowLocalCleartextForTests: Boolean = false,
)
