package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.RecapEpisodeText.Line
import com.nuvio.tv.core.recap.RecapEpisodeText.LineKind
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Weighs every pause in which a recap can end: by the pause itself, by how long the recap is then, and
 * by the words on both sides of it.
 *
 * The figures come from the subtitles of 129 reality show episodes, each of them tried out with fifteen
 * choices of earlier episodes to compare it with, from none at all to the four before it.
 */
internal class OpeningEnds(
    private val lines: List<Line>,
    /** The numbers of the lines in which somebody talks. */
    private val spoken: List<Int>,
    /** Which of those the recap starts with. */
    private val first: Int,
    /** How well each of those is found in an earlier episode; NaN when it tells nothing. */
    private val score: FloatArray,
    private val foundAgain: FoundAgain,
    private val length: RecapLength,
    private val wentOn: WentOn? = null,
    /** False for a line of which nothing but the time is known yet. */
    private val isRead: (line: Int) -> Boolean = { true },
) {
    /** The recap ends with number [at] of the lines in which somebody talks. */
    class End(
        val at: Int,
        val timeMs: Long,
        /** How likely that is, as a natural logarithm. */
        val total: Float,
        /** How likely it can become when the lines right behind it are read, and turn out to be sounds. */
        val mostTotal: Float,
        /** The pause looks like that of a title card, and comes when a recap can be over, or the viewer went on there. */
        val hasTitle: Boolean,
        val matched: Int,
        val judged: Int,
    ) {
        /** There is something to show for it: the title card, or enough lines that were said in earlier episodes. */
        val isFounded: Boolean get() = hasTitle || (matched >= MIN_MATCHED && matched * 10 >= judged * MIN_MATCHED_TENTHS)
    }

    /** In the order of the lines. */
    val all: List<End> = weigh()

    val likeliest: End? = all.maxByOrNull { it.total }

    /**
     * The one to go by, if any has something to show for it. When the recap goes on behind it, the viewer
     * sees a bit of an old scene. When it is over before, they miss a new one, which is worse. So of two
     * likely ends it is the earlier one.
     */
    val best: End? = likeliest?.let { likeliest ->
        val chance = FloatArray(all.size) { exp(all[it].total - likeliest.total) }
        all.filter { it.isFounded }.minByOrNull { end ->
            var harm = 0f
            for (i in all.indices) {
                val apart = end.timeMs - all[i].timeMs
                harm += chance[i] * if (apart > 0) TOO_LATE * min(1f, apart / FULL_HARM_MS) else min(1f, -apart / FULL_HARM_MS)
            }
            harm
        }
    }

    private fun weigh(): List<End> {
        val startMs = lines[spoken[first]].startMs
        // Which episodes a recap is made of differs, so how many of its lines are found again is judged
        // by its opening seconds as well.
        var sampled = 0
        var sampledHits = 0
        for (k in first until spoken.size) {
            if (lines[spoken[k]].startMs - startMs > SAMPLE_MS) break
            if (score[k].isNaN()) continue
            sampled++
            if (score[k] >= OpeningFinder.HIT) sampledHits++
        }
        val evidence = foundAgain.evidence(sampledHits, sampled)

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
                words += if (score[k] >= OpeningFinder.HIT) evidence.ofHit else evidence.ofMiss
            }
            val line = lines[spoken[k]]
            val next = spoken.getOrNull(k + 1)
            val pauseMs = if (next != null) lines[next].startMs - line.endMs else 0L
            val hasCredit = next != null && (spoken[k] + 1 until next).any { lines[it].kind == LineKind.CREDIT }
            val lengthMs = line.endMs - startMs
            if (lengthMs > MAX_LENGTH_MS) break
            if (lengthMs >= MIN_LENGTH_MS) {
                val nextMs = if (next != null) lines[next].startMs else Long.MAX_VALUE
                val byViewer = wentOn?.fitOf(line.endMs, nextMs) ?: 0f
                val fit = length.fitOf(lengthMs) + byViewer
                val shape = when {
                    pauseMs < MIN_PAUSE_MS && !hasCredit -> Float.NEGATIVE_INFINITY
                    else -> fit + of(pauseMs, TITLE_PAUSE) + if (hasCredit) CREDIT else 0f
                }
                val total = words + pauses + shape
                val most = max(total, words + pauses + fit + likeliestPauseBehind(k))
                if (most > Float.NEGATIVE_INFINITY) {
                    out.add(End(k, line.endMs, total, most, shape >= MIN_SHAPE || byViewer >= THERE, matched, judged))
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

    private fun of(pauseMs: Long, weights: FloatArray): Float {
        for (i in PAUSES.indices) if (pauseMs < PAUSES[i]) return weights[i]
        return weights[PAUSES.size]
    }

    private companion object {
        const val SAMPLE_MS = 45_000L
        const val MIN_LENGTH_MS = 25_000L
        const val MAX_LENGTH_MS = 225_000L
        const val MIN_PAUSE_MS = 3_000L
        const val GIVE_UP_DROP = 14f
        const val MIN_SHAPE = -2f
        const val THERE = 1f
        const val MIN_MATCHED = 5
        const val MIN_MATCHED_TENTHS = 6

        /** So many times worse is an end that comes too late than one that comes too early. */
        const val TOO_LATE = 3f
        const val FULL_HARM_MS = 20_000f

        /** A title card is seldom subtitled with more than that. */
        const val MAX_SOUNDS = 3

        /** The caption credit is shown over the title card. */
        const val CREDIT = 6f

        // Upper limits of the classes of pause the figures below are for; the last class has none.
        val PAUSES = longArrayOf(6_000, 8_000, 10_000, 12_000, 15_000, 18_000, 22_000, 30_000)
        val TITLE_PAUSE = floatArrayOf(-5.5f, -3.6f, -2.7f, -1.4f, 0f, 0.9f, 1.6f, 2.8f, 3.4f)
        val INNER_PAUSE = floatArrayOf(0f, 0f, 0f, 0f, 0f, -0.4f, -0.6f, -1f, -2f)
    }
}
