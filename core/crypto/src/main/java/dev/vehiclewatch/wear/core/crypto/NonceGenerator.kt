package dev.vehiclewatch.wear.core.crypto

import java.security.SecureRandom

fun interface NonceGenerator {
    fun nextNonce(): String
}

/** 16 cryptographically random bytes encoded as unpadded base64url. */
class SecureNonceGenerator(
    private val random: SecureRandom = SecureRandom(),
) : NonceGenerator {
    override fun nextNonce(): String {
        val bytes = ByteArray(NONCE_BYTES)
        random.nextBytes(bytes)
        return Base64Url.encode(bytes)
    }

    companion object {
        const val NONCE_BYTES = 16
    }
}
