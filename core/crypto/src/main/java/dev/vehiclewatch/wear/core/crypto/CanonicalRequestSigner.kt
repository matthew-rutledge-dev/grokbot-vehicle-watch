package dev.vehiclewatch.wear.core.crypto

/**
 * Signs the v1 canonical request string and encodes the DER ECDSA signature as
 * unpadded base64url for `X-Watch-Signature`.
 */
class CanonicalRequestSigner(
    private val keyManager: WatchKeyManager,
    private val nonceGenerator: NonceGenerator = SecureNonceGenerator(),
) : RequestSigner {
    fun nextNonce(): String = nonceGenerator.nextNonce()

    fun canonicalBytes(
        method: String,
        pathAndQuery: String,
        body: ByteArray,
        timestampEpochSeconds: Long,
        nonce: String,
    ): ByteArray = CanonicalRequest.canonicalBytes(
        method = method,
        pathAndQuery = pathAndQuery,
        body = body,
        timestampEpochSeconds = timestampEpochSeconds,
        nonce = nonce,
    )

    fun signRequest(
        method: String,
        pathAndQuery: String,
        body: ByteArray,
        timestampEpochSeconds: Long,
        nonce: String,
    ): String = sign(
        canonicalBytes(
            method = method,
            pathAndQuery = pathAndQuery,
            body = body,
            timestampEpochSeconds = timestampEpochSeconds,
            nonce = nonce,
        ),
    )

    override fun sign(canonicalBytes: ByteArray): String =
        Base64Url.encode(keyManager.sign(canonicalBytes))
}
