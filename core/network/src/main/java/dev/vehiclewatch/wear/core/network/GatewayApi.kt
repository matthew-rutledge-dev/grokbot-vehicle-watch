package dev.vehiclewatch.wear.core.network

import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.CommandRequest
import dev.vehiclewatch.wear.core.model.CommandResponse
import dev.vehiclewatch.wear.core.model.EnrollRequest
import dev.vehiclewatch.wear.core.model.EnrollResponse
import dev.vehiclewatch.wear.core.model.HealthResponse
import dev.vehiclewatch.wear.core.model.StatusResponse

/** Thin HTTPS client for the v1 Fleet gateway. Wired in the network-enrollment PR. */
interface GatewayApi {
    suspend fun health(): HealthResponse
    suspend fun enroll(request: EnrollRequest): EnrollResponse
    suspend fun status(): StatusResponse
    suspend fun command(action: CommandAction, request: CommandRequest): CommandResponse
}

class UnimplementedGatewayApi : GatewayApi {
    override suspend fun health(): HealthResponse = unsupported()
    override suspend fun enroll(request: EnrollRequest): EnrollResponse = unsupported()
    override suspend fun status(): StatusResponse = unsupported()
    override suspend fun command(action: CommandAction, request: CommandRequest): CommandResponse =
        unsupported()

    private fun unsupported(): Nothing {
        throw UnsupportedOperationException("Gateway HTTP client is not implemented in the scaffold.")
    }
}
