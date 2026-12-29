package dev.vehiclewatch.wear.core.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.vehiclewatch.wear.core.model.StatusResponse
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GlanceStoreTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private val status = StatusResponse(
        ok = true, asleep = false, updatedAt = "2026-12-26T17:48:12Z", staleSeconds = 108,
        batteryPct = 78, rangeMi = 238, chargingState = "Disconnected", locked = false,
        climateOn = false, insideTempC = 14.2, outsideTempC = 6.0, defrostOn = false,
        sentryOn = true, trunkOpen = false, frunkOpen = false,
    )

    @Test fun notifiesOnStatusAndEnrollmentChangesOnly() = runTest {
        val snapshots = mutableListOf<GlanceSnapshot>()
        lateinit var store: DataStoreWatchLocalStore
        val dataStore = PreferenceDataStoreFactory.create(
            produceFile = { File(temporaryFolder.root, "glance.preferences_pb") },
        )
        store = DataStoreWatchLocalStore(dataStore) { snapshots += store.readGlance() }

        store.saveEnrollment(EnrollmentMetadata("https://watch-gateway.example.com", "dev_example", "default", "2026-12-26T17:50:00Z"))
        store.writeStatus(status)
        val cachedAt = store.readGlance().cachedAtEpochMs
        store.writeStatus(status)
        assertEquals(2, snapshots.size)
        store.writeParking(ParkingFix(0.0, 0.0, 1L))
        store.writeTtsConfirmationsEnabled(false)
        assertEquals(2, snapshots.size)

        store.markCachedLocked()
        assertEquals(3, snapshots.size)
        assertTrue(store.readGlance().status!!.locked)
        assertEquals(cachedAt, store.readGlance().cachedAtEpochMs)

        store.clearEnrollment()
        assertEquals(4, snapshots.size)
        assertFalse(snapshots.last().enrolled)
        assertNull(snapshots.last().status)
        store.markCachedLocked()
        assertNull(store.readStatus())
    }

    @Test fun refreshFailureDoesNotFailTheWrite() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            produceFile = { File(temporaryFolder.root, "glance_failure.preferences_pb") },
        )
        val store = DataStoreWatchLocalStore(dataStore) { error("refresh failed") }
        store.writeStatus(status)
        assertEquals(status, store.readStatus())
    }
}
