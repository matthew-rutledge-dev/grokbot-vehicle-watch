package dev.vehiclewatch.wear.core.proximity

import dev.vehiclewatch.wear.core.data.ParkingFix
import dev.vehiclewatch.wear.core.data.ParkingStore
import dev.vehiclewatch.wear.core.model.ProximityState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Combines passive BLE, the near/away engine, and watch-local GPS fallback.
 * Parking coordinates are written only to [ParkingStore] on the watch.
 */
class ProximityRepository(
    private val parkingStore: ParkingStore,
    private val locationSource: WatchLocationSource,
    private val scanner: TeslaBleProximityScanner,
    private val engine: ProximityStateEngine,
    private val gpsFallback: GpsProximityFallback,
    private val clock: () -> Long,
    private val scope: CoroutineScope,
    private val tickIntervalMs: Long = 1_000L,
) {
    private val mutex = Mutex()
    private val mutableSnapshot = MutableStateFlow(ProximitySnapshot.Unknown)
    val snapshot: StateFlow<ProximitySnapshot> = mutableSnapshot.asStateFlow()
    val state: StateFlow<ProximityState>
        get() = engine.state

    private var tickJob: Job? = null
    private var bleUnavailable: BleUnavailableReason? = BleUnavailableReason.STOPPED

    fun start() {
        scanner.onForeground()
        bleUnavailable = scanner.status.value.readiness.toUnavailableReason()
        tickJob?.cancel()
        tickJob = scope.launch {
            while (isActive) {
                refresh()
                delay(tickIntervalMs)
            }
        }
        scope.launch { refresh() }
    }

    fun stop() {
        tickJob?.cancel()
        tickJob = null
        scanner.onBackground()
        bleUnavailable = BleUnavailableReason.STOPPED
        engine.reset()
        mutableSnapshot.value = ProximitySnapshot.Unknown
    }

    fun onBleSighting(sighting: BleSighting) {
        scope.launch {
            mutex.withLock {
                engine.onAdvertisement(sighting.rssiDbm, sighting.timestampEpochMs)
                bleUnavailable = null
                maybeRecordBleParking()
                publishLocked()
            }
        }
    }

    suspend fun saveUserParkingPin(fix: WatchFix) {
        parkingStore.writeUserPin(
            ParkingFix(
                latitude = fix.latitude,
                longitude = fix.longitude,
                recordedAtEpochMs = fix.recordedAtEpochMs,
            ),
        )
        refresh()
    }

    suspend fun refresh() {
        // Location lookups and parking reads are binder/disk work; keep them off Main.
        withContext(Dispatchers.IO) {
            refreshLocked()
        }
    }

    private suspend fun refreshLocked() {
        mutex.withLock {
            scanner.status.value.let { status ->
                if (!status.scanning) {
                    bleUnavailable = status.readiness.toUnavailableReason()
                        ?: BleUnavailableReason.STOPPED
                }
            }
            engine.onTick(clock())
            if (engine.state.value == ProximityState.NEAR && !engine.isStale(clock())) {
                maybeRecordBleParking()
            }
            publishLocked()
        }
    }

    private suspend fun maybeRecordBleParking() {
        if (engine.state.value != ProximityState.NEAR) return
        val fix = locationSource.lastKnownFix() ?: return
        if (!gpsFallback.isFreshAccurateFix(fix)) return
        parkingStore.write(
            ParkingFix(
                latitude = fix.latitude,
                longitude = fix.longitude,
                recordedAtEpochMs = clock(),
            ),
        )
    }

    private suspend fun publishLocked() {
        val bleReady = scanner.status.value.scanning && scanner.currentReadiness() == BleScanReadiness.READY
        val bleFresh = bleReady && !engine.isStale(clock())
        if (bleFresh && engine.state.value == ProximityState.NEAR) {
            mutableSnapshot.value = ProximitySnapshot(
                state = ProximityState.NEAR,
                source = ProximitySource.BLE,
                confidence = 0.9f,
                smoothedRssiDbm = engine.smoothedRssiDbm.value,
                bleAvailable = true,
            )
            return
        }
        if (bleFresh && engine.state.value == ProximityState.AWAY) {
            mutableSnapshot.value = ProximitySnapshot(
                state = ProximityState.AWAY,
                source = ProximitySource.BLE,
                confidence = 0.8f,
                smoothedRssiDbm = engine.smoothedRssiDbm.value,
                bleAvailable = true,
            )
            return
        }

        val fallback = gpsFallback.evaluate(
            currentFix = locationSource.lastKnownFix(),
            parkingPin = parkingStore.readPreferredPin(),
            locationPermissionGranted = locationSource.hasLocationPermission(),
        )
        mutableSnapshot.value = when (fallback.decision) {
            GpsFallbackDecision.NEAR -> ProximitySnapshot(
                state = ProximityState.NEAR,
                source = ProximitySource.GPS_FALLBACK,
                confidence = 0.45f,
                bleAvailable = bleReady,
                gpsFallbackUsed = true,
            )
            GpsFallbackDecision.AWAY, GpsFallbackDecision.UNAVAILABLE -> ProximitySnapshot(
                state = ProximityState.AWAY,
                source = if (fallback.decision == GpsFallbackDecision.AWAY) {
                    ProximitySource.GPS_FALLBACK
                } else {
                    ProximitySource.NONE
                },
                confidence = 0.2f,
                bleAvailable = bleReady,
                gpsFallbackUsed = fallback.decision == GpsFallbackDecision.AWAY,
            )
        }
    }
}

private fun BleScanReadiness.toUnavailableReason(): BleUnavailableReason? = when (this) {
    BleScanReadiness.READY -> null
    BleScanReadiness.PERMISSION_DENIED -> BleUnavailableReason.PERMISSION_DENIED
    BleScanReadiness.ADAPTER_OFF -> BleUnavailableReason.ADAPTER_OFF
    BleScanReadiness.ADAPTER_MISSING -> BleUnavailableReason.ADAPTER_MISSING
}
