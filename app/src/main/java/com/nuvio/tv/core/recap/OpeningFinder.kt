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
    /** The words of earlier episodes, and how many episodes back each of them is. */
    private val earlier: List<Pair<RecapWordStream, Int>>,
    private val hints: OpeningHints,
) {
    /** The recap runs from line [first] to line [last]. */
    class Found(val first: Int, val last: Int, val matched: Int, val judged: Int)

    private val spoken = lines.indices.filter { lines[it].isSpoken && lines[it].startMs <= SEARCH_MS }
    private val announced: Int? = announcement(lines, spoken, hints)
    private val unannounced: OpeningHints? = hints.unannounced?.takeUnless { announced != null || isOfReunion(lines, spoken) }

    /** Whether the episode says that it opens with a recap. */
    val isAnnounced: Boolean get() = announced != null

    /** Whether it can open with one although it does not say so. */
    val canBeUnannounced: Boolean get() = unannounced != null

    fun find(): Found? {
        if (spoken.size < MIN_LINES) return null

        val hints = (if (announced != null) hints else unannounced) ?: return null
        val foundAgain = FoundAgain(earlier, vocabulary, hints.habits.isCareful)
        val score = FloatArray(spoken.size) { foundAgain.scoreOf(stream.lineWords[spoken[it]]) }
        val repeatedUntil = if (announced != null) null else repeatedUntil(lines, spoken, score, hints)
        val first = announced ?: firstRepeated(lines, spoken, score, foundAgain) ?: repeatedUntil?.let { 0 }
            ?: if (hints.isTold && earlier.none { it.second == 1 }) 0 else return null
        val end = OpeningEnds(lines, spoken, first, score, hints, isAnnounced = announced != null, repeatedUntil) { hits, sampled ->
            foundAgain.evidence(hits, sampled, hints.habits)
        }.best ?: return null
        return Found(spoken[first], spoken[end.at], end.matched, end.judged)
    }

    companion object {
        private val MARKERS = listOf(
            "previously on", "previous on", "previously in", "last time on", "last time at", "last time in", "last week on", "last season on",
        )

        /** Which of the [spoken] lines announces a recap. */
        fun announcement(lines: List<Line>, spoken: List<Int>, hints: OpeningHints): Int? =
            spoken.indices.firstOrNull { k ->
                val line = lines[spoken[k]]
                if (line.startMs > MARKER_SEARCH_MS) return null
                isMarker(line) || (k == 0 && hints.isShowName(line.words))
            }

        /** Whether one of the first [spoken] lines tells that the episode is a [Reunion]. */
        fun isOfReunion(lines: List<Line>, spoken: List<Int>): Boolean =
            spoken.any { lines[it].startMs <= MARKER_SEARCH_MS && Reunion.isToldIn(lines[it].words) }

        private fun isMarker(line: Line): Boolean {
            if (line.kind != LineKind.SPEECH) return false
            val words = line.words
            if (words.isEmpty()) return false
            if (words[0] == "previously" || (words.size > 1 && words[1] == "previously")) return true
            val text = RecapText.join(words)
            return MARKERS.any { text.contains(it) }
        }

        /**
         * Which of the [spoken] lines a recap without an announcement starts with: the first line of all when
         * enough of what follows was said before, or else the first one followed by many that were.
         */
        fun firstRepeated(lines: List<Line>, spoken: List<Int>, score: FloatArray, foundAgain: FoundAgain): Int? {
            val firstMs = lines[spoken.firstOrNull() ?: return null].startMs
            val opening = spoken.indices.filter { lines[spoken[it]].startMs - firstMs <= MARKER_SEARCH_MS && !score[it].isNaN() }
            val hits = opening.count { score[it] >= HIT }
            if (foundAgain.forRecap(hits, opening.size - hits) >= SURELY) return 0
            for (k in spoken.indices) {
                if (lines[spoken[k]].startMs > MARKER_SEARCH_MS) return null
                if (score[k].isNaN() || score[k] < HIT) continue
                val next = (k + 1 until spoken.size).filter { !score[it].isNaN() }.take(6)
                if (next.count { score[it] >= HIT } >= 4) return k
            }
            return null
        }

        /**
         * Up to which of the [spoken] lines the episode reads like a recap: by how many of them were said before, and how many were
         * not. Null when that is not more than new scenes have of them. A recap that goes back further than the episodes that are
         * known can begin with lines which are not found, so this looks at more than its first ones.
         */
        fun repeatedUntil(lines: List<Line>, spoken: List<Int>, score: FloatArray, hints: OpeningHints): Int? {
            // The figures are those of the shows that were measured.
            if (hints.habits.isCareful) return null
            var sum = 0f
            var best = SURELY_REPEATED
            var until: Int? = null
            for (k in spoken.indices) {
                if (lines[spoken[k]].startMs > REPEATED_MS) break
                if (score[k].isNaN()) continue
                sum += if (score[k] >= HIT) SAID_BEFORE else NOT_SAID_BEFORE
                if (sum >= best) {
                    best = sum
                    until = k
                }
            }
            return until
        }

        const val SEARCH_MS = 330_000L
        const val MARKER_SEARCH_MS = 45_000L
        private const val MIN_LINES = 4
        const val HIT = 0.7f

        /** Twenty times as likely, as a natural logarithm. */
        private const val SURELY = 3f

        /** The longest recaps are about as long. */
        private const val REPEATED_MS = 200_000L

        /**
         * What a line that was said before says for a recap, and one that was not, as natural logarithms. In 66 episodes of a show
         * that announces none, 17 of the 18 with a recap came to 10 and more, and all others to 4 at most, compared with the four
         * episodes before them. With only one of those known, others came to 6.
         */
        private const val SAID_BEFORE = 2.1f
        private const val NOT_SAID_BEFORE = -0.6f
        private const val SURELY_REPEATED = 8f
    }
}
