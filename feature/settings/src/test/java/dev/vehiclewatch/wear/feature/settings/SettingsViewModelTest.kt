package dev.vehiclewatch.wear.feature.settings

import dev.vehiclewatch.wear.core.crypto.WatchKeyManager
import dev.vehiclewatch.wear.core.data.ConfirmGuardMode
import dev.vehiclewatch.wear.core.data.EnrollmentMetadata
import dev.vehiclewatch.wear.core.data.InMemoryEnrollmentStore
import dev.vehiclewatch.wear.core.data.InMemoryParkingStore
import dev.vehiclewatch.wear.core.data.InMemoryWatchPreferences
import dev.vehiclewatch.wear.core.data.ProximityOverride
import dev.vehiclewatch.wear.core.proximity.ProximitySnapshot
import dev.vehiclewatch.wear.core.proximity.WatchFix
import dev.vehiclewatch.wear.core.proximity.WatchLocationSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    @Test
    fun unenrollWipesKeypairAndMetadata() = runTest {
        val store = InMemoryEnrollmentStore()
        store.saveEnrollment(
            EnrollmentMetadata(
                gatewayBaseUrl = "https://watch-gateway.example.com",
                deviceId = "dev_a1b2c3d4e5f60718",
                vehicleAlias = "default",
                enrolledAt = "2026-12-26T17:50:00Z",
            ),
        )
        val keys = FakeWatchKeyManager().also { it.generateKey() }
        val viewModel = viewModel(store = store, keys = keys, scope = viewModelScope())
        advanceUntilIdle()
        viewModel.requestUnenroll()
        viewModel.confirmUnenroll()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.unenrolled)
        assertFalse(keys.hasKey())
        assertNull(store.read())
    }

    @Test
    fun saveAndClearParkedSpot() = runTest {
        val parking = InMemoryParkingStore()
        val viewModel = viewModel(parking = parking, scope = viewModelScope())
        advanceUntilIdle()
        viewModel.saveParkedSpot()
        advanceUntilIdle()
        assertNotNull(parking.readUserPin())
        assertTrue(viewModel.state.value.hasParkedSpot)
        viewModel.clearParkedSpot()
        advanceUntilIdle()
        assertNull(parking.readUserPin())
        assertFalse(viewModel.state.value.hasParkedSpot)
    }

    @Test
    fun persistsGuardModeAndTtsToggles() = runTest {
        val prefs = InMemoryWatchPreferences()
        val viewModel = viewModel(prefs = prefs, scope = viewModelScope())
        advanceUntilIdle()
        viewModel.setConfirmGuardMode(ConfirmGuardMode.TWO_TAP)
        viewModel.setTtsConfirmationsEnabled(false)
        viewModel.setOverride(ProximityOverride.AWAY)
        advanceUntilIdle()
        assertEquals(ConfirmGuardMode.TWO_TAP, prefs.read().confirmGuardMode)
        assertFalse(prefs.read().ttsConfirmationsEnabled)
        assertEquals(ProximityOverride.AWAY, prefs.read().proximityOverride)
        assertEquals("dev_…0718", SettingsViewModel.maskDeviceId("dev_a1b2c3d4e5f60718"))
    }

    private suspend fun viewModel(
        store: InMemoryEnrollmentStore = InMemoryEnrollmentStore(),
        parking: InMemoryParkingStore = InMemoryParkingStore(),
        prefs: InMemoryWatchPreferences = InMemoryWatchPreferences(),
        keys: FakeWatchKeyManager = FakeWatchKeyManager().also { it.generateKey() },
        scope: CoroutineScope,
    ): SettingsViewModel {
        if (store.read() == null) {
            store.saveEnrollment(
                EnrollmentMetadata(
                    gatewayBaseUrl = "https://watch-gateway.example.com",
                    deviceId = "dev_a1b2c3d4e5f60718",
                    vehicleAlias = "default",
                    enrolledAt = "2026-12-26T17:50:00Z",
                ),
            )
        }
        return SettingsViewModel(
        enrollmentStore = store,
        parkingStore = parking,
        preferences = prefs,
        keyManager = keys,
        locationSource = FakeLocationSource(),
        proximity = MutableStateFlow(ProximitySnapshot.AwaySafeDefault),
        wipeLocalEnrollment = { store.clear() },
        scope = scope,
        backgroundDispatcher = (scope.coroutineContext[kotlin.coroutines.ContinuationInterceptor] as kotlinx.coroutines.CoroutineDispatcher),
        clock = { 1_767_000_000_000L },
        )
    }
}

private fun TestScope.viewModelScope(): CoroutineScope =
    CoroutineScope(coroutineContext + Job())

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

private class FakeLocationSource : WatchLocationSource {
    override fun hasLocationPermission(): Boolean = true
    override fun lastKnownFix(): WatchFix =
        WatchFix(latitude = 0.0, longitude = 0.0, accuracyMeters = 8f, recordedAtEpochMs = 1_767_000_000_000L)
}
