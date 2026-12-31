package dev.vehiclewatch.wear.feature.dashboard

import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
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
import org.junit.Assert.assertTrue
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
                    clock = { composeRule.mainClock.currentTime },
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
                    clock = { composeRule.mainClock.currentTime },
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
                    clock = { composeRule.mainClock.currentTime },
                    viewModel = vm,
                    onOpenVoice = {},
                    onOpenSettings = {},
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        // Tap Frunk -> shows confirm overlay with Back button underneath hold control.
        scrollToDashboardControl("Frunk").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithContentDescription("Hold to Frunk").assertIsDisplayed()
        composeRule.onNodeWithText("Back").assertIsDisplayed()

        // Tapping Back dismisses overlay, sends nothing, and keeps options visible.
        composeRule.onNodeWithText("Back").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(0, gateway.dispatched.size)
        composeRule.onNodeWithText("Frunk").assertIsDisplayed()

        // Confirming Frunk dispatches FRUNK_OPEN and stays on the confirmation screen (not the menu).
        scrollToDashboardControl("Frunk").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        val frunkHold = composeRule.onNodeWithContentDescription("Hold to Frunk")
        frunkHold.performTouchInput { down(center) }
        composeRule.mainClock.advanceTimeBy(HOLD_TO_CONFIRM_MS + 100L)
        composeRule.onRoot().performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(listOf(CommandAction.FRUNK_OPEN), gateway.dispatched)
        composeRule.onNodeWithText("Confirm Frunk").assertIsDisplayed()
        composeRule.onNodeWithText("Back").assertIsDisplayed()
        composeRule.onNodeWithText("Near car").assertIsNotDisplayed()

        // Only Back returns to the options list, at the same place.
        composeRule.onNodeWithText("Back").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("Confirm Frunk").assertDoesNotExist()
        composeRule.onNodeWithText("Back").assertDoesNotExist()
        composeRule.onNodeWithText("Frunk").assertIsDisplayed()
        assertEquals(listOf(CommandAction.FRUNK_OPEN), gateway.dispatched)
    }

    @Test
    fun confirmationScreenStaysAfterCommandError() {
        val gateway = UiFakeGatewayApi()
        gateway.failCommands = true
        val vm = buildUiViewModel(gateway = gateway)

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                DashboardScreen(
                    clock = { composeRule.mainClock.currentTime },
                    viewModel = vm,
                    onOpenVoice = {},
                    onOpenSettings = {},
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        composeRule.onNodeWithText("Unlock").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        val hold = composeRule.onNodeWithContentDescription("Hold to Unlock")
        hold.performTouchInput { down(center) }
        // Stationary finger: no move events at all.
        composeRule.mainClock.advanceTimeBy(HOLD_TO_CONFIRM_MS + 100L)
        composeRule.onRoot().performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(listOf(CommandAction.UNLOCK), gateway.dispatched)
        composeRule.onNodeWithText("Confirm Unlock").assertIsDisplayed()
        composeRule.onNodeWithText("Back").assertIsDisplayed()
        composeRule.onNodeWithText("Near car").assertIsNotDisplayed()
    }

    @Test
    fun stationaryFingerConfirmsAtAbout1500Ms() {
        var confirmed = 0
        var cancelled = 0
        var confirmedAtMs = -1L

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                HoldToConfirmButton(
                    clock = { composeRule.mainClock.currentTime },
                    label = "Frunk",
                    onConfirmed = {
                        confirmed += 1
                        confirmedAtMs = composeRule.mainClock.currentTime
                    },
                    onHoldCancelled = { cancelled += 1 },
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        val button = composeRule.onNodeWithContentDescription("Hold to Frunk")
        val downAtMs = composeRule.mainClock.currentTime
        // Finger goes down and never moves: no further pointer events are injected.
        button.performTouchInput { down(center) }

        composeRule.mainClock.advanceTimeBy(1_450L)
        assertEquals(0, confirmed)

        composeRule.mainClock.advanceTimeBy(150L)
        assertEquals(1, confirmed)
        val heldMs = confirmedAtMs - downAtMs
        assertTrue("confirmed after $heldMs ms", heldMs in 1_500L..1_700L)

        // Still held and still: must not fire again.
        composeRule.mainClock.advanceTimeBy(3_000L)
        assertEquals(1, confirmed)

        button.performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(1, confirmed)
        assertEquals(0, cancelled)
    }

    @Test
    fun stationaryFingerReleasedEarlyNeverConfirms() {
        var confirmed = 0
        var cancelled = 0

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                HoldToConfirmButton(
                    clock = { composeRule.mainClock.currentTime },
                    label = "Unlock",
                    onConfirmed = { confirmed += 1 },
                    onHoldCancelled = { cancelled += 1 },
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        val button = composeRule.onNodeWithContentDescription("Hold to Unlock")
        button.performTouchInput { down(center) }
        composeRule.mainClock.advanceTimeBy(1_000L)
        button.performTouchInput { up() }
        composeRule.mainClock.advanceTimeBy(2_000L)
        assertEquals(0, confirmed)
        assertEquals(1, cancelled)
    }

    @Test
    fun dashboardTrunkAndGarageDispatchOnlyAfterHold() {
        val gateway = UiFakeGatewayApi()
        val vm = buildUiViewModel(gateway = gateway)

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                DashboardScreen(
                    clock = { composeRule.mainClock.currentTime },
                    viewModel = vm,
                    onOpenVoice = {},
                    onOpenSettings = {},
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        // Rear trunk -> opens confirmation overlay; early release sends nothing; full hold dispatches trunk_toggle.
        scrollToDashboardControl("Rear trunk").performClick()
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
        // The confirmation screen stays up after the command; Back returns to the options list.
        composeRule.onNodeWithText("Confirm Rear trunk").assertIsDisplayed()
        composeRule.onNodeWithText("Back").performClick()
        composeRule.mainClock.advanceTimeByFrame()

        // Scroll down to Garage (below Frunk in the lazy list) -> opens confirmation overlay; full hold dispatches garage_homelink.
        scrollToDashboardControl("Garage").performClick()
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
                    clock = { composeRule.mainClock.currentTime },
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

    @Test
    fun confirmationButtonStaysVisibleAndAllowsAnotherFullHold() {
        val gateway = UiFakeGatewayApi()
        val vm = buildUiViewModel(gateway = gateway)

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                DashboardScreen(
                    viewModel = vm,
                    onOpenVoice = {},
                    onOpenSettings = {},
                    clock = { composeRule.mainClock.currentTime },
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("Unlock").performClick()
        composeRule.mainClock.advanceTimeByFrame()

        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        gateway.gate = gate
        val hold = composeRule.onNodeWithContentDescription("Hold to Unlock")
        val initialBounds = hold.fetchSemanticsNode().boundsInRoot
        hold.performTouchInput { down(center) }
        composeRule.mainClock.advanceTimeBy(HOLD_TO_CONFIRM_MS + 100L)
        composeRule.mainClock.advanceTimeByFrame()

        assertEquals(listOf(CommandAction.UNLOCK), gateway.dispatched)
        hold.assertIsDisplayed()
        hold.assertIsNotEnabled()
        composeRule.onNodeWithText("Sending…").assertIsDisplayed()

        gate.complete(Unit)
        gateway.gate = null
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()

        // Keeping the same finger down after completion must not send another command.
        composeRule.mainClock.advanceTimeBy(HOLD_TO_CONFIRM_MS + 500L)
        assertEquals(listOf(CommandAction.UNLOCK), gateway.dispatched)
        composeRule.onRoot().performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()

        hold.assertIsDisplayed()
        hold.assertIsEnabled()
        composeRule.onNodeWithText("Car unlocked.").assertIsDisplayed()
        val buttonTop = hold.fetchSemanticsNode().boundsInRoot.bottom
        val resultTop = composeRule.onNodeWithText("Car unlocked.").fetchSemanticsNode().boundsInRoot.top
        assertTrue(resultTop >= buttonTop)

        hold.performTouchInput { down(center) }
        composeRule.mainClock.advanceTimeBy(HOLD_TO_CONFIRM_MS + 100L)
        composeRule.onRoot().performTouchInput { up() }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals(listOf(CommandAction.UNLOCK, CommandAction.UNLOCK), gateway.dispatched)

        composeRule.onNodeWithText("Back").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("Unlock").assertIsDisplayed()
        assertTrue(initialBounds.height > 0f)
    }

    @Test
    fun singleTapButtonRemainsWithResultBelowItAndStatusAppearsOnce() {
        val gateway = UiFakeGatewayApi()
        val vm = buildUiViewModel(gateway = gateway)

        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            MaterialTheme {
                DashboardScreen(
                    viewModel = vm,
                    onOpenVoice = {},
                    onOpenSettings = {},
                    clock = { composeRule.mainClock.currentTime },
                )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText("Lock").performClick()
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()

        assertEquals(listOf(CommandAction.LOCK), gateway.dispatched)
        composeRule.onNodeWithText("Lock").assertIsDisplayed()
        val result = composeRule.onNodeWithText("Car locked.")
        result.assertIsDisplayed()
        assertTrue(
            result.fetchSemanticsNode().boundsInRoot.top >=
                composeRule.onNodeWithText("Lock").fetchSemanticsNode().boundsInRoot.bottom,
        )
        composeRule.onNodeWithText("Layout: Auto").assertDoesNotExist()
        composeRule.onNodeWithText("Cached status").assertDoesNotExist()
    }


    @Test
    fun climateOffShowsNeedsClimateHintUnderHeatButtonsThatStayEnabled() {
        val gateway = UiFakeGatewayApi()
        val vm = buildUiViewModel(gateway = gateway)

        composeRule.setContent {
            MaterialTheme {
                DashboardScreen(
                    viewModel = vm,
                    onOpenVoice = {},
                    onOpenSettings = {},
                    clock = { composeRule.mainClock.currentTime },
                )
            }
        }
        composeRule.waitForIdle()
        // The fake gateway reports climate off in cached status.
        assertEquals(false, vm.state.value.climateOn)
        assertTrue(vm.state.value.cachedStatus != null)

        scrollToDashboardControl("Steering wheel heat off")
        val hints = composeRule.onAllNodesWithText(NEEDS_CLIMATE_ON)
        assertEquals(3, hints.fetchSemanticsNodes().size)
        composeRule.onNodeWithText("Seat heat").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("Steering wheel heat on").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("Steering wheel heat off").assertIsDisplayed().assertIsEnabled()
    }

    private fun scrollToDashboardControl(label: String): SemanticsNodeInteraction {
        val previous = composeRule.mainClock.autoAdvance
        composeRule.mainClock.autoAdvance = true
        try {
            composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(label))
            composeRule.waitForIdle()
        } finally {
            composeRule.mainClock.autoAdvance = previous
        }
        composeRule.mainClock.advanceTimeByFrame()
        return composeRule.onNodeWithText(label)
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
    var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var failCommands = false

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
        gate?.await()
        if (failCommands) {
            return GatewayResult.Failure(GatewayFailureKind.NETWORK, "placeholder network failure")
        }
        return GatewayResult.Success(
            CommandResponse(true, action.pathSegment, "req_${dispatched.size}", wokeCar = false, executedAt = "2026-12-26T17:50:05Z"),
            200,
        )
    }
}
