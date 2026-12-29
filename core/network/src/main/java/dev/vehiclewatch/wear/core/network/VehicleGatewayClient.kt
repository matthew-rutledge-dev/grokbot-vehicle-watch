package dev.vehiclewatch.wear.core.network

import dev.vehiclewatch.wear.core.crypto.CanonicalRequestSigner
import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.CommandRequest
import dev.vehiclewatch.wear.core.model.CommandResponse
import dev.vehiclewatch.wear.core.model.EnrollRequest
import dev.vehiclewatch.wear.core.model.EnrollResponse
import dev.vehiclewatch.wear.core.model.GatewayErrorCode
import dev.vehiclewatch.wear.core.model.GatewayErrorResponse
import dev.vehiclewatch.wear.core.model.GatewayJson
import dev.vehiclewatch.wear.core.model.HealthResponse
import dev.vehiclewatch.wear.core.model.SeatHeatLevel
import dev.vehiclewatch.wear.core.model.StatusResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * OkHttp + kotlinx.serialization client for the v1 gateway contract.
 * Signed calls retry once after `timestamp_skew` or `replay_detected`.
 */
class VehicleGatewayClient(
    private val config: GatewayClientConfig,
    private val signer: CanonicalRequestSigner? = null,
    private val deviceIdProvider: () -> String? = { null },
    private val clockOffset: ClockOffset = ClockOffset(),
    httpClient: OkHttpClient? = null,
) : GatewayApi {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val baseUrl = GatewayUrlPolicy.requireAllowed(
        config.baseUrl.trimEnd('/'),
        config.allowLocalCleartextForTests,
    )
    private val client: OkHttpClient = httpClient ?: defaultClient()

    override suspend fun health(): GatewayResult<HealthResponse> = withContext(Dispatchers.IO) {
        val result = execute(
            request = Request.Builder().url(resolve("/v1/health")).get().build(),
            serializer = HealthResponse.serializer(),
        )
        if (result is GatewayResult.Success) {
            clockOffset.updateFromHttpDate(result.httpDate)
        }
        result
    }

    override suspend fun enroll(request: EnrollRequest): GatewayResult<EnrollResponse> =
        withContext(Dispatchers.IO) {
            val body = GatewayJson.encodeToString(EnrollRequest.serializer(), request)
            val result = execute(
                request = Request.Builder()
                    .url(resolve("/v1/enroll"))
                    .post(body.toRequestBody(jsonMediaType))
                    .build(),
                serializer = EnrollResponse.serializer(),
                expectedSuccessCodes = setOf(200, 201),
            )
            if (result is GatewayResult.Success) {
                clockOffset.updateFromServerTime(result.value.serverTime)
                clockOffset.updateFromHttpDate(result.httpDate)
            }
            result
        }

    override suspend fun status(): GatewayResult<StatusResponse> = withContext(Dispatchers.IO) {
        signed(
            requestFactory = {
                Request.Builder().url(resolve("/v1/status")).get().build()
            },
            serializer = StatusResponse.serializer(),
        )
    }

    override suspend fun command(
        action: CommandAction,
        request: CommandRequest,
    ): GatewayResult<CommandResponse> = command(action.pathSegment, request)

    suspend fun command(
        action: String,
        request: CommandRequest,
    ): GatewayResult<CommandResponse> = withContext(Dispatchers.IO) {
        if (action !in CommandAction.ALLOWLIST) {
            return@withContext GatewayResult.Failure(
                kind = GatewayFailureKind.CLIENT,
                message = "Command is not on the v1 allowlist.",
                errorCode = GatewayErrorCode.COMMAND_NOT_ALLOWED,
                errorWireValue = GatewayErrorCode.COMMAND_NOT_ALLOWED.wireValue,
            )
        }
        if (
            (action == CommandAction.SEAT_HEAT_DRIVER.pathSegment &&
                SeatHeatLevel.fromWireValue(request.level) == null) ||
            (action != CommandAction.SEAT_HEAT_DRIVER.pathSegment && request.level != null)
        ) {
            return@withContext GatewayResult.Failure(
                kind = GatewayFailureKind.CLIENT,
                message = "Invalid seat heat level.",
            )
        }
        val body = GatewayJson.encodeToString(CommandRequest.serializer(), request)
        signed(
            requestFactory = {
                Request.Builder()
                    .url(resolve("/v1/commands/$action"))
                    .post(body.toRequestBody(jsonMediaType))
                    .build()
            },
            serializer = CommandResponse.serializer(),
        )
    }

    fun currentClockOffsetSeconds(): Long = clockOffset.offsetSeconds

    private suspend fun <T> signed(
        requestFactory: () -> Request,
        serializer: KSerializer<T>,
    ): GatewayResult<T> {
        val first = execute(requestFactory(), serializer)
        val retryCode = (first as? GatewayResult.Failure)?.errorCode
        return when (retryCode) {
            GatewayErrorCode.TIMESTAMP_SKEW -> {
                refreshClockOffset(first)
                execute(requestFactory(), serializer)
            }
            GatewayErrorCode.REPLAY_DETECTED -> execute(requestFactory(), serializer)
            else -> first
        }
    }

    private fun refreshClockOffset(failure: GatewayResult.Failure) {
        clockOffset.updateFromServerTime(failure.serverTime)
        clockOffset.updateFromHttpDate(failure.httpDate)
        if (failure.serverTime == null && failure.httpDate == null) {
            val healthRequest = Request.Builder().url(resolve("/v1/health")).get().build()
            try {
                client.newCall(healthRequest).execute().use { response ->
                    clockOffset.updateFromHttpDate(response.header("Date"))
                }
            } catch (_: IOException) {
                // Keep the previous offset if the health probe fails.
            }
        }
    }

    private fun <T> execute(
        request: Request,
        serializer: KSerializer<T>,
        expectedSuccessCodes: Set<Int> = setOf(200),
    ): GatewayResult<T> {
        return try {
            GatewayUrlPolicy.requireAllowed(request.url, config.allowLocalCleartextForTests)
            client.newCall(request).execute().use { response ->
                parseResponse(response, serializer, expectedSuccessCodes)
            }
        } catch (e: SSLException) {
            GatewayResult.Failure(
                kind = GatewayFailureKind.TLS,
                message = "TLS handshake with the gateway failed.",
            )
        } catch (e: IOException) {
            GatewayResult.Failure(
                kind = GatewayFailureKind.NETWORK,
                message = "Network error while contacting the gateway.",
            )
        } catch (e: IllegalArgumentException) {
            GatewayResult.Failure(
                kind = GatewayFailureKind.CLIENT,
                message = e.message ?: "Gateway request was rejected locally.",
            )
        } catch (e: IllegalStateException) {
            GatewayResult.Failure(
                kind = GatewayFailureKind.CLIENT,
                message = e.message ?: "Gateway client is not ready.",
            )
        }
    }

    private fun <T> parseResponse(
        response: Response,
        serializer: KSerializer<T>,
        expectedSuccessCodes: Set<Int>,
    ): GatewayResult<T> {
        val httpDate = response.header("Date")
        val retryAfter = response.header("Retry-After")?.toLongOrNull()
        // Gateway JSON is UTF-8 for both successful and error responses.
        val raw = response.body?.bytes()?.toString(Charsets.UTF_8).orEmpty()
            .removePrefix("\uFEFF")
        val serverTimeHint = extractServerTime(raw)

        if (response.code in expectedSuccessCodes) {
            return try {
                val decoded = GatewayJson.decodeFromString(serializer, raw)
                GatewayResult.Success(
                    value = decoded,
                    httpStatus = response.code,
                    httpDate = httpDate,
                    serverTime = serverTimeHint,
                )
            } catch (_: Exception) {
                GatewayResult.Failure(
                    kind = GatewayFailureKind.PARSE,
                    message = "Gateway returned an unexpected success payload.",
                    httpStatus = response.code,
                    httpDate = httpDate,
                    serverTime = serverTimeHint,
                )
            }
        }

        // Gateways and proxies may return JSON errors with any status, including 5xx.
        val jsonError = runCatching {
            GatewayJson.parseToJsonElement(raw) as? JsonObject
        }.getOrNull()
        val typedError = jsonError?.let {
            runCatching {
                GatewayJson.decodeFromJsonElement(GatewayErrorResponse.serializer(), it)
            }.getOrNull()
        }

        fun field(name: String): String? =
            (jsonError?.get(name) as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }
                ?.contentOrNull
                ?.takeIf { it.isNotBlank() }

        val nestedError = jsonError?.get("error") as? JsonObject
        val wire = typedError?.error?.takeIf { it.isNotBlank() }
            ?: field("error")
            ?: (nestedError?.get("code") as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }?.contentOrNull
        val jsonMessage = typedError?.message?.takeIf { it.isNotBlank() }
            ?: field("message")
            ?: (nestedError?.get("message") as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

        val isServerError = response.code in 500..599
        if (isServerError && jsonError == null) {
            val contentType = (response.header("Content-Type") ?: "none")
                .replace(Regex("[\r\n\t]"), " ")
                .take(80)
            try {
                android.util.Log.w(
                    "VehicleWatch",
                    "gateway_non_json_error http=" + response.code + " content_type=" + contentType,
                )
            } catch (_: RuntimeException) {
                // Android logging is unavailable in plain JVM unit tests.
            }
        }
        val message = when {
            isServerError && jsonError == null -> "Server couldn't reach the car (" + response.code + ")"
            jsonMessage != null -> jsonMessage
            isServerError -> "Server couldn't reach the car (" + response.code + ")"
            else -> "Gateway request failed."
        }
        return GatewayResult.Failure(
            kind = if (wire != null) GatewayFailureKind.GATEWAY_ERROR else GatewayFailureKind.HTTP,
            message = message,
            httpStatus = response.code,
            errorCode = wire?.let(GatewayErrorCode::fromWireValue),
            errorWireValue = wire,
            requestId = field("request_id"),
            retryAfterSeconds = retryAfter,
            httpDate = httpDate,
            serverTime = serverTimeHint,
            reason = typedError?.reason?.takeIf { it.isNotBlank() } ?: field("reason"),
        )
    }

    private fun extractServerTime(raw: String): String? {
        if (raw.isBlank()) return null
        return runCatching {
            val element = GatewayJson.parseToJsonElement(raw)
            (element as? JsonObject)?.get("server_time")?.jsonPrimitive?.contentOrNull
        }.getOrNull()
    }

    private fun resolve(path: String) = baseUrl.newBuilder()
        .encodedPath(path)
        .build()

    private fun defaultClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(config.readTimeoutMs, TimeUnit.MILLISECONDS)
        if (signer != null) {
            builder.addInterceptor(
                SigningInterceptor(
                    deviceIdProvider = deviceIdProvider,
                    signer = signer,
                    timestampProvider = { clockOffset.adjustedEpochSeconds() },
                ),
            )
        }
        return builder.build()
    }
}
