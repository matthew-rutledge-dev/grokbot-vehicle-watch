package dev.vehiclewatch.wear.feature.enrollment

import dev.vehiclewatch.wear.core.crypto.DeviceSecurity
import dev.vehiclewatch.wear.core.crypto.WatchKeyManager
import dev.vehiclewatch.wear.core.data.InMemoryEnrollmentStore
import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.CommandRequest
import dev.vehiclewatch.wear.core.model.CommandResponse
import dev.vehiclewatch.wear.core.model.EnrollRequest
import dev.vehiclewatch.wear.core.model.EnrollResponse
import dev.vehiclewatch.wear.core.model.GatewayErrorCode
import dev.vehiclewatch.wear.core.model.HealthResponse
import dev.vehiclewatch.wear.core.model.StatusResponse
import dev.vehiclewatch.wear.core.network.GatewayApi
import dev.vehiclewatch.wear.core.network.GatewayFailureKind
import dev.vehiclewatch.wear.core.network.GatewayResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EnrollmentViewModelTest {
    @Test
    fun blocksEnrollmentWhenWristLockIsMissing() = runTest {
        val keys = FakeWatchKeyManager()
        val viewModel = viewModel(
            security = FakeDeviceSecurity(secure = false),
            keys = keys,
            scope = this,
        )
        viewModel.enroll()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.wristLockMissing)
        assertEquals(EnrollmentErrorKind.WRIST_LOCK_MISSING, viewModel.state.value.errorKind)
        assertFalse(keys.generated)
    }

    @Test
    fun rejectsNonHttpsGatewayUrl() = runTest {
        val viewModel = viewModel(scope = this)
        viewModel.onGatewayUrlChanged("http://watch-gateway.example.com")
        viewModel.onPairingCodeChanged("ABCD-EFGH")
        viewModel.enroll()
        advanceUntilIdle()
        assertEquals(EnrollmentErrorKind.INVALID_GATEWAY_URL, viewModel.state.value.errorKind)
        assertFalse(viewModel.state.value.enrolled)
    }

    @Test
    fun enrollsAndPersistsMetadataOnHappyPath() = runTest {
        val store = InMemoryEnrollmentStore()
        val keys = FakeWatchKeyManager()
        val gateway = FakeGatewayApi(
            enrollResult = GatewayResult.Success(
                value = EnrollResponse(
                    ok = true,
                    deviceId = "dev_a1b2c3d4e5f60718",
                    vehicleAlias = "default",
                    serverTime = "2026-12-26T17:50:00Z",
                ),
                httpStatus = 201,
            ),
        )
        val viewModel = viewModel(store = store, keys = keys, gateway = gateway, scope = this)
        viewModel.onPairingCodeChanged("  abcd-efgh  ")
        viewModel.enroll()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.enrolled)
        assertEquals("ABCD-EFGH", gateway.lastEnroll?.pairingCode)
        assertEquals("https://watch-gateway.example.com", store.read()?.gatewayBaseUrl)
        assertEquals("dev_a1b2c3d4e5f60718", store.read()?.deviceId)
        assertTrue(keys.generated)
    }

    @Test
    fun mapsInvalidPairingRateLimitAndNetworkErrors() = runTest {
        val invalid = viewModel(
            gateway = FakeGatewayApi(
                enrollResult = GatewayResult.Failure(
                    kind = GatewayFailureKind.HTTP,
                    message = "invalid pairing code",
                    httpStatus = 400,
                ),
            ),
            scope = this,
        )
        invalid.onPairingCodeChanged("ABCD-EFGH")
        invalid.enroll()
        advanceUntilIdle()
        assertEquals(EnrollmentErrorKind.INVALID_PAIRING_CODE, invalid.state.value.errorKind)

        val limited = viewModel(
            gateway = FakeGatewayApi(
                enrollResult = GatewayResult.Failure(
                    kind = GatewayFailureKind.GATEWAY_ERROR,
                    message = "slow down",
                    httpStatus = 429,
                    errorCode = GatewayErrorCode.RATE_LIMITED,
                ),
            ),
            scope = this,
        )
        limited.onPairingCodeChanged("ABCD-EFGH")
        limited.enroll()
        advanceUntilIdle()
        assertEquals(EnrollmentErrorKind.RATE_LIMITED, limited.state.value.errorKind)

        val network = viewModel(
            gateway = FakeGatewayApi(
                enrollResult = GatewayResult.Failure(
                    kind = GatewayFailureKind.NETWORK,
                    message = "offline",
                ),
            ),
            scope = this,
        )
        network.onPairingCodeChanged("ABCD-EFGH")
        network.enroll()
        advanceUntilIdle()
        assertEquals(EnrollmentErrorKind.NETWORK, network.state.value.errorKind)
    }

    @Test
    fun deviceRevokedWipesKeyAndMetadata() = runTest {
        val store = InMemoryEnrollmentStore()
        store.saveEnrollment(
            dev.vehiclewatch.wear.core.data.EnrollmentMetadata(
                gatewayBaseUrl = "https://watch-gateway.example.com",
                deviceId = "dev_a1b2c3d4e5f60718",
                vehicleAlias = "default",
                enrolledAt = "2026-12-26T17:50:00Z",
            ),
        )
        val keys = FakeWatchKeyManager().also { it.generateKey() }
        val viewModel = viewModel(
            store = store,
            keys = keys,
            gateway = FakeGatewayApi(
                enrollResult = GatewayResult.Failure(
                    kind = GatewayFailureKind.GATEWAY_ERROR,
                    message = "revoked",
                    httpStatus = 401,
                    errorCode = GatewayErrorCode.DEVICE_REVOKED,
                ),
            ),
            wipe = { store.clear() },
            scope = this,
        )
        viewModel.onPairingCodeChanged("ABCD-EFGH")
        viewModel.enroll()
        advanceUntilIdle()
        assertEquals(EnrollmentErrorKind.DEVICE_REVOKED, viewModel.state.value.errorKind)
        assertTrue(viewModel.state.value.revokedNotice)
        assertFalse(keys.hasKey())
        assertNull(store.read())
    }

    private fun viewModel(
        security: FakeDeviceSecurity = FakeDeviceSecurity(secure = true),
        keys: FakeWatchKeyManager = FakeWatchKeyManager(),
        store: InMemoryEnrollmentStore = InMemoryEnrollmentStore(),
        gateway: FakeGatewayApi = FakeGatewayApi(),
        wipe: suspend () -> Unit = { store.clear() },
        scope: kotlinx.coroutines.CoroutineScope,
    ) = EnrollmentViewModel(
        deviceSecurity = security,
        keyManager = keys,
        enrollmentStore = store,
        gatewayFactory = { gateway },
        wipeLocalEnrollment = wipe,
        scope = scope,
        keystoreDispatcher = (scope.coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher),
    )
}

private class FakeDeviceSecurity(
    private val secure: Boolean,
    private val locked: Boolean = false,
) : DeviceSecurity {
    override fun isDeviceSecure(): Boolean = secure
    override fun isDeviceLocked(): Boolean = locked
}

private class FakeWatchKeyManager : WatchKeyManager {
    var generated: Boolean = false
        private set

    override fun hasKey(): Boolean = generated
    override fun generateKey(attestationChallenge: ByteArray?) {
        generated = true
    }
    override fun publicKeySpkiB64(): String = "cGs="
    override fun keyAttestationChainB64(): List<String>? = null
    override fun sign(data: ByteArray): ByteArray = byteArrayOf(1, 2, 3)
    override fun deleteKey() {
        generated = false
    }
}

private class FakeGatewayApi(
    var enrollResult: GatewayResult<EnrollResponse> = GatewayResult.Failure(
        kind = GatewayFailureKind.CLIENT,
        message = "unused",
    ),
) : GatewayApi {
    var lastEnroll: EnrollRequest? = null

    override suspend fun health(): GatewayResult<HealthResponse> =
        GatewayResult.Success(HealthResponse(ok = true), 200)

    override suspend fun enroll(request: EnrollRequest): GatewayResult<EnrollResponse> {
        lastEnroll = request
        return enrollResult
    }

    override suspend fun status(): GatewayResult<StatusResponse> =
        GatewayResult.Failure(GatewayFailureKind.CLIENT, "unused")

    override suspend fun command(
        action: CommandAction,
        request: CommandRequest,
    ): GatewayResult<CommandResponse> = GatewayResult.Failure(GatewayFailureKind.CLIENT, "unused")
}
