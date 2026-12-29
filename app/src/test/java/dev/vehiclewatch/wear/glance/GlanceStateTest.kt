package dev.vehiclewatch.wear.glance

import dev.vehiclewatch.wear.core.data.GlanceSnapshot
import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.CommandResponse
import dev.vehiclewatch.wear.core.model.StatusResponse
import dev.vehiclewatch.wear.feature.dashboard.CommandOutcome
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class GlanceStateTest {
    private val updated = Instant.parse("2026-12-26T17:48:12Z").toEpochMilli()
    private val status = StatusResponse(
        ok = true,
        asleep = false,
        updatedAt = "2026-12-26T17:48:12Z",
        staleSeconds = 0,
        batteryPct = 78,
        rangeMi = 238,
        chargingState = "Disconnected",
        locked = true,
        climateOn = false,
        insideTempC = 14.2,
        outsideTempC = 6.0,
        defrostOn = false,
        sentryOn = true,
        trunkOpen = false,
        frunkOpen = false,
    )
    private fun enrolled(value: StatusResponse? = status) = GlanceSnapshot(true, value)

    @Test fun tileMapsCachedLockedStatus() {
        val tile = GlanceMapper.tile(enrolled(), updated + 108_000)
        assertTrue(tile.enrolled)
        assertEquals("78%", tile.battery)
        assertEquals("Locked · Inside 14°C", tile.details)
        assertEquals("Updated 1 min ago", tile.freshness)
        assertFalse(tile.stale)
        assertEquals(listOf(TileChip.LOCK, TileChip.OPEN), tile.chips)
    }

    @Test fun tileMapsUnlockedAndNegativeTemperature() {
        val tile = GlanceMapper.tile(enrolled(status.copy(locked = false, insideTempC = -4.6)), updated)
        assertEquals("Unlocked · Inside -5°C", tile.details)
    }

    @Test fun tileUsesGatewayAgeAndAdvancesLocally() {
        val snapshot = GlanceSnapshot(true, status.copy(staleSeconds = 600), cachedAtEpochMs = updated + 600_000)
        assertEquals(600L, GlanceMapper.ageSeconds(snapshot, updated + 600_000))
        assertEquals(1200L, GlanceMapper.ageSeconds(snapshot, updated + 1_200_000))
        assertTrue(GlanceMapper.tile(snapshot, updated + 1_200_000).stale)
    }

    @Test fun formatsStaleDurations() {
        assertEquals("Updated just now", GlanceMapper.formatAge(-5))
        assertEquals("Updated just now", GlanceMapper.formatAge(0))
        assertEquals("Updated just now", GlanceMapper.formatAge(59))
        assertEquals("Updated 1 min ago", GlanceMapper.formatAge(60))
        assertEquals("Updated 59 min ago", GlanceMapper.formatAge(3599))
        assertEquals("Updated 1 h ago", GlanceMapper.formatAge(3600))
        assertEquals("Updated 23 h ago", GlanceMapper.formatAge(86399))
        assertEquals("Updated 1 d ago", GlanceMapper.formatAge(86400))
        assertEquals("Updated 3 d ago", GlanceMapper.formatAge(3 * 86400))
        assertEquals("Age unknown", GlanceMapper.formatAge(null))
    }

    @Test fun handlesClockSkewAndInvalidTimestamp() {
        assertEquals(0L, GlanceMapper.ageSeconds(enrolled(), updated - 5000))
        val invalid = enrolled(status.copy(updatedAt = "unknown", staleSeconds = 120))
        assertEquals("Updated 2 min ago", GlanceMapper.tile(invalid, updated).freshness)
    }

    @Test fun unenrolledHidesAnyPreviousStatus() {
        val snapshot = GlanceSnapshot(false, status)
        val tile = GlanceMapper.tile(snapshot, updated)
        assertFalse(tile.enrolled)
        assertEquals("Open VehicleWatch to pair", tile.details)
        assertEquals("", tile.battery)
        assertEquals(listOf(TileChip.OPEN), tile.chips)
        assertFalse(tile.contentDescription.contains("78"))
        val complication = GlanceMapper.complication(snapshot, updated)
        assertNull(complication.batteryPercent)
        assertEquals("--", complication.text)
        assertEquals("Pair", complication.title)
        assertEquals("Open VehicleWatch to pair", complication.contentDescription)
    }

    @Test fun enrolledWithoutCacheShowsEmptyState() {
        val tile = GlanceMapper.tile(enrolled(null), updated)
        assertEquals("--", tile.battery)
        assertEquals("No cached status", tile.details)
        assertEquals(listOf(TileChip.LOCK, TileChip.OPEN), tile.chips)
        val complication = GlanceMapper.complication(enrolled(null), updated)
        assertNull(complication.batteryPercent)
        assertEquals("VehicleWatch. No cached status", complication.contentDescription)
    }

    @Test fun complicationMapsBatteryAndLock() {
        val complication = GlanceMapper.complication(enrolled(status.copy(locked = false)), updated + 7_200_000)
        assertEquals(78, complication.batteryPercent)
        assertEquals("78%", complication.text)
        assertEquals("Unlocked", complication.title)
        assertEquals("VehicleWatch. Battery 78 percent. Unlocked. Updated 2 h ago", complication.contentDescription)
    }

    @Test fun clampsBatteryToValidRange() {
        assertEquals(0, GlanceMapper.complication(enrolled(status.copy(batteryPct = -1)), updated).batteryPercent)
        assertEquals(100, GlanceMapper.complication(enrolled(status.copy(batteryPct = 101)), updated).batteryPercent)
    }

    @Test fun tileNeverExposesUnlockOrTrunk() = runTest {
        val sent = mutableListOf<CommandAction>()
        val controller = controller(sent)
        for (locked in listOf(true, false)) {
            val tile = GlanceMapper.tile(enrolled(status.copy(locked = locked)), updated)
            assertEquals(listOf("Lock", "Open"), tile.chips.map { it.label })
        }
        val ignored = listOf(null, "", "unlock", "trunk", "trunk_toggle", TileChip.OPEN.id, "vehicle_tile_background")
        ignored.forEach { assertNull(controller.handle(it)) }
        assertTrue(sent.isEmpty())
        val parsed = CommandAction.entries.filter { GlanceMapper.click(it.pathSegment, true) != TileClick.NONE }
        assertTrue(parsed.isEmpty())
        assertEquals(CommandAction.LOCK, GlanceMapper.commandFor(TileClick.LOCK))
        assertNull(GlanceMapper.commandFor(TileClick.NONE))
    }

    @Test fun lockChipSendsOnlyLockAndRefreshes() = runTest {
        val sent = mutableListOf<CommandAction>()
        val events = mutableListOf<String>()
        val controller = controller(sent, events = events)
        assertEquals("Car locked", controller.handle(TileChip.LOCK.id))
        assertEquals(listOf(CommandAction.LOCK), sent)
        assertEquals(listOf("execute", "cache", "refresh"), events)
    }

    @Test fun unenrolledLockChipSendsNothing() = runTest {
        val sent = mutableListOf<CommandAction>()
        assertNull(controller(sent, isEnrolled = false).handle(TileChip.LOCK.id))
        assertTrue(sent.isEmpty())
        assertEquals(TileClick.NONE, GlanceMapper.click(TileChip.LOCK.id, enrolled = false))
    }

    @Test fun failedLockDoesNotChangeCache() = runTest {
        val sent = mutableListOf<CommandAction>()
        val events = mutableListOf<String>()
        val lockedWatch = controller(sent, events, CommandOutcome.BlockedWatchLocked)
        assertEquals("Unlock watch to lock car", lockedWatch.handle(TileChip.LOCK.id))
        assertEquals(listOf("execute"), events)
        val revoked = controller(sent, outcome = CommandOutcome.Failed("revoked", revoked = true))
        assertEquals(GlanceMapper.PAIR_MESSAGE, revoked.handle(TileChip.LOCK.id))
    }

    @Test fun duplicateLockWhileInFlightIsIgnored() = runTest {
        lateinit var controller: TileLockController
        var calls = 0
        var duplicate: String? = null
        controller = TileLockController(
            isEnrolled = { true },
            execute = {
                calls++
                duplicate = controller.handle(TileChip.LOCK.id)
                success()
            },
            markCachedLocked = {},
            refreshGlance = {},
        )
        controller.handle(TileChip.LOCK.id)
        assertEquals(1, calls)
        assertEquals("Lock in progress", duplicate)
    }

    private fun success() = CommandOutcome.Success(
        CommandResponse(true, "lock", "req_example", false, "2026-12-26T17:48:12Z"),
        "Car locked.",
    )

    private fun controller(
        sent: MutableList<CommandAction>,
        events: MutableList<String> = mutableListOf(),
        outcome: CommandOutcome = success(),
        isEnrolled: Boolean = true,
    ) = TileLockController(
        isEnrolled = { isEnrolled },
        execute = {
            sent += it
            events += "execute"
            outcome
        },
        markCachedLocked = { events += "cache" },
        refreshGlance = { events += "refresh" },
    )

    @Test fun tileStillExposesOnlyLockAndOpen() {
        assertEquals(listOf(TileChip.LOCK, TileChip.OPEN), TileChip.entries)
        assertEquals(CommandAction.LOCK, GlanceMapper.commandFor(TileClick.LOCK))
        for (chip in TileChip.entries) {
            assertFalse(chip.label.contains("Honk", ignoreCase = true))
            assertFalse(chip.label.contains("Sentry", ignoreCase = true))
            assertFalse(chip.label.contains("Window", ignoreCase = true))
            assertFalse(chip.label.contains("Charge", ignoreCase = true))
        }
    }
}
