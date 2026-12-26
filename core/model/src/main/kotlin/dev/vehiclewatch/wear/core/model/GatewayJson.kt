package dev.vehiclewatch.wear.core.model

import kotlinx.serialization.json.Json

/** Shared JSON codec for the v1 gateway contract. Unknown fields are ignored. */
val GatewayJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}
