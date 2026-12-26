package dev.vehiclewatch.wear.core.data

import dev.vehiclewatch.wear.core.model.StatusResponse

/** Last cached `GET /v1/status` payload. Glance reads this cache and never wakes the car. */
interface StatusCache {
    suspend fun read(): StatusResponse?
    suspend fun write(status: StatusResponse)
    suspend fun clear()
}

class InMemoryStatusCache : StatusCache {
    private var cached: StatusResponse? = null

    override suspend fun read(): StatusResponse? = cached
    override suspend fun write(status: StatusResponse) {
        cached = status
    }

    override suspend fun clear() {
        cached = null
    }
}
