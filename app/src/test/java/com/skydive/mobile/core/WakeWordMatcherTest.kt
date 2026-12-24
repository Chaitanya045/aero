package com.skydive.mobile.core.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordMatcherTest {

    @Test
    fun defaultAeroMatchesExactPrefixedAndHomophones() {
        val positiveInputs = listOf(
            "Hey Aero",
            "aero",
            "AERO",
            "OK arrow",
            "hey airo",
            "Okay Aero",
            "hi erro",
            "yo euro",
            "hello ayro",
            "hey hero",
            "ok hero",
            "arrow",
        )
        for (input in positiveInputs) {
            val result = WakeWordMatcher.match(input, "Aero")
            assertTrue("Expected '$input' to match default wake word 'Aero'", result.matched)
            assertEquals("Expected empty trailing command for '$input'", "", result.trailingCommand)
        }
    }

    @Test
    fun defaultAeroDoesNotMatchBareHero() {
        assertFalse(WakeWordMatcher.match("hero", "Aero").matched)
        assertFalse(WakeWordMatcher.match("hero of the story", "Aero").matched)
    }

    @Test
    fun customSingleWordNamesMatchExactAndFuzzyVariants() {
        // Jarvis (length 6 -> Levenshtein <= 2)
        for (input in listOf("Jarvis", "Hey Jarvis", "OK Jarvus", "hey Jarbis", "Hey Jarviss")) {
            val result = WakeWordMatcher.match(input, "Jarvis")
            assertTrue("Expected '$input' to match 'Jarvis'", result.matched)
        }

        // Nova (length 4 -> Levenshtein <= 1)
        for (input in listOf("Nova", "Hey Nova", "OK Nove", "Novaa")) {
            val result = WakeWordMatcher.match(input, "Nova")
            assertTrue("Expected '$input' to match 'Nova'", result.matched)
        }
        assertFalse(WakeWordMatcher.match("No", "Nova").matched)

        // Friday (length 6 -> Levenshtein <= 2)
        for (input in listOf("Friday", "Hey Friday", "Hey Fridey", "OK Fryday")) {
            val result = WakeWordMatcher.match(input, "Friday")
            assertTrue("Expected '$input' to match 'Friday'", result.matched)
        }
    }

    @Test
    fun customTwoWordNamesMatchExactFuzzyAndTrailingCommands() {
        for (input in listOf("Hey Buddy", "Hey Budy", "Hey, Buddy!", "OK Hey Buddy")) {
            val result = WakeWordMatcher.match(input, "Hey Buddy")
            assertTrue("Expected '$input' to match 'Hey Buddy'", result.matched)
            assertEquals("", result.trailingCommand)
        }

        val cmdResult = WakeWordMatcher.match("Hey Buddy, turn on Wi-Fi", "Hey Buddy")
        assertTrue(cmdResult.matched)
        assertEquals("turn on Wi-Fi", cmdResult.trailingCommand)

        val twoWordNoPrefix = WakeWordMatcher.match("Hey Iron Man, open Spotify", "Iron Man")
        assertTrue(twoWordNoPrefix.matched)
        assertEquals("open Spotify", twoWordNoPrefix.trailingCommand)

        val joined = WakeWordMatcher.match("Hey Ironman", "Iron Man")
        assertTrue(joined.matched)
    }

    @Test
    fun extractsOneBreathTrailingCommandCleanly() {
        val jarvisCmd = WakeWordMatcher.match(
            "Hey Jarvis, open YouTube and play lo-fi beats",
            "Jarvis",
        )
        assertTrue(jarvisCmd.matched)
        assertEquals("Hey Jarvis", jarvisCmd.matchedPhrase)
        assertEquals("open YouTube and play lo-fi beats", jarvisCmd.trailingCommand)

        val bareWakeCmd = WakeWordMatcher.match("Jarvis, open YouTube", "Jarvis")
        assertTrue(bareWakeCmd.matched)
        assertEquals("Jarvis", bareWakeCmd.matchedPhrase)
        assertEquals("open YouTube", bareWakeCmd.trailingCommand)

        val politeCmd = WakeWordMatcher.match("Hey Aero, please open Display settings", "Aero")
        assertTrue(politeCmd.matched)
        assertEquals("open Display settings", politeCmd.trailingCommand)

        val pleaseOnly = WakeWordMatcher.match("Hey Jarvis, please", "Jarvis")
        assertTrue(pleaseOnly.matched)
        assertEquals("", pleaseOnly.trailingCommand)

        val pleasantNotStripped = WakeWordMatcher.match("Hey Jarvis, pleasant music", "Jarvis")
        assertTrue(pleasantNotStripped.matched)
        assertEquals("pleasant music", pleasantNotStripped.trailingCommand)

        val wakeOnly = WakeWordMatcher.match("Hey Jarvis", "Jarvis")
        assertTrue(wakeOnly.matched)
        assertEquals("", wakeOnly.trailingCommand)
    }

    @Test
    fun rejectsAmbientNonMatchingSentences() {
        val nonMatches = listOf(
            "turn on the lights",
            "what time is it",
            "hey what time is it",
            "open YouTube",
            "I told Jarvis to wait",
            "",
            "   ",
            "...",
        )
        for (input in nonMatches) {
            assertFalse("Did not expect '$input' to match 'Aero'", WakeWordMatcher.match(input, "Aero").matched)
            assertFalse("Did not expect '$input' to match 'Jarvis'", WakeWordMatcher.match(input, "Jarvis").matched)
        }
    }

    @Test
    fun shortCustomNamesRequireExactMatch() {
        assertTrue(WakeWordMatcher.match("Max", "Max").matched)
        assertTrue(WakeWordMatcher.match("Hey Max", "Max").matched)
        assertTrue(WakeWordMatcher.match("Hey Max, open Maps", "Max").matched)
        assertEquals("open Maps", WakeWordMatcher.match("Hey Max, open Maps", "Max").trailingCommand)
        assertFalse(WakeWordMatcher.match("Hey Mac", "Max").matched)
        assertFalse(WakeWordMatcher.match("Tax", "Max").matched)
        assertFalse(WakeWordMatcher.match("Hey Jax", "Max").matched)

        assertTrue(WakeWordMatcher.match("Sam", "Sam").matched)
        assertTrue(WakeWordMatcher.match("OK Sam", "Sam").matched)
        assertFalse(WakeWordMatcher.match("Hey Pam", "Sam").matched)
        assertFalse(WakeWordMatcher.match("Some", "Sam").matched)
    }

    @Test
    fun displayTriggerPhraseFormatsCleanly() {
        assertEquals("Hey Aero", WakeWordMatcher.displayTriggerPhrase("Aero"))
        assertEquals("Hey Jarvis", WakeWordMatcher.displayTriggerPhrase("Jarvis"))
        assertEquals("Hey Jarvis", WakeWordMatcher.displayTriggerPhrase("Hey Jarvis"))
        assertEquals("OK Nova", WakeWordMatcher.displayTriggerPhrase("OK Nova"))
        assertEquals("Hey Buddy", WakeWordMatcher.displayTriggerPhrase("Hey Buddy"))
        assertEquals("Hey Aero", WakeWordMatcher.displayTriggerPhrase("   "))
    }
}
