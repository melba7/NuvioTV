package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeamlessCutCheckTest {
    private val cut = SeamlessCut(startUs = 100_000_000, endUs = 130_000_000)
    private val check = SeamlessCutCheck()

    /** Looks every 100 ms for [ms]; returns whether playback goes on, every time it was judged. */
    private fun watch(
        ms: Long,
        picturesPerSecond: Int,
        positionMoves: Boolean = true,
        isPlaying: Boolean = true,
    ): List<Boolean> = (0..ms step 100).mapNotNull { t ->
        val position = 130_000L + if (positionMoves) t else 0
        check.look(cut, position, 5_000 + (t * picturesPerSecond / 1_000).toInt(), t, isPlaying)?.goesOn
    }

    @Test
    fun `playback that goes on is judged once and left alone`() {
        assertEquals(listOf(true), watch(5_000, picturesPerSecond = 24))
        assertTrue(check.worksHere)
    }

    @Test
    fun `a picture that stands still is noticed`() {
        assertEquals(listOf(false), watch(5_000, picturesPerSecond = 0))
        assertFalse(check.worksHere)
    }

    @Test
    fun `a clock that stands still is noticed`() {
        assertEquals(listOf(false), watch(5_000, picturesPerSecond = 24, positionMoves = false))
    }

    @Test
    fun `nothing is judged before playback has reached the cut or while it is paused`() {
        assertNull(check.look(cut, 99_000, 10, 0, true))
        assertNull(check.look(cut, 99_900, 10, 5_000, true))
        assertEquals(emptyList<Boolean>(), watch(5_000, picturesPerSecond = 0, positionMoves = false, isPlaying = false))
        assertTrue(check.worksHere)
    }

    @Test
    fun `tells how long the picture stood still at the cut`() {
        var stillMs = -1L
        for (t in 0..3_000 step 20) {
            val position = if (t < 500) 99_500 + t else 129_500 + t
            // A new picture every 40 ms, but none in the 200 ms after the cut.
            val pictures = if (t < 500) t / 40 else if (t < 700) 12 else 13 + (t - 700) / 40
            check.look(cut, position.toLong(), pictures, t.toLong(), true)?.let { stillMs = it.longestStillMs }
        }
        assertTrue("still for $stillMs ms", stillMs in 160..240)
        assertFalse(check.wantsFrequentLooks(cut, 132_500))
        assertFalse(check.wantsFrequentLooks(cut.copy(startUs = 200_000_000, endUs = 230_000_000), 150_000))
        assertTrue(check.wantsFrequentLooks(cut.copy(startUs = 200_000_000, endUs = 230_000_000), 199_800))
    }

    @Test
    fun `a jump ends the check`() {
        assertNull(check.look(cut, 130_000, 10, 0, true))
        assertNull(check.look(null, 90_000, 10, 200, true))
        assertNull(check.look(null, 90_000, 10, 2_000, true))
        assertTrue(check.worksHere)
    }
}
