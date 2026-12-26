package com.nuvio.tv.core.recap

import org.junit.Assert.assertEquals
import org.junit.Test

class OpeningTalkTest {

    private val usual = RecapLength(emptyList(), OpeningHabits.MEASURED)

    /** Lines of 1.5 seconds every 2 seconds, but none in the [pauses]. All in seconds. */
    private fun talk(vararg pauses: IntRange, lastWordOfRecapMs: Long? = null) = OpeningTalk(
        (2..260 step 2).filter { at -> pauses.none { at >= it.first && at < it.last } }.map { it * 1_000L..it * 1_000L + 1_500 },
        lastWordOfRecapMs,
    )

    @Test
    fun `the title card is looked for in the long pauses of the talk, the likeliest one first`() {
        val talk = talk(60..66, 110..120, 180..188, 200..202)

        // The key picture behind the card is needed as well.
        assertEquals(listOf(109_500L..122_500L, 179_500L..190_500L, 59_500L..68_500L), talk.placesOfCard(usual))
        // Where the other recaps of the season are longer, the later one is more likely.
        val long = RecapLength(List(3) { RecapLength.Known(180_000, isSure = true) }, OpeningHabits.MEASURED)
        assertEquals(179_500L..190_500L, talk.placesOfCard(long).first())
    }

    @Test
    fun `the title card comes right behind the last word of the recap, when the words have shown that`() {
        val pauses = arrayOf(60..66, 110..120, 180..188)

        assertEquals(listOf(59_500L..68_500L, 109_500L..122_500L, 179_500L..190_500L), talk(*pauses, lastWordOfRecapMs = 59_500).placesOfCard(usual))
        // No card has room between words.
        assertEquals(talk(*pauses).placesOfCard(usual), talk(*pauses, lastWordOfRecapMs = 91_500).placesOfCard(usual))
    }

    @Test
    fun `of a very long pause only the beginning is looked at`() {
        assertEquals(listOf(99_500L..119_500L), talk(100..150).placesOfCard(usual))
    }

    @Test
    fun `a recap is neither over at once nor goes on into the episode`() {
        assertEquals(emptyList<LongRange>(), talk(20..30, 236..250).placesOfCard(usual))
        assertEquals(listOf(45_000L..58_500L), talk(40..56).placesOfCard(usual))
        assertEquals(emptyList<LongRange>(), OpeningTalk(emptyList()).placesOfCard(usual))
        assertEquals(listOf(false, true), listOf(talk(), OpeningTalk(emptyList())).map { it.isUnknown })
    }
}
