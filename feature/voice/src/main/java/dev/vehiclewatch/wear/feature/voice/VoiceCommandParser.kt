package dev.vehiclewatch.wear.feature.voice

import dev.vehiclewatch.wear.core.model.CommandAction
import dev.vehiclewatch.wear.core.model.SeatHeatLevel

sealed interface VoiceParseResult {
    data class Command(val action: CommandAction, val level: Int? = null) : VoiceParseResult
    data object StatusQuery : VoiceParseResult
    data class Rejected(val reason: String) : VoiceParseResult
}

/**
 * Deterministic offline parser for the v1 allowlist.
 * Unsupported or ambiguous phrases are rejected and never mapped to a command.
 */
object VoiceCommandParser {
    // Match complete utterances so negated or combined requests never trigger a new control.
    private val ADDITIONAL_PHRASES: Map<String, VoiceParseResult.Command> = buildMap {
        fun add(action: CommandAction, vararg phrases: String) {
            for (phrase in phrases) put(phrase, VoiceParseResult.Command(action))
        }
        add(
            CommandAction.FLASH_LIGHTS,
            "flash lights", "flash the lights", "flash my lights",
            "flash car lights", "flash the car lights",
            "find my car", "find car",
        )
        add(CommandAction.HONK_HORN, "honk", "honk horn", "honk the horn")
        add(
            CommandAction.SENTRY_ON,
            "sentry on", "sentry mode on", "turn on sentry", "turn sentry on",
            "turn on sentry mode", "turn sentry mode on", "enable sentry", "enable sentry mode",
        )
        add(
            CommandAction.SENTRY_OFF,
            "sentry off", "sentry mode off", "turn off sentry", "turn sentry off",
            "turn off sentry mode", "turn sentry mode off", "disable sentry", "disable sentry mode",
        )
        add(CommandAction.WINDOWS_VENT, "vent windows", "vent the windows", "vent my windows")
        add(CommandAction.WINDOWS_CLOSE, "close windows", "close the windows", "close my windows")
        add(
            CommandAction.CHARGE_PORT_OPEN,
            "open charge port", "open the charge port", "open charging port", "open the charging port",
        )
        add(
            CommandAction.CHARGE_PORT_CLOSE,
            "close charge port", "close the charge port", "close charging port", "close the charging port",
        )
        add(
            CommandAction.PET_MODE_ON,
            "pet mode on", "dog mode on",
            "turn on pet mode", "turn on dog mode",
            "turn pet mode on", "turn dog mode on",
            "enable pet mode", "enable dog mode",
        )
        add(
            CommandAction.PET_MODE_OFF,
            "pet mode off", "dog mode off",
            "turn off pet mode", "turn off dog mode",
            "turn pet mode off", "turn dog mode off",
            "disable pet mode", "disable dog mode",
        )
        add(
            CommandAction.BIOWEAPON_MODE_ON,
            "bioweapon mode on", "bioweapon defense on",
            "bioweapon defense mode on", "bioweapon defence on",
            "turn on bioweapon mode", "turn on bioweapon defense",
            "turn on bioweapon defense mode",
        )
        add(
            CommandAction.BIOWEAPON_MODE_OFF,
            "bioweapon mode off", "bioweapon defense off",
            "bioweapon defense mode off", "bioweapon defence off",
            "turn off bioweapon mode", "turn off bioweapon defense",
            "turn off bioweapon defense mode",
        )
        add(CommandAction.CHARGE_START, "start charging")
        add(CommandAction.CHARGE_STOP, "stop charging")
        for (level in SeatHeatLevel.entries) {
            val name = level.label.lowercase()
            val command = VoiceParseResult.Command(CommandAction.SEAT_HEAT_DRIVER, level.wireValue)
            for (
                subject in listOf("seat heat", "seat heater", "driver seat heat", "driver seat heater")
            ) {
                put("$subject $name", command)
                put("$subject to $name", command)
                put("set $subject to $name", command)
                put("set $subject $name", command)
                if (level != SeatHeatLevel.OFF) put("$subject on $name", command)
            }
        }
        put("seat heat med", VoiceParseResult.Command(CommandAction.SEAT_HEAT_DRIVER, 2))
        put("turn off seat heat", VoiceParseResult.Command(CommandAction.SEAT_HEAT_DRIVER, 0))
        add(
            CommandAction.STEERING_WHEEL_HEAT_ON,
            "steering wheel heat on", "steering wheel heater on",
            "turn on steering wheel heat", "turn on the steering wheel heat",
            "turn on steering wheel heater", "turn on the steering wheel heater",
            "turn steering wheel heat on",
        )
        add(
            CommandAction.STEERING_WHEEL_HEAT_OFF,
            "steering wheel heat off", "steering wheel heater off",
            "turn off steering wheel heat", "turn off the steering wheel heat",
            "turn off steering wheel heater", "turn off the steering wheel heater",
            "turn steering wheel heat off",
        )
    }

    private val ADDITIONAL_KEYWORDS = listOf(
        "honk", "horn", "flash", "window", "windows",
        "charge port", "charging port", "sentry",
        "seat heat", "seat heater", "driver seat heat",
        "steering wheel heat", "steering wheel heater",
        "start charging", "stop charging",
        "pet mode", "dog mode",
        "bioweapon",
    )

    private val DISALLOWED = listOf(
        "drive",
        "summon",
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
        val polite = text.removePrefix("please ").removeSuffix(" please").trim()
        ADDITIONAL_PHRASES[polite]?.let { return it }
        val sharesFrunk = containsAny(text, "frunk", "front trunk")
        if (
            ADDITIONAL_KEYWORDS.any { containsPhrase(text, it) }
        ) {
            val frunkClose = sharesFrunk && containsAny(
                text,
                "close", "closes", "closed", "closing",
                "shut", "shuts", "shutting",
                "toggle", "toggles", "toggled", "toggling",
            )
            if (frunkClose) return VoiceParseResult.Rejected("The frunk can only be opened.")
            if (containsPhrase(text, "and")) {
                return VoiceParseResult.Rejected("That command is ambiguous.")
            }
            return VoiceParseResult.Rejected("That command is not supported.")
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
