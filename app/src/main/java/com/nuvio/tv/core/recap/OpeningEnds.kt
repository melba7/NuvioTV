package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.RecapEpisodeText.Line
import com.nuvio.tv.core.recap.RecapEpisodeText.LineKind
import kotlin.math.ln
import kotlin.math.max

/**
 * Weighs every pause in which a recap can end: by the pause itself, by how long the recap is then, and
 * by the words on both sides of it.
 *
 * The figures were measured on the subtitles of 120 reality show episodes.
 */
internal class OpeningEnds(
    private val lines: List<Line>,
    /** The numbers of the lines in which somebody talks. */
    private val spoken: List<Int>,
    /** Which of those the recap starts with. */
    private val first: Int,
    /** How well each of those is found in an earlier episode; NaN when it tells nothing. */
    private val score: FloatArray,
    /** False for a line of which nothing but the time is known yet. */
    private val isRead: (line: Int) -> Boolean = { true },
) {
    /** The recap ends with number [at] of the lines in which somebody talks. */
    class End(
        val at: Int,
        /** How likely that is, as a natural logarithm. */
        val total: Float,
        /** How likely it can become when the lines right behind it are read, and turn out to be sounds. */
        val mostTotal: Float,
        /** A pause as clear as that of a title card follows. */
        val hasTitle: Boolean,
        val matched: Int,
        val judged: Int,
    ) {
        /** Enough of it was said in earlier episodes to be sure of it whatever follows. */
        val isMatched: Boolean get() = matched >= MIN_MATCHED && matched * 10 >= judged * MIN_MATCHED_TENTHS
    }

    /** In the order of the lines. */
    val all: List<End> = weigh()

    private fun weigh(): List<End> {
        val startMs = lines[spoken[first]].startMs
        // Earlier episodes can be missing, so how many of the recap's lines will be found again is
        // judged by its opening seconds.
        var sampled = 0
        var sampledHits = 0
        for (k in first until spoken.size) {
            if (lines[spoken[k]].startMs - startMs > SAMPLE_MS) break
            if (score[k].isNaN()) continue
            sampled++
            if (score[k] >= OpeningFinder.HIT) sampledHits++
        }
        val coverage = ((sampledHits + 1f) / (sampled + 1.6f)).coerceIn(MIN_COVERAGE, MAX_COVERAGE)
        val hitWeight = ln(coverage / HIT_IN_NEW_SCENE)
        val missWeight = ln((1 - coverage) / (1 - HIT_IN_NEW_SCENE))

        val out = ArrayList<End>()
        var bestTotal = Float.NEGATIVE_INFINITY
        var words = 0f
        var matched = 0
        var judged = 0
        var pauses = 0f
        for (k in first until spoken.size) {
            if (!score[k].isNaN()) {
                judged++
                if (score[k] >= OpeningFinder.HIT) matched++
                words += if (score[k] >= OpeningFinder.HIT) hitWeight else missWeight
            }
            val line = lines[spoken[k]]
            val next = spoken.getOrNull(k + 1)
            val pauseMs = if (next != null) lines[next].startMs - line.endMs else 0L
            val hasCredit = next != null && (spoken[k] + 1 until next).any { lines[it].kind == LineKind.CREDIT }
            val lengthMs = line.endMs - startMs
            if (lengthMs > MAX_LENGTH_MS) break
            if (lengthMs >= MIN_LENGTH_MS) {
                val length = length(lengthMs)
                val isPause = pauseMs >= MIN_PAUSE_MS || hasCredit
                val shape = of(pauseMs, TITLE_PAUSE) + (if (hasCredit) CREDIT else 0f) + length
                val total = if (isPause) words + pauses + shape else Float.NEGATIVE_INFINITY
                val most = max(total, words + pauses + length + likeliestPauseBehind(k))
                if (isPause || most > total) {
                    out.add(End(k, total, most, isPause && shape >= MIN_SHAPE, matched, judged))
                    bestTotal = max(bestTotal, total)
                }
            }
            pauses += of(pauseMs, INNER_PAUSE)
            // Far into the new scenes by now; an old scene shown again there is no recap.
            if (bestTotal - words - pauses > GIVE_UP_DROP) break
        }
        return out
    }

    /** What the pause behind number [k] would count for if some of the next lines, which have not been read, were sounds. */
    private fun likeliestPauseBehind(k: Int): Float {
        var best = Float.NEGATIVE_INFINITY
        for (sounds in 1..MAX_SOUNDS) {
            if (k + sounds + 1 > spoken.lastIndex || isRead(spoken[k + sounds])) break
            val pauseMs = lines[spoken[k + sounds + 1]].startMs - lines[spoken[k]].endMs
            if (pauseMs >= MIN_PAUSE_MS) best = max(best, of(pauseMs, TITLE_PAUSE))
        }
        return best
    }

    private fun length(lengthMs: Long): Float {
        val apart = (lengthMs - USUAL_LENGTH_MS) / (if (lengthMs < USUAL_LENGTH_MS) SHORTER_SPREAD_MS else LONGER_SPREAD_MS)
        return -0.5f * apart * apart
    }

    private fun of(pauseMs: Long, weights: FloatArray): Float {
        for (i in PAUSES.indices) if (pauseMs < PAUSES[i]) return weights[i]
        return weights[PAUSES.size]
    }

    private companion object {
        const val HIT_IN_NEW_SCENE = 0.06f
        const val SAMPLE_MS = 45_000L
        const val MIN_COVERAGE = 0.08f
        const val MAX_COVERAGE = 0.93f
        const val MIN_LENGTH_MS = 25_000L
        const val MAX_LENGTH_MS = 225_000L
        const val MIN_PAUSE_MS = 3_000L
        const val GIVE_UP_DROP = 14f
        const val MIN_MATCHED = 5
        const val MIN_MATCHED_TENTHS = 6
        const val MIN_SHAPE = -1.5f

        /** A title card is seldom subtitled with more than that. */
        const val MAX_SOUNDS = 3

        const val USUAL_LENGTH_MS = 108_000L
        const val SHORTER_SPREAD_MS = 27_000f
        const val LONGER_SPREAD_MS = 34_000f

        /** The caption credit is shown over the title card. */
        const val CREDIT = 6f

        // Upper limits of the classes of pause the figures below are for; the last class has none.
        val PAUSES = longArrayOf(6_000, 8_000, 10_000, 12_000, 15_000, 18_000, 22_000, 30_000)
        val TITLE_PAUSE = floatArrayOf(-5.5f, -4f, -3f, -1.5f, -0.3f, 0.8f, 2f, 3.2f, 3.5f)
        val INNER_PAUSE = floatArrayOf(0f, 0f, 0f, 0f, 0f, -0.3f, -0.8f, -1.5f, -2f)
    }
}
