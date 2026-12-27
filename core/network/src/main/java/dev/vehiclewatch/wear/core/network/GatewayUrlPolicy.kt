package dev.vehiclewatch.wear.core.network

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object GatewayUrlPolicy {
    fun requireAllowed(url: String, allowLocalCleartextForTests: Boolean): HttpUrl {
        val parsed = url.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Gateway URL is not a valid HTTP URL.")
        return requireAllowed(parsed, allowLocalCleartextForTests)
    }

    fun isAllowed(url: String, allowLocalCleartextForTests: Boolean = false): Boolean =
        runCatching { requireAllowed(url, allowLocalCleartextForTests) }.isSuccess

    fun requireAllowed(url: HttpUrl, allowLocalCleartextForTests: Boolean): HttpUrl {
        if (url.isHttps) return url
        if (allowLocalCleartextForTests && isLocalTestHost(url.host)) return url
        throw IllegalArgumentException("Gateway requests must use HTTPS.")
    }

    fun isLocalTestHost(host: String): Boolean {
        val normalized = host.lowercase()
        return normalized == "localhost" ||
            normalized == "127.0.0.1" ||
            normalized == "::1" ||
            normalized == "[::1]"
    }
}
