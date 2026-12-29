package dev.vehiclewatch.wear.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayContractTest {
    @Test
    fun enrollRequestUsesContractFieldNames() {
        val json = GatewayJson.encodeToString(
            EnrollRequest.serializer(),
            EnrollRequest(
                pairingCode = "ABCD-EFGH",
                deviceLabel = "My Watch",
                publicKeySpkiB64 = "c3BraQ==",
            ),
        )
        assertTrue(json.contains("\"pairing_code\":\"ABCD-EFGH\""))
        assertTrue(json.contains("\"device_label\":\"My Watch\""))
        assertTrue(json.contains("\"public_key_spki_b64\":\"c3BraQ==\""))
    }

    @Test
    fun enrollResponseRoundTrip() {
        val payload = """
            {"ok":true,"device_id":"dev_a1b2c3d4e5f60718","vehicle_alias":"default","server_time":"2026-12-26T17:50:00Z"}
        """.trimIndent()
        val decoded = GatewayJson.decodeFromString(EnrollResponse.serializer(), payload)
        assertEquals("dev_a1b2c3d4e5f60718", decoded.deviceId)
        assertEquals("default", decoded.vehicleAlias)
        assertEquals("2026-12-26T17:50:00Z", decoded.serverTime)
    }

    @Test
    fun statusResponseMatchesCachedPayload() {
        val payload = """
            {
              "ok": true, "asleep": false, "updated_at": "2026-12-26T17:48:12Z", "stale_seconds": 108,
              "battery_pct": 78, "range_mi": 238, "charging_state": "Disconnected", "locked": true,
              "climate_on": false, "inside_temp_c": 14.2, "outside_temp_c": 6.0, "defrost_on": false,
              "sentry_on": true, "trunk_open": false, "frunk_open": false
            }
        """.trimIndent()
        val decoded = GatewayJson.decodeFromString(StatusResponse.serializer(), payload)
        assertEquals(78, decoded.batteryPct)
        assertEquals(238, decoded.rangeMi)
        assertEquals(14.2, decoded.insideTempC, 0.0)
        assertTrue(decoded.locked)
        assertTrue(decoded.sentryOn)
    }

    @Test
    fun commandAllowlistIsExactV1Set() {
        assertEquals(
            setOf(
                "climate_on",
                "climate_off",
                "defrost_on",
                "defrost_off",
                "lock",
                "unlock",
                "trunk_toggle",
                "frunk_open",
                "garage_homelink",
                "flash_lights",
                "honk_horn",
                "charge_port_open",
                "charge_port_close",
                "charge_start",
                "charge_stop",
                "sentry_on",
                "sentry_off",
                "windows_vent",
                "windows_close",
                "seat_heat_driver",
                "steering_wheel_heat_on",
                "steering_wheel_heat_off",
                "pet_mode_on",
                "pet_mode_off",
                "bioweapon_mode_on",
                "bioweapon_mode_off",
            ),
            CommandAction.ALLOWLIST,
        )
        assertEquals(CommandAction.TRUNK_TOGGLE, CommandAction.fromPathSegment("trunk_toggle"))
        assertEquals(CommandAction.FRUNK_OPEN, CommandAction.fromPathSegment("frunk_open"))
        assertEquals(CommandAction.GARAGE_HOMELINK, CommandAction.fromPathSegment("garage_homelink"))
        assertNull(CommandAction.fromPathSegment("frunk_toggle"))
    }

    @Test
    fun commandRequestOmitsNullTemp() {
        val json = GatewayJson.encodeToString(
            CommandRequest.serializer(),
            CommandRequest(idempotencyKey = "11111111-1111-4111-8111-111111111111"),
        )
        assertTrue(json.contains("\"allow_wake\":true"))
        assertTrue(json.contains("\"idempotency_key\":\"11111111-1111-4111-8111-111111111111\""))
        assertTrue(!json.contains("temp_c"))
        assertTrue(!json.contains("level"))
    }

    @Test
    fun gatewayErrorCodesMatchContract() {
        val payload = """
            {"ok":false,"error":"device_revoked","message":"Device revoked","request_id":"req_example"}
        """.trimIndent()
        val decoded = GatewayJson.decodeFromString(GatewayErrorResponse.serializer(), payload)
        assertEquals(GatewayErrorCode.DEVICE_REVOKED, GatewayErrorCode.fromWireValue(decoded.error))
        assertEquals(null, decoded.reason)
        assertEquals(
            setOf(
                "invalid_signature",
                "timestamp_skew",
                "replay_detected",
                "device_revoked",
                "command_not_allowed",
                "rate_limited",
                "vehicle_asleep",
                "homelink_unavailable",
                "frunk_unavailable",
                "flash_lights_unavailable",
                "honk_horn_unavailable",
                "charge_port_unavailable",
                "charge_unavailable",
                "sentry_unavailable",
                "windows_unavailable",
                "seat_heat_unavailable",
                "steering_wheel_heat_unavailable",
                "pet_mode_unavailable",
                "bioweapon_mode_unavailable",
                "invalid_request",
                "upstream_error",
                "vehicle_refused",
            ),
            GatewayErrorCode.entries.map { it.wireValue }.toSet(),
        )
        assertEquals(GatewayErrorCode.FRUNK_UNAVAILABLE, GatewayErrorCode.fromWireValue("frunk_unavailable"))
    }

    @Test
    fun proximityUnknownIsDistinctFromAway() {
        assertEquals(3, ProximityState.entries.size)
        assertEquals(ProximityState.UNKNOWN, ProximityState.valueOf("UNKNOWN"))
    }
}
