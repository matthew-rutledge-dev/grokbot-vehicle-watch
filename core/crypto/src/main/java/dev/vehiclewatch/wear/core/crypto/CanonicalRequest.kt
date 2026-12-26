package dev.vehiclewatch.wear.core.crypto

import java.security.MessageDigest

/**
 * Builds the UTF-8 canonical string signed for every authenticated gateway call.
 *
 * Format (no trailing newline):
 * ```
 * <METHOD_UPPER>
 * <PATH_AND_QUERY>
 * <SHA256_HEX_LOWER_OF_RAW_BODY>
 * <X-Watch-Timestamp>
 * <X-Watch-Nonce>
 * ```
 */
object CanonicalRequest {
    const val EMPTY_BODY_SHA256_HEX =
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    fun bodySha256Hex(body: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(body)
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    fun canonicalString(
        method: String,
        pathAndQuery: String,
        body: ByteArray,
        timestampEpochSeconds: Long,
        nonce: String,
    ): String = listOf(
        method.uppercase(),
        pathAndQuery,
        bodySha256Hex(body),
        timestampEpochSeconds.toString(),
        nonce,
    ).joinToString("\n")

    fun canonicalBytes(
        method: String,
        pathAndQuery: String,
        body: ByteArray,
        timestampEpochSeconds: Long,
        nonce: String,
    ): ByteArray = canonicalString(
        method = method,
        pathAndQuery = pathAndQuery,
        body = body,
        timestampEpochSeconds = timestampEpochSeconds,
        nonce = nonce,
    ).toByteArray(Charsets.UTF_8)
}
