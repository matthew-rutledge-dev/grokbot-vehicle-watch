package dev.vehiclewatch.wear.core.data

/** Persists enrollment metadata. Private key material never enters this store. */
interface EnrollmentStore {
    suspend fun deviceId(): String?
    suspend fun gatewayBaseUrl(): String?
    suspend fun saveEnrollment(deviceId: String, gatewayBaseUrl: String)
    suspend fun clear()
}

class InMemoryEnrollmentStore : EnrollmentStore {
    private var storedDeviceId: String? = null
    private var storedBaseUrl: String? = null

    override suspend fun deviceId(): String? = storedDeviceId
    override suspend fun gatewayBaseUrl(): String? = storedBaseUrl

    override suspend fun saveEnrollment(deviceId: String, gatewayBaseUrl: String) {
        storedDeviceId = deviceId
        storedBaseUrl = gatewayBaseUrl
    }

    override suspend fun clear() {
        storedDeviceId = null
        storedBaseUrl = null
    }
}
