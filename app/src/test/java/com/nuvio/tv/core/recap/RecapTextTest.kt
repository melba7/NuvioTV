package com.nuvio.tv.core.recap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecapTextTest {

    @Test
    fun `song words are left out however the music note survived`() {
        val lyrics = listOf(
            "\u266A La la la, the sun is up \u266A",
            "??? La la la, the sun is up\nAnd the day is new ???",
            "<i>??? One more time around ???</i>",
            "- ??? One more time around ???",
            "# La la la, the sun is up #",
            "\u00B6 And the day is new \u00B6",
            "\uFFFD One more time around \uFFFD",
            "\u00E2\u2122\u00AA La la la, the sun is up \u00E2\u2122\u00AA",
            "Hello.\n??? And the day is new ???",
        )
        for (line in lyrics) {
            assertTrue("taken for speech: $line", RecapText.words(line).isEmpty())
        }
    }

    @Test
    fun `spoken lines with question marks or a hash are kept`() {
        assertEquals(listOf("what", "you", "did", "what"), RecapText.words("What?? You did what?"))
        assertEquals(listOf("are", "you", "serious"), RecapText.words("Are you serious???"))
        assertEquals(listOf("she", "is", "my", "1", "fan"), RecapText.words("She is my #1 fan."))
        assertEquals(listOf("who", "is", "it"), RecapText.words("- Who is it?\n- ..."))
    }
}
