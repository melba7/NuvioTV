package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.RecapEpisodeText.Line
import com.nuvio.tv.core.recap.RecapEpisodeText.LineKind
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Weighs every pause in which a recap can end: by the pause itself, by how long the recap is then, and
 * by the words on both sides of it. How much each of these says is in [OpeningHabits].
 *
 * The figures come from the subtitles of 317 reality show episodes, each of them tried out with several
 * choices of earlier episodes to compare it with, from none at all to the four before it.
 */
internal class OpeningEnds(
    private val lines: List<Line>,
    /** The numbers of the lines in which somebody talks. */
    private val spoken: List<Int>,
    /** Which of those the recap starts with. */
    private val first: Int,
    /** How well each of those is found where the lines of a recap come from; NaN when it tells nothing. */
    private val score: FloatArray,
    private val hints: OpeningHints,
    /** False when only its words tell that there is a recap. */
    private val isAnnounced: Boolean,
    /** Up to which of them they read like those of a recap, where nothing else tells of it. See [OpeningFinder.repeatedUntil]. */
    repeatedUntil: Int? = null,
    /** False for a line of which nothing but the time is known yet. */
    private val isRead: (line: Int) -> Boolean = { true },
    /** What a line that is found says, and one that is not, when so many of the sampled ones are. */
    private val evidence: (hits: Int, sampled: Int) -> FoundAgain.Evidence,
) {
    /** The recap ends with number [at] of the lines in which somebody talks. */
    class End(
        val at: Int,
        val timeMs: Long,
        /** How likely that is, as a natural logarithm. */
        val total: Float,
        /** How likely it can become when the lines right behind it are read, and turn out to be sounds. */
        val mostTotal: Float,
        /** The caption credit stands in the pause, and in the shows where that is only ever at the end. */
        val isSure: Boolean,
        /** The pause looks like that of a title card, and comes when a recap can be over, or the viewer went on there. */
        val hasTitle: Boolean,
        val matched: Int,
        val judged: Int,
        private val leastFound: Int,
    ) {
        /** There is something to show for it: the title card, or enough lines that were said in earlier episodes. */
        val isFounded: Boolean get() = isSure || hasTitle || (matched >= MIN_MATCHED && matched * 10 >= judged * leastFound)
    }

    private val habits = hints.habits

    /**
     * Up to which of its lines the recap is judged by how many of them are found again, as that differs with the episodes
     * it is made of.
     */
    val sampleUntil: Int = repeatedUntil ?: spoken.indexOfLast { lines[it].startMs - lines[spoken[first]].startMs <= SAMPLE_MS }

    /**
     * Where the new scenes may begin without a pause, with how likely that is, as a natural logarithm. The first one
     * is the beginning itself, for when there is no recap.
     */
    private val hidden = ArrayList<Pair<Long, Float>>()

    /** In the order of the lines. */
    val all: List<End> = weigh()

    val likeliest: End? = all.maxByOrNull { it.total }

    /**
     * The one to go by, if any has something to show for it. When the recap goes on behind it, the viewer
     * sees a bit of an old scene. When it is over before, they miss a new one, which is worse. So of two
     * likely ends it is the earlier one, and none when that is better still, unless a recap is sure to be there.
     */
    val best: End? = likeliest?.let { likeliest ->
        val chance = FloatArray(all.size) { exp(all[it].total - likeliest.total) }
        fun harmOf(end: End): Float {
            var harm = 0f
            for (i in all.indices) {
                val apart = end.timeMs - all[i].timeMs
                harm += chance[i] * if (apart > 0) TOO_LATE * min(1f, apart / FULL_HARM_MS) else min(1f, -apart / FULL_HARM_MS)
            }
            if (habits.isCareful) for ((timeMs, total) in hidden) {
                if (end.timeMs > timeMs) harm += exp(total - likeliest.total) * TOO_LATE * min(1f, (end.timeMs - timeMs) / FULL_HARM_MS)
            }
            return harm
        }
        // To skip nothing shows the whole recap, wherever it ends.
        val most = if (habits.isCareful || !isAnnounced) chance.sum() else Float.MAX_VALUE
        all.filter { it.isFounded }.map { it to harmOf(it) }.filter { it.second < most }.minByOrNull { it.second }?.first
            ?.takeIf { isAnnounced || habits.isCareful || it.isSure || !isInNewScenes(it) }
    }

    /** True when the new scenes began before this [end] by all that is known, and its pause only is the first one in them. */
    private fun isInNewScenes(end: End): Boolean =
        hidden.drop(1).any { (timeMs, total) -> timeMs < end.timeMs && total > end.total + FAR_LIKELIER }

    private fun weigh(): List<End> {
        val startMs = lines[spoken[first]].startMs
        var sampled = 0
        var sampledHits = 0
        for (k in first..sampleUntil) {
            if (score[k].isNaN()) continue
            sampled++
            if (score[k] >= OpeningFinder.HIT) sampledHits++
        }
        val evidence = evidence(sampledHits, sampled)
        hidden.add(startMs to if (isAnnounced || hints.isTold) NONE_THOUGH_ANNOUNCED else NONE_UNLESS_SURE)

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
            if (lengthMs >= habits.shortestMs) {
                val nextMs = if (next != null) lines[next].startMs else Long.MAX_VALUE
                val byViewer = hints.wentOn?.fitOf(line.endMs, nextMs) ?: 0f
                val fit = hints.length.fitOf(lengthMs) + byViewer
                val canEnd = pauseMs >= MIN_PAUSE_MS || hasCredit
                val shape = if (canEnd) fit + habits.ofEnd(pauseMs) + (if (hasCredit) CREDIT else 0f) else Float.NEGATIVE_INFINITY
                if (!canEnd) hidden.add(line.endMs to words + pauses + fit + habits.ofEnd(pauseMs))
                val total = words + pauses + shape
                val isSure = hasCredit && habits.isCreditAtEnd
                val most = max(total, words + pauses + fit + likeliestPauseBehind(k))
                if (most > Float.NEGATIVE_INFINITY) {
                    val hasTitle = shape >= MIN_SHAPE || byViewer >= THERE
                    out.add(End(k, line.endMs, total, most, isSure, hasTitle, matched, judged, habits.leastFound))
                    bestTotal = max(bestTotal, total)
                }
                // What is said again behind the title card is a new scene that begins with the end of an old one.
                if (isSure) return listOf(out.last())
            }
            pauses += habits.ofInside(pauseMs)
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
            if (pauseMs >= MIN_PAUSE_MS) best = max(best, habits.ofEnd(pauseMs))
        }
        return best
    }

    private companion object {
        const val SAMPLE_MS = 45_000L
        const val MAX_LENGTH_MS = 225_000L
        const val MIN_PAUSE_MS = 3_000L
        const val GIVE_UP_DROP = 14f
        const val MIN_SHAPE = -2f
        const val THERE = 1f
        const val MIN_MATCHED = 5

        /** As a natural logarithm. Before the ends of 25 recaps that nothing announces, it was 2.4 at most. */
        const val FAR_LIKELIER = 5f

        /** So many times worse is an end that comes too late than one that comes too early. */
        const val TOO_LATE = 3f
        const val FULL_HARM_MS = 20_000f

        /** A title card is seldom subtitled with more than that. */
        const val MAX_SOUNDS = 3

        /** The caption credit is shown over the title card. */
        const val CREDIT = 6f

        /**
         * How likely it is that there is no recap, as a natural logarithm, when one is announced and when none is. Many
         * episodes begin with the last scene of the one before it, and go on with it.
         */
        const val NONE_THOUGH_ANNOUNCED = -5f
        const val NONE_UNLESS_SURE = 10f
    }
}
