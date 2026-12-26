package dev.vehiclewatch.wear.core.crypto

/**
 * Compatibility facade over [WatchKeyManager] for callers that only need
 * enrollment public-key export.
 */
interface WatchKeyStore {
    val alias: String
        get() = DEFAULT_ALIAS

    fun hasKey(): Boolean
    fun publicKeySpkiBase64(): String

    companion object {
        const val DEFAULT_ALIAS = WatchKeyManager.DEFAULT_ALIAS
    }
}

class WatchKeyStoreAdapter(
    private val keyManager: WatchKeyManager,
) : WatchKeyStore {
    override val alias: String
        get() = keyManager.alias

    override fun hasKey(): Boolean = keyManager.hasKey()

    override fun publicKeySpkiBase64(): String = keyManager.publicKeySpkiB64()
}
