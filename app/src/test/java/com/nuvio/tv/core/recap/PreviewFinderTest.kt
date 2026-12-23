package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.RecapEpisodeText.Line
import com.nuvio.tv.core.recap.RecapEpisodeText.LineKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Finds the previews of a real episode from what is known about its lines. Two of its scenes end
 * with lines that are shown again later, right before a preview: at 13:47 and at 53:34.
 */
class PreviewFinderTest {
    private val lines = ArrayList<Line>()
    private val saidAgain = ArrayList<SaidAgain?>()

    init {
        val rows = checkNotNull(javaClass.getResource("/recap/episode-in-numbers.txt")).readText().lines()
        for (row in rows) if (row.isNotEmpty() && row[0] != '#') add(row.split(' ').map { it.toInt() })
    }

    private val finder = PreviewFinder(lines, saidAgain)

    /** The first and the last words of the previews, in milliseconds. */
    private val previews = listOf(
        844_700L to 879_700L, 1_319_800L to 1_338_500L, 1_995_600L to 2_013_800L, 2_399_400L to 2_436_300L,
        3_230_700L to 3_243_500L, 3_923_200L to 3_936_000L, 4_267_300L to 4_280_600L, 4_577_200L to 4_598_800L,
    )

    @Test
    fun `tells the previews from scenes whose last lines are shown again later`() {
        val found = finder.find()

        assertEquals(previews, found.map { it.toTimes() })
        assertTrue(found.all { it.certain })
    }

    @Test
    fun `finds the same previews before the black screens behind them`() {
        for (preview in previews) assertEquals(preview, finder.endingAt(preview.second + 5_000)?.toTimes())
    }

    @Test
    fun `what looks like a preview in the first minutes has to be confirmed`() {
        val sooner = 400_000L
        val left = lines.indices.filter { lines[it].startMs > sooner }
        val finder = PreviewFinder(
            left.map { lines[it].run { Line(startMs - sooner, endMs - sooner, words, kind) } },
            left.map { saidAgain[it]?.run { SaidAgain(information, score, copyMs - sooner, goesOn, sameStory) } },
        )

        assertEquals(previews.map { it.first - sooner > 480_000L }, finder.find().map { it.certain })
    }

    private fun PreviewFinder.Found.toTimes() = lines[first].startMs to lines[last].endMs

    private fun add(row: List<Int>) {
        val (start, end, words, information, score) = row
        addScene(untilMs = start * 100L)
        val isHeard = words > 0
        lines.add(line(start * 100L, end * 100L, words, if (isHeard) LineKind.SPEECH else LineKind.UNHEARD_SPEECH))
        saidAgain.add(
            if (!isHeard) null else SaidAgain(
                information / 10f, score / 100f, copyMs = row[5] * 1_000L, goesOn = row[6] == 1, sameStory = row[7] / 1_000f
            )
        )
    }

    /** What is said between the previews counts as an ordinary scene. */
    private fun addScene(untilMs: Long) {
        val fromMs = lines.lastOrNull()?.endMs ?: 0L
        if (untilMs - fromMs < 100_000L) return
        for (startMs in fromMs + 60_000L until untilMs - 1_500L step 2_600L) {
            lines.add(line(startMs, startMs + 2_000L, words = 8, LineKind.SPEECH))
            saidAgain.add(SaidAgain(information = 4.5f, score = 0.3f, copyMs = startMs + 600_000L, goesOn = false, sameStory = 0f))
        }
    }

    private fun line(startMs: Long, endMs: Long, words: Int, kind: LineKind) = Line(startMs, endMs, List(words.coerceAtLeast(0)) { "word" }, kind)
}
