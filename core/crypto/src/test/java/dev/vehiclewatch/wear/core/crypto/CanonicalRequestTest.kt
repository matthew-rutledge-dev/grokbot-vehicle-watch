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
    }

    @Test
    fun canonicalGetStatusHasFourNewlinesAndNoTrailingNewline() {
        val canonical = CanonicalRequest.canonicalBytes(
            method = "get",
            pathAndQuery = "/v1/status",
            body = ByteArray(0),
            timestampEpochSeconds = 1_767_000_000L,
            nonce = "placeholder-nonce",
        ).toString(Charsets.UTF_8)

        assertEquals(4, canonical.count { it == '\n' })
        assertFalse(canonical.endsWith("\n"))
        assertEquals(
            "GET\n/v1/status\n${CanonicalRequest.EMPTY_BODY_SHA256_HEX}\n1767000000\nplaceholder-nonce",
            canonical,
        )
    }
}
