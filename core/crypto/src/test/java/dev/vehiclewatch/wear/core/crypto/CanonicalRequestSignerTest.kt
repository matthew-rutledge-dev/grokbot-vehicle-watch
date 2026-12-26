package dev.vehiclewatch.wear.core.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

class CanonicalRequestSignerTest {
    @Test
    fun signsCanonicalBytesWithDerEcdsaAndUnpaddedBase64Url() {
        val keyManager = JcaWatchKeyManager()
        val signer = CanonicalRequestSigner(keyManager)
        val canonical = CanonicalRequest.canonicalBytes(
            method = "GET",
            pathAndQuery = "/v1/status",
            body = ByteArray(0),
            timestampEpochSeconds = 1_767_000_000L,
            nonce = "unit-test-nonce",
        )

        val signature = signer.sign(canonical)

        assertFalse(signature.contains("="))
        assertFalse(signature.contains("+"))
        assertFalse(signature.contains("/"))
        assertTrue(verifyIndependently(keyManager.publicKeySpkiB64(), canonical, signature))
    }

    @Test
    fun publicKeySpkiB64IsStandardBase64OfSubjectPublicKeyInfo() {
        val keyManager = JcaWatchKeyManager()
        val spki = keyManager.publicKeySpkiB64()
        val decoded = Base64.getDecoder().decode(spki)
        val restored = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(decoded))

        assertEquals(keyManager.keyPair.public, restored)
        assertTrue(spki.endsWith("=") || decoded.isNotEmpty())
    }

    @Test
    fun nonceIsAtLeastSixteenRandomBytesEncodedAsBase64Url() {
        val generator = SecureNonceGenerator()
        val first = generator.nextNonce()
        val second = generator.nextNonce()
        assertTrue(first != second)
        assertFalse(first.contains("="))
        assertTrue(Base64Url.decode(first).size >= 16)
    }

    private fun verifyIndependently(
        publicKeySpkiB64: String,
        data: ByteArray,
        signatureB64Url: String,
    ): Boolean {
        val publicKey = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.getDecoder().decode(publicKeySpkiB64)),
        )
        return Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey)
            update(data)
            verify(Base64Url.decode(signatureB64Url))
        }
    }
}
