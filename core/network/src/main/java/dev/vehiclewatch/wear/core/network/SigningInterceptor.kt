package dev.vehiclewatch.wear.core.network

import dev.vehiclewatch.wear.core.crypto.CanonicalRequestSigner
import dev.vehiclewatch.wear.core.model.SignedRequestHeaders
import okhttp3.Interceptor
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer

/**
 * Attaches `X-Watch-*` headers to signed v1 endpoints.
 * `/v1/health` and `/v1/enroll` stay unsigned.
 */
class SigningInterceptor(
    private val deviceIdProvider: () -> String?,
    private val signer: CanonicalRequestSigner,
    private val timestampProvider: () -> Long,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        if (!requiresSignature(original.url.encodedPath)) {
            return chain.proceed(original)
        }

        val deviceId = deviceIdProvider()?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Signed gateway calls require an enrolled device_id.")

        val bodyBytes = original.body?.let { body ->
            val buffer = Buffer()
            body.writeTo(buffer)
            buffer.readByteArray()
        } ?: ByteArray(0)

        val timestamp = timestampProvider().toString()
        val nonce = signer.nextNonce()
        val pathAndQuery = buildString {
            append(original.url.encodedPath)
            original.url.encodedQuery?.let { query ->
                append('?')
                append(query)
            }
        }
        val signature = signer.signRequest(
            method = original.method,
            pathAndQuery = pathAndQuery,
            body = bodyBytes,
            timestampEpochSeconds = timestamp.toLong(),
            nonce = nonce,
        )

        val rebuiltBody = original.body?.let { body ->
            bodyBytes.toRequestBody(body.contentType())
        }
        val signed = original.newBuilder()
            .method(original.method, rebuiltBody)
            .header(SignedRequestHeaders.DEVICE, deviceId)
            .header(SignedRequestHeaders.TIMESTAMP, timestamp)
            .header(SignedRequestHeaders.NONCE, nonce)
            .header(SignedRequestHeaders.SIGNATURE, signature)
            .build()
        return chain.proceed(signed)
    }

    companion object {
        fun requiresSignature(encodedPath: String): Boolean {
            val path = encodedPath.trimEnd('/')
            return path != "/v1/health" && path != "/v1/enroll"
        }
    }
}
