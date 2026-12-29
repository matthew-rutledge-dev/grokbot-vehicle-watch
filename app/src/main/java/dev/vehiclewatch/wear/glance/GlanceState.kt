package dev.vehiclewatch.wear.glance

import dev.vehiclewatch.wear.core.data.GlanceSnapshot
import dev.vehiclewatch.wear.core.model.CommandAction
import java.time.Instant
import java.time.OffsetDateTime
import kotlin.math.roundToInt

enum class TileChip(val id: String, val label: String) {
    LOCK("vehicle_lock", "Lock"),
    OPEN("vehicle_open", "Open"),
}

enum class TileClick {
    NONE,
    LOCK,
}

data class TileState(
    val enrolled: Boolean,
    val headline: String,
    val battery: String,
    val details: String,
    val freshness: String,
    val stale: Boolean,
    val chips: List<TileChip>,
    val contentDescription: String,
)

data class ComplicationState(
    val batteryPercent: Int?,
    val text: String,
    val title: String,
    val contentDescription: String,
)

/** Pure mapping from local cached data to glanceable text. Never accesses the network. */
object GlanceMapper {
    const val PAIR_MESSAGE = "Open VehicleWatch to pair"
    const val STALE_AFTER_SECONDS = 15 * 60L

    fun ageSeconds(snapshot: GlanceSnapshot, nowEpochMs: Long): Long? {
        val status = snapshot.status ?: return null
        val updated = parseTime(status.updatedAt)
        val cachedAt = snapshot.cachedAtEpochMs
        return when {
            cachedAt != null -> status.staleSeconds.coerceAtLeast(0).toLong() +
                ((nowEpochMs - cachedAt) / 1000L).coerceAtLeast(0L)
            updated != null -> ((nowEpochMs - updated) / 1000L).coerceAtLeast(0L)
            else -> status.staleSeconds.coerceAtLeast(0).toLong()
        }
    }

    fun formatAge(ageSeconds: Long?): String = when {
        ageSeconds == null -> "Age unknown"
        ageSeconds < 60 -> "Updated just now"
        ageSeconds < 3600 -> "Updated ${ageSeconds / 60} min ago"
        ageSeconds < 86400 -> "Updated ${ageSeconds / 3600} h ago"
        else -> "Updated ${ageSeconds / 86400} d ago"
    }

    fun tile(snapshot: GlanceSnapshot, nowEpochMs: Long, message: String? = null): TileState {
        if (!snapshot.enrolled) {
            return TileState(
                enrolled = false,
                headline = "VehicleWatch",
                battery = "",
                details = PAIR_MESSAGE,
                freshness = "",
                stale = false,
                chips = listOf(TileChip.OPEN),
                contentDescription = PAIR_MESSAGE,
            )
        }
        val chips = listOf(TileChip.LOCK, TileChip.OPEN)
        val status = snapshot.status
            ?: return TileState(
                enrolled = true,
                headline = "VehicleWatch",
                battery = "--",
                details = "No cached status",
                freshness = message ?: "Open the app to refresh",
                stale = false,
                chips = chips,
                contentDescription = listOfNotNull("VehicleWatch", "No cached status", message).joinToString(". "),
            )
        val battery = "${status.batteryPct.coerceIn(0, 100)}%"
        val lock = if (status.locked) "Locked" else "Unlocked"
        val temp = if (status.insideTempC.isFinite()) "Inside ${status.insideTempC.roundToInt()}°C" else "Inside --"
        val details = "$lock · $temp"
        val age = ageSeconds(snapshot, nowEpochMs)
        val freshness = formatAge(age)
        return TileState(
            enrolled = true,
            headline = "VehicleWatch",
            battery = battery,
            details = details,
            freshness = if (message == null) freshness else "$message · $freshness",
            stale = age == null || age >= STALE_AFTER_SECONDS,
            chips = chips,
            contentDescription = listOfNotNull(
                "VehicleWatch", "Battery $battery", lock, temp, freshness, message,
            ).joinToString(". "),
        )
    }

    fun complication(snapshot: GlanceSnapshot, nowEpochMs: Long): ComplicationState {
        if (!snapshot.enrolled) {
            return ComplicationState(null, "--", "Pair", PAIR_MESSAGE)
        }
        val status = snapshot.status
            ?: return ComplicationState(null, "--", "Car", "VehicleWatch. No cached status")
        val battery = status.batteryPct.coerceIn(0, 100)
        val lock = if (status.locked) "Locked" else "Unlocked"
        return ComplicationState(
            batteryPercent = battery,
            text = "$battery%",
            title = lock,
            contentDescription = "VehicleWatch. Battery $battery percent. $lock. " +
                formatAge(ageSeconds(snapshot, nowEpochMs)),
        )
    }

    /** Only the Lock chip may issue a command, and only while enrolled. */
    fun click(clickId: String?, enrolled: Boolean): TileClick =
        if (enrolled && clickId == TileChip.LOCK.id) TileClick.LOCK else TileClick.NONE

    fun commandFor(click: TileClick): CommandAction? = when (click) {
        TileClick.LOCK -> CommandAction.LOCK
        TileClick.NONE -> null
    }

    private fun parseTime(value: String): Long? =
        try {
            Instant.parse(value).toEpochMilli()
        } catch (_: Exception) {
            try {
                OffsetDateTime.parse(value).toInstant().toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
}
