package dev.vehiclewatch.wear.core.crypto

import java.util.Base64

/** Base64url encoding without padding, matching `X-Watch-Signature`. */
object Base64Url {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun encode(bytes: ByteArray): String = encoder.encodeToString(bytes)

    fun decode(value: String): ByteArray = decoder.decode(value)
}
