package dev.vehiclewatch.wear.core.data

/** Non-secret enrollment metadata persisted on the watch. Private keys never enter this store. */
data class EnrollmentMetadata(
    val gatewayBaseUrl: String,
    val deviceId: String,
    val vehicleAlias: String,
    val enrolledAt: String,
)

interface EnrollmentStore {
    suspend fun read(): EnrollmentMetadata?
    suspend fun deviceId(): String? = read()?.deviceId
    suspend fun gatewayBaseUrl(): String? = read()?.gatewayBaseUrl
    suspend fun saveEnrollment(metadata: EnrollmentMetadata)
    suspend fun clear()
}

class InMemoryEnrollmentStore : EnrollmentStore {
    private var stored: EnrollmentMetadata? = null

    override suspend fun read(): EnrollmentMetadata? = stored

    override suspend fun saveEnrollment(metadata: EnrollmentMetadata) {
        stored = metadata
    }

    override suspend fun clear() {
        stored = null
    }
}
