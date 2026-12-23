package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.data.repository.SkipInterval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubtitleSkipGateTest {
    private val preview = SkipInterval(100.0, 130.0, SKIP_TYPE_PREVIEW, RECAP_SKIP_PROVIDER)
    private val gate = SubtitleSkipGate()
    private var nowMs = 50_000L

    /** Plays on from [fromMs] in steps of half a second and returns where it was told to skip. */
    private fun play(
        fromMs: Long,
        untilMs: Long,
        intervals: List<SkipInterval> = listOf(preview),
        isPlaying: Boolean = true,
    ): Long? {
        var position = fromMs
        while (position <= untilMs) {
            if (gate.partToSkip(intervals, position, nowMs, isPlaying) != null) return position
            nowMs += 500
            position += 500
        }
        return null
    }

    @Test
    fun `playback that runs into a preview skips it at once`() {
        assertEquals(100_000L, play(95_000, 140_000))
    }

    @Test
    fun `the jump begins while the last picture of the scene is on screen`() {
        assertNull(gate.partToSkip(listOf(preview), 99_850L, nowMs, true))
        nowMs += 60
        assertEquals(preview, gate.partToSkip(listOf(preview), 99_910L, nowMs, true))
    }

    @Test
    fun `the same preview is skipped again every time`() {
        repeat(3) {
            assertEquals(100_000L, play(95_000, 140_000))
            nowMs += 500
            assertNull(play(130_000, 140_000))
        }
    }

    @Test
    fun `a jump ahead into a preview skips after a moment`() {
        assertNull(play(50_000, 55_000))
        assertEquals(111_500L, play(110_000, 140_000))
    }

    @Test
    fun `going back into a preview shows it, this once`() {
        assertEquals(100_000L, play(95_000, 140_000))
        nowMs += 500
        assertNull(play(130_000, 135_000))
        assertNull(play(120_000, 140_000))
        assertNull(play(70_000, 75_000))
        assertEquals(100_000L, play(95_000, 140_000))
    }

    @Test
    fun `going back to the very beginning of a part skips it again`() {
        val opening = SkipInterval(0.0, 130.0, "recap", RECAP_SKIP_PROVIDER)
        assertNull(play(200_000, 201_000, listOf(opening)))
        assertEquals(1_500L, play(0, 129_000, listOf(opening)))
    }

    @Test
    fun `stepping back over a preview is not interrupted`() {
        assertNull(play(135_000, 136_000))
        assertNull(play(126_000, 126_500))
        assertNull(play(116_500, 117_000))
        assertNull(play(107_000, 107_500))
        assertNull(play(97_000, 97_500))
    }

    @Test
    fun `nothing is skipped while paused`() {
        assertNull(play(99_000, 105_000, isPlaying = false))
        assertEquals(105_500L, play(105_500, 120_000))
    }

    @Test
    fun `a part that turns out longer is skipped to its new end at once`() {
        assertEquals(100_000L, play(99_000, 110_000, listOf(preview.copy(endTime = 110.0))))
        nowMs += 500
        assertNull(play(110_000, 111_000, listOf(preview.copy(endTime = 110.0))))
        assertEquals(111_500L, play(111_500, 129_000))
        nowMs += 500
        // Somebody who goes back from there wants to see it.
        assertNull(play(130_000, 131_000))
        assertNull(play(121_000, 129_000))
    }

    @Test
    fun `a jump of the viewer right after a skip is not taken for the skip`() {
        assertEquals(100_000L, play(99_000, 110_000, listOf(preview.copy(endTime = 110.0))))
        nowMs += 200
        assertNull(play(120_000, 121_000, listOf(preview)))
        assertEquals(121_500L, play(121_500, 129_000))
    }

    @Test
    fun `a stream that does not jump is not asked for ever`() {
        var skips = 0
        repeat(100) {
            if (gate.partToSkip(listOf(preview), 101_000L, nowMs, true) != null) skips++
            nowMs += 500
        }
        assertEquals(3, skips)
    }

    @Test
    fun `a part that is left out of the video needs no jump`() {
        assertNull(gate.partToSkip(listOf(preview), 99_900L, nowMs, true) { true })
        nowMs += 200
        assertNull(gate.partToSkip(listOf(preview), 100_100L, nowMs, true) { true })
        nowMs += 200
        assertNull(gate.partToSkip(listOf(preview), 130_050L, nowMs, true) { true })
    }

    @Test
    fun `a part that is played after all is jumped over`() {
        for (step in 0..9) {
            assertNull(gate.partToSkip(listOf(preview), 100_000L + step * 100, nowMs, true) { true })
            nowMs += 100
        }
        assertEquals(preview, gate.partToSkip(listOf(preview), 101_000L, nowMs, true) { true })
    }

    @Test
    fun `parts that did not come from subtitles are left to the button`() {
        assertNull(play(95_000, 140_000, listOf(SkipInterval(100.0, 130.0, "intro", "introdb"))))
    }
}
