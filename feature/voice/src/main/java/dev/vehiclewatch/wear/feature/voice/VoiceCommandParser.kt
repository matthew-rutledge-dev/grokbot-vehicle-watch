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
        "honk",
        "horn",
        "flash",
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

    /**
     * Phrases where the word "start" is part of an allowlisted climate action.
     * Any other use of "start" (bare "start", "start car", "start engine", ...) stays rejected.
     */
    private val ALLOWED_START_PHRASES = listOf(
        "start climate",
        "start preheat",
        "start defrost",
    )

    fun parse(raw: String): VoiceParseResult {
        val text = normalize(raw)
        if (text.isBlank()) {
            return VoiceParseResult.Rejected("Sorry, I didn't catch that.")
        }
        if (DISALLOWED.any { containsPhrase(text, it) } || hasDisallowedStart(text)) {
            return VoiceParseResult.Rejected("That command is not supported.")
        }

        val tokens = text.split(" ")
        val wantsUnlock = "unlock" in tokens || containsAny(text, "open the doors", "open doors")
        val wantsLock = "lock" in tokens || containsAny(text, "lock the car", "lock car", "lock doors")
        val wantsFrunk = containsAny(text, "open the frunk", "open frunk", "frunk", "front trunk")
        // The frunk is open-only; never turn a request to close or toggle it into an open command.
        if (
            wantsFrunk &&
            containsAny(
                text,
                "close", "closes", "closed", "closing",
                "shut", "shuts", "shutting",
                "toggle", "toggles", "toggled", "toggling",
            )
        ) {
            return VoiceParseResult.Rejected("The frunk can only be opened.")
        }
        val trunkText = " $text ".replace(" front trunk ", " ").trim()
        val wantsTrunk = containsAny(trunkText, "rear trunk", "open trunk", "close trunk", "toggle trunk", "trunk")
        val wantsGarage = containsAny(
            text,
            "open the garage",
            "close the garage",
            "open garage",
            "close garage",
            "garage door",
            "trigger garage",
            "homelink",
            "home link",
        )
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
            if (wantsFrunk) add("frunk_open")
            if (wantsGarage) add("garage_homelink")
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
            "frunk_open" -> VoiceParseResult.Command(CommandAction.FRUNK_OPEN)
            "garage_homelink" -> VoiceParseResult.Command(CommandAction.GARAGE_HOMELINK)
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

    /**
     * True when the utterance uses "start" outside an allowed phrase such as "start climate".
     * Allowed phrases are removed first, so "start climate start car" is still rejected.
     */
    private fun hasDisallowedStart(text: String): Boolean {
        if (!containsPhrase(text, "start")) return false
        var remainder = " $text "
        for (phrase in ALLOWED_START_PHRASES) {
            remainder = remainder.replace(" ${normalize(phrase)} ", " ")
        }
        return containsPhrase(remainder.trim(), "start")
    }

    private fun containsAny(text: String, vararg phrases: String): Boolean =
        phrases.any { containsPhrase(text, it) }

    private fun containsPhrase(text: String, phrase: String): Boolean {
        val haystack = " $text "
        val needle = " ${normalize(phrase)} "
        return haystack.contains(needle)
    }
}
