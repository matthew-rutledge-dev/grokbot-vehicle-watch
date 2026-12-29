package dev.vehiclewatch.wear.feature.dashboard

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.wear.compose.material3.MaterialTheme
import dev.vehiclewatch.wear.core.crypto.DeviceSecurity
import dev.vehiclewatch.wear.core.crypto.WatchKeyManager
import dev.vehiclewatch.wear.core.data.ConfirmGuardMode
import dev.vehiclewatch.wear.core.data.InMemoryEnrollmentStore
import dev.vehiclewatch.wear.core.data.InMemoryStatusCache
import dev.vehiclewatch.wear.core.data.InMemoryWatchPreferences
import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.CommandRequest
import dev.vehiclewatch.wear.core.model.CommandResponse
import dev.vehiclewatch.wear.core.model.EnrollRequest
import dev.vehiclewatch.wear.core.model.EnrollResponse
import dev.vehiclewatch.wear.core.model.HealthResponse
import dev.vehiclewatch.wear.core.model.ProximityState
import dev.vehiclewatch.wear.core.model.StatusResponse
import dev.vehiclewatch.wear.core.network.GatewayApi
import dev.vehiclewatch.wear.core.network.GatewayFailureKind
import dev.vehiclewatch.wear.core.network.GatewayResult
import dev.vehiclewatch.wear.core.proximity.ProximitySnapshot
import dev.vehiclewatch.wear.core.proximity.ProximitySource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HoldToConfirmUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun holdToConfirmEarlyReleaseCancelsAndFullHoldFiresOnce() {
        assertEquals(1_500L, HOLD_TO_CONFIRM_MS)
        var confirmed = 0
        var cancelled = 0

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                HoldToConfirmButton(
                    label = "Rear trunk",
                    onConfirmed = { confirmed += 1 },
                    onHoldCancelled = { cancelled += 1 },
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        val button = composeRule.onNodeWithContentDescription("Hold to Rear trunk")
        button.assertIsDisplayed()

        // Press and release early (after 600ms < 1500ms) -> cancels, never confirms.
        button.performTouchInput { down(center) }
        composeRule.mainClock.advanceTimeBy(600L)
        button.performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(0, confirmed)
        assertEquals(1, cancelled)

        // Press and hold for full default duration (1500ms) -> fires exactly once.
        button.performTouchInput { down(center) }
        composeRule.mainClock.advanceTimeBy(HOLD_TO_CONFIRM_MS + 100L)
        button.performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(1, confirmed)
        assertEquals(1, cancelled)
    }

    @Test
    fun holdToConfirmFiresAtApprox1500MsRealElapsedTime() {
        var confirmed = 0
        var cancelled = 0

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                HoldToConfirmButton(
                    label = "Garage",
                    onConfirmed = { confirmed += 1 },
                    onHoldCancelled = { cancelled += 1 },
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        val button = composeRule.onNodeWithContentDescription("Hold to Garage")
        button.performTouchInput { down(center) }

        // At 1400ms (< 1500ms), confirm must NOT have fired yet.
        composeRule.mainClock.advanceTimeBy(1_400L)
        assertEquals(0, confirmed)

        // Advancing another 150ms (1550ms total) crosses 1500ms and fires once.
        composeRule.mainClock.advanceTimeBy(150L)
        assertEquals(1, confirmed)

        button.performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(1, confirmed)
        assertEquals(0, cancelled)
    }

    @Test
    fun confirmOverlayShowsBackButtonAndKeepsOptionsOpen() {
        val gateway = UiFakeGatewayApi()
        val vm = buildUiViewModel(gateway = gateway)

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                DashboardScreen(
                    viewModel = vm,
                    onOpenVoice = {},
                    onOpenSettings = {},
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        // Tap Frunk -> shows confirm overlay with Back button underneath hold control.
        composeRule.onNodeWithText("Frunk").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithContentDescription("Hold to Frunk").assertIsDisplayed()
        composeRule.onNodeWithText("Back").assertIsDisplayed()

        // Tapping Back dismisses overlay, sends nothing, and keeps options visible.
        composeRule.onNodeWithText("Back").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(0, gateway.dispatched.size)
        composeRule.onNodeWithText("Frunk").assertIsDisplayed()

        // Confirming Frunk dispatches FRUNK_OPEN and returns to the options screen.
        composeRule.onNodeWithText("Frunk").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        val frunkHold = composeRule.onNodeWithContentDescription("Hold to Frunk")
        frunkHold.performTouchInput { down(center) }
        composeRule.mainClock.advanceTimeBy(HOLD_TO_CONFIRM_MS + 100L)
        composeRule.onRoot().performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(listOf(CommandAction.FRUNK_OPEN), gateway.dispatched)
        composeRule.onNodeWithText("Frunk").assertIsDisplayed()
    }

    @Test
    fun dashboardTrunkAndGarageDispatchOnlyAfterHold() {
        val gateway = UiFakeGatewayApi()
        val vm = buildUiViewModel(gateway = gateway)

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                DashboardScreen(
                    viewModel = vm,
                    onOpenVoice = {},
                    onOpenSettings = {},
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        // Rear trunk -> opens confirmation overlay; early release sends nothing; full hold dispatches trunk_toggle.
        composeRule.onNodeWithText("Rear trunk").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(0, gateway.dispatched.size)

        val trunkHold = composeRule.onNodeWithContentDescription("Hold to Rear trunk")
        trunkHold.assertIsDisplayed()
        trunkHold.performTouchInput { down(center) }
        composeRule.mainClock.advanceTimeBy(500L)
        trunkHold.performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(0, gateway.dispatched.size)
        composeRule.onNodeWithText("Hold longer to confirm Rear trunk.").assertIsDisplayed()

        trunkHold.performTouchInput { down(center) }
        composeRule.mainClock.advanceTimeBy(HOLD_TO_CONFIRM_MS + 100L)
        composeRule.onRoot().performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(listOf(CommandAction.TRUNK_TOGGLE), gateway.dispatched)

        // Scroll down to Garage (below Frunk in the lazy list) -> opens confirmation overlay; full hold dispatches garage_homelink.
        composeRule.onRoot().performTouchInput { swipeUp() }
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.onNodeWithText("Garage").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        val garageHold = composeRule.onNodeWithContentDescription("Hold to Garage")
        garageHold.assertIsDisplayed()
        garageHold.performTouchInput { down(center) }
        composeRule.mainClock.advanceTimeBy(HOLD_TO_CONFIRM_MS + 100L)
        composeRule.onRoot().performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(
            listOf(CommandAction.TRUNK_TOGGLE, CommandAction.GARAGE_HOMELINK),
            gateway.dispatched,
        )
    }

    @Test
    fun dashboardTwoTapModeRequiresTwoTapsForUnlock() {
        val gateway = UiFakeGatewayApi()
        val prefs = InMemoryWatchPreferences()
        kotlinx.coroutines.runBlocking { prefs.writeConfirmGuardMode(ConfirmGuardMode.TWO_TAP) }
        val vm = buildUiViewModel(gateway = gateway, preferences = prefs)

        composeRule.setContent {
            MaterialTheme {
                DashboardScreen(
                    viewModel = vm,
                    onOpenVoice = {},
                    onOpenSettings = {},
                )
            }
        }
        composeRule.waitForIdle()

        // Lock button sends LOCK directly.
        composeRule.onNodeWithText("Lock").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(CommandAction.LOCK), gateway.dispatched)

        // Unlock button opens two-tap confirm; first tap arms, second tap dispatches UNLOCK.
        composeRule.onNodeWithText("Unlock").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Tap to Unlock").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(CommandAction.LOCK), gateway.dispatched)

        composeRule.onNodeWithText("Tap again to confirm").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(CommandAction.LOCK, CommandAction.UNLOCK), gateway.dispatched)
    }

    private fun buildUiViewModel(
        gateway: UiFakeGatewayApi,
        preferences: InMemoryWatchPreferences = InMemoryWatchPreferences(),
    ): DashboardViewModel {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val statusCache = InMemoryStatusCache()
        val store = InMemoryEnrollmentStore()
        val security = object : DeviceSecurity {
            override fun isDeviceSecure(): Boolean = true
            override fun isDeviceLocked(): Boolean = false
        }
        val keys = object : WatchKeyManager {
            override fun hasKey(): Boolean = true
            override fun generateKey(attestationChallenge: ByteArray?) = Unit
            override fun publicKeySpkiB64(): String = "cGs="
            override fun keyAttestationChainB64(): List<String>? = null
            override fun sign(data: ByteArray): ByteArray = byteArrayOf(1)
            override fun deleteKey() = Unit
        }
        val executor = VehicleCommandExecutor(
            deviceSecurity = security,
            keyManager = keys,
            enrollmentStore = store,
            statusCache = statusCache,
            gatewayProvider = { gateway },
            wipeLocalEnrollment = { store.clear() },
            keystoreDispatcher = Dispatchers.Main.immediate,
        )
        return DashboardViewModel(
            deviceSecurity = security,
            statusCache = statusCache,
            preferences = preferences,
            executor = executor,
            proximity = MutableStateFlow(ProximitySnapshot(ProximityState.NEAR, ProximitySource.BLE, 0.9f)),
            scope = scope,
        )
    }
}

private class UiFakeGatewayApi : GatewayApi {
    val dispatched = mutableListOf<CommandAction>()

    override suspend fun health(): GatewayResult<HealthResponse> =
        GatewayResult.Success(HealthResponse(ok = true), 200)

    override suspend fun enroll(request: EnrollRequest): GatewayResult<EnrollResponse> =
        GatewayResult.Failure(GatewayFailureKind.CLIENT, "unused")

    override suspend fun status(): GatewayResult<StatusResponse> =
        GatewayResult.Success(
            StatusResponse(
                ok = true,
                asleep = false,
                updatedAt = "2026-12-26T17:48:12Z",
                staleSeconds = 30,
                batteryPct = 80,
                rangeMi = 240,
                chargingState = "Disconnected",
                locked = true,
                climateOn = false,
                insideTempC = 18.0,
                outsideTempC = 10.0,
                defrostOn = false,
                sentryOn = false,
                trunkOpen = false,
                frunkOpen = false,
            ),
            200,
        )

    override suspend fun command(
        action: CommandAction,
        request: CommandRequest,
    ): GatewayResult<CommandResponse> {
        dispatched += action
        return GatewayResult.Success(
            CommandResponse(true, action.pathSegment, "req_${dispatched.size}", wokeCar = false, executedAt = "2026-12-26T17:50:05Z"),
            200,
        )
    }
}
