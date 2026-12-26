package dev.vehiclewatch.wear.core.crypto

/** Signs canonical request bytes. Implemented with Android Keystore in a later PR. */
interface RequestSigner {
    fun sign(canonicalBytes: ByteArray): String
}

/** Placeholder until Keystore-backed ECDSA P-256 signing is wired. */
class UnimplementedRequestSigner : RequestSigner {
    override fun sign(canonicalBytes: ByteArray): String {
        throw UnsupportedOperationException("Keystore request signing is not implemented in the scaffold.")
    }
}
