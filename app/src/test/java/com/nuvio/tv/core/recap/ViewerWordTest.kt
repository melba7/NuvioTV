package com.nuvio.tv.core.recap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerWordTest {
    private val recap = PlannedPart(RecapSegmentKind.RECAP, 0L, 137_000L, canBeLeftOut = false, endsInBlack = false)
    private val preview = PlannedPart(RecapSegmentKind.PREVIEW, 840_000L, 890_000L, canBeLeftOut = true, endsInBlack = true)
    private val doubtful = RecapSegment(1_500_000L, 1_530_000L, RecapSegmentKind.PREVIEW, 3, 9, isCertain = false)

    private fun told(
        fromMs: Long,
        toMs: Long,
        skipped: PlannedPart? = null,
        isInsisted: Boolean = false,
        hasRecap: Boolean = true,
        before: ViewerWord = ViewerWord(),
        stoppedAtMs: Long = 0L,
    ): ViewerWord? = before.with(ViewerMoves.Move(fromMs, toMs, skipped, isInsisted), listOf(doubtful), hasRecap, stoppedAtMs)

    @Test
    fun `going back into the recap tells that the new scenes begin there`() {
        assertEquals(ViewerWord(WentOn(110_000, wentBack = true)), told(142_000, 110_000, recap))
        // One that is seen from its beginning is wanted as a whole ...
        assertEquals(ViewerWord(wanted = listOf(0L..137_000L)), told(142_000, 3_000, recap))
        assertEquals(ViewerWord(wanted = listOf(0L..137_000L)), told(142_000, 0, recap, isInsisted = true))
        // It is the same for a trailer ...
        assertEquals(ViewerWord(WentOn(110_000, wentBack = true)), told(142_000, 110_000, recap.copy(kind = RecapSegmentKind.TRAILER)))
        // ... and this one was over anyway.
        assertNull(told(142_000, 135_500, recap))
    }

    @Test
    fun `jumping ahead after the recap or without one tells that it was still going on`() {
        assertEquals(ViewerWord(WentOn(162_000, wentBack = false)), told(142_000, 162_000, recap))
        assertEquals(ViewerWord(WentOn(120_000, wentBack = false)), told(9_000, 120_000, hasRecap = false))
        assertNull("they went past it before the app did", told(9_000, 150_000))
        assertNull("that is somewhere else in the episode", told(142_000, 900_000, recap))
        assertNull("later on it has nothing to do with a recap", told(400_000, 420_000, hasRecap = false))
        // The next move is about it as well when it follows soon.
        val before = ViewerWord(WentOn(110_000, wentBack = true))
        assertEquals(ViewerWord(WentOn(150_000, wentBack = false)), told(120_000, 150_000, before = before))
        assertNull(told(170_000, 190_000, before = before))
    }

    @Test
    fun `going to where they had stopped the last time tells nothing`() {
        // The episode was opened at its first new scene again, as they had hardly seen more.
        assertNull(told(138_000, 158_000, recap, stoppedAtMs = 160_000))
        assertNull("the steps of the remote do not end right there", told(138_000, 168_000, recap, stoppedAtMs = 160_000))
        assertNull(told(1_508_000, 1_538_000, stoppedAtMs = 1_800_000))
        assertEquals(ViewerWord(WentOn(178_000, wentBack = false)), told(138_000, 178_000, recap, stoppedAtMs = 160_000))
        // Whoever goes back misses something, whether it is for the first time or not.
        assertEquals(ViewerWord(WentOn(110_000, wentBack = true)), told(142_000, 110_000, recap, stoppedAtMs = 160_000))
    }

    @Test
    fun `a preview that the viewer goes back into is wanted`() {
        val wanted = ViewerWord(wanted = listOf(840_000L..890_000L))
        assertEquals(wanted, told(893_000, 860_000, preview))
        assertEquals(wanted, told(893_000, 820_000, preview, isInsisted = true))
        assertNull("they see the end of it only", told(893_000, 886_000, preview))
        assertNull("they see it skipped again", told(893_000, 820_000, preview))
        assertNull("they were not sent past anything", told(893_000, 860_000))

        assertTrue(wanted.isWanted(preview))
        assertTrue("its edges can become clearer", wanted.isWanted(preview.copy(startMs = 845_000)))
        assertFalse(wanted.isWanted(preview.copy(startMs = 890_000, endMs = 920_000)))
    }

    @Test
    fun `a preview that the words are in doubt about is one when the viewer goes past it`() {
        val found = listOf(doubtful, doubtful.copy(startMs = 2_500_000, endMs = 2_530_000))
        val word = told(1_508_000, 1_538_000)
        assertEquals(ViewerWord(passed = listOf(1_508_000L..1_538_000L)), word)
        assertEquals(listOf(true, false), word!!.confirm(found, all = false).map { it.isCertain })
        assertEquals(listOf(false, false), ViewerWord().confirm(found, all = false).map { it.isCertain })
        assertEquals(listOf(true, true), ViewerWord().confirm(found, all = true).map { it.isCertain })

        assertNull("there is none", told(1_600_000, 1_630_000))
        assertNull("they are looking for something else", told(1_400_000, 1_700_000))
        assertNull("it goes on for long after that", told(1_490_000, 1_510_000))
    }

    @Test
    fun `what the viewer has told is kept`() {
        val words = listOf(
            ViewerWord(),
            ViewerWord(WentOn(110_000, wentBack = true), wanted = listOf(840_000L..890_000L, 0L..137_000L)),
            ViewerWord(WentOn(162_000, wentBack = false), passed = listOf(1_508_000L..1_538_000L)),
        )
        for (word in words) assertEquals(word, ViewerWord.decode(word.encode()))
        assertNull(ViewerWord.decode("something else"))
        assertNull(ViewerWord.decode(words[1].encode() + "wanted\t1\n"))
    }
}
