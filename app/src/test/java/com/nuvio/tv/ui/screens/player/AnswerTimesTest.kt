package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Test

class AnswerTimesTest {
    @Test
    fun `the average counts, and only that of the last video`() {
        AnswerTimes.note("first", 4_000)
        assertEquals(4_000L, AnswerTimes.averageMs("first"))
        AnswerTimes.note("first", 1_000)
        assertEquals(2_500L, AnswerTimes.averageMs("first"))
        assertEquals("nothing is known of it", 0L, AnswerTimes.averageMs("second"))

        AnswerTimes.note("second", 90)
        assertEquals(90L, AnswerTimes.averageMs("second"))
        assertEquals(0L, AnswerTimes.averageMs("first"))
        // The server can be a quicker one the next time.
        AnswerTimes.note("first", 200)
        assertEquals(200L, AnswerTimes.averageMs("first"))
    }
}
