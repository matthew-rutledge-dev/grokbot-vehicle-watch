package dev.vehiclewatch.wear.feature.voice

/** Testable tap-to-speak trigger. Production uses RecognizerIntent / SpeechRecognizer. */
interface SpeechRecognizerClient {
    fun isAvailable(): Boolean
    fun startListening(onResult: (String) -> Unit, onError: (String) -> Unit)
    fun stopListening()
}

/** Testable spoken confirmation wrapper around TextToSpeech. */
interface SpeechSpeaker {
    fun speak(text: String)
    fun shutdown()
}

class NoOpSpeechSpeaker : SpeechSpeaker {
    override fun speak(text: String) = Unit
    override fun shutdown() = Unit
}

class FakeSpeechRecognizerClient(
    var available: Boolean = true,
    var nextUtterance: String? = null,
    var nextError: String? = null,
) : SpeechRecognizerClient {
    var started: Boolean = false
        private set

    override fun isAvailable(): Boolean = available

    override fun startListening(onResult: (String) -> Unit, onError: (String) -> Unit) {
        started = true
        nextError?.let {
            onError(it)
            return
        }
        nextUtterance?.let(onResult)
    }

    override fun stopListening() {
        started = false
    }
}

class RecordingSpeechSpeaker : SpeechSpeaker {
    val spoken = mutableListOf<String>()
    override fun speak(text: String) {
        spoken += text
    }
    override fun shutdown() = Unit
}
