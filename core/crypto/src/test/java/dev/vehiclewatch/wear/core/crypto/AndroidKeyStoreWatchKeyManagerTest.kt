package dev.vehiclewatch.wear.core.crypto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyFactory
import java.security.KeyStore
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidKeyStoreWatchKeyManagerTest {
    @Test
    fun refusesKeyGenerationWhenWatchLockIsNotSet() {
        val manager = AndroidKeyStoreWatchKeyManager(
            deviceSecurity = FakeDeviceSecurity(secure = false, locked = false),
            alias = "vehicle_watch_signing_key_insecure",
        )
        try {
            manager.generateKey()
            fail("Expected DeviceNotSecureException")
        } catch (_: DeviceNotSecureException) {
            // Wrist-lock precondition is enforced before any Keystore access.
        }
    }

    @Test
    fun generatesSignsExportsAndDeletesWhenDeviceIsSecure() {
        assumeTrue(
            "Android Keystore is unavailable in this Robolectric runtime",
            androidKeyStoreAvailable(),
        )
        val alias = "vehicle_watch_signing_key_test"
        val manager = AndroidKeyStoreWatchKeyManager(
            deviceSecurity = FakeDeviceSecurity(secure = true, locked = false),
            alias = alias,
        )
        manager.deleteKey()
        manager.generateKey()

        assertTrue(manager.hasKey())
        val spki = manager.publicKeySpkiB64()
        val publicKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(spki)))
        assertNotNull(publicKey)

        val payload = "canonical-test".toByteArray(Charsets.UTF_8)
        val der = manager.sign(payload)
        val verified = Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey)
            update(payload)
            verify(der)
        }
        assertTrue(verified)

        manager.deleteKey()
        assertFalse(manager.hasKey())
    }

    @Test
    fun refusesSigningWhenWatchIsLocked() {
        val manager = AndroidKeyStoreWatchKeyManager(
            deviceSecurity = FakeDeviceSecurity(secure = true, locked = true),
            alias = "vehicle_watch_signing_key_locked",
        )
        try {
            manager.sign(byteArrayOf(1, 2, 3))
            fail("Expected DeviceLockedException")
        } catch (_: DeviceLockedException) {
            // expected
        }
    }

    private fun androidKeyStoreAvailable(): Boolean =
        runCatching { KeyStore.getInstance("AndroidKeyStore") }.isSuccess

    private class FakeDeviceSecurity(
        private val secure: Boolean,
        private val locked: Boolean,
    ) : DeviceSecurity {
        override fun isDeviceSecure(): Boolean = secure
        override fun isDeviceLocked(): Boolean = locked
    }
}
