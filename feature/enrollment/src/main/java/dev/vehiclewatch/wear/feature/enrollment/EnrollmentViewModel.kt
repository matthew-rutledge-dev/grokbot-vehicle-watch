package dev.vehiclewatch.wear.feature.enrollment

import dev.vehiclewatch.wear.core.crypto.DeviceNotSecureException
import dev.vehiclewatch.wear.core.crypto.DeviceSecurity
import dev.vehiclewatch.wear.core.crypto.WatchKeyManager
import dev.vehiclewatch.wear.core.data.EnrollmentMetadata
import dev.vehiclewatch.wear.core.data.EnrollmentStore
import dev.vehiclewatch.wear.core.model.EnrollRequest
import dev.vehiclewatch.wear.core.model.GatewayErrorCode
import dev.vehiclewatch.wear.core.network.GatewayApi
import dev.vehiclewatch.wear.core.network.GatewayFailureKind
import dev.vehiclewatch.wear.core.network.GatewayResult
import dev.vehiclewatch.wear.core.network.GatewayUrlPolicy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

enum class EnrollmentErrorKind {
    WRIST_LOCK_MISSING,
    INVALID_GATEWAY_URL,
    INVALID_PAIRING_CODE,
    EXPIRED_PAIRING_CODE,
    RATE_LIMITED,
    NETWORK,
    DEVICE_REVOKED,
    UNKNOWN,
}

data class EnrollmentUiState(
    val wristLockMissing: Boolean = false,
    val gatewayUrl: String = DEFAULT_GATEWAY_URL,
    val pairingCode: String = "",
    val deviceLabel: String = DEFAULT_DEVICE_LABEL,
    val inProgress: Boolean = false,
    val errorKind: EnrollmentErrorKind? = null,
    val errorMessage: String? = null,
    val enrolled: Boolean = false,
    val revokedNotice: Boolean = false,
) {
    companion object {
        const val DEFAULT_GATEWAY_URL = "https://watch-gateway.example.com"
        const val DEFAULT_DEVICE_LABEL = "Pixel Watch"
    }
}

fun interface EnrollmentGatewayFactory {
    fun create(baseUrl: String): GatewayApi
}

class EnrollmentViewModel(
    private val deviceSecurity: DeviceSecurity,
    private val keyManager: WatchKeyManager,
    private val enrollmentStore: EnrollmentStore,
    private val gatewayFactory: EnrollmentGatewayFactory,
    private val wipeLocalEnrollment: suspend () -> Unit,
    private val scope: CoroutineScope,
    private val keystoreDispatcher: CoroutineDispatcher = Dispatchers.Default,
    defaultGatewayUrl: String = EnrollmentUiState.DEFAULT_GATEWAY_URL,
    defaultDeviceLabel: String = EnrollmentUiState.DEFAULT_DEVICE_LABEL,
    private val enrolledAtProvider: () -> String = { Instant.now().toString() },
) {
    private val mutableState = MutableStateFlow(
        EnrollmentUiState(
            wristLockMissing = !deviceSecurity.isDeviceSecure(),
            gatewayUrl = defaultGatewayUrl.ifBlank { EnrollmentUiState.DEFAULT_GATEWAY_URL },
            deviceLabel = defaultDeviceLabel.ifBlank { EnrollmentUiState.DEFAULT_DEVICE_LABEL },
        ),
    )
    val state: StateFlow<EnrollmentUiState> = mutableState.asStateFlow()

    fun recheckWristLock() {
        val missing = !deviceSecurity.isDeviceSecure()
        mutableState.update {
            it.copy(
                wristLockMissing = missing,
                errorKind = if (missing) EnrollmentErrorKind.WRIST_LOCK_MISSING else null,
                errorMessage = if (missing) WRIST_LOCK_MESSAGE else null,
            )
        }
    }

    fun onGatewayUrlChanged(value: String) {
        mutableState.update { it.copy(gatewayUrl = value, errorKind = null, errorMessage = null) }
    }

    fun onPairingCodeChanged(value: String) {
        mutableState.update { it.copy(pairingCode = value, errorKind = null, errorMessage = null) }
    }

    fun onDeviceLabelChanged(value: String) {
        mutableState.update { it.copy(deviceLabel = value) }
    }

    fun showRevocationNotice() {
        mutableState.update {
            it.copy(
                enrolled = false,
                revokedNotice = true,
                errorKind = EnrollmentErrorKind.DEVICE_REVOKED,
                errorMessage = REVOKED_MESSAGE,
                inProgress = false,
            )
        }
    }

    fun enroll() {
        val current = mutableState.value
        if (current.inProgress) return
        if (!deviceSecurity.isDeviceSecure()) {
            mutableState.update {
                it.copy(
                    wristLockMissing = true,
                    errorKind = EnrollmentErrorKind.WRIST_LOCK_MISSING,
                    errorMessage = WRIST_LOCK_MESSAGE,
                )
            }
            return
        }
        val normalizedUrl = current.gatewayUrl.trim().trimEnd('/')
        if (!GatewayUrlPolicy.isAllowed(normalizedUrl, allowLocalCleartextForTests = false)) {
            mutableState.update {
                it.copy(
                    errorKind = EnrollmentErrorKind.INVALID_GATEWAY_URL,
                    errorMessage = "Gateway URL must be a valid HTTPS address.",
                )
            }
            return
        }
        val pairingCode = normalizePairingCode(current.pairingCode)
        if (pairingCode.isBlank()) {
            mutableState.update {
                it.copy(
                    errorKind = EnrollmentErrorKind.INVALID_PAIRING_CODE,
                    errorMessage = "Enter the single-use pairing code.",
                )
            }
            return
        }
        val deviceLabel = current.deviceLabel.trim().ifBlank { EnrollmentUiState.DEFAULT_DEVICE_LABEL }
        mutableState.update {
            it.copy(
                inProgress = true,
                pairingCode = pairingCode,
                gatewayUrl = normalizedUrl,
                deviceLabel = deviceLabel,
                errorKind = null,
                errorMessage = null,
                revokedNotice = false,
            )
        }
        scope.launch {
            try {
                // Keystore key generation and key reads are binder calls; keep them off Main.
                val (publicKey, attestationChain) = withContext(keystoreDispatcher) {
                    keyManager.generateKey()
                    keyManager.publicKeySpkiB64() to keyManager.keyAttestationChainB64()
                }
                val gateway = gatewayFactory.create(normalizedUrl)
                val result = gateway.enroll(
                    EnrollRequest(
                        pairingCode = pairingCode,
                        deviceLabel = deviceLabel,
                        publicKeySpkiB64 = publicKey,
                        keyAttestationChainB64 = attestationChain,
                    ),
                )
                when (result) {
                    is GatewayResult.Success -> {
                        enrollmentStore.saveEnrollment(
                            EnrollmentMetadata(
                                gatewayBaseUrl = normalizedUrl,
                                deviceId = result.value.deviceId,
                                vehicleAlias = result.value.vehicleAlias,
                                enrolledAt = result.value.serverTime.ifBlank { enrolledAtProvider() },
                            ),
                        )
                        mutableState.update {
                            it.copy(inProgress = false, enrolled = true, errorKind = null, errorMessage = null)
                        }
                    }
                    is GatewayResult.Failure -> handleFailure(result)
                }
            } catch (_: DeviceNotSecureException) {
                mutableState.update {
                    it.copy(
                        inProgress = false,
                        wristLockMissing = true,
                        errorKind = EnrollmentErrorKind.WRIST_LOCK_MISSING,
                        errorMessage = WRIST_LOCK_MESSAGE,
                    )
                }
            } catch (_: Exception) {
                mutableState.update {
                    it.copy(
                        inProgress = false,
                        errorKind = EnrollmentErrorKind.UNKNOWN,
                        errorMessage = "Enrollment failed. Try again.",
                    )
                }
            }
        }
    }

    private suspend fun handleFailure(failure: GatewayResult.Failure) {
        if (failure.errorCode == GatewayErrorCode.DEVICE_REVOKED || failure.httpStatus == 401) {
            withContext(keystoreDispatcher) { keyManager.deleteKey() }
            wipeLocalEnrollment()
            mutableState.update {
                it.copy(
                    inProgress = false,
                    enrolled = false,
                    revokedNotice = true,
                    errorKind = EnrollmentErrorKind.DEVICE_REVOKED,
                    errorMessage = REVOKED_MESSAGE,
                )
            }
            return
        }
        val kind = when {
            failure.errorCode == GatewayErrorCode.RATE_LIMITED || failure.httpStatus == 429 ->
                EnrollmentErrorKind.RATE_LIMITED
            failure.kind == GatewayFailureKind.NETWORK || failure.kind == GatewayFailureKind.TLS ->
                EnrollmentErrorKind.NETWORK
            failure.httpStatus == 410 || failure.message.contains("expir", ignoreCase = true) ->
                EnrollmentErrorKind.EXPIRED_PAIRING_CODE
            failure.httpStatus in listOf(400, 403, 404) ||
                failure.message.contains("pair", ignoreCase = true) ||
                failure.message.contains("code", ignoreCase = true) ->
                EnrollmentErrorKind.INVALID_PAIRING_CODE
            else -> EnrollmentErrorKind.UNKNOWN
        }
        val message = when (kind) {
            EnrollmentErrorKind.RATE_LIMITED -> "Too many pairing attempts. Wait a moment and try again."
            EnrollmentErrorKind.NETWORK -> "Network error while contacting the gateway."
            EnrollmentErrorKind.EXPIRED_PAIRING_CODE -> "That pairing code has expired. Generate a new one."
            EnrollmentErrorKind.INVALID_PAIRING_CODE -> "That pairing code is invalid or already used."
            else -> failure.message.ifBlank { "Enrollment failed. Try again." }
        }
        mutableState.update {
            it.copy(inProgress = false, errorKind = kind, errorMessage = message)
        }
    }

    companion object {
        const val WRIST_LOCK_MESSAGE =
            "Set a PIN, pattern, or password on this watch before pairing. " +
                "The Keystore signing key is bound to Wear OS wrist-lock and cannot be created without a screen lock."
        const val REVOKED_MESSAGE =
            "This watch was revoked. The local signing key and enrollment metadata were wiped. Pair again to continue."

        fun normalizePairingCode(raw: String): String =
            raw.trim().uppercase().replace("\\s+".toRegex(), "")
    }
}
