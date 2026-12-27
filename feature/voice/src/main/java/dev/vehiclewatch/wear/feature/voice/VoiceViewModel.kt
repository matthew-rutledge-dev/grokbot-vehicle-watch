package dev.vehiclewatch.wear.feature.voice

import dev.vehiclewatch.wear.core.crypto.DeviceSecurity
import dev.vehiclewatch.wear.core.data.ConfirmGuardMode
import dev.vehiclewatch.wear.core.data.WatchPreferences
import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.feature.dashboard.CommandOutcome
import dev.vehiclewatch.wear.feature.dashboard.PendingConfirmation
import dev.vehiclewatch.wear.feature.dashboard.VehicleCommandExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class VoiceUiState(
    val listening: Boolean = false,
    val transcript: String? = null,
    val banner: String? = null,
    val confirmGuardMode: ConfirmGuardMode = ConfirmGuardMode.HOLD_TO_CONFIRM,
    val pendingConfirmation: PendingConfirmation? = null,
    val inFlight: Boolean = false,
    val revoked: Boolean = false,
    val ttsEnabled: Boolean = true,
    val audioPermissionDenied: Boolean = false,
)

class VoiceViewModel(
    private val deviceSecurity: DeviceSecurity,
    private val preferences: WatchPreferences,
    private val executor: VehicleCommandExecutor,
    private val recognizer: SpeechRecognizerClient,
    private val speaker: SpeechSpeaker,
    private val scope: CoroutineScope,
    private val audioPermissionGranted: () -> Boolean = { true },
) {
    private val mutableState = MutableStateFlow(VoiceUiState())
    val state: StateFlow<VoiceUiState> = mutableState.asStateFlow()

    init {
        scope.launch { reloadPreferences() }
    }

    fun onAudioPermissionResult(granted: Boolean) {
        mutableState.update {
            it.copy(
                audioPermissionDenied = !granted,
                banner = if (granted) it.banner else "Microphone permission is required for tap-to-speak.",
            )
        }
    }

    fun startTapToSpeak() {
        if (!audioPermissionGranted()) {
            mutableState.update {
                it.copy(
                    audioPermissionDenied = true,
                    banner = "Microphone permission is required for tap-to-speak.",
                )
            }
            return
        }
        if (!recognizer.isAvailable()) {
            mutableState.update { it.copy(banner = "Speech recognition is unavailable on this watch.") }
            return
        }
        mutableState.update { it.copy(listening = true, banner = "Listening…", pendingConfirmation = null) }
        recognizer.startListening(
            onResult = { utterance ->
                mutableState.update { it.copy(listening = false, transcript = utterance) }
                handleUtterance(utterance)
            },
            onError = { message ->
                mutableState.update { it.copy(listening = false, banner = message) }
                speakIfEnabled(message)
            },
        )
    }

    fun handleUtterance(utterance: String) {
        when (val parsed = VoiceCommandParser.parse(utterance)) {
            is VoiceParseResult.Rejected -> {
                mutableState.update { it.copy(banner = parsed.reason) }
                speakIfEnabled(parsed.reason)
            }
            VoiceParseResult.StatusQuery -> queryStatus()
            is VoiceParseResult.Command -> requestCommand(parsed.action)
        }
    }

    fun confirmPendingHold() {
        val pending = mutableState.value.pendingConfirmation ?: return
        execute(pending.action)
    }

    fun confirmPendingTwoTap() {
        val pending = mutableState.value.pendingConfirmation ?: return
        if (!pending.twoTapArmed) {
            mutableState.update {
                it.copy(
                    pendingConfirmation = pending.copy(twoTapArmed = true),
                    banner = "Tap again to confirm ${pending.label}.",
                )
            }
            return
        }
        execute(pending.action)
    }

    fun cancelPending() {
        mutableState.update { it.copy(pendingConfirmation = null, banner = "Cancelled.") }
    }

    private fun queryStatus() {
        scope.launch {
            when (val outcome = executor.refreshCachedStatus()) {
                is CommandOutcome.StatusSuccess -> {
                    mutableState.update { it.copy(banner = outcome.message) }
                    speakIfEnabled(outcome.message)
                }
                is CommandOutcome.Failed -> handleFailure(outcome)
                else -> Unit
            }
        }
    }

    private fun requestCommand(action: CommandAction) {
        if (!deviceSecurity.isDeviceSecure()) {
            val message = "Set a watch screen lock before sending commands."
            mutableState.update { it.copy(banner = message) }
            speakIfEnabled(message)
            return
        }
        if (deviceSecurity.isDeviceLocked()) {
            val message = "Unlock the watch before sending commands."
            mutableState.update { it.copy(banner = message) }
            speakIfEnabled(message)
            return
        }
        if (VehicleCommandExecutor.isHighRisk(action)) {
            val label = if (action == CommandAction.UNLOCK) "Unlock" else "Rear trunk"
            mutableState.update {
                it.copy(
                    pendingConfirmation = PendingConfirmation(action, label),
                    banner = "Confirm $label on the watch. Voice never unlocks or opens the trunk by itself.",
                )
            }
            speakIfEnabled("Confirm $label on the watch.")
            return
        }
        execute(action)
    }

    private fun execute(action: CommandAction) {
        if (mutableState.value.inFlight || executor.isInFlight()) {
            mutableState.update { it.copy(banner = "Command already in progress.") }
            return
        }
        mutableState.update { it.copy(inFlight = true, pendingConfirmation = null) }
        scope.launch {
            when (val outcome = executor.execute(action)) {
                is CommandOutcome.Success -> {
                    mutableState.update { it.copy(inFlight = false, banner = outcome.message) }
                    speakIfEnabled(outcome.message)
                }
                is CommandOutcome.Failed -> {
                    mutableState.update { it.copy(inFlight = false) }
                    handleFailure(outcome)
                }
                CommandOutcome.BlockedWatchLocked -> {
                    val message = "Unlock the watch before sending commands."
                    mutableState.update { it.copy(inFlight = false, banner = message) }
                    speakIfEnabled(message)
                }
                CommandOutcome.BlockedWristLockMissing -> {
                    val message = "Set a watch screen lock before sending commands."
                    mutableState.update { it.copy(inFlight = false, banner = message) }
                    speakIfEnabled(message)
                }
                CommandOutcome.DuplicateIgnored -> mutableState.update {
                    it.copy(inFlight = false, banner = "Command already in progress.")
                }
                is CommandOutcome.StatusSuccess -> mutableState.update { it.copy(inFlight = false) }
            }
        }
    }

    private fun handleFailure(outcome: CommandOutcome.Failed) {
        mutableState.update { it.copy(banner = outcome.message, revoked = outcome.revoked) }
        speakIfEnabled(outcome.message)
    }

    private suspend fun reloadPreferences() {
        val snapshot = preferences.read()
        mutableState.update {
            it.copy(
                confirmGuardMode = snapshot.confirmGuardMode,
                ttsEnabled = snapshot.ttsConfirmationsEnabled,
            )
        }
    }

    private fun speakIfEnabled(text: String) {
        if (mutableState.value.ttsEnabled) {
            speaker.speak(text)
        }
    }
}
