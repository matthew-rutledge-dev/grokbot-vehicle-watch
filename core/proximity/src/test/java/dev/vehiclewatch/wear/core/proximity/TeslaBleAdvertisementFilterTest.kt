package dev.vehiclewatch.wear.core.proximity

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class TeslaBleAdvertisementFilterTest {
    private val teslaUuid = TeslaBleAdvertisementFilter.SERVICE_UUID
    private val otherUuid = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")

    @Test
    fun acceptsTeslaVehicleServiceUuid() {
        assertTrue(
            TeslaBleAdvertisementFilter.matches(
                serviceUuids = listOf(teslaUuid),
                localName = null,
            ),
        )
        assertTrue(
            TeslaBleAdvertisementFilter.matchesUuidStrings(
                serviceUuidStrings = listOf("00000211-b2d1-43f0-9b88-960cebf8b91e"),
            ),
        )
    }

    @Test
    fun ignoresNonTeslaAdvertisements() {
        assertFalse(
            TeslaBleAdvertisementFilter.matches(
                serviceUuids = listOf(otherUuid),
                localName = "Tesla vehicle",
            ),
        )
        assertFalse(
            TeslaBleAdvertisementFilter.matches(
                serviceUuids = emptyList(),
                localName = "S0",
            ),
        )
    }

    @Test
    fun optionalNamePrefixAcceptsSOrTeslaWhenNamePresent() {
        assertTrue(
            TeslaBleAdvertisementFilter.matches(
                serviceUuids = listOf(teslaUuid),
                localName = "S example",
            ),
        )
        assertTrue(
            TeslaBleAdvertisementFilter.matches(
                serviceUuids = listOf(teslaUuid),
                localName = "Tesla placeholder",
            ),
        )
        assertFalse(
            TeslaBleAdvertisementFilter.matches(
                serviceUuids = listOf(teslaUuid),
                localName = "Beacon",
            ),
        )
    }
}
