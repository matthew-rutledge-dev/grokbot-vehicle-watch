package dev.vehiclewatch.wear.core.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.security.keystore.UserNotAuthenticatedException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * Android Keystore ECDSA P-256 key manager.
 *
 * StrongBox is preferred and TEE is used when StrongBox is unavailable.
 * [KeyGenParameterSpec.Builder.setUnlockedDeviceRequired] binds use of the key
 * to an unlocked watch. Per-use user authentication is intentionally omitted so
 * Wear OS does not prompt for the PIN on every request.
 */
class AndroidKeyStoreWatchKeyManager(
    private val deviceSecurity: DeviceSecurity,
    override val alias: String = WatchKeyManager.DEFAULT_ALIAS,
) : WatchKeyManager {

    override fun hasKey(): Boolean {
        val keyStore = loadKeyStore()
        return keyStore.containsAlias(alias)
    }

    override fun generateKey(attestationChallenge: ByteArray?) {
        if (!deviceSecurity.isDeviceSecure()) {
            throw DeviceNotSecureException()
        }
        if (hasKey()) return
        try {
            generateInternal(strongBox = true, attestationChallenge)
        } catch (_: StrongBoxUnavailableException) {
            generateInternal(strongBox = false, attestationChallenge)
        }
    }

    override fun publicKeySpkiB64(): String {
        val certificate = loadKeyStore().getCertificate(alias)
            ?: throw WatchKeyUnavailableException("Watch signing key is missing.")
        return Base64.getEncoder().encodeToString(certificate.publicKey.encoded)
    }

    override fun keyAttestationChainB64(): List<String>? {
        val chain = loadKeyStore().getCertificateChain(alias) ?: return null
        if (chain.isEmpty()) return null
        return chain.map { certificate ->
            Base64.getEncoder().encodeToString(certificate.encoded)
        }
    }

    override fun sign(data: ByteArray): ByteArray {
        if (deviceSecurity.isDeviceLocked()) {
            throw DeviceLockedException()
        }
        val privateKey = loadKeyStore().getKey(alias, null) as? PrivateKey
            ?: throw WatchKeyUnavailableException("Watch signing key is missing.")
        return try {
            Signature.getInstance(SIGNATURE_ALGORITHM).run {
                initSign(privateKey)
                update(data)
                sign()
            }
        } catch (e: UserNotAuthenticatedException) {
            throw DeviceLockedException().apply { initCause(e) }
        } catch (e: KeyPermanentlyInvalidatedException) {
            deleteKey()
            throw WatchKeyUnavailableException(
                "Watch signing key was invalidated. Pair the watch again.",
                e,
            )
        }
    }

    override fun deleteKey() {
        val keyStore = loadKeyStore()
        if (keyStore.containsAlias(alias)) {
            keyStore.deleteEntry(alias)
        }
    }

    private fun generateInternal(strongBox: Boolean, attestationChallenge: ByteArray?) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUnlockedDeviceRequired(true)
            .apply {
                if (strongBox) setIsStrongBoxBacked(true)
                if (attestationChallenge != null) setAttestationChallenge(attestationChallenge)
            }
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
            .apply { initialize(spec) }
            .generateKeyPair()
    }

    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val SIGNATURE_ALGORITHM = "SHA256withECDSA"
    }
}
