package dev.vehiclewatch.wear.core.crypto

/**
 * Builds the UTF-8 canonical string signed for every authenticated gateway call.
 * Full Keystore signing lands in the crypto-signing PR.
 */
object CanonicalRequest {
    const val EMPTY_BODY_SHA256_HEX =
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    fun bodySha256Hex(body: ByteArray): String {
        if (body.isEmpty()) return EMPTY_BODY_SHA256_HEX
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(body)
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    fun canonicalBytes(
        method: String,
        pathAndQuery: String,
        body: ByteArray,
        timestampEpochSeconds: Long,
        nonce: String,
    ): ByteArray {
        val canonical = listOf(
            method.uppercase(),
            pathAndQuery,
            bodySha256Hex(body),
            timestampEpochSeconds.toString(),
            nonce,
        ).joinToString("\n")
        return canonical.toByteArray(Charsets.UTF_8)
    }
}
