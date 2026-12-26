package dev.vehiclewatch.wear.core.network

import java.time.Clock
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** Tracks `serverEpoch - localEpoch` so signed timestamps stay inside the ±60 s window. */
class ClockOffset(
    private val clock: Clock = Clock.systemUTC(),
) {
    @Volatile
    var offsetSeconds: Long = 0
        private set

    fun localEpochSeconds(): Long = clock.instant().epochSecond

    fun adjustedEpochSeconds(): Long = localEpochSeconds() + offsetSeconds

    fun updateFromHttpDate(dateHeader: String?) {
        val serverEpoch = parseHttpDate(dateHeader) ?: return
        offsetSeconds = serverEpoch - localEpochSeconds()
    }

    fun updateFromServerTime(serverTime: String?) {
        val serverEpoch = parseServerTime(serverTime) ?: return
        offsetSeconds = serverEpoch - localEpochSeconds()
    }

    companion object {
        fun parseHttpDate(dateHeader: String?): Long? {
            if (dateHeader.isNullOrBlank()) return null
            return try {
                ZonedDateTime.parse(dateHeader, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toEpochSecond()
            } catch (_: DateTimeParseException) {
                null
            }
        }

        fun parseServerTime(serverTime: String?): Long? {
            if (serverTime.isNullOrBlank()) return null
            return try {
                Instant.parse(serverTime).epochSecond
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }
}
