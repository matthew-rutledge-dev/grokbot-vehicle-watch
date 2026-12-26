package dev.vehiclewatch.wear.core.network

import dev.vehiclewatch.wear.core.crypto.Base64Url
import dev.vehiclewatch.wear.core.crypto.CanonicalRequest
import dev.vehiclewatch.wear.core.crypto.CanonicalRequestSigner
import dev.vehiclewatch.wear.core.crypto.WatchKeyManager
import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.CommandRequest
import dev.vehiclewatch.wear.core.model.EnrollRequest
import dev.vehiclewatch.wear.core.model.GatewayErrorCode
import dev.vehiclewatch.wear.core.model.SignedRequestHeaders
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

class VehicleGatewayClientTest {
    private lateinit var server: MockWebServer
    private lateinit var keyPair: KeyPair
    private lateinit var keyManager: WatchKeyManager
    private val deviceId = "dev_a1b2c3d4e5f60718"
    private val clock = Clock.fixed(Instant.parse("2026-12-26T17:50:00Z"), ZoneOffset.UTC)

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

    @Test
    fun healthAndEnrollAreUnsignedAndParseContractPayloads() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Date", "Sat, 26 Dec 2026 17:50:00 GMT")
                .setBody("""{"ok":true}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(201)
                .setBody(
                    """{"ok":true,"device_id":"$deviceId","vehicle_alias":"default","server_time":"2026-12-26T17:50:00Z"}""",
                ),
        )

        val client = unsignedClient()
        val health = client.health()
        val enroll = client.enroll(
            EnrollRequest(
                pairingCode = "ABCD-EFGH",
                deviceLabel = "My Watch",
                publicKeySpkiB64 = Base64.getEncoder().encodeToString(keyPair.public.encoded),
            ),
        )

        assertTrue(health is GatewayResult.Success)
        assertEquals(true, (health as GatewayResult.Success).value.ok)
        assertTrue(enroll is GatewayResult.Success)
        assertEquals(deviceId, (enroll as GatewayResult.Success).value.deviceId)
        assertEquals("default", enroll.value.vehicleAlias)

        val healthRequest = server.takeRequest()
        val enrollRequest = server.takeRequest()
        assertEquals("/v1/health", healthRequest.path)
        assertEquals("/v1/enroll", enrollRequest.path)
        assertEquals(null, healthRequest.getHeader(SignedRequestHeaders.SIGNATURE))
        assertEquals(null, enrollRequest.getHeader(SignedRequestHeaders.SIGNATURE))
        assertTrue(enrollRequest.body.readUtf8().contains("\"pairing_code\":\"ABCD-EFGH\""))
    }

    @Test
    fun statusAndCommandAreSignedAndIndependentlyVerified() = runBlocking {
        server.dispatcher = verifyingDispatcher()
        val client = signedClient()

        val status = client.status()
        val command = client.command(
            CommandAction.CLIMATE_ON,
            CommandRequest(
                allowWake = true,
                idempotencyKey = "11111111-1111-4111-8111-111111111111",
                tempC = 20.5,
            ),
        )

        assertTrue(status is GatewayResult.Success)
        assertEquals(78, (status as GatewayResult.Success).value.batteryPct)
        assertTrue(command is GatewayResult.Success)
        assertEquals("climate_on", (command as GatewayResult.Success).value.action)
        assertEquals(false, command.value.wokeCar)
    }

    @Test
    fun mapsAllContractErrorCodes() = runBlocking {
        val cases = listOf(
            Triple(401, "invalid_signature", GatewayErrorCode.INVALID_SIGNATURE),
            Triple(401, "timestamp_skew", GatewayErrorCode.TIMESTAMP_SKEW),
            Triple(401, "replay_detected", GatewayErrorCode.REPLAY_DETECTED),
            Triple(401, "device_revoked", GatewayErrorCode.DEVICE_REVOKED),
            Triple(403, "command_not_allowed", GatewayErrorCode.COMMAND_NOT_ALLOWED),
            Triple(429, "rate_limited", GatewayErrorCode.RATE_LIMITED),
            Triple(409, "vehicle_asleep", GatewayErrorCode.VEHICLE_ASLEEP),
            Triple(502, "upstream_error", GatewayErrorCode.UPSTREAM_ERROR),
        )

        val client = signedClient()
        for ((status, wire, code) in cases) {
            // timestamp_skew and replay_detected retry once, so enqueue two failures.
            val repeats = if (wire == "timestamp_skew" || wire == "replay_detected") 2 else 1
            repeat(repeats) {
                server.enqueue(
                    MockResponse()
                        .setResponseCode(status)
                        .setHeader("Date", "Sat, 26 Dec 2026 17:50:00 GMT")
                        .setHeader("Retry-After", "5")
                        .setBody(
                            """{"ok":false,"error":"$wire","message":"safe","request_id":"req_example","server_time":"2026-12-26T17:50:00Z"}""",
                        ),
                )
            }
            val result = client.status()
            assertTrue("$wire should fail", result is GatewayResult.Failure)
            val failure = result as GatewayResult.Failure
            assertEquals(code, failure.errorCode)
            assertEquals(wire, failure.errorWireValue)
            assertEquals("req_example", failure.requestId)
            if (wire == "timestamp_skew") {
                assertEquals("2026-12-26T17:50:00Z", failure.serverTime)
                assertEquals("Sat, 26 Dec 2026 17:50:00 GMT", failure.httpDate)
            }
            if (wire == "rate_limited") {
                assertEquals(5L, failure.retryAfterSeconds)
            }
        }
    }

    @Test
    fun rejectsCommandsOutsideAllowlistWithoutCallingGateway() = runBlocking {
        val result = signedClient().command(
            "frunk_toggle",
            CommandRequest(idempotencyKey = "11111111-1111-4111-8111-111111111111"),
        )
        assertTrue(result is GatewayResult.Failure)
        assertEquals(
            GatewayErrorCode.COMMAND_NOT_ALLOWED,
            (result as GatewayResult.Failure).errorCode,
        )
        assertEquals(0, server.requestCount)
    }

    @Test
    fun rejectsHttpGatewayUrlsOutsideLocalTests() {
        try {
            VehicleGatewayClient(
                GatewayClientConfig(baseUrl = "http://watch-gateway.example.com"),
            )
            throw AssertionError("HTTP gateway URL should be rejected")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message!!.contains("HTTPS"))
        }
    }

    @Test
    fun allowsLocalHttpOnlyWhenTestFlagIsSet() {
        val allowed = GatewayUrlPolicy.requireAllowed(
            server.url("/").toString(),
            allowLocalCleartextForTests = true,
        )
        assertEquals("http", allowed.scheme)
        try {
            GatewayUrlPolicy.requireAllowed(
                server.url("/").toString(),
                allowLocalCleartextForTests = false,
            )
            throw AssertionError("Local HTTP must stay disabled unless the test flag is set")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    private fun unsignedClient(): VehicleGatewayClient =
        VehicleGatewayClient(
            config = GatewayClientConfig(
                baseUrl = server.url("/").toString().trimEnd('/'),
                allowLocalCleartextForTests = true,
            ),
            clockOffset = ClockOffset(clock),
        )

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

    private fun verifyingDispatcher(): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path ?: return MockResponse().setResponseCode(404)
            if (path == "/v1/health" || path == "/v1/enroll") {
                return MockResponse().setResponseCode(404)
            }
            val signature = request.getHeader(SignedRequestHeaders.SIGNATURE)
            val timestamp = request.getHeader(SignedRequestHeaders.TIMESTAMP)
            val nonce = request.getHeader(SignedRequestHeaders.NONCE)
            val device = request.getHeader(SignedRequestHeaders.DEVICE)
            if (signature == null || timestamp == null || nonce == null || device != deviceId) {
                return errorResponse(401, "invalid_signature")
            }
            assertFalse(signature.contains("="))
            val body = request.body.readByteArray()
            val canonical = CanonicalRequest.canonicalBytes(
                method = request.method ?: "",
                pathAndQuery = path,
                body = body,
                timestampEpochSeconds = timestamp.toLong(),
                nonce = nonce,
            )
            val publicKey = KeyFactory.getInstance("EC").generatePublic(
                X509EncodedKeySpec(keyPair.public.encoded),
            )
            val verified = Signature.getInstance("SHA256withECDSA").run {
                initVerify(publicKey)
                update(canonical)
                verify(Base64Url.decode(signature))
            }
            if (!verified) {
                return errorResponse(401, "invalid_signature")
            }
            return when {
                path == "/v1/status" && request.method == "GET" -> MockResponse()
                    .setResponseCode(200)
                    .setBody(STATUS_JSON)
                path == "/v1/commands/climate_on" && request.method == "POST" -> {
                    val json = body.toString(Charsets.UTF_8)
                    assertTrue(json.contains("\"allow_wake\":true"))
                    assertTrue(json.contains("\"idempotency_key\""))
                    assertTrue(json.contains("\"temp_c\":20.5"))
                    MockResponse().setResponseCode(200).setBody(COMMAND_JSON)
                }
                else -> errorResponse(403, "command_not_allowed")
            }
        }
    }

    private fun errorResponse(status: Int, code: String): MockResponse =
        MockResponse()
            .setResponseCode(status)
            .setBody("""{"ok":false,"error":"$code","message":"safe","request_id":"req_example"}""")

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

    companion object {
        private const val STATUS_JSON = """
            {
              "ok": true, "asleep": false, "updated_at": "2026-12-26T17:48:12Z", "stale_seconds": 108,
              "battery_pct": 78, "range_mi": 238, "charging_state": "Disconnected", "locked": true,
              "climate_on": false, "inside_temp_c": 14.2, "outside_temp_c": 6.0, "defrost_on": false,
              "sentry_on": true, "trunk_open": false, "frunk_open": false
            }
        """
        private const val COMMAND_JSON =
            """{"ok":true,"action":"climate_on","request_id":"req_example","woke_car":false,"executed_at":"2026-12-26T17:50:05Z"}"""
    }
}
