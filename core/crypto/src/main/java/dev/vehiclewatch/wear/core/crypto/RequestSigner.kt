package dev.vehiclewatch.wear.core.crypto

/** Signs canonical request bytes and returns unpadded base64url. */
fun interface RequestSigner {
    fun sign(canonicalBytes: ByteArray): String
}
