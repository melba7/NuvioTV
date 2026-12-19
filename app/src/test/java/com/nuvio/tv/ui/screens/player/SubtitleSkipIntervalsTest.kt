package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.data.repository.SkipInterval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleSkipIntervalsTest {
    private fun found(start: Double, end: Double, type: String) = SkipInterval(start, end, type, RECAP_SKIP_PROVIDER)

    @Test
    fun `intervals found from subtitles are added to the known ones`() {
        val known = listOf(SkipInterval(100.0, 130.0, "intro", "introdb"))
        val fromSubtitles = listOf(found(0.0, 95.0, "recap"), found(700.0, 730.0, SKIP_TYPE_PREVIEW))

        val combined = combineWithSubtitleSkipIntervals(known, fromSubtitles)

        assertEquals(3, combined.size)
        assertTrue(combined.containsAll(known + fromSubtitles))
    }

    @Test
    fun `a recap the database already marks keeps the database timing and still skips by itself`() {
        val known = listOf(SkipInterval(2.0, 88.0, "recap", "introdb"), SkipInterval(100.0, 130.0, "intro", "introdb"))
        val fromSubtitles = listOf(found(0.0, 95.0, "recap"))

        val combined = combineWithSubtitleSkipIntervals(known, fromSubtitles)

        assertEquals(2, combined.size)
        val recap = combined.single { it.type == "recap" }
        assertEquals(2.0, recap.startTime, 0.0)
        assertEquals(88.0, recap.endTime, 0.0)
        assertTrue(recap.isFoundFromSubtitles)
    }

    @Test
    fun `nothing changes when subtitles found nothing`() {
        val known = listOf(SkipInterval(100.0, 130.0, "intro", "introdb"))
        assertEquals(known, combineWithSubtitleSkipIntervals(known, emptyList()))
    }
}
