package dev.vehiclewatch.wear.feature.dashboard

import dev.vehiclewatch.wear.core.crypto.DeviceSecurity
import dev.vehiclewatch.wear.core.crypto.WatchKeyManager
import dev.vehiclewatch.wear.core.data.InMemoryEnrollmentStore
import dev.vehiclewatch.wear.core.data.InMemoryStatusCache
import dev.vehiclewatch.wear.core.data.InMemoryWatchPreferences
import dev.vehiclewatch.wear.core.data.ProximityOverride
import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.CommandRequest
import dev.vehiclewatch.wear.core.model.CommandResponse
import dev.vehiclewatch.wear.core.model.EnrollRequest
import dev.vehiclewatch.wear.core.model.EnrollResponse
import dev.vehiclewatch.wear.core.model.GatewayErrorCode
import dev.vehiclewatch.wear.core.model.HealthResponse
import dev.vehiclewatch.wear.core.model.ProximityState
import dev.vehiclewatch.wear.core.model.StatusResponse
import dev.vehiclewatch.wear.core.network.GatewayApi
import dev.vehiclewatch.wear.core.network.GatewayFailureKind
import dev.vehiclewatch.wear.core.network.GatewayResult
import dev.vehiclewatch.wear.core.proximity.ProximitySnapshot
import dev.vehiclewatch.wear.core.proximity.ProximitySource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DashboardViewModelTest {
    @Test
    fun nearAndAwayDefaultActionOrdering() = runTest {
        val proximity = MutableStateFlow(
            ProximitySnapshot(ProximityState.NEAR, ProximitySource.BLE, 0.9f),
        )
        val viewModel = viewModel(proximity = proximity, scope = viewModelScope())
        advanceUntilIdle()
        assertEquals(DashboardUiState.NEAR_PRIMARY, viewModel.state.value.primaryActions)
        assertEquals(ProximityState.NEAR, viewModel.state.value.layout)

        proximity.value = ProximitySnapshot(ProximityState.AWAY, ProximitySource.BLE, 0.8f)
        advanceUntilIdle()
        assertEquals(DashboardUiState.AWAY_PRIMARY, viewModel.state.value.primaryActions)
        assertEquals(ProximityState.AWAY, viewModel.state.value.layout)

        viewModel.setOverride(ProximityOverride.NEAR)
        advanceUntilIdle()
        assertEquals(DashboardUiState.NEAR_PRIMARY, viewModel.state.value.primaryActions)
    }

    @Test
    fun glanceRefreshUsesCachedStatusAndNeverSendsCommands() = runTest {
        val gateway = FakeGatewayApi()
        val viewModel = viewModel(gateway = gateway, scope = viewModelScope())
        advanceUntilIdle()
        viewModel.refreshCachedStatus()
        advanceUntilIdle()
        assertTrue(gateway.statusCalls >= 1)
        assertEquals(0, gateway.commandCalls)
        assertEquals(78, viewModel.state.value.cachedStatus?.batteryPct)
    }

    @Test
    fun unlockAndTrunkRequireConfirmationGuard() = runTest {
        val gateway = FakeGatewayApi()
        val viewModel = viewModel(gateway = gateway, scope = viewModelScope())
        advanceUntilIdle()
        val commandsAfterInit = gateway.commandCalls

        viewModel.onUnlock()
        advanceUntilIdle()
        assertEquals(CommandAction.UNLOCK, viewModel.state.value.pendingConfirmation?.action)
        assertEquals(commandsAfterInit, gateway.commandCalls)

        viewModel.confirmPendingHold()
        advanceUntilIdle()
        assertEquals(commandsAfterInit + 1, gateway.commandCalls)
        assertEquals(CommandAction.UNLOCK, gateway.lastAction)

        viewModel.onRearTrunk()
        advanceUntilIdle()
        assertEquals(CommandAction.TRUNK_TOGGLE, viewModel.state.value.pendingConfirmation?.action)
        viewModel.confirmPendingHold()
        advanceUntilIdle()
        assertEquals(CommandAction.TRUNK_TOGGLE, gateway.lastAction)
    }

    @Test
    fun duplicateTapsAreIgnoredWhileCommandInFlight() = runTest {
        val gateway = FakeGatewayApi(commandDelay = true)
        val viewModel = viewModel(gateway = gateway, scope = viewModelScope())
        advanceUntilIdle()
        viewModel.onLock()
        viewModel.onLock()
        advanceUntilIdle()
        assertEquals(1, gateway.commandCalls)
        assertEquals(1, gateway.idempotencyKeys.size)
    }

    @Test
    fun freshIdempotencyKeyPerAttempt() = runTest {
        val gateway = FakeGatewayApi()
        val viewModel = viewModel(gateway = gateway, scope = viewModelScope())
        advanceUntilIdle()
        viewModel.onLock()
        advanceUntilIdle()
        viewModel.onLock()
        advanceUntilIdle()
        assertEquals(2, gateway.idempotencyKeys.size)
        assertNotEquals(gateway.idempotencyKeys[0], gateway.idempotencyKeys[1])
    }

    @Test
    fun deviceRevokedWipesEnrollmentAndSignalsReset() = runTest {
        val store = InMemoryEnrollmentStore()
        val keys = FakeWatchKeyManager().also { it.generateKey() }
        val gateway = FakeGatewayApi(
            commandResult = GatewayResult.Failure(
                kind = GatewayFailureKind.GATEWAY_ERROR,
                message = "revoked",
                httpStatus = 401,
                errorCode = GatewayErrorCode.DEVICE_REVOKED,
            ),
        )
        val viewModel = viewModel(store = store, keys = keys, gateway = gateway, scope = viewModelScope())
        advanceUntilIdle()
        viewModel.onLock()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.revoked)
        assertFalse(keys.hasKey())
    }

    @Test
    fun mapsWakeAsleepRateLimitAndUpstreamErrors() = runTest {
        val gateway = FakeGatewayApi(
            commandResult = GatewayResult.Success(
                CommandResponse(true, "lock", "req_1", wokeCar = true, executedAt = "2026-12-26T17:50:05Z"),
                200,
            ),
        )
        val viewModel = viewModel(gateway = gateway, scope = viewModelScope())
        advanceUntilIdle()
        viewModel.onLock()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.banner!!.contains("woken", ignoreCase = true))

        gateway.commandResult = GatewayResult.Failure(
            GatewayFailureKind.GATEWAY_ERROR,
            "asleep",
            errorCode = GatewayErrorCode.VEHICLE_ASLEEP,
        )
        viewModel.onLock()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.banner!!.contains("asleep", ignoreCase = true))

        gateway.commandResult = GatewayResult.Failure(
            GatewayFailureKind.GATEWAY_ERROR,
            "limit",
            errorCode = GatewayErrorCode.RATE_LIMITED,
        )
        viewModel.onLock()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.banner!!.contains("Too many", ignoreCase = true))

        gateway.commandResult = GatewayResult.Failure(
            GatewayFailureKind.GATEWAY_ERROR,
            "upstream",
            errorCode = GatewayErrorCode.UPSTREAM_ERROR,
        )
        viewModel.onLock()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.banner!!.contains("gateway error", ignoreCase = true))
    }

    private fun viewModel(
        proximity: MutableStateFlow<ProximitySnapshot> = MutableStateFlow(ProximitySnapshot.AwaySafeDefault),
        store: InMemoryEnrollmentStore = InMemoryEnrollmentStore(),
        keys: FakeWatchKeyManager = FakeWatchKeyManager().also { it.generateKey() },
        gateway: FakeGatewayApi = FakeGatewayApi(),
        scope: CoroutineScope,
    ): DashboardViewModel {
        val statusCache = InMemoryStatusCache()
        val executor = VehicleCommandExecutor(
            deviceSecurity = FakeDeviceSecurity(),
            keyManager = keys,
            enrollmentStore = store,
            statusCache = statusCache,
            gatewayProvider = { gateway },
            wipeLocalEnrollment = { store.clear() },
            keystoreDispatcher = (scope.coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher),
        )
        return DashboardViewModel(
            deviceSecurity = FakeDeviceSecurity(),
            statusCache = statusCache,
            preferences = InMemoryWatchPreferences(),
            executor = executor,
            proximity = proximity,
            scope = scope,
        )
    }
}

private fun TestScope.viewModelScope(): CoroutineScope =
    CoroutineScope(coroutineContext + Job())

private class FakeDeviceSecurity : DeviceSecurity {
    override fun isDeviceSecure(): Boolean = true
    override fun isDeviceLocked(): Boolean = false
}

private class FakeWatchKeyManager : WatchKeyManager {
    private var present = false
    override fun hasKey(): Boolean = present
    override fun generateKey(attestationChallenge: ByteArray?) {
        present = true
    }
    override fun publicKeySpkiB64(): String = "cGs="
    override fun keyAttestationChainB64(): List<String>? = null
    override fun sign(data: ByteArray): ByteArray = byteArrayOf(1)
    override fun deleteKey() {
        present = false
    }
}

private class FakeGatewayApi(
    var commandResult: GatewayResult<CommandResponse> = GatewayResult.Success(
        CommandResponse(true, "lock", "req_1", wokeCar = false, executedAt = "2026-12-26T17:50:05Z"),
        200,
    ),
    private val commandDelay: Boolean = false,
) : GatewayApi {
    var statusCalls = 0
    var commandCalls = 0
    var lastAction: CommandAction? = null
    val idempotencyKeys = mutableListOf<String>()

    override suspend fun health(): GatewayResult<HealthResponse> =
        GatewayResult.Success(HealthResponse(ok = true), 200)

    override suspend fun enroll(request: EnrollRequest): GatewayResult<EnrollResponse> =
        GatewayResult.Failure(GatewayFailureKind.CLIENT, "unused")

    override suspend fun status(): GatewayResult<StatusResponse> {
        statusCalls += 1
        return GatewayResult.Success(sampleStatus(), 200)
    }

    override suspend fun command(
        action: CommandAction,
        request: CommandRequest,
    ): GatewayResult<CommandResponse> {
        commandCalls += 1
        lastAction = action
        idempotencyKeys += request.idempotencyKey
        if (commandDelay) {
            kotlinx.coroutines.delay(50)
        }
        return commandResult
    }

    private fun sampleStatus() = StatusResponse(
        ok = true,
        asleep = false,
        updatedAt = "2026-12-26T17:48:12Z",
        staleSeconds = 108,
        batteryPct = 78,
        rangeMi = 238,
        chargingState = "Disconnected",
        locked = true,
        climateOn = false,
        insideTempC = 14.2,
        outsideTempC = 6.0,
        defrostOn = false,
        sentryOn = true,
        trunkOpen = false,
        frunkOpen = false,
    )
}
