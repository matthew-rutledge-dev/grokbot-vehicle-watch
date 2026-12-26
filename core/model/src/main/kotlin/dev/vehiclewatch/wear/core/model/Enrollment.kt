package dev.vehiclewatch.wear.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class EnrollRequest(
    @SerialName("pairing_code") val pairingCode: String,
    @SerialName("device_label") val deviceLabel: String,
    @SerialName("public_key_spki_b64") val publicKeySpkiB64: String,
    @SerialName("key_attestation_chain_b64") val keyAttestationChainB64: List<String>? = null,
)

@Serializable
data class EnrollResponse(
    val ok: Boolean,
    @SerialName("device_id") val deviceId: String,
    @SerialName("vehicle_alias") val vehicleAlias: String,
    @SerialName("server_time") val serverTime: String,
)
