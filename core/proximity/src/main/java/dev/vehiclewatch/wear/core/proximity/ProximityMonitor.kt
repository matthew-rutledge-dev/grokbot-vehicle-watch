package dev.vehiclewatch.wear.core.proximity

import dev.vehiclewatch.wear.core.model.ProximityState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/** Passive BLE advertisement monitor with GPS fallback. Implemented in the proximity PR. */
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
