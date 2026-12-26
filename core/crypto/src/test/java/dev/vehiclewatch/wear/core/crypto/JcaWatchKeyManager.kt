package dev.vehiclewatch.wear.core.crypto

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** In-memory ECDSA P-256 key used only by JVM unit tests. */
class JcaWatchKeyManager(
    val keyPair: KeyPair = generateP256(),
) : WatchKeyManager {
    private var present: Boolean = true

    override fun hasKey(): Boolean = present

    override fun generateKey(attestationChallenge: ByteArray?) {
        present = true
    }

    override fun publicKeySpkiB64(): String =
        Base64.getEncoder().encodeToString(keyPair.public.encoded)

    override fun keyAttestationChainB64(): List<String>? = null

    override fun sign(data: ByteArray): ByteArray {
        check(present) { "Test key has been deleted." }
        return Signature.getInstance("SHA256withECDSA").run {
            initSign(keyPair.private)
            update(data)
            sign()
        }
    }

    override fun deleteKey() {
        present = false
    }

    companion object {
        fun generateP256(): KeyPair =
            KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
    }
}
