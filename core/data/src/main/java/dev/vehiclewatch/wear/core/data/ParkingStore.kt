package dev.vehiclewatch.wear.core.data

/** How a watch-local parking coordinate was recorded. Never sent to the gateway. */
enum class ParkingSource {
    BLE_LAST_SEEN,
    USER_PIN,
}

/** Watch-local parking coordinates used for GPS fallback. */
data class ParkingFix(
    val latitude: Double,
    val longitude: Double,
    val recordedAtEpochMs: Long,
    val source: ParkingSource = ParkingSource.BLE_LAST_SEEN,
)

interface ParkingStore {
    /** Last BLE-confirmed parking coordinate, if any. */
    suspend fun read(): ParkingFix?

    suspend fun write(fix: ParkingFix)

    suspend fun readUserPin(): ParkingFix?

    suspend fun writeUserPin(fix: ParkingFix)

    suspend fun clearUserPin()

    /**
     * Preferred GPS-fallback pin: a user-saved pin wins over the last BLE-confirmed fix.
     */
    suspend fun readPreferredPin(): ParkingFix? = readUserPin() ?: read()

    suspend fun clear()
}

class InMemoryParkingStore : ParkingStore {
    private var stored: ParkingFix? = null
    private var userPin: ParkingFix? = null

    override suspend fun read(): ParkingFix? = stored

    override suspend fun write(fix: ParkingFix) {
        stored = fix.copy(source = ParkingSource.BLE_LAST_SEEN)
    }

    override suspend fun readUserPin(): ParkingFix? = userPin

    override suspend fun writeUserPin(fix: ParkingFix) {
        userPin = fix.copy(source = ParkingSource.USER_PIN)
    }

    override suspend fun clearUserPin() {
        userPin = null
    }

    override suspend fun clear() {
        stored = null
        userPin = null
    }
}
