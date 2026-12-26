package dev.vehiclewatch.wear.core.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CanonicalRequestTest {
    @Test
    fun emptyBodyHashMatchesContract() {
        assertEquals(
            CanonicalRequest.EMPTY_BODY_SHA256_HEX,
            CanonicalRequest.bodySha256Hex(ByteArray(0)),
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            CanonicalRequest.bodySha256Hex(ByteArray(0)),
        )
    }

    @Test
    fun canonicalGetStatusHasFourNewlinesAndNoTrailingNewline() {
        val canonical = CanonicalRequest.canonicalString(
            method = "get",
            pathAndQuery = "/v1/status",
            body = ByteArray(0),
            timestampEpochSeconds = 1_767_000_000L,
            nonce = "placeholder-nonce",
        )

        assertEquals(4, canonical.count { it == '\n' })
        assertFalse(canonical.endsWith("\n"))
        assertEquals(
            "GET\n/v1/status\n${CanonicalRequest.EMPTY_BODY_SHA256_HEX}\n1767000000\nplaceholder-nonce",
            canonical,
        )
    }

    @Test
    fun canonicalJsonPostHashesExactRawBody() {
        val body = """{"allow_wake":true,"idempotency_key":"11111111-1111-4111-8111-111111111111"}"""
            .toByteArray(Charsets.UTF_8)
        val bodyHash = CanonicalRequest.bodySha256Hex(body)
        val canonical = CanonicalRequest.canonicalString(
            method = "post",
            pathAndQuery = "/v1/commands/climate_on",
            body = body,
            timestampEpochSeconds = 1_767_000_100L,
            nonce = "post-nonce",
        )

        assertEquals(4, canonical.count { it == '\n' })
        assertFalse(canonical.endsWith("\n"))
        assertEquals(
            "POST\n/v1/commands/climate_on\n$bodyHash\n1767000100\npost-nonce",
            canonical,
        )
        assertFalse(bodyHash == CanonicalRequest.EMPTY_BODY_SHA256_HEX)
    }
}
