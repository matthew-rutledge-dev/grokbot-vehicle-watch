package dev.vehiclewatch.wear.feature.voice

import dev.vehiclewatch.wear.core.crypto.DeviceSecurity
import dev.vehiclewatch.wear.core.crypto.WatchKeyManager
import dev.vehiclewatch.wear.core.data.InMemoryEnrollmentStore
import dev.vehiclewatch.wear.core.data.InMemoryStatusCache
import dev.vehiclewatch.wear.core.data.InMemoryWatchPreferences
import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.CommandRequest
import dev.vehiclewatch.wear.core.model.CommandResponse
import dev.vehiclewatch.wear.core.model.EnrollRequest
import dev.vehiclewatch.wear.core.model.EnrollResponse
import dev.vehiclewatch.wear.core.model.HealthResponse
import dev.vehiclewatch.wear.core.model.StatusResponse
import dev.vehiclewatch.wear.core.network.GatewayApi
import dev.vehiclewatch.wear.core.network.GatewayResult
import dev.vehiclewatch.wear.feature.dashboard.VehicleCommandExecutor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AdditionalVoiceControlsTest {
    private val sent = mutableListOf<Pair<CommandAction, CommandRequest>>()

    private fun vm(scope: TestScope): VoiceViewModel {
        val gateway = object : GatewayApi {
            override suspend fun health(): GatewayResult<HealthResponse> = error("unused")
            override suspend fun enroll(request: EnrollRequest): GatewayResult<EnrollResponse> = error("unused")
            override suspend fun status(): GatewayResult<StatusResponse> = error("unused")
            override suspend fun command(
                action: CommandAction,
                request: CommandRequest,
            ): GatewayResult<CommandResponse> {
                sent += action to request
                return GatewayResult.Success(
                    CommandResponse(true, action.pathSegment, "req_example", false, "2026-12-26T17:50:05Z"),
                    200,
                )
            }
        }
        val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val executor = VehicleCommandExecutor(
            deviceSecurity = object : DeviceSecurity {
                override fun isDeviceSecure() = true
                override fun isDeviceLocked() = false
            },
            keyManager = object : WatchKeyManager {
                override fun hasKey() = true
                override fun generateKey(attestationChallenge: ByteArray?) = Unit
                override fun publicKeySpkiB64(): String = "cGs="
                override fun keyAttestationChainB64(): List<String>? = null
                override fun sign(data: ByteArray): ByteArray = byteArrayOf(1)
                override fun deleteKey() = Unit
            },
            enrollmentStore = InMemoryEnrollmentStore(),
            statusCache = InMemoryStatusCache(),
            gatewayProvider = { gateway },
            wipeLocalEnrollment = {},
            keystoreDispatcher = dispatcher,
        )
        return VoiceViewModel(
            deviceSecurity = object : DeviceSecurity {
                override fun isDeviceSecure() = true
                override fun isDeviceLocked() = false
            },
            preferences = InMemoryWatchPreferences(),
            executor = executor,
            recognizer = FakeSpeechRecognizerClient(),
            speaker = RecordingSpeechSpeaker(),
            scope = scope.backgroundScope,
        )
    }

    @Test
    fun highRiskVoiceCommandsRequireConfirmation() = runTest {
        val vm = vm(this)
        val cases = listOf(
            "sentry off" to CommandAction.SENTRY_OFF,
            "vent windows" to CommandAction.WINDOWS_VENT,
            "open charge port" to CommandAction.CHARGE_PORT_OPEN,
            "honk" to CommandAction.HONK_HORN,
            "pet mode off" to CommandAction.PET_MODE_OFF,
            "dog mode off" to CommandAction.PET_MODE_OFF,
        )
        for ((phrase, action) in cases) {
            val before = sent.size
            vm.handleUtterance(phrase)
            testScheduler.runCurrent()
            assertEquals(before, sent.size)
            assertEquals(action, vm.state.value.pendingConfirmation?.action)
            vm.confirmPendingHold()
            testScheduler.runCurrent()
            assertEquals(before + 1, sent.size)
            assertEquals(action, sent.last().first)
            vm.cancelPending()
        }
    }

    @Test
    fun singleTapVoiceCommandsSendDirectlyIncludingSeatHeatLevel() = runTest {
        val vm = vm(this)
        vm.handleUtterance("find my car")
        testScheduler.runCurrent()
        assertNull(vm.state.value.pendingConfirmation)
        assertEquals(CommandAction.FLASH_LIGHTS, sent.last().first)

        vm.handleUtterance("seat heat high")
        testScheduler.runCurrent()
        assertEquals(CommandAction.SEAT_HEAT_DRIVER, sent.last().first)
        assertEquals(3, sent.last().second.level)

        vm.handleUtterance("dog mode on")
        testScheduler.runCurrent()
        assertNull(vm.state.value.pendingConfirmation)
        assertEquals(CommandAction.PET_MODE_ON, sent.last().first)
        assertEquals(3, sent.size)
    }
}
