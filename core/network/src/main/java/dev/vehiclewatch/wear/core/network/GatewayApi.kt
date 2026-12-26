package dev.vehiclewatch.wear.core.network

import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.CommandRequest
import dev.vehiclewatch.wear.core.model.CommandResponse
import dev.vehiclewatch.wear.core.model.EnrollRequest
import dev.vehiclewatch.wear.core.model.EnrollResponse
import dev.vehiclewatch.wear.core.model.HealthResponse
import dev.vehiclewatch.wear.core.model.StatusResponse

/** Thin HTTPS client for the v1 Fleet gateway. */
interface GatewayApi {
    suspend fun health(): GatewayResult<HealthResponse>
    suspend fun enroll(request: EnrollRequest): GatewayResult<EnrollResponse>
    suspend fun status(): GatewayResult<StatusResponse>
    suspend fun command(action: CommandAction, request: CommandRequest): GatewayResult<CommandResponse>
}
