package dev.vehiclewatch.wear.core.data

/** Watch-local last BLE-confirmed parking coordinates used for GPS fallback. */
data class ParkingFix(
    val latitude: Double,
    val longitude: Double,
    val recordedAtEpochMs: Long,
)

interface ParkingStore {
    suspend fun read(): ParkingFix?
    suspend fun write(fix: ParkingFix)
    suspend fun clear()
}

class InMemoryParkingStore : ParkingStore {
    private var stored: ParkingFix? = null

    override suspend fun read(): ParkingFix? = stored

    override suspend fun write(fix: ParkingFix) {
        stored = fix
    }

    override suspend fun clear() {
        stored = null
    }
}
