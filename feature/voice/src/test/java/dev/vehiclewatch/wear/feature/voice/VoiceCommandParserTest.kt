package dev.vehiclewatch.wear.feature.voice

import dev.vehiclewatch.wear.core.model.CommandAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCommandParserTest {
    @Test
    fun parsesAllowlistedCommands() {
        assertEquals(VoiceParseResult.Command(CommandAction.LOCK), VoiceCommandParser.parse("lock the car"))
        assertEquals(VoiceParseResult.Command(CommandAction.UNLOCK), VoiceCommandParser.parse("unlock"))
        assertEquals(VoiceParseResult.Command(CommandAction.TRUNK_TOGGLE), VoiceCommandParser.parse("open trunk"))
        assertEquals(VoiceParseResult.Command(CommandAction.TRUNK_TOGGLE), VoiceCommandParser.parse("rear trunk"))
        assertEquals(VoiceParseResult.Command(CommandAction.FRUNK_OPEN), VoiceCommandParser.parse("open the frunk"))
        assertEquals(VoiceParseResult.Command(CommandAction.FRUNK_OPEN), VoiceCommandParser.parse("open frunk"))
        assertEquals(VoiceParseResult.Command(CommandAction.FRUNK_OPEN), VoiceCommandParser.parse("frunk"))
        assertEquals(VoiceParseResult.Command(CommandAction.FRUNK_OPEN), VoiceCommandParser.parse("front trunk"))
        assertEquals(VoiceParseResult.Command(CommandAction.GARAGE_HOMELINK), VoiceCommandParser.parse("open the garage"))
        assertEquals(VoiceParseResult.Command(CommandAction.GARAGE_HOMELINK), VoiceCommandParser.parse("close the garage"))
        assertEquals(VoiceParseResult.Command(CommandAction.GARAGE_HOMELINK), VoiceCommandParser.parse("garage door"))
        assertEquals(VoiceParseResult.Command(CommandAction.GARAGE_HOMELINK), VoiceCommandParser.parse("trigger garage"))
        assertEquals(VoiceParseResult.Command(CommandAction.GARAGE_HOMELINK), VoiceCommandParser.parse("homelink"))
        assertEquals(VoiceParseResult.Command(CommandAction.CLIMATE_ON), VoiceCommandParser.parse("preheat"))
        assertEquals(VoiceParseResult.Command(CommandAction.CLIMATE_ON), VoiceCommandParser.parse("climate on"))
        assertEquals(VoiceParseResult.Command(CommandAction.CLIMATE_OFF), VoiceCommandParser.parse("climate off"))
        assertEquals(VoiceParseResult.Command(CommandAction.DEFROST_ON), VoiceCommandParser.parse("defrost"))
        assertEquals(VoiceParseResult.Command(CommandAction.DEFROST_OFF), VoiceCommandParser.parse("defrost off"))
    }

    @Test
    fun parsesStatusQueries() {
        assertEquals(VoiceParseResult.StatusQuery, VoiceCommandParser.parse("status"))
        assertEquals(VoiceParseResult.StatusQuery, VoiceCommandParser.parse("battery"))
        assertEquals(VoiceParseResult.StatusQuery, VoiceCommandParser.parse("what's the range"))
    }

    @Test
    fun rejectsUnsupportedAndAmbiguousPhrases() {
        assertTrue(VoiceCommandParser.parse("front trunk and rear trunk") is VoiceParseResult.Rejected)
        assertTrue(VoiceCommandParser.parse("summon") is VoiceParseResult.Rejected)
        assertTrue(VoiceCommandParser.parse("start the car") is VoiceParseResult.Rejected)
        assertTrue(VoiceCommandParser.parse("drive") is VoiceParseResult.Rejected)
        assertTrue(VoiceCommandParser.parse("lock and unlock") is VoiceParseResult.Rejected)
        assertTrue(VoiceCommandParser.parse("unlock and open the garage") is VoiceParseResult.Rejected)
        assertTrue(VoiceCommandParser.parse("climate") is VoiceParseResult.Rejected)
        assertTrue(VoiceCommandParser.parse("") is VoiceParseResult.Rejected)
        assertTrue(VoiceCommandParser.parse("   ") is VoiceParseResult.Rejected)
    }

    @Test
    fun acceptsStartClimateButRejectsOtherStartPhrases() {
        assertEquals(VoiceParseResult.Command(CommandAction.CLIMATE_ON), VoiceCommandParser.parse("start climate"))
        assertEquals(VoiceParseResult.Command(CommandAction.CLIMATE_ON), VoiceCommandParser.parse("Start climate!"))
        assertEquals(VoiceParseResult.Command(CommandAction.CLIMATE_ON), VoiceCommandParser.parse("start preheat"))
        assertEquals(VoiceParseResult.Command(CommandAction.DEFROST_ON), VoiceCommandParser.parse("start defrost"))
        assertTrue(VoiceCommandParser.parse("start car") is VoiceParseResult.Rejected)
        assertTrue(VoiceCommandParser.parse("start engine") is VoiceParseResult.Rejected)
        assertTrue(VoiceCommandParser.parse("start driving") is VoiceParseResult.Rejected)
        assertTrue(VoiceCommandParser.parse("start") is VoiceParseResult.Rejected)
        assertTrue(VoiceCommandParser.parse("start climate start car") is VoiceParseResult.Rejected)
    }

    @Test
    fun normalizesPunctuationAndCase() {
        assertEquals(VoiceParseResult.Command(CommandAction.LOCK), VoiceCommandParser.parse("LOCK!"))
        assertEquals(VoiceParseResult.Command(CommandAction.UNLOCK), VoiceCommandParser.parse("Please unlock."))
        assertEquals(VoiceParseResult.Command(CommandAction.GARAGE_HOMELINK), VoiceCommandParser.parse("HomeLink!"))
    }
    @Test
    fun rejectsClosingOrTogglingFrunk() {
        val phrases = listOf(
            "close the frunk",
            "shut the frunk",
            "toggle frunk",
            "close frunk",
            "close the front trunk",
            "shut the front trunk",
            "toggle front trunk",
            "frunk close",
            "CLOSE THE FRUNK!",
            "frunk_close",
            "frunk_toggle",
        )
        for (phrase in phrases) {
            assertEquals(
                phrase,
                VoiceParseResult.Rejected("The frunk can only be opened."),
                VoiceCommandParser.parse(phrase),
            )
        }
    }

    @Test
    fun opensFrunkAndLeavesRearTrunkPhrasesUnchanged() {
        for (phrase in listOf("open the frunk", "frunk", "front trunk")) {
            assertEquals(phrase, VoiceParseResult.Command(CommandAction.FRUNK_OPEN), VoiceCommandParser.parse(phrase))
        }
        for (
            phrase in listOf(
                "open the rear trunk",
                "close the rear trunk",
                "close trunk",
                "shut the trunk",
                "toggle trunk",
                "toggle the rear trunk",
                "trunk",
            )
        ) {
            assertEquals(phrase, VoiceParseResult.Command(CommandAction.TRUNK_TOGGLE), VoiceCommandParser.parse(phrase))
        }
    }

    @Test
    fun parsesAdditionalVehicleControls() {
        val cases = listOf(
            "pet mode on" to CommandAction.PET_MODE_ON,
            "pet mode off" to CommandAction.PET_MODE_OFF,
            "dog mode on" to CommandAction.PET_MODE_ON,
            "dog mode off" to CommandAction.PET_MODE_OFF,
            "bioweapon mode on" to CommandAction.BIOWEAPON_MODE_ON,
            "bioweapon mode off" to CommandAction.BIOWEAPON_MODE_OFF,
            "bioweapon defense on" to CommandAction.BIOWEAPON_MODE_ON,
            "bioweapon defense off" to CommandAction.BIOWEAPON_MODE_OFF,
            "flash lights" to CommandAction.FLASH_LIGHTS,
            "honk" to CommandAction.HONK_HORN,
            "find my car" to CommandAction.FLASH_LIGHTS,
            "sentry on" to CommandAction.SENTRY_ON,
            "sentry off" to CommandAction.SENTRY_OFF,
            "vent windows" to CommandAction.WINDOWS_VENT,
            "close windows" to CommandAction.WINDOWS_CLOSE,
            "open charge port" to CommandAction.CHARGE_PORT_OPEN,
            "close charge port" to CommandAction.CHARGE_PORT_CLOSE,
            "start charging" to CommandAction.CHARGE_START,
            "stop charging" to CommandAction.CHARGE_STOP,
            "steering wheel heat on" to CommandAction.STEERING_WHEEL_HEAT_ON,
            "steering wheel heat off" to CommandAction.STEERING_WHEEL_HEAT_OFF,
            "Please flash the lights!" to CommandAction.FLASH_LIGHTS,
            "honk the horn" to CommandAction.HONK_HORN,
        )
        for ((phrase, action) in cases) {
            assertEquals(phrase, VoiceParseResult.Command(action), VoiceCommandParser.parse(phrase))
        }
        for ((phrase, level) in listOf(
            "seat heat off" to 0,
            "seat heat low" to 1,
            "seat heat medium" to 2,
            "seat heat high" to 3,
        )) {
            assertEquals(
                phrase,
                VoiceParseResult.Command(CommandAction.SEAT_HEAT_DRIVER, level),
                VoiceCommandParser.parse(phrase),
            )
        }
    }

    @Test
    fun rejectsNegatedAmbiguousAndInvalidAdditionalVoiceCommands() {
        for (phrase in listOf(
            "don't vent windows",
            "do not turn sentry off",
            "sentry on and sentry off",
            "unlock and honk",
            "seat heat",
            "seat heat 4",
            "seat heat maximum",
            "start charging start car",
            "open windows",
            "don't turn dog mode off",
        )) {
            assertTrue(phrase, VoiceCommandParser.parse(phrase) is VoiceParseResult.Rejected)
        }
    }
}
