package com.nuvio.tv.core.recap

import org.junit.Assert.assertEquals
import org.junit.Test

class ReunionTest {

    @Test
    fun `the title of a reunion tells that it is one`() {
        for (title in listOf(
            "Tell All", "Tell-All: Part 1", "The Tell All (Part Two)", "TELL ALL PART 3", "Couples Tell-All", "Tell.All.Part.1", "TellAll", "The Tell-Alls",
            "Reunion", "The Reunion, Part 1", "Reunion: Part One", "Season 4 Reunions",
        )) assertEquals(title, true, Reunion.isNamedIn(title))
        for (title in listOf(
            null, "", "Episode 14", "14", "A Day at the Beach", "Tell Me All About It", "Tell Allison", "Retell All of It", "I Will Tell", "Reunionen",
        )) assertEquals(title, false, Reunion.isNamedIn(title))
    }

    @Test
    fun `only two words tell it when they are said`() {
        for ((line, isTold) in listOf(
            "Welcome to the tell all" to true, "- The Tell-All starts now." to true, "TELL ALL" to true,
            "This is a reunion" to false, "I will tell you all" to false, "All you can tell" to false, "She did not tell" to false, "" to false,
        )) assertEquals(line, isTold, Reunion.isToldIn(RecapText.words(line)))
    }
}
