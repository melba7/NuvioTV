package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.RecapEpisodeText.Line
import com.nuvio.tv.core.recap.RecapEpisodeText.LineKind
import kotlin.math.ln
import kotlin.math.max

/**
 * Finds the "Previously on ..." part an episode opens with.
 *
 * A narrator nearly always announces it, but nothing says where it ends. What tells is the title
 * card that follows, which shows up as a long pause in the talk, how long recaps usually last, and
 * the words: those of the recap were said in earlier episodes, those of the new scenes were not.
 * Each pause is weighed on all three. When the earlier episodes are not known, the first two are
 * enough to go on.
 *
 * The figures were measured on the subtitles of 120 reality show episodes.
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
        val first = if (marker != null) spoken.indexOf(marker) else firstRepeated(spoken, score) ?: return null
        val startMs = lines[spoken[first]].startMs

        // Earlier episodes can be missing, so how many of the recap's lines will be found again is
        // judged by its opening seconds.
        var sampled = 0
        var sampledHits = 0
        for (k in first until spoken.size) {
            if (lines[spoken[k]].startMs - startMs > SAMPLE_MS) break
            if (score[k].isNaN()) continue
            sampled++
            if (score[k] >= HIT) sampledHits++
        }
        val coverage = ((sampledHits + 1f) / (sampled + 1.6f)).coerceIn(MIN_COVERAGE, MAX_COVERAGE)
        val hitWeight = ln(coverage / HIT_IN_NEW_SCENE)
        val missWeight = ln((1 - coverage) / (1 - HIT_IN_NEW_SCENE))

        var best = -1
        var bestTotal = 0f
        var bestShape = 0f
        var words = 0f
        var matched = 0
        var judged = 0
        var pauses = 0f
        var result: Found? = null
        for (k in first until spoken.size) {
            if (!score[k].isNaN()) {
                judged++
                if (score[k] >= HIT) matched++
                words += if (score[k] >= HIT) hitWeight else missWeight
            }
            val line = lines[spoken[k]]
            val next = spoken.getOrNull(k + 1)
            val pauseMs = if (next != null) lines[next].startMs - line.endMs else 0L
            val hasCredit = next != null && (spoken[k] + 1 until next).any { lines[it].kind == LineKind.CREDIT }
            val lengthMs = line.endMs - startMs
            if (lengthMs > MAX_LENGTH_MS) break
            if (lengthMs >= MIN_LENGTH_MS && (pauseMs >= MIN_PAUSE_MS || hasCredit)) {
                val shape = of(pauseMs, TITLE_PAUSE) + (if (hasCredit) CREDIT else 0f) + length(lengthMs)
                val total = words + pauses + shape
                if (best < 0 || total > bestTotal) {
                    best = k
                    bestTotal = total
                    bestShape = shape
                    result = Found(spoken[first], spoken[k], matched, judged)
                }
            }
            pauses += of(pauseMs, INNER_PAUSE)
            // Far into the new scenes by now; an old scene shown again there is no recap.
            if (best >= 0 && bestTotal - words - pauses > GIVE_UP_DROP) break
        }
        val found = result ?: return null
        // The words prove it, or else a clear title card after the announcement.
        val isMatched = found.matched >= MIN_MATCHED && found.matched * 10 >= found.judged * MIN_MATCHED_TENTHS
        return found.takeIf { isMatched || (marker != null && bestShape >= MIN_SHAPE) }
    }

    /** The first line that was said before and is followed by more such lines. */
    private fun firstRepeated(spoken: List<Int>, score: FloatArray): Int? {
        for (k in spoken.indices) {
            if (lines[spoken[k]].startMs > MARKER_SEARCH_MS) return null
            if (score[k].isNaN() || score[k] < HIT) continue
            val next = (k + 1 until spoken.size).filter { !score[it].isNaN() }.take(6)
            if (next.count { score[it] >= HIT } >= 4) return k
        }
        return null
    }

    private fun length(lengthMs: Long): Float {
        val apart = (lengthMs - USUAL_LENGTH_MS) / (if (lengthMs < USUAL_LENGTH_MS) SHORTER_SPREAD_MS else LONGER_SPREAD_MS)
        return -0.5f * apart * apart
    }

    private fun of(pauseMs: Long, weights: FloatArray): Float {
        for (i in PAUSES.indices) if (pauseMs < PAUSES[i]) return weights[i]
        return weights[PAUSES.size]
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

        const val SEARCH_MS = 330_000L
        private const val MARKER_SEARCH_MS = 45_000L
        private const val MIN_LINES = 4
        private const val HIT = 0.7f
        private const val HIT_IN_NEW_SCENE = 0.06f
        private const val SAMPLE_MS = 45_000L
        private const val MIN_COVERAGE = 0.08f
        private const val MAX_COVERAGE = 0.93f
        private const val MIN_LENGTH_MS = 25_000L
        private const val MAX_LENGTH_MS = 225_000L
        private const val MIN_PAUSE_MS = 3_000L
        private const val GIVE_UP_DROP = 14f
        private const val MIN_MATCHED = 5
        private const val MIN_MATCHED_TENTHS = 6
        private const val MIN_SHAPE = -1.5f

        private const val USUAL_LENGTH_MS = 108_000L
        private const val SHORTER_SPREAD_MS = 27_000f
        private const val LONGER_SPREAD_MS = 34_000f

        /** The caption credit is shown over the title card. */
        private const val CREDIT = 6f

        // Upper limits of the classes of pause the figures below are for; the last class has none.
        private val PAUSES = longArrayOf(6_000, 8_000, 10_000, 12_000, 15_000, 18_000, 22_000, 30_000)
        private val TITLE_PAUSE = floatArrayOf(-5.5f, -4f, -3f, -1.5f, -0.3f, 0.8f, 2f, 3.2f, 3.5f)
        private val INNER_PAUSE = floatArrayOf(0f, 0f, 0f, 0f, 0f, -0.3f, -0.8f, -1.5f, -2f)
    }
}
