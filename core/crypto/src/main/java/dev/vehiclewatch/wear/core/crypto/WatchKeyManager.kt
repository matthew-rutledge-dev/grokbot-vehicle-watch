package dev.vehiclewatch.wear.core.crypto

/**
 * Non-exportable ECDSA P-256 signing key used for gateway request authentication.
 * Private key material never leaves the backing store.
 */
interface WatchKeyManager {
    val alias: String
        get() = DEFAULT_ALIAS

    fun hasKey(): Boolean

    /**
     * Creates the signing key if needed. Refuses enrollment when the watch has no
     * secure lock, because wrist-lock cannot protect the key otherwise.
     */
    fun generateKey(attestationChallenge: ByteArray? = null)

    /** Standard Base64 (with padding) of the SubjectPublicKeyInfo DER. */
    fun publicKeySpkiB64(): String

    /**
     * Optional Base64-encoded X.509 DER certificates, leaf first, when the
     * backing store provides an attestation chain.
     */
    fun keyAttestationChainB64(): List<String>?

    /** Raw ASN.1 DER `SHA256withECDSA` signature over [data]. */
    fun sign(data: ByteArray): ByteArray

    fun deleteKey()

    companion object {
        const val DEFAULT_ALIAS = "vehicle_watch_signing_key_v1"
    }
}
