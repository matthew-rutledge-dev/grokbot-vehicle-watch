package dev.vehiclewatch.wear.glance

import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.feature.dashboard.CommandOutcome
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Executes only the Lock action exposed by the tile. */
class TileLockController(
    private val isEnrolled: suspend () -> Boolean,
    private val execute: suspend (CommandAction) -> CommandOutcome,
    private val markCachedLocked: suspend () -> Unit,
    private val refreshGlance: suspend () -> Unit,
    private val busy: AtomicBoolean = AtomicBoolean(false),
) {
    /** Returns a short user-facing result, or null when the click does nothing. */
    suspend fun handle(clickId: String?): String? {
        if (GlanceMapper.click(clickId, enrolled = true) != TileClick.LOCK) return null
        if (!isEnrolled()) return null
        val action = GlanceMapper.commandFor(GlanceMapper.click(clickId, enrolled = true)) ?: return null
        if (action != CommandAction.LOCK) return null
        if (!busy.compareAndSet(false, true)) return "Lock in progress"
        try {
            return when (val outcome = execute(action)) {
                is CommandOutcome.Success -> {
                    markCachedLocked()
                    try {
                        refreshGlance()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // The lock succeeded; the periodic refresh will update the tile later.
                    }
                    "Car locked"
                }
                is CommandOutcome.Failed ->
                    if (outcome.revoked) GlanceMapper.PAIR_MESSAGE else "Lock failed; open app"
                CommandOutcome.BlockedWatchLocked -> "Unlock watch to lock car"
                CommandOutcome.BlockedWristLockMissing -> "Set a watch screen lock"
                CommandOutcome.DuplicateIgnored -> "Lock in progress"
                is CommandOutcome.StatusSuccess -> "Lock failed; open app"
            }
        } finally {
            busy.set(false)
        }
    }
}
