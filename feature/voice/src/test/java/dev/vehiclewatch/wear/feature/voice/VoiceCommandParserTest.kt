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
        assertTrue(VoiceCommandParser.parse("honk the horn") is VoiceParseResult.Rejected)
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
}
