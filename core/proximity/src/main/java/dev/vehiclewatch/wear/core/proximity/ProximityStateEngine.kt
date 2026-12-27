package dev.vehiclewatch.wear.core.proximity

import dev.vehiclewatch.wear.core.model.ProximityState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ProximityEngineConfig(
    val enterRssiDbm: Int = -78,
    val exitRssiDbm: Int = -88,
    val debounceMs: Long = 3_000L,
    val staleTimeoutMs: Long = 25_000L,
    val minEnterSamples: Int = 3,
    val windowSize: Int = 5,
    val emaAlpha: Double = 0.4,
) {
    init {
        require(enterRssiDbm > exitRssiDbm) {
            "Enter RSSI must be stronger than exit RSSI so hysteresis can prevent flapping"
        }
    }
}

/**
 * Deterministic near/away state machine. [clock] is injected so tests can advance time
 * without sleeping. Enter [ProximityState.NEAR] only after smoothed RSSI stays at or
 * above the enter threshold across the debounce window; leave on a sustained weak
 * RSSI or when advertisements go stale.
 */
class ProximityStateEngine(
    private val clock: () -> Long,
    private val config: ProximityEngineConfig = ProximityEngineConfig(),
) {
    private val smoother = RssiSmoother(config.windowSize, config.emaAlpha)
    private val mutableState = MutableStateFlow(ProximityState.UNKNOWN)
    private val mutableSmoothedRssi = MutableStateFlow<Int?>(null)

    private var lastSightingAtMs: Long? = null
    private var enterCandidateSinceMs: Long? = null
    private var exitCandidateSinceMs: Long? = null

    val state: StateFlow<ProximityState> = mutableState.asStateFlow()
    val smoothedRssiDbm: StateFlow<Int?> = mutableSmoothedRssi.asStateFlow()

    val lastSightingEpochMs: Long?
        get() = lastSightingAtMs

    fun onAdvertisement(rssiDbm: Int, timestampEpochMs: Long = clock()) {
        smoother.add(rssiDbm)
        lastSightingAtMs = timestampEpochMs
        mutableSmoothedRssi.value = smoother.smoothed()?.toInt()
        evaluate(timestampEpochMs)
    }

    fun onTick(nowEpochMs: Long = clock()) {
        evaluate(nowEpochMs)
    }

    fun isStale(nowEpochMs: Long = clock()): Boolean {
        val last = lastSightingAtMs ?: return true
        return nowEpochMs - last > config.staleTimeoutMs
    }

    fun reset() {
        smoother.reset()
        lastSightingAtMs = null
        enterCandidateSinceMs = null
        exitCandidateSinceMs = null
        mutableSmoothedRssi.value = null
        mutableState.value = ProximityState.UNKNOWN
    }

    private fun evaluate(nowEpochMs: Long) {
        if (isStale(nowEpochMs)) {
            enterCandidateSinceMs = null
            exitCandidateSinceMs = null
            if (lastSightingAtMs != null) {
                mutableState.value = ProximityState.AWAY
            }
            return
        }

        val smoothed = smoother.smoothed() ?: return
        mutableSmoothedRssi.value = smoothed.toInt()
        val current = mutableState.value

        if (current != ProximityState.NEAR) {
            exitCandidateSinceMs = null
            if (smoothed >= config.enterRssiDbm && smoother.sampleCount >= config.minEnterSamples) {
                val since = enterCandidateSinceMs ?: nowEpochMs.also { enterCandidateSinceMs = it }
                if (nowEpochMs - since >= config.debounceMs) {
                    mutableState.value = ProximityState.NEAR
                    enterCandidateSinceMs = null
                }
            } else {
                enterCandidateSinceMs = null
                if (current == ProximityState.UNKNOWN && lastSightingAtMs != null) {
                    mutableState.value = ProximityState.AWAY
                }
            }
            return
        }

        enterCandidateSinceMs = null
        if (smoothed <= config.exitRssiDbm) {
            val since = exitCandidateSinceMs ?: nowEpochMs.also { exitCandidateSinceMs = it }
            if (nowEpochMs - since >= config.debounceMs) {
                mutableState.value = ProximityState.AWAY
                exitCandidateSinceMs = null
            }
        } else {
            exitCandidateSinceMs = null
        }
    }
}
