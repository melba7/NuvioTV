package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.RecapEpisodeText.Line
import com.nuvio.tv.core.recap.RecapEpisodeText.LineKind

/**
 * Finds the "Previously on ..." part an episode opens with.
 *
 * A narrator nearly always announces it, but nothing says where it ends. What tells is the title
 * card that follows, which shows up as a long pause in the talk, how long recaps usually last, and
 * the words: those of the recap were said in earlier episodes, those of the new scenes were not.
 * Each pause is weighed on all three, see [OpeningEnds]. When the earlier episodes are not known, the
 * first two are enough to go on.
 */
internal class OpeningFinder(
    private val lines: List<Line>,
    private val stream: RecapWordStream,
    private val vocabulary: RecapVocabulary,
    private val earlier: List<RecapWordStream>,
) {
    /** The recap runs from line [first] to line [last]. */
    class Found(val first: Int, val last: Int, val matched: Int, val judged: Int)

    fun find(): Found? {
        val spoken = lines.indices.filter { lines[it].isSpoken && lines[it].startMs <= SEARCH_MS }
        if (spoken.size < MIN_LINES) return null
        val marker = spoken.firstOrNull { lines[it].startMs <= MARKER_SEARCH_MS && isMarker(lines[it]) }

        // How well each telling line is found in an earlier episode; NaN when it tells nothing.
        val score = FloatArray(spoken.size) { Float.NaN }
        if (earlier.isNotEmpty()) for (k in spoken.indices) {
            val words = stream.lineWords[spoken[k]]
            if (!RecapMatcher.isJudged(words, vocabulary)) continue
            score[k] = earlier.maxOf { RecapMatcher.find(words, it, vocabulary)?.score ?: 0f }
        }
        val first = if (marker != null) spoken.indexOf(marker) else firstRepeated(lines, spoken, score) ?: return null
        val found = OpeningEnds(lines, spoken, first, score).all.maxByOrNull { it.total } ?: return null
        // The words prove it, or else a clear title card after the announcement.
        if (!found.isMatched && (marker == null || !found.hasTitle)) return null
        return Found(spoken[first], spoken[found.at], found.matched, found.judged)
    }

    companion object {
        private val MARKERS = listOf("previously on", "previously in", "last time on", "last week on", "last season on")

        fun isMarker(line: Line): Boolean {
            if (line.kind != LineKind.SPEECH) return false
            val words = line.words
            if (words.isEmpty()) return false
            if (words[0] == "previously" || (words.size > 1 && words[1] == "previously")) return true
            val text = RecapText.join(words)
            return MARKERS.any { text.contains(it) }
        }

        /** The first of the [spoken] lines that was said before and is followed by more such lines. */
        fun firstRepeated(lines: List<Line>, spoken: List<Int>, score: FloatArray): Int? {
            for (k in spoken.indices) {
                if (lines[spoken[k]].startMs > MARKER_SEARCH_MS) return null
                if (score[k].isNaN() || score[k] < HIT) continue
                val next = (k + 1 until spoken.size).filter { !score[it].isNaN() }.take(6)
                if (next.count { score[it] >= HIT } >= 4) return k
            }
            return null
        }

        const val SEARCH_MS = 330_000L
        const val MARKER_SEARCH_MS = 45_000L
        private const val MIN_LINES = 4
        const val HIT = 0.7f
    }
}
