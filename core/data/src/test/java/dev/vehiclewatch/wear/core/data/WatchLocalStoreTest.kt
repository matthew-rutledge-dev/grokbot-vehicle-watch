package dev.vehiclewatch.wear.core.data

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import dev.vehiclewatch.wear.core.model.StatusResponse
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WatchLocalStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var repository: WatchLocalRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dataStore = PreferenceDataStoreFactory.create(
            produceFile = { File(temporaryFolder.root, "vehicle_watch_local.preferences_pb") },
        )
        repository = WatchLocalRepository(DataStoreWatchLocalStore(dataStore))
        // Context is required by Robolectric even though this test injects a file-backed store.
        check(context.packageName.isNotBlank())
    }

    @Test
    fun storesEnrollmentStatusAndParkingWithoutSecrets() = runTest {
        repository.enrollment.saveEnrollment(
            EnrollmentMetadata(
                gatewayBaseUrl = "https://watch-gateway.example.com",
                deviceId = "dev_a1b2c3d4e5f60718",
                vehicleAlias = "default",
                enrolledAt = "2026-12-26T17:50:00Z",
            ),
        )
        repository.status.write(sampleStatus())
        repository.parking.write(
            ParkingFix(latitude = 0.0, longitude = 0.0, recordedAtEpochMs = 1_767_000_000_000L),
        )

        val enrollment = repository.enrollment.read()
        assertEquals("https://watch-gateway.example.com", enrollment?.gatewayBaseUrl)
        assertEquals("dev_a1b2c3d4e5f60718", enrollment?.deviceId)
        assertEquals("default", enrollment?.vehicleAlias)
        assertEquals(78, repository.status.read()?.batteryPct)
        assertEquals(0.0, repository.parking.read()?.latitude)

        repository.parking.writeUserPin(
            ParkingFix(
                latitude = 0.0,
                longitude = 0.0,
                recordedAtEpochMs = 1_767_000_000_100L,
                source = ParkingSource.USER_PIN,
            ),
        )
        assertEquals(ParkingSource.USER_PIN, repository.parking.readUserPin()?.source)
        assertEquals(ParkingSource.USER_PIN, repository.parking.readPreferredPin()?.source)

        repository.preferences.writeConfirmGuardMode(ConfirmGuardMode.TWO_TAP)
        repository.preferences.writeTtsConfirmationsEnabled(false)
        repository.preferences.writeProximityOverride(ProximityOverride.NEAR)
        val storedPrefs = repository.preferences.read()
        assertEquals(ConfirmGuardMode.TWO_TAP, storedPrefs.confirmGuardMode)
        assertEquals(false, storedPrefs.ttsConfirmationsEnabled)
        assertEquals(ProximityOverride.NEAR, storedPrefs.proximityOverride)
    }

    @Test
    fun clearEnrollmentWipesLocalWatchState() = runTest {
        repository.enrollment.saveEnrollment(
            EnrollmentMetadata(
                gatewayBaseUrl = "https://watch-gateway.example.com",
                deviceId = "dev_a1b2c3d4e5f60718",
                vehicleAlias = "default",
                enrolledAt = "2026-12-26T17:50:00Z",
            ),
        )
        repository.status.write(sampleStatus())
        repository.parking.write(
            ParkingFix(latitude = 0.0, longitude = 0.0, recordedAtEpochMs = 1L),
        )
        repository.parking.writeUserPin(
            ParkingFix(latitude = 0.0, longitude = 0.0, recordedAtEpochMs = 2L),
        )

        repository.clearEnrollment()

        assertNull(repository.enrollment.read())
        assertNull(repository.status.read())
        assertNull(repository.parking.read())
        assertNull(repository.parking.readUserPin())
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
