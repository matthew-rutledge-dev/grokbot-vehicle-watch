package dev.vehiclewatch.wear.core.model

/** Header names for signed v1 calls other than `/v1/health` and `/v1/enroll`. */
object SignedRequestHeaders {
    const val DEVICE = "X-Watch-Device"
    const val TIMESTAMP = "X-Watch-Timestamp"
    const val NONCE = "X-Watch-Nonce"
    const val SIGNATURE = "X-Watch-Signature"
}
