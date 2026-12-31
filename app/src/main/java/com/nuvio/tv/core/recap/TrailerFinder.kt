package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.RecapEpisodeText.Line
import kotlin.math.pow

/**
 * Finds the trailer of itself that an episode opens with instead of a recap. Some reunions show bits of what comes in them for
 * two or three minutes, before their title and their first scene.
 *
 * It ends like a recap does, see [OpeningEnds]. What proves it are lines that are said again later in the same episode, which
 * is rare for those of a new scene.
 */
internal class TrailerFinder(
    private val lines: List<Line>,
    private val stream: RecapWordStream,
    private val vocabulary: RecapVocabulary,
    private val hints: OpeningHints,
    /** False while some words of the episode are still missing, so that a line can also be said again in those. */
    private val isComplete: Boolean,
) {
    fun find(): OpeningFinder.Found? {
        val hintsForIt = hints.trailer ?: return null
        val spoken = lines.indices.filter { lines[it].isSpoken && lines[it].startMs <= OpeningFinder.SEARCH_MS }
        if (spoken.size < MIN_LINES) return null
        val score = FloatArray(spoken.size) { saidAgain(spoken[it]) }
        val says = FoundAgain.Evidence(ofHit = SAID_AGAIN, ofMiss = if (isComplete) NOT_SAID_AGAIN else 0f)
        val end = OpeningEnds(lines, spoken, first = 0, score, hintsForIt, isAnnounced = true) { _, _ -> says }.best ?: return null
        if (!isProven(end, score)) return null
        return OpeningFinder.Found(spoken[0], spoken[end.at], end.matched, end.judged, RecapSegmentKind.TRAILER)
    }

    private fun isProven(end: OpeningEnds.End, score: FloatArray): Boolean {
        if (end.matched < LEAST_LINES || end.matched * 100 < end.judged * LEAST_SHARE) return false
        // Where it opens with a scene and shows a preview then, the lines that are said again do not begin soon enough for their number.
        val before = score.filterNot { it.isNaN() }.indexOfFirst { it >= OpeningFinder.HIT }
        return (1.0 - end.matched.toDouble() / end.judged).pow(before) >= LEAST_LIKELY
    }

    /** How well the [line] is found further on in the episode; NaN when that would tell nothing. */
    private fun saidAgain(line: Int): Float {
        val words = stream.lineWords[line]
        if (words.size < TELLING_WORDS || RecapMatcher.information(words, vocabulary) < TELLING_INFORMATION) return Float.NaN
        val other = (line + 1 until lines.size).firstOrNull { lines[it].startMs - lines[line].startMs >= SaidAgain.MIN_DISTANCE_MS } ?: return 0f
        return RecapMatcher.find(words, stream, vocabulary, from = stream.firstWordOfLine[other])?.score ?: 0f
    }

    private companion object {
        const val MIN_LINES = 4

        /** Shorter lines are said again by chance. */
        const val TELLING_WORDS = 4
        const val TELLING_INFORMATION = 2.2f

        /** What a line that is said again says for the trailer going on until there, and one that is not, as natural logarithms. */
        const val SAID_AGAIN = 2.2f
        const val NOT_SAID_AGAIN = -0.3f

        /**
         * So many lines before the title have to be said again, and so many of 100. In 26 episodes with a trailer it was 4 to 15
         * lines and 16 to 60 of 100, and at most 9 of 100 where the episode begins with a scene.
         */
        const val LEAST_LINES = 4
        const val LEAST_SHARE = 15

        /**
         * How likely it has to be that none of the first lines is said again, as far as that goes. Of 26 trailers one came to 0.03
         * and the others to 0.07 and more, and an episode that has a scene before its preview to 0.002.
         */
        const val LEAST_LIKELY = 0.01
    }
}
