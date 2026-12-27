package dev.vehiclewatch.wear.core.proximity

/**
 * Rolling-window mean plus exponential moving average for noisy BLE RSSI.
 * Pure Kotlin so unit tests can feed a fixed sample sequence.
 */
class RssiSmoother(
    private val windowSize: Int = 5,
    private val emaAlpha: Double = 0.4,
) {
    private val window = ArrayDeque<Int>(windowSize)
    private var ema: Double? = null

    val sampleCount: Int
        get() = window.size

    fun add(rssiDbm: Int) {
        if (window.size == windowSize) {
            window.removeFirst()
        }
        window.addLast(rssiDbm)
        val previous = ema
        ema = if (previous == null) {
            rssiDbm.toDouble()
        } else {
            emaAlpha * rssiDbm + (1.0 - emaAlpha) * previous
        }
    }

    fun windowMean(): Double? {
        if (window.isEmpty()) return null
        return window.average()
    }

    fun emaValue(): Double? = ema

    /** Combined smoother: average of the rolling window, falling back to EMA. */
    fun smoothed(): Double? = windowMean() ?: ema

    fun reset() {
        window.clear()
        ema = null
    }
}
