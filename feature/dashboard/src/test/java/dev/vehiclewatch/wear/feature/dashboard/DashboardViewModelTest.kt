package dev.vehiclewatch.wear.feature.dashboard

import dev.vehiclewatch.wear.core.crypto.DeviceSecurity
import dev.vehiclewatch.wear.core.crypto.WatchKeyManager
import dev.vehiclewatch.wear.core.data.ConfirmGuardMode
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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        assertTrue(DashboardAction.FRUNK in viewModel.state.value.primaryActions)
        assertEquals(
            viewModel.state.value.primaryActions.indexOf(DashboardAction.REAR_TRUNK) + 1,
            viewModel.state.value.primaryActions.indexOf(DashboardAction.FRUNK),
        )
        assertTrue(DashboardAction.GARAGE in viewModel.state.value.primaryActions)
        assertEquals(ProximityState.NEAR, viewModel.state.value.layout)

        proximity.value = ProximitySnapshot(ProximityState.AWAY, ProximitySource.BLE, 0.8f)
        advanceUntilIdle()
        assertEquals(DashboardUiState.AWAY_PRIMARY, viewModel.state.value.primaryActions)
        assertTrue(DashboardAction.FRUNK in viewModel.state.value.quickActions)
        assertTrue(DashboardAction.GARAGE in viewModel.state.value.quickActions)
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
    fun lockDispatchesLockAndUnlockDispatchesUnlock() = runTest {
        val gateway = FakeGatewayApi()
        val viewModel = viewModel(gateway = gateway, scope = viewModelScope())
        advanceUntilIdle()

        viewModel.onLock()
        advanceUntilIdle()
        assertEquals(CommandAction.LOCK, gateway.lastAction)
        assertEquals(1, gateway.commandCalls)

        viewModel.onUnlock()
        advanceUntilIdle()
        assertEquals(CommandAction.UNLOCK, viewModel.state.value.pendingConfirmation?.action)
        assertEquals(1, gateway.commandCalls)

        viewModel.confirmPendingHold()
        advanceUntilIdle()
        assertEquals(CommandAction.UNLOCK, gateway.lastAction)
        assertEquals(2, gateway.commandCalls)
    }

    @Test
    fun unlockTrunkAndGarageRequireConfirmationGuard() = runTest {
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
        assertEquals(commandsAfterInit + 1, gateway.commandCalls)
        viewModel.confirmPendingHold()
        advanceUntilIdle()
        assertEquals(commandsAfterInit + 2, gateway.commandCalls)
        assertEquals(CommandAction.TRUNK_TOGGLE, gateway.lastAction)

        viewModel.onFrunk()
        advanceUntilIdle()
        assertEquals(CommandAction.FRUNK_OPEN, viewModel.state.value.pendingConfirmation?.action)
        assertEquals(commandsAfterInit + 2, gateway.commandCalls)
        viewModel.confirmPendingHold()
        advanceUntilIdle()
        assertEquals(commandsAfterInit + 3, gateway.commandCalls)
        assertEquals(CommandAction.FRUNK_OPEN, gateway.lastAction)
        assertEquals(true, viewModel.state.value.cachedStatus?.frunkOpen)

        viewModel.onGarage()
        advanceUntilIdle()
        assertEquals(CommandAction.GARAGE_HOMELINK, viewModel.state.value.pendingConfirmation?.action)
        assertEquals(commandsAfterInit + 3, gateway.commandCalls)
        viewModel.confirmPendingHold()
        advanceUntilIdle()
        assertEquals(commandsAfterInit + 4, gateway.commandCalls)
        assertEquals(CommandAction.GARAGE_HOMELINK, gateway.lastAction)
    }

    @Test
    fun frunkMapsCommandNotAllowedToClearGatewayMessage() = runTest {
        val gateway = FakeGatewayApi(
            commandResult = GatewayResult.Failure(
                GatewayFailureKind.GATEWAY_ERROR,
                "Command not allowed",
                httpStatus = 403,
                errorCode = GatewayErrorCode.COMMAND_NOT_ALLOWED,
            ),
        )
        val viewModel = viewModel(gateway = gateway, scope = viewModelScope())
        advanceUntilIdle()

        viewModel.onFrunk()
        viewModel.confirmPendingHold()
        advanceUntilIdle()

        assertEquals(CommandAction.FRUNK_OPEN, gateway.lastAction)
        assertNotNull(viewModel.state.value.pendingConfirmation)
        assertTrue(viewModel.state.value.pendingConfirmation!!.finished)
        assertTrue(viewModel.state.value.banner!!.contains("gateway", ignoreCase = true))
    }

    @Test
    fun frunkMapsUnavailableAsleepAndUpstreamErrors() = runTest {
        val gateway = FakeGatewayApi()
        val viewModel = viewModel(gateway = gateway, scope = viewModelScope())
        advanceUntilIdle()

        val cases = listOf(
            Triple(409, GatewayErrorCode.FRUNK_UNAVAILABLE, "Frunk isn't available right now."),
            Triple(409, GatewayErrorCode.VEHICLE_ASLEEP, "Car is asleep."),
            Triple(502, GatewayErrorCode.UPSTREAM_ERROR, "Couldn't reach the car."),
            Triple(403, GatewayErrorCode.COMMAND_NOT_ALLOWED, "Frunk isn't enabled on the gateway yet."),
        )
        for ((status, code, expected) in cases) {
            gateway.commandResult = GatewayResult.Failure(
                GatewayFailureKind.GATEWAY_ERROR,
                "generic gateway message",
                httpStatus = status,
                errorCode = code,
            )
            viewModel.onFrunk()
            viewModel.confirmPendingHold()
            advanceUntilIdle()

            assertEquals(CommandAction.FRUNK_OPEN, gateway.lastAction)
            assertEquals(expected, viewModel.state.value.banner)
            assertFalse(viewModel.state.value.revoked)
            assertFalse(viewModel.state.value.cachedStatus?.frunkOpen == true)
        }
        assertEquals(cases.size, gateway.commandCalls)
    }

    @Test
    fun frunkAlreadyOpenResponseIsSuccess() = runTest {
        val keys = FakeWatchKeyManager().also { it.generateKey() }
        val store = InMemoryEnrollmentStore()
        val scope = viewModelScope()
        val response = CommandResponse(
            true, "frunk_open", "req_frunk", wokeCar = false, executedAt = "2026-12-26T17:50:05Z",
        )
        val gateway = FakeGatewayApi(commandResult = GatewayResult.Success(response, 200))
        val executor = VehicleCommandExecutor(
            deviceSecurity = FakeDeviceSecurity(),
            keyManager = keys,
            enrollmentStore = store,
            statusCache = InMemoryStatusCache(),
            gatewayProvider = { gateway },
            wipeLocalEnrollment = { store.clear() },
            keystoreDispatcher = (scope.coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher),
        )

        val outcome = executor.execute(CommandAction.FRUNK_OPEN)
        assertTrue(outcome is CommandOutcome.Success)
        assertEquals(response, (outcome as CommandOutcome.Success).response)
        assertEquals("Frunk open command sent.", outcome.message)

        val viewModel = viewModel(gateway = gateway, scope = scope)
        advanceUntilIdle()
        viewModel.onFrunk()
        viewModel.confirmPendingHold()
        advanceUntilIdle()
        assertEquals("Frunk open command sent.", viewModel.state.value.banner)
        assertEquals(true, viewModel.state.value.cachedStatus?.frunkOpen)
    }

    @Test
    fun frunkAsleepKeepsAsleepFlagAndForbiddenKeepsExistingMessage() = runTest {
        val keys = FakeWatchKeyManager().also { it.generateKey() }
        val store = InMemoryEnrollmentStore()
        val scope = viewModelScope()
        val gateway = FakeGatewayApi(
            commandResult = GatewayResult.Failure(
                GatewayFailureKind.GATEWAY_ERROR,
                "asleep",
                httpStatus = 409,
                errorCode = GatewayErrorCode.VEHICLE_ASLEEP,
            ),
        )
        val executor = VehicleCommandExecutor(
            deviceSecurity = FakeDeviceSecurity(),
            keyManager = keys,
            enrollmentStore = store,
            statusCache = InMemoryStatusCache(),
            gatewayProvider = { gateway },
            wipeLocalEnrollment = { store.clear() },
            keystoreDispatcher = (scope.coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher),
        )

        assertEquals(
            CommandOutcome.Failed(message = "Car is asleep.", asleep = true),
            executor.execute(CommandAction.FRUNK_OPEN, allowWake = false),
        )

        gateway.commandResult = GatewayResult.Failure(
            GatewayFailureKind.HTTP,
            "Forbidden",
            httpStatus = 403,
        )
        assertEquals(
            CommandOutcome.Failed(message = "Frunk isn't enabled on the gateway yet."),
            executor.execute(CommandAction.FRUNK_OPEN),
        )
    }

    @Test
    fun backDismissesPendingConfirmationWithoutSending() = runTest {
        val gateway = FakeGatewayApi()
        val viewModel = viewModel(gateway = gateway, scope = viewModelScope())
        advanceUntilIdle()

        viewModel.onFrunk()
        advanceUntilIdle()
        assertEquals(CommandAction.FRUNK_OPEN, viewModel.state.value.pendingConfirmation?.action)

        viewModel.cancelPending()
        advanceUntilIdle()
        assertNull(viewModel.state.value.pendingConfirmation)
        assertNull(viewModel.state.value.banner)
        assertEquals(0, gateway.commandCalls)
    }

    @Test
    fun earlyHoldCancelSendsNothingAndSurfacesMessage() = runTest {
        val gateway = FakeGatewayApi()
        val viewModel = viewModel(gateway = gateway, scope = viewModelScope())
        advanceUntilIdle()

        viewModel.onRearTrunk()
        advanceUntilIdle()
        viewModel.onPendingHoldCancelled()
        advanceUntilIdle()

        assertEquals(0, gateway.commandCalls)
        assertEquals(CommandAction.TRUNK_TOGGLE, viewModel.state.value.pendingConfirmation?.action)
        assertTrue(viewModel.state.value.banner!!.contains("Hold longer", ignoreCase = true))
    }

    @Test
    fun twoTapModeNeedsTwoTapsAndTimesOutIfNotConfirmed() = runTest {
        val gateway = FakeGatewayApi()
        val prefs = InMemoryWatchPreferences().apply {
            writeConfirmGuardMode(ConfirmGuardMode.TWO_TAP)
        }
        val viewModel = viewModel(gateway = gateway, preferences = prefs, scope = viewModelScope())
        advanceUntilIdle()

        viewModel.onGarage()
        advanceUntilIdle()
        assertEquals(CommandAction.GARAGE_HOMELINK, viewModel.state.value.pendingConfirmation?.action)
        assertFalse(viewModel.state.value.pendingConfirmation!!.twoTapArmed)

        // First tap arms, does not send.
        viewModel.confirmPendingTwoTap()
        assertEquals(0, gateway.commandCalls)
        assertTrue(viewModel.state.value.pendingConfirmation!!.twoTapArmed)
        assertTrue(viewModel.state.value.banner!!.contains("Tap again", ignoreCase = true))

        // Waiting past timeout disarms without sending.
        advanceTimeBy(TWO_TAP_TIMEOUT_MS + 100L)
        advanceUntilIdle()
        assertEquals(0, gateway.commandCalls)
        assertFalse(viewModel.state.value.pendingConfirmation!!.twoTapArmed)
        assertTrue(viewModel.state.value.banner!!.contains("timed out", ignoreCase = true))

        // Re-arm and confirm with second tap within window.
        viewModel.confirmPendingTwoTap()
        assertTrue(viewModel.state.value.pendingConfirmation!!.twoTapArmed)
        viewModel.confirmPendingTwoTap()
        advanceUntilIdle()
        assertEquals(1, gateway.commandCalls)
        assertEquals(CommandAction.GARAGE_HOMELINK, gateway.lastAction)
        assertNotNull(viewModel.state.value.pendingConfirmation)
        assertTrue(viewModel.state.value.pendingConfirmation!!.finished)
    }

    @Test
    fun blockedGuardsSurfaceVisibleMessages() = runTest {
        val gateway = FakeGatewayApi()
        val security = FakeDeviceSecurity(secure = false, locked = false)
        val viewModel = viewModel(gateway = gateway, security = security, scope = viewModelScope())
        advanceUntilIdle()

        viewModel.onUnlock()
        advanceUntilIdle()
        assertEquals(0, gateway.commandCalls)
        assertNull(viewModel.state.value.pendingConfirmation)
        assertTrue(viewModel.state.value.banner!!.contains("screen lock", ignoreCase = true))

        security.secure = true
        security.locked = true
        viewModel.onRearTrunk()
        advanceUntilIdle()
        assertEquals(0, gateway.commandCalls)
        assertNull(viewModel.state.value.pendingConfirmation)
        assertTrue(viewModel.state.value.banner!!.contains("Unlock the watch", ignoreCase = true))

        // Not enrolled surfaces visible message when confirmed.
        val unenrolledVm = viewModel(gateway = null, scope = viewModelScope())
        advanceUntilIdle()
        unenrolledVm.onGarage()
        unenrolledVm.confirmPendingHold()
        advanceUntilIdle()
        assertTrue(unenrolledVm.state.value.banner!!.contains("not enrolled", ignoreCase = true))
    }

    @Test
    fun garageHomeLinkMapsUnavailableAsleepAndUpstreamErrors() = runTest {
        val gateway = FakeGatewayApi(
            commandResult = GatewayResult.Failure(
                GatewayFailureKind.GATEWAY_ERROR,
                "unavailable",
                httpStatus = 409,
                errorCode = GatewayErrorCode.HOMELINK_UNAVAILABLE,
            ),
        )
        val viewModel = viewModel(gateway = gateway, scope = viewModelScope())
        advanceUntilIdle()

        viewModel.onGarage()
        viewModel.confirmPendingHold()
        advanceUntilIdle()
        assertEquals("HomeLink isn't available right now.", viewModel.state.value.banner)

        gateway.commandResult = GatewayResult.Failure(
            GatewayFailureKind.GATEWAY_ERROR,
            "asleep",
            httpStatus = 409,
            errorCode = GatewayErrorCode.VEHICLE_ASLEEP,
        )
        viewModel.onGarage()
        viewModel.confirmPendingHold()
        advanceUntilIdle()
        assertEquals("Car is asleep.", viewModel.state.value.banner)

        gateway.commandResult = GatewayResult.Failure(
            GatewayFailureKind.GATEWAY_ERROR,
            "upstream",
            httpStatus = 502,
            errorCode = GatewayErrorCode.UPSTREAM_ERROR,
        )
        viewModel.onGarage()
        viewModel.confirmPendingHold()
        advanceUntilIdle()
        assertEquals("Car must be home and awake for HomeLink.", viewModel.state.value.banner)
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
        gateway: FakeGatewayApi? = FakeGatewayApi(),
        preferences: InMemoryWatchPreferences = InMemoryWatchPreferences(),
        security: FakeDeviceSecurity = FakeDeviceSecurity(),
        scope: CoroutineScope,
    ): DashboardViewModel {
        val statusCache = InMemoryStatusCache()
        val executor = VehicleCommandExecutor(
            deviceSecurity = security,
            keyManager = keys,
            enrollmentStore = store,
            statusCache = statusCache,
            gatewayProvider = { gateway },
            wipeLocalEnrollment = { store.clear() },
            keystoreDispatcher = (scope.coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher),
        )
        return DashboardViewModel(
            deviceSecurity = security,
            statusCache = statusCache,
            preferences = preferences,
            executor = executor,
            proximity = proximity,
            scope = scope,
        )
    }
}

private fun TestScope.viewModelScope(): CoroutineScope =
    CoroutineScope(coroutineContext + Job())

private class FakeDeviceSecurity(
    var secure: Boolean = true,
    var locked: Boolean = false,
) : DeviceSecurity {
    override fun isDeviceSecure(): Boolean = secure
    override fun isDeviceLocked(): Boolean = locked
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
