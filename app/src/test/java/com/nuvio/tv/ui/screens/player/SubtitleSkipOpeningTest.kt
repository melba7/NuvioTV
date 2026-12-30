package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleSkipOpeningTest {
    @Test
    fun `the end of a recap is waited for only while its pictures come in fast enough`() {
        // It takes a moment until there is anything at all.
        assertTrue(isWorthWaitingForEnd(loadedMs = 0, waitedMs = 0))
        assertTrue(isWorthWaitingForEnd(loadedMs = 0, waitedMs = 1_000))
        assertFalse(isWorthWaitingForEnd(loadedMs = 0, waitedMs = 1_500))
        // A link that is hardly faster than the video plays, and one that is ten times as fast.
        assertFalse(isWorthWaitingForEnd(loadedMs = 2_000, waitedMs = 1_500))
        assertTrue(isWorthWaitingForEnd(loadedMs = 10_000, waitedMs = 1_500))
        assertTrue(isWorthWaitingForEnd(loadedMs = 25_000, waitedMs = 3_000))
        // While a slow server has yet to answer, nobody can tell.
        assertTrue(isWorthWaitingForEnd(loadedMs = 0, waitedMs = -4_000))
    }

    @Test
    fun `the player jumps where what it loads already comes later than a new answer`() {
        // The first request was made a moment ago, so another one loses nothing.
        assertTrue(isSoonerByJump(missingMs = 94_000, loadedMs = 0, waitedMs = 50, answerMs = 4_000))
        // It has waited for nearly all of the answer. A place not far behind comes with that, one far behind does not.
        assertFalse(isSoonerByJump(missingMs = 18_000, loadedMs = 0, waitedMs = 3_800, answerMs = 4_000))
        assertTrue(isSoonerByJump(missingMs = 40_000, loadedMs = 0, waitedMs = 3_800, answerMs = 4_000))
        // Where an answer takes no time, there is nothing to wait for.
        assertTrue(isSoonerByJump(missingMs = 5_000, loadedMs = 0, waitedMs = 1_000, answerMs = 100))
        // Nothing is missing.
        assertFalse(isSoonerByJump(missingMs = 0, loadedMs = 20_000, waitedMs = 4_500, answerMs = 4_000))
        assertFalse(isSoonerByJump(missingMs = -3_000, loadedMs = 20_000, waitedMs = 0, answerMs = 0))
    }

    @Test
    fun `how fast the video comes in tells whether the rest is worth waiting for`() {
        // 40 seconds of it in half a second, and only 2.
        assertFalse(isSoonerByJump(missingMs = 60_000, loadedMs = 40_000, waitedMs = 4_500, answerMs = 4_000))
        assertTrue(isSoonerByJump(missingMs = 60_000, loadedMs = 2_000, waitedMs = 4_500, answerMs = 4_000))
        // That says nothing yet a moment after the first bytes.
        assertTrue(isSoonerByJump(missingMs = 60_000, loadedMs = 20_000, waitedMs = 4_100, answerMs = 4_000))
    }

    @Test
    fun `a slow server gets longer to tell how the episode opens`() {
        assertEquals(6_000L, longestHoldMs(answerMs = 0))
        assertEquals(6_000L, longestHoldMs(answerMs = 1_000))
        assertEquals(10_000L, longestHoldMs(answerMs = 4_000))
        assertEquals("nobody waits for ever", 12_000L, longestHoldMs(answerMs = 30_000))
    }
}
