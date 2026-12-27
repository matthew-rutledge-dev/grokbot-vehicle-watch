package dev.vehiclewatch.wear.feature.voice

import dev.vehiclewatch.wear.core.model.CommandAction

sealed interface VoiceParseResult {
    data class Command(val action: CommandAction) : VoiceParseResult
    data object StatusQuery : VoiceParseResult
    data class Rejected(val reason: String) : VoiceParseResult
}

/**
 * Deterministic offline parser for the v1 allowlist.
 * Unsupported or ambiguous phrases are rejected and never mapped to a command.
 */
object VoiceCommandParser {
    private val DISALLOWED = listOf(
        "frunk",
        "front trunk",
        "honk",
        "horn",
        "flash",
        "start",
        "drive",
        "summon",
        "window",
        "windows",
        "charge port",
        "charging port",
        "sentry",
        "fart",
        "boombox",
    )

    fun parse(raw: String): VoiceParseResult {
        val text = normalize(raw)
        if (text.isBlank()) {
            return VoiceParseResult.Rejected("Sorry, I didn't catch that.")
        }
        if (DISALLOWED.any { containsPhrase(text, it) }) {
            return VoiceParseResult.Rejected("That command is not supported.")
        }

        val tokens = text.split(" ")
        val wantsUnlock = "unlock" in tokens || containsAny(text, "open the doors", "open doors")
        val wantsLock = "lock" in tokens || containsAny(text, "lock the car", "lock car", "lock doors")
        val wantsTrunk = containsAny(text, "rear trunk", "open trunk", "close trunk", "toggle trunk", "trunk")
        val climateOff = containsAny(text, "climate off", "turn off climate", "stop climate", "stop preheat", "preheat off")
        val climateOn = containsAny(
            text,
            "climate on",
            "turn on climate",
            "preheat",
            "warm up",
            "cool down",
            "start climate",
        ) && !climateOff
        val defrostOff = containsAny(text, "defrost off", "turn off defrost", "stop defrost")
        val defrostOn = containsAny(text, "defrost on", "turn on defrost", "defrost") && !defrostOff
        val status = containsAny(text, "status", "battery", "range", "how's the car", "how is the car")

        val hits = buildList {
            if (wantsUnlock) add("unlock")
            if (wantsLock) add("lock")
            if (wantsTrunk) add("trunk")
            if (climateOn) add("climate_on")
            if (climateOff) add("climate_off")
            if (defrostOn) add("defrost_on")
            if (defrostOff) add("defrost_off")
            if (status) add("status")
        }
        if (hits.size > 1) {
            return VoiceParseResult.Rejected("That command is ambiguous.")
        }
        return when (hits.singleOrNull()) {
            "unlock" -> VoiceParseResult.Command(CommandAction.UNLOCK)
            "lock" -> VoiceParseResult.Command(CommandAction.LOCK)
            "trunk" -> VoiceParseResult.Command(CommandAction.TRUNK_TOGGLE)
            "climate_on" -> VoiceParseResult.Command(CommandAction.CLIMATE_ON)
            "climate_off" -> VoiceParseResult.Command(CommandAction.CLIMATE_OFF)
            "defrost_on" -> VoiceParseResult.Command(CommandAction.DEFROST_ON)
            "defrost_off" -> VoiceParseResult.Command(CommandAction.DEFROST_OFF)
            "status" -> VoiceParseResult.StatusQuery
            else -> VoiceParseResult.Rejected("Sorry, I didn't catch that.")
        }
    }

    fun normalize(raw: String): String =
        raw.lowercase()
            .replace("[^a-z0-9\\s]".toRegex(), " ")
            .replace("\\s+".toRegex(), " ")
            .trim()

    private fun containsAny(text: String, vararg phrases: String): Boolean =
        phrases.any { containsPhrase(text, it) }

    private fun containsPhrase(text: String, phrase: String): Boolean {
        val haystack = " $text "
        val needle = " ${normalize(phrase)} "
        return haystack.contains(needle)
    }
}
