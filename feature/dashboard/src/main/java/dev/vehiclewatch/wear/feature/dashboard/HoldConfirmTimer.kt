package dev.vehiclewatch.wear.feature.dashboard

/**
 * Pure timing logic for a press-and-hold confirmation.
 *
 * The hold is measured against a monotonic clock ([android.os.SystemClock.uptimeMillis] on
 * device) from the moment the finger goes down. Completion depends only on elapsed time,
 * never on pointer movement, so a perfectly still finger confirms at [durationMs].
 */
class HoldConfirmTimer(
    val durationMs: Long = HOLD_TO_CONFIRM_MS,
    private val clock: () -> Long,
) {
    private var startedAtMs: Long? = null
    private var finished = false

    val isRunning: Boolean get() = startedAtMs != null && !finished

    /** Starts (or restarts) the hold at the current clock time. */
    fun start(): Long {
        val now = clock()
        startedAtMs = now
        finished = false
        return now
    }

    fun elapsedMs(): Long {
        val start = startedAtMs ?: return 0L
        return (clock() - start).coerceAtLeast(0L)
    }

    fun remainingMs(): Long = (durationMs - elapsedMs()).coerceAtLeast(0L)

    /** Ring fill fraction, 0..1, from the same clock that decides completion. */
    fun progress(): Float {
        if (durationMs <= 0L) return 1f
        return (elapsedMs().toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    }

    fun isDue(): Boolean = isRunning && elapsedMs() >= durationMs

    /**
     * Marks the hold complete if it is due. Returns true exactly once per [start];
     * later calls (or calls after [cancel]) return false.
     */
    fun tryComplete(): Boolean {
        if (!isDue()) return false
        finished = true
        return true
    }

    /** Marks complete without a clock check (used only when the clock did not advance at all). */
    fun completeAfterDelay(): Boolean {
        if (!isRunning) return false
        finished = true
        return true
    }

    /** Stops the hold without completing. Returns the elapsed time for logging. */
    fun cancel(): Long {
        val elapsed = elapsedMs()
        startedAtMs = null
        finished = true
        return elapsed
    }
}
