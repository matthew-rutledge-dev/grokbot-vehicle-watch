package dev.vehiclewatch.wear.core.proximity

import dev.vehiclewatch.wear.core.data.InMemoryParkingStore
import dev.vehiclewatch.wear.core.data.ParkingFix
import dev.vehiclewatch.wear.core.data.ParkingSource
import dev.vehiclewatch.wear.core.model.ProximityState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProximityRepositoryTest {
    @Test
    fun bleNearUpdatesWatchLocalParkingPin() = runTest {
        val clock = FakeClock()
        val parking = InMemoryParkingStore()
        val location = FakeWatchLocationSource(
            fix = WatchFix(0.0, 0.0, accuracyMeters = 6f, recordedAtEpochMs = clock.now()),
        )
        val env = FakeBleEnvironment()
        val engine = ProximityStateEngine(clock::now)
        lateinit var repository: ProximityRepository
        val scanner = TeslaBleProximityScanner(
            environment = env,
            clock = clock::now,
            scope = this,
            onSighting = { repository.onBleSighting(it) },
        )
        repository = ProximityRepository(
            parkingStore = parking,
            locationSource = location,
            scanner = scanner,
            engine = engine,
            gpsFallback = GpsProximityFallback(clock::now),
            clock = clock::now,
            scope = this,
        )

        repository.start()
        runCurrent()
        repeat(3) {
            repository.onBleSighting(BleSighting(-70, clock.now()))
            runCurrent()
            clock.advance(1_000L)
        }
        clock.advance(3_000L)
        repository.refresh()

        assertEquals(ProximityState.NEAR, repository.snapshot.value.state)
        assertEquals(ProximitySource.BLE, repository.snapshot.value.source)
        val saved = parking.read()
        assertNotNull(saved)
        assertEquals(0.0, saved!!.latitude, 0.0)
        assertEquals(ParkingSource.BLE_LAST_SEEN, saved.source)
        repository.stop()
    }

    @Test
    fun gpsFallbackUsesSavedPinWhenBleUnavailable() = runTest {
        val clock = FakeClock()
        val parking = InMemoryParkingStore()
        parking.writeUserPin(
            ParkingFix(0.0, 0.0, clock.now(), ParkingSource.USER_PIN),
        )
        val location = FakeWatchLocationSource(
            permissionGranted = true,
            fix = WatchFix(0.0001, 0.0, accuracyMeters = 7f, recordedAtEpochMs = clock.now()),
        )
        val env = FakeBleEnvironment(bluetoothScanGranted = false)
        val engine = ProximityStateEngine(clock::now)
        val scanner = TeslaBleProximityScanner(
            environment = env,
            clock = clock::now,
            scope = this,
            onSighting = {},
        )
        val repository = ProximityRepository(
            parkingStore = parking,
            locationSource = location,
            scanner = scanner,
            engine = engine,
            gpsFallback = GpsProximityFallback(clock::now),
            clock = clock::now,
            scope = this,
        )

        repository.start()
        runCurrent()
        repository.refresh()

        assertEquals(ProximityState.NEAR, repository.snapshot.value.state)
        assertEquals(ProximitySource.GPS_FALLBACK, repository.snapshot.value.source)
        repository.stop()
    }

    @Test
    fun missingPinAndDeniedBluetoothDefaultToAway() = runTest {
        val clock = FakeClock()
        val parking = InMemoryParkingStore()
        val location = FakeWatchLocationSource(
            permissionGranted = true,
            fix = WatchFix(0.0, 0.0, accuracyMeters = 7f, recordedAtEpochMs = clock.now()),
        )
        val env = FakeBleEnvironment(adapterEnabled = false)
        val scanner = TeslaBleProximityScanner(
            environment = env,
            clock = clock::now,
            scope = this,
            onSighting = {},
        )
        val repository = ProximityRepository(
            parkingStore = parking,
            locationSource = location,
            scanner = scanner,
            engine = ProximityStateEngine(clock::now),
            gpsFallback = GpsProximityFallback(clock::now),
            clock = clock::now,
            scope = this,
        )

        repository.start()
        runCurrent()
        repository.refresh()

        assertEquals(ProximityState.AWAY, repository.snapshot.value.state)
        assertNull(parking.read())
        repository.stop()
    }
}
