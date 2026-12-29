package dev.vehiclewatch.wear.core.proximity

import android.content.Context
import dev.vehiclewatch.wear.core.data.ParkingStore
import dev.vehiclewatch.wear.core.model.ProximityState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** Passive BLE advertisement monitor with GPS fallback. */
interface ProximityMonitor {
    val state: Flow<ProximityState>
    fun start()
    fun stop()
}

class IdleProximityMonitor : ProximityMonitor {
    private val mutableState = MutableStateFlow(ProximityState.UNKNOWN)
    override val state: Flow<ProximityState> = mutableState

    override fun start() {
        mutableState.value = ProximityState.UNKNOWN
    }

    override fun stop() {
        mutableState.value = ProximityState.UNKNOWN
    }
}

/**
 * Foreground proximity monitor. Scanning stops when [stop] is called (app backgrounded).
 */
class DefaultProximityMonitor(
    private val repository: ProximityRepository,
    private val scope: CoroutineScope,
) : ProximityMonitor {
    // Start/stop commands run in call order on a background thread, so BLE scan setup and
    // teardown (binder calls) never run on the main thread from Activity onStart/onStop.
    private val commands = Channel<Boolean>(Channel.UNLIMITED)

    init {
        scope.launch(Dispatchers.Default) {
            for (start in commands) {
                runCatching { if (start) repository.start() else repository.stop() }
                    .onFailure { error ->
                        BleScanLog.warn(if (start) "start" else "stop", error)
                    }
            }
        }
    }

    override val state: StateFlow<ProximityState> = repository.snapshot
        .map { it.state }
        .stateIn(scope, SharingStarted.Eagerly, ProximityState.UNKNOWN)

    val snapshot: StateFlow<ProximitySnapshot> = repository.snapshot

    override fun start() {
        commands.trySend(true)
    }

    override fun stop() {
        commands.trySend(false)
    }

    companion object {
        fun create(
            context: Context,
            parkingStore: ParkingStore,
            scope: CoroutineScope,
            clock: () -> Long = { System.currentTimeMillis() },
        ): DefaultProximityMonitor {
            lateinit var repository: ProximityRepository
            val engine = ProximityStateEngine(clock)
            val scanner = TeslaBleProximityScanner(
                environment = AndroidBleEnvironment(context, clock),
                clock = clock,
                scope = scope,
                onSighting = { sighting -> repository.onBleSighting(sighting) },
            )
            repository = ProximityRepository(
                parkingStore = parkingStore,
                locationSource = AndroidWatchLocationSource(context, clock),
                scanner = scanner,
                engine = engine,
                gpsFallback = GpsProximityFallback(clock),
                clock = clock,
                scope = scope,
            )
            return DefaultProximityMonitor(repository, scope)
        }
    }
}
