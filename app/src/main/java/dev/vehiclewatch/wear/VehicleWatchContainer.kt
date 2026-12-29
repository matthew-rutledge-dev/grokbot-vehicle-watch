package dev.vehiclewatch.wear

import android.content.Context
import android.os.Build
import dev.vehiclewatch.wear.core.crypto.AndroidDeviceSecurity
import dev.vehiclewatch.wear.core.crypto.AndroidKeyStoreWatchKeyManager
import dev.vehiclewatch.wear.core.crypto.CanonicalRequestSigner
import dev.vehiclewatch.wear.core.crypto.DeviceSecurity
import dev.vehiclewatch.wear.core.crypto.WatchKeyManager
import dev.vehiclewatch.wear.core.data.DataStoreWatchLocalStore
import dev.vehiclewatch.wear.core.data.WatchLocalRepository
import dev.vehiclewatch.wear.core.network.ClockOffset
import dev.vehiclewatch.wear.core.network.GatewayApi
import dev.vehiclewatch.wear.core.network.GatewayClientConfig
import dev.vehiclewatch.wear.core.network.VehicleGatewayClient
import dev.vehiclewatch.wear.core.proximity.AndroidWatchLocationSource
import dev.vehiclewatch.wear.core.proximity.DefaultProximityMonitor
import dev.vehiclewatch.wear.core.proximity.WatchLocationSource
import dev.vehiclewatch.wear.feature.dashboard.DashboardViewModel
import dev.vehiclewatch.wear.feature.dashboard.VehicleCommandExecutor
import dev.vehiclewatch.wear.feature.enrollment.EnrollmentGatewayFactory
import dev.vehiclewatch.wear.feature.enrollment.EnrollmentViewModel
import dev.vehiclewatch.wear.feature.settings.SettingsViewModel
import dev.vehiclewatch.wear.feature.voice.AndroidSpeechRecognizerClient
import dev.vehiclewatch.wear.feature.voice.AndroidTextToSpeechSpeaker
import dev.vehiclewatch.wear.feature.voice.VoiceViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

class VehicleWatchContainer(
    context: Context,
    val defaultGatewayBaseUrl: String,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    val deviceSecurity: DeviceSecurity = AndroidDeviceSecurity(appContext)
    val keyManager: WatchKeyManager = AndroidKeyStoreWatchKeyManager(deviceSecurity)
    val localRepository = WatchLocalRepository(
        DataStoreWatchLocalStore(appContext) {
            dev.vehiclewatch.wear.glance.GlanceUpdater.requestUpdate(appContext)
        },
    )
    val locationSource: WatchLocationSource = AndroidWatchLocationSource(appContext)
    val proximityMonitor = DefaultProximityMonitor.create(
        context = appContext,
        parkingStore = localRepository.parking,
        scope = scope,
    )
    private val clockOffset = ClockOffset()
    private val signer = CanonicalRequestSigner(keyManager)

    val commandExecutor = VehicleCommandExecutor(
        deviceSecurity = deviceSecurity,
        keyManager = keyManager,
        enrollmentStore = localRepository.enrollment,
        statusCache = localRepository.status,
        gatewayProvider = { signedGatewayOrNull() },
        wipeLocalEnrollment = { localRepository.clearEnrollment() },
    )

    private val enrollmentPresence = EnrollmentPresence(
        scope = scope,
        readEnrolled = { localRepository.enrollment.read() != null },
    )

    /**
     * Non-blocking enrollment state: `null` until the stored enrollment has been read on
     * Dispatchers.IO, then `true`/`false`. Never blocks the main thread.
     */
    val enrolled: StateFlow<Boolean?> = enrollmentPresence.enrolled

    /** Records a local enrollment change so later UI reads see the new state. */
    fun setEnrolled(enrolled: Boolean) {
        enrollmentPresence.set(enrolled)
    }

    fun unsignedGateway(baseUrl: String): GatewayApi =
        VehicleGatewayClient(
            config = GatewayClientConfig(baseUrl = baseUrl),
            clockOffset = clockOffset,
        )

    suspend fun signedGatewayOrNull(): GatewayApi? {
        val enrollment = localRepository.enrollment.read() ?: return null
        return VehicleGatewayClient(
            config = GatewayClientConfig(baseUrl = enrollment.gatewayBaseUrl),
            signer = signer,
            deviceIdProvider = { enrollment.deviceId },
            clockOffset = clockOffset,
        )
    }

    fun enrollmentViewModel(revokedNotice: Boolean): EnrollmentViewModel {
        val viewModel = EnrollmentViewModel(
            deviceSecurity = deviceSecurity,
            keyManager = keyManager,
            enrollmentStore = localRepository.enrollment,
            gatewayFactory = EnrollmentGatewayFactory { url -> unsignedGateway(url) },
            wipeLocalEnrollment = { localRepository.clearEnrollment() },
            scope = scope,
            defaultGatewayUrl = defaultGatewayBaseUrl,
            defaultDeviceLabel = Build.MODEL.ifBlank { "Pixel Watch" },
        )
        if (revokedNotice) viewModel.showRevocationNotice()
        return viewModel
    }

    fun dashboardViewModel(): DashboardViewModel =
        DashboardViewModel(
            deviceSecurity = deviceSecurity,
            statusCache = localRepository.status,
            preferences = localRepository.preferences,
            executor = commandExecutor,
            proximity = proximityMonitor.snapshot,
            scope = scope,
        )

    fun voiceViewModel(audioPermissionGranted: () -> Boolean): VoiceViewModel =
        VoiceViewModel(
            deviceSecurity = deviceSecurity,
            preferences = localRepository.preferences,
            executor = commandExecutor,
            recognizer = AndroidSpeechRecognizerClient(appContext),
            speaker = AndroidTextToSpeechSpeaker(appContext),
            scope = scope,
            audioPermissionGranted = audioPermissionGranted,
        )

    fun settingsViewModel(): SettingsViewModel =
        SettingsViewModel(
            enrollmentStore = localRepository.enrollment,
            parkingStore = localRepository.parking,
            preferences = localRepository.preferences,
            keyManager = keyManager,
            locationSource = locationSource,
            proximity = proximityMonitor.snapshot,
            wipeLocalEnrollment = { localRepository.clearEnrollment() },
            scope = scope,
        )
}
