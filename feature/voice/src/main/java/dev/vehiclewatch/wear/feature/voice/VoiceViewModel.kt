package dev.vehiclewatch.wear.feature.voice

import dev.vehiclewatch.wear.core.crypto.DeviceSecurity
import dev.vehiclewatch.wear.core.data.ConfirmGuardMode
import dev.vehiclewatch.wear.core.data.WatchPreferences
import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.feature.dashboard.CommandOutcome
import dev.vehiclewatch.wear.feature.dashboard.PendingConfirmation
import dev.vehiclewatch.wear.feature.dashboard.TWO_TAP_TIMEOUT_MS
import dev.vehiclewatch.wear.feature.dashboard.VehicleCommandExecutor
import dev.vehiclewatch.wear.feature.dashboard.VehicleWatchLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
    private val twoTapTimeoutMs: Long = TWO_TAP_TIMEOUT_MS,
) {
    private val mutableState = MutableStateFlow(VoiceUiState())
    val state: StateFlow<VoiceUiState> = mutableState.asStateFlow()
    private var twoTapTimeoutJob: Job? = null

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
            is VoiceParseResult.Command -> requestCommand(parsed.action, parsed.level)
        }
    }

    fun confirmPendingHold() {
        val pending = mutableState.value.pendingConfirmation ?: return
        if (mutableState.value.inFlight) return
        twoTapTimeoutJob?.cancel()
        twoTapTimeoutJob = null
        VehicleWatchLog.info("guard_completed action=${pending.action.pathSegment} mode=hold source=voice")
        execute(pending.action)
    }

    fun onPendingHoldCancelled() {
        val pending = mutableState.value.pendingConfirmation ?: return
        if (mutableState.value.inFlight) return
        VehicleWatchLog.info("guard_cancelled action=${pending.action.pathSegment} reason=released_early source=voice")
        mutableState.update { it.copy(banner = "Hold longer to confirm ${pending.label}.") }
    }

    fun confirmPendingTwoTap() {
        val pending = mutableState.value.pendingConfirmation ?: return
        if (mutableState.value.inFlight) return
        if (!pending.twoTapArmed) {
            VehicleWatchLog.info("guard_armed action=${pending.action.pathSegment} mode=two_tap source=voice")
            mutableState.update {
                it.copy(
                    pendingConfirmation = pending.copy(twoTapArmed = true),
                    banner = "Tap again to confirm ${pending.label}.",
                )
            }
            twoTapTimeoutJob?.cancel()
            twoTapTimeoutJob = scope.launch {
                delay(twoTapTimeoutMs)
                val current = mutableState.value.pendingConfirmation
                if (current != null && current.action == pending.action && current.twoTapArmed) {
                    VehicleWatchLog.info("guard_cancelled action=${pending.action.pathSegment} reason=two_tap_timeout source=voice")
                    mutableState.update {
                        it.copy(
                            pendingConfirmation = current.copy(twoTapArmed = false),
                            banner = "${pending.label} confirmation timed out. Tap again.",
                        )
                    }
                }
            }
            return
        }
        twoTapTimeoutJob?.cancel()
        twoTapTimeoutJob = null
        VehicleWatchLog.info("guard_completed action=${pending.action.pathSegment} mode=two_tap source=voice")
        execute(pending.action)
    }

    fun cancelPending() {
        twoTapTimeoutJob?.cancel()
        twoTapTimeoutJob = null
        val pending = mutableState.value.pendingConfirmation
        if (pending != null) {
            VehicleWatchLog.info("guard_cancelled action=${pending.action.pathSegment} reason=user_cancelled source=voice")
        }
        mutableState.update { it.copy(pendingConfirmation = null, banner = null) }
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

    private fun requestCommand(action: CommandAction, level: Int? = null) {
        VehicleWatchLog.info("action_requested action=${action.pathSegment} source=voice")
        if (!deviceSecurity.isDeviceSecure()) {
            VehicleWatchLog.info("guard_cancelled action=${action.pathSegment} reason=wrist_lock_missing source=voice")
            val message = "Set a watch screen lock before sending commands."
            mutableState.update { it.copy(banner = message) }
            speakIfEnabled(message)
            return
        }
        if (deviceSecurity.isDeviceLocked()) {
            VehicleWatchLog.info("guard_cancelled action=${action.pathSegment} reason=watch_locked source=voice")
            val message = "Unlock the watch before sending commands."
            mutableState.update { it.copy(banner = message) }
            speakIfEnabled(message)
            return
        }
        if (VehicleCommandExecutor.isHighRisk(action)) {
            val label = when (action) {
                CommandAction.UNLOCK -> "Unlock"
                CommandAction.TRUNK_TOGGLE -> "Rear trunk"
                CommandAction.FRUNK_OPEN -> "Frunk"
                CommandAction.GARAGE_HOMELINK -> "Garage"
                CommandAction.SENTRY_OFF -> "Sentry off"
                CommandAction.WINDOWS_VENT -> "Vent windows"
                CommandAction.CHARGE_PORT_OPEN -> "Open charge port"
                CommandAction.HONK_HORN -> "Honk"
                CommandAction.PET_MODE_OFF -> "Pet Mode off"
                else -> action.pathSegment
            }
            val mode = mutableState.value.confirmGuardMode
            VehicleWatchLog.info("guard_armed action=${action.pathSegment} mode=${mode.name.lowercase()} source=voice")
            mutableState.update {
                it.copy(
                    pendingConfirmation = PendingConfirmation(action, label),
                    banner = "Confirm $label on the watch.",
                )
            }
            speakIfEnabled("Confirm $label on the watch.")
            return
        }
        execute(action, level)
    }

    private fun execute(action: CommandAction, level: Int? = null) {
        if (mutableState.value.inFlight || executor.isInFlight()) {
            VehicleWatchLog.info("guard_cancelled action=${action.pathSegment} reason=busy source=voice")
            mutableState.update { it.copy(banner = "Command already in progress.") }
            return
        }
        // Stay on the confirmation overlay after the command (success or error); only Back leaves it.
        val keepOverlay = mutableState.value.pendingConfirmation?.action == action
        mutableState.update {
            it.copy(
                inFlight = true,
                pendingConfirmation = if (keepOverlay) {
                    it.pendingConfirmation?.copy(finished = false, twoTapArmed = false)
                } else {
                    null
                },
            )
        }
        scope.launch {
            when (val outcome = executor.execute(action, level = level)) {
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
            if (keepOverlay) {
                mutableState.update { current ->
                    val pending = current.pendingConfirmation
                    if (pending != null && pending.action == action) {
                        current.copy(pendingConfirmation = pending.copy(finished = true))
                    } else {
                        current
                    }
                }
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
