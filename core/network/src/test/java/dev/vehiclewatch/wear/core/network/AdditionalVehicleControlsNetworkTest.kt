package dev.vehiclewatch.wear.core.network

import dev.vehiclewatch.wear.core.crypto.Base64Url
import dev.vehiclewatch.wear.core.crypto.CanonicalRequestSigner
import dev.vehiclewatch.wear.core.crypto.WatchKeyManager
import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.CommandRequest
import dev.vehiclewatch.wear.core.model.GatewayErrorCode
import dev.vehiclewatch.wear.core.model.GatewayErrorResponse
import dev.vehiclewatch.wear.core.model.GatewayJson
import dev.vehiclewatch.wear.core.model.vehicleRefusedMessage
import dev.vehiclewatch.wear.core.model.SignedRequestHeaders
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AdditionalVehicleControlsNetworkTest {
    private lateinit var server: MockWebServer
    private lateinit var keyPair: KeyPair
    private lateinit var keyManager: WatchKeyManager
    private val deviceId = "dev_example"
    private val clock = Clock.fixed(Instant.parse("2026-12-26T17:50:00Z"), ZoneOffset.UTC)
    private val key = "11111111-1111-4111-8111-111111111111"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        keyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        keyManager = TestWatchKeyManager(keyPair)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun success(action: String) {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok":true,"action":"$action","request_id":"req_example","woke_car":false,"executed_at":"2026-12-26T17:50:05Z"}""",
            ),
        )
    }

    private fun failure(status: Int, code: String) {
        server.enqueue(
            MockResponse().setResponseCode(status).setBody(
                """{"ok":false,"error":"$code","message":"safe","request_id":"req_example"}""",
            ),
        )
    }

    private fun verify(request: RecordedRequest, body: ByteArray): Boolean {
        val hash = MessageDigest.getInstance("SHA-256").digest(body)
            .joinToString("") { "%02x".format(it) }
        val canonical = listOf(
            request.method,
            request.path,
            hash,
            request.getHeader(SignedRequestHeaders.TIMESTAMP),
            request.getHeader(SignedRequestHeaders.NONCE),
        ).joinToString("\n")
        return Signature.getInstance("SHA256withECDSA").run {
            initVerify(keyPair.public)
            update(canonical.toByteArray(Charsets.UTF_8))
            verify(Base64Url.decode(request.getHeader(SignedRequestHeaders.SIGNATURE)!!))
        }
    }

    @Test
    fun allAdditionalControlsUseSignedAllowlistedPaths() = runBlocking {
        val client = signedClient()
        val actions = listOf(
            "flash_lights", "honk_horn", "charge_port_open", "charge_port_close",
            "charge_start", "charge_stop", "sentry_on", "sentry_off",
            "windows_vent", "windows_close", "seat_heat_driver",
            "steering_wheel_heat_on", "steering_wheel_heat_off",
            "pet_mode_on", "pet_mode_off",
            "bioweapon_mode_on", "bioweapon_mode_off",
        )
        for (name in actions) {
            success(name)
            val action = CommandAction.fromPathSegment(name)!!
            val result = client.command(
                action,
                CommandRequest(
                    idempotencyKey = key,
                    level = if (action == CommandAction.SEAT_HEAT_DRIVER) 1 else null,
                ),
            )
            assertTrue(name, result is GatewayResult.Success)
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/v1/commands/$name", request.path)
            val bytes = request.body.readByteArray()
            assertTrue(name, verify(request, bytes))
            val suffix = if (action == CommandAction.SEAT_HEAT_DRIVER) {
                ",\"level\":1}"
            } else {
                "}"
            }
            assertEquals(
                "{\"allow_wake\":true,\"idempotency_key\":\"$key\"" + suffix,
                bytes.toString(Charsets.UTF_8),
            )
        }
    }

    @Test
    fun everySeatHeatLevelIsSentAsIntegerAndCoveredBySignature() = runBlocking {
        val client = signedClient()
        for (level in 0..3) {
            success("seat_heat_driver")
            val result = client.command(
                CommandAction.SEAT_HEAT_DRIVER,
                CommandRequest(allowWake = false, idempotencyKey = key, level = level),
            )
            assertTrue(result is GatewayResult.Success)
            val request = server.takeRequest()
            val body = request.body.readByteArray()
            val text = body.toString(Charsets.UTF_8)
            assertEquals(
                "{\"allow_wake\":false,\"idempotency_key\":\"$key\",\"level\":$level}",
                text,
            )
            assertTrue(verify(request, body))
            val other = (level + 1) % 4
            val changed = text.replace("\"level\":$level", "\"level\":$other")
            assertFalse(verify(request, changed.toByteArray(Charsets.UTF_8)))
            assertFalse(verify(request, ByteArray(0)))
        }
    }

    @Test
    fun seatHeatRetrySignsTheSameBodyAgain() = runBlocking {
        failure(409, "replay_detected")
        success("seat_heat_driver")
        val result = signedClient().command(
            CommandAction.SEAT_HEAT_DRIVER,
            CommandRequest(idempotencyKey = key, level = 0),
        )
        assertTrue(result is GatewayResult.Success)
        val first = server.takeRequest()
        val second = server.takeRequest()
        val firstBody = first.body.readByteArray()
        val secondBody = second.body.readByteArray()
        assertEquals(firstBody.toString(Charsets.UTF_8), secondBody.toString(Charsets.UTF_8))
        assertTrue(secondBody.toString(Charsets.UTF_8).contains("\"level\":0"))
        assertTrue(verify(first, firstBody))
        assertTrue(verify(second, secondBody))
        assertFalse(
            first.getHeader(SignedRequestHeaders.NONCE) == second.getHeader(SignedRequestHeaders.NONCE),
        )
    }

    @Test
    fun invalidSeatLevelsAreRejectedWithoutCallingGateway() = runBlocking {
        val client = signedClient()
        for (level in listOf<Int?>(null, -1, 4, 100)) {
            val result = client.command(
                CommandAction.SEAT_HEAT_DRIVER,
                CommandRequest(idempotencyKey = key, level = level),
            )
            assertTrue(result is GatewayResult.Failure)
            assertEquals("Invalid seat heat level.", (result as GatewayResult.Failure).message)
        }
        val unexpected = client.command(
            CommandAction.FLASH_LIGHTS,
            CommandRequest(idempotencyKey = key, level = 1),
        )
        assertTrue(unexpected is GatewayResult.Failure)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun additionalControlErrorsMapToTypedCodes() = runBlocking {
        val cases = listOf(
            Triple(409, "flash_lights_unavailable", GatewayErrorCode.FLASH_LIGHTS_UNAVAILABLE),
            Triple(409, "honk_horn_unavailable", GatewayErrorCode.HONK_HORN_UNAVAILABLE),
            Triple(409, "charge_port_unavailable", GatewayErrorCode.CHARGE_PORT_UNAVAILABLE),
            Triple(409, "charge_unavailable", GatewayErrorCode.CHARGE_UNAVAILABLE),
            Triple(409, "sentry_unavailable", GatewayErrorCode.SENTRY_UNAVAILABLE),
            Triple(409, "windows_unavailable", GatewayErrorCode.WINDOWS_UNAVAILABLE),
            Triple(409, "seat_heat_unavailable", GatewayErrorCode.SEAT_HEAT_UNAVAILABLE),
            Triple(409, "steering_wheel_heat_unavailable", GatewayErrorCode.STEERING_WHEEL_HEAT_UNAVAILABLE),
            Triple(400, "upstream_error", GatewayErrorCode.UPSTREAM_ERROR),
            Triple(409, "pet_mode_unavailable", GatewayErrorCode.PET_MODE_UNAVAILABLE),
            Triple(409, "bioweapon_mode_unavailable", GatewayErrorCode.BIOWEAPON_MODE_UNAVAILABLE),
            Triple(400, "invalid_request", GatewayErrorCode.INVALID_REQUEST),
        )
        val client = signedClient()
        for ((status, wire, code) in cases) {
            failure(status, wire)
            val result = client.command(
                CommandAction.SEAT_HEAT_DRIVER,
                CommandRequest(idempotencyKey = key, level = 2),
            )
            assertTrue(wire, result is GatewayResult.Failure)
            result as GatewayResult.Failure
            assertEquals(code, result.errorCode)
            assertEquals(status, result.httpStatus)
        }
    }

    @Test
    fun parsesJsonErrorsFromEveryServerErrorStatus() = runBlocking {
        val client = signedClient()
        for (status in listOf(500, 502, 503, 504)) {
            server.enqueue(
                MockResponse()
                    .setResponseCode(status)
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """{"ok":false,"error":"upstream_error","message":"Climate control failed","request_id":"req_example"}""",
                    ),
            )
            val result = client.command(
                CommandAction.CLIMATE_ON,
                CommandRequest(idempotencyKey = key),
            ) as GatewayResult.Failure
            assertEquals(status, result.httpStatus)
            assertEquals(GatewayErrorCode.UPSTREAM_ERROR, result.errorCode)
            assertEquals("upstream_error", result.errorWireValue)
            assertEquals("Climate control failed", result.message)
            assertEquals("req_example", result.requestId)
        }

        // Accept gateway errors even when optional wrapper fields are absent.
        server.enqueue(
            MockResponse()
                .setResponseCode(502)
                .setBody("""{"error":"upstream_error","message":"No response from car"}"""),
        )
        val partial = client.status() as GatewayResult.Failure
        assertEquals(GatewayErrorCode.UPSTREAM_ERROR, partial.errorCode)
        assertEquals("No response from car", partial.message)
    }

    @Test
    fun climate502ParsesExactGatewayUpstreamError() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(502)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"ok":false,"error":"upstream_error","message":"Vehicle command failed.","request_id":"..."}"""),
        )
        val result = signedClient().command(
            CommandAction.CLIMATE_ON,
            CommandRequest(idempotencyKey = key),
        ) as GatewayResult.Failure

        assertEquals(502, result.httpStatus)
        assertEquals(GatewayFailureKind.GATEWAY_ERROR, result.kind)
        assertEquals(GatewayErrorCode.UPSTREAM_ERROR, result.errorCode)
        assertEquals("upstream_error", result.errorWireValue)
        assertEquals("Vehicle command failed.", result.message)
        assertEquals("...", result.requestId)
        assertEquals(null, result.reason)
    }

    @Test
    fun vehicleRefusedParsesOptionalReason() = runBlocking {
        val client = signedClient()
        val cases = listOf(
            Triple(
                """{"ok":false,"error":"vehicle_refused","message":"Vehicle refused.","request_id":"req_example","reason":"door_open"}""",
                "door_open",
                "Car refused: a door is open",
            ),
            Triple(
                """{"ok":false,"error":"vehicle_refused","message":"Vehicle refused.","request_id":"req_example","reason":"charge_cable_locked"}""",
                "charge_cable_locked",
                "Car refused: charge cable locked",
            ),
            Triple(
                """{"ok":false,"error":"vehicle_refused","message":"Vehicle refused.","request_id":"req_example"}""",
                null,
                "Car refused: no reason given",
            ),
            Triple(
                """{"ok":false,"error":"vehicle_refused","message":"Vehicle refused.","request_id":"req_example","reason":null}""",
                null,
                "Car refused: no reason given",
            ),
        )
        for ((body, reason, expected) in cases) {
            server.enqueue(
                MockResponse().setResponseCode(409)
                    .setHeader("Content-Type", "application/json")
                    .setBody(body),
            )
            val decoded = GatewayJson.decodeFromString(GatewayErrorResponse.serializer(), body)
            assertEquals(reason, decoded.reason)
            val result = client.command(
                CommandAction.LOCK,
                CommandRequest(idempotencyKey = key),
            ) as GatewayResult.Failure
            assertEquals(409, result.httpStatus)
            assertEquals(GatewayErrorCode.VEHICLE_REFUSED, result.errorCode)
            assertEquals(reason, result.reason)
            assertEquals(expected, vehicleRefusedMessage(result.reason))
        }
    }

    @Test
    fun nonJsonServerErrorsShowFriendlyMessageWithStatus() = runBlocking {
        val client = signedClient()
        for ((status, contentType, body) in listOf(
            Triple(502, "text/html; charset=UTF-8", "<html><body>Bad gateway</body></html>"),
            Triple(503, "text/plain", "Service unavailable"),
            Triple(504, "text/plain", ""),
        )) {
            server.enqueue(
                MockResponse()
                    .setResponseCode(status)
                    .setHeader("Content-Type", contentType)
                    .setBody(body),
            )
            val result = client.command(
                CommandAction.CLIMATE_ON,
                CommandRequest(idempotencyKey = key),
            ) as GatewayResult.Failure
            assertEquals(status, result.httpStatus)
            assertEquals(GatewayFailureKind.HTTP, result.kind)
            assertEquals(null, result.errorCode)
            assertEquals("Server couldn't reach the car ($status)", result.message)
        }
    }

    private fun signedClient(): VehicleGatewayClient =
        VehicleGatewayClient(
            config = GatewayClientConfig(
                baseUrl = server.url("/").toString().trimEnd('/'),
                allowLocalCleartextForTests = true,
            ),
            signer = CanonicalRequestSigner(keyManager),
            deviceIdProvider = { deviceId },
            clockOffset = ClockOffset(clock),
        )

    private class TestWatchKeyManager(
        private val keyPair: KeyPair,
    ) : WatchKeyManager {
        override fun hasKey(): Boolean = true
        override fun generateKey(attestationChallenge: ByteArray?) = Unit
        override fun publicKeySpkiB64(): String =
            Base64.getEncoder().encodeToString(keyPair.public.encoded)
        override fun keyAttestationChainB64(): List<String>? = null
        override fun sign(data: ByteArray): ByteArray =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(keyPair.private)
                update(data)
                sign()
            }
        override fun deleteKey() = Unit
    }

}
