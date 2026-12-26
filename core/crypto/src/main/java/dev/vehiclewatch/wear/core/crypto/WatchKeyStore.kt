package dev.vehiclewatch.wear.core.crypto

/** Non-exportable ECDSA P-256 key held only in Android Keystore. */
interface WatchKeyStore {
    val alias: String
        get() = DEFAULT_ALIAS

    fun hasKey(): Boolean
    fun publicKeySpkiBase64(): String

    companion object {
        const val DEFAULT_ALIAS = "vehicle_watch_signing_key_v1"
    }
}

class UnimplementedWatchKeyStore : WatchKeyStore {
    override fun hasKey(): Boolean = false

    override fun publicKeySpkiBase64(): String {
        throw UnsupportedOperationException("Android Keystore key generation is not implemented in the scaffold.")
    }
}
