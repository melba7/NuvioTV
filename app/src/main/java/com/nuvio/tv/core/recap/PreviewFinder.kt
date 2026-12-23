package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.RecapEpisodeText.Line
import com.nuvio.tv.core.recap.RecapEpisodeText.LineKind
import kotlin.math.abs
import kotlin.math.max

/**
 * Finds the previews in an episode: the half minute before a break that shows bits of the scenes
 * to come. Nothing announces them, some of the talk in them has no captions, and a scene can
 * repeat a line by chance, so no single line settles it.
 *
 * Every spoken line counts for or against being in a preview: whether it is said again later on,
 * and how unlikely that is for words like these. The pauses count too, because a preview is set
 * apart by a pause on both sides and is cut tightly inside. Of all the ways to divide the episode
 * into scenes and previews, the one that fits best is taken.
 *
 * The figures were measured on the subtitles of 160 reality show episodes.
 */
internal class PreviewFinder(
    private val lines: List<Line>,
    private val stream: RecapWordStream,
    private val vocabulary: RecapVocabulary,
) {
    /** Lines [first] to [last] are a preview; [matched] of the [judged] lines in it come again later. */
    class Found(val first: Int, val last: Int, val gain: Float, val certain: Boolean, val matched: Int, val judged: Int)

    /** The lines with talk in them; everything below counts in these. */
    private val spoken: IntArray = lines.indices.filter { lines[it].isSpoken }.toIntArray()
    private val evidence = FloatArray(spoken.size)

    /** Extra evidence when the line goes on at the same place as the line before it. */
    private val continues = FloatArray(spoken.size)

    init {
        val copyOf = IntArray(spoken.size) { -1 }
        for (k in spoken.indices) {
            val line = lines[spoken[k]]
            if (line.kind != LineKind.SPEECH) continue
            val words = stream.lineWords[spoken[k]]
            val match = RecapMatcher.find(words, stream, vocabulary) { p ->
                lines[stream.lineOfWord[p]].startMs - line.startMs >= MIN_DISTANCE_MS
            }
            val score = match?.score ?: 0f
            val information = RecapMatcher.information(words, vocabulary)
            var weight = EVIDENCE[classOf(information, INFORMATION_CLASSES)][classOf(score, SCORE_CLASSES)]
            if (words.size < RecapMatcher.MIN_LINE_WORDS) weight = weight.coerceIn(-1f, 1.5f)
            evidence[k] = weight
            if (match != null && score >= FOLLOWED_SCORE) copyOf[k] = stream.lineOfWord[match.position]
            if (k > 0 && copyOf[k - 1] >= 0 && pauseBefore(k) < SAME_CLIP_PAUSE_MS && goesOn(k, copyOf[k - 1])) {
                continues[k] = when {
                    words.size < RecapMatcher.MIN_LINE_WORDS -> 2.3f
                    information < 2.2f -> 2f
                    else -> 1f
                }
            }
        }
    }

    /** True when line [k] is also said right after [copy], where the line before [k] is said again. */
    private fun goesOn(k: Int, copy: Int): Boolean {
        val line = lines[spoken[k]]
        val expected = line.startMs + lines[copy].startMs - lines[spoken[k - 1]].startMs
        for (m in copy + 1 until lines.size) {
            val other = lines[m]
            if (other.startMs > expected + SAME_CLIP_SLACK_MS) break
            if (other.startMs < expected - SAME_CLIP_SLACK_MS || other.kind != LineKind.SPEECH) continue
            if (line.words.count { it in other.words } * 2 >= line.words.size) return true
        }
        return false
    }

    /** Silence between line [k] and the talk before it. */
    private fun pauseBefore(k: Int): Long = when {
        k <= 0 || k >= spoken.size -> EDGE_PAUSE_MS
        else -> max(0L, lines[spoken[k]].startMs - lines[spoken[k - 1]].endMs)
    }

    /**
     * The previews, in order. Those that are not [Found.certain] fit the way this show is made, but
     * their words alone do not prove it: something else has to confirm them.
     */
    fun find(): List<Found> {
        if (spoken.size < 2) return emptyList()
        val clear = ArrayList<Stretch>()
        val divided = divide()
        // An episode without a single clear preview has none, so a faint one is a coincidence.
        val hasPreviews = divided.count { it.gain >= CLEAR_GAIN } >= MIN_CLEAR
        for (stretch in divided) {
            val pauseAfterMs = pauseBefore(stretch.last + 1)
            val accepted = when {
                stretch.gain < MIN_GAIN -> false
                stretch.gain >= CLEAR_GAIN -> true
                pauseAfterMs < SHORT_PAUSE_MS -> false
                stretch.gain >= FAINT_GAIN -> true
                else -> hasPreviews && pauseBefore(stretch.first) >= FAINT_PAUSE_BEFORE_MS && pauseAfterMs >= FAINT_PAUSE_AFTER_MS
            }
            if (!accepted) continue
            // Breaks are minutes apart. Of two previews close together one is a scene.
            val previous = clear.lastOrNull()
            if (previous != null && startOf(stretch) - endOf(previous) < MIN_SPACING_MS &&
                minOf(previous.gain, stretch.gain) < CLEAR_GAIN
            ) {
                if (previous.gain >= stretch.gain) continue
                clear.removeAt(clear.size - 1)
            }
            clear.add(stretch)
        }
        val guesses = if (clear.count { it.gain >= CLEAR_GAIN } >= MIN_CLEAR) guesses(clear) else emptyList()
        return (clear.map { found(it, certain = true) } + guesses.map { found(it, certain = false) }).sortedBy { it.first }
    }

    private fun found(stretch: Stretch, certain: Boolean) = Found(
        first = spoken[stretch.first],
        last = spoken[stretch.last],
        gain = stretch.gain,
        certain = certain,
        matched = (stretch.first..stretch.last).count { evidence[it] > 0f },
        judged = stretch.last - stretch.first + 1,
    )

    /** Where a long stretch has no preview, the likeliest place for one, if there is a fair one. */
    private fun guesses(clear: List<Stretch>): List<Stretch> {
        val out = ArrayList<Stretch>()
        val episodeEndMs = lines[spoken.last()].endMs
        for (i in 0..clear.size) {
            val fromMs = if (i > 0) endOf(clear[i - 1]) else 0L
            val untilMs = if (i < clear.size) startOf(clear[i]) else episodeEndMs
            if (untilMs - fromMs < if (i == 0) MAX_WITHOUT_AT_START_MS else MAX_WITHOUT_MS) continue
            val from = fromMs + if (i == 0) FIRST_AFTER_MS else MIN_SPACING_MS
            best(from, untilMs - MIN_SPACING_MS)?.let { out.add(it) }
        }
        return out
    }

    private fun startOf(stretch: Stretch): Long = lines[spoken[stretch.first]].startMs

    private fun endOf(stretch: Stretch): Long = lines[spoken[stretch.last]].endMs

    /**
     * The likeliest preview between two times, or null when nothing there looks like one. It has to
     * be set apart by clear pauses.
     */
    private fun best(fromMs: Long, untilMs: Long): Stretch? {
        var found: Stretch? = null
        for (first in spoken.indices) {
            val startMs = lines[spoken[first]].startMs
            if (startMs < fromMs || pauseBefore(first) < GUESS_PAUSE_BEFORE_MS) continue
            if (startMs > untilMs) break
            follow(first) { last, gainInside ->
                val gain = gainInside + leaving(last + 1)
                if (lines[spoken[last]].endMs <= untilMs && pauseBefore(last + 1) >= GUESS_PAUSE_AFTER_MS &&
                    gain >= MIN_GUESS_GAIN && gain > (found?.gain ?: NEVER)
                ) {
                    found = Stretch(first, last, gain)
                }
            }
        }
        return found
    }

    /**
     * The preview that ends where the screen goes black at [blackMs], or null when what is said
     * before that does not look like one. With its end known, much less has to speak for it.
     */
    fun endingAt(blackMs: Long): Found? {
        val last = spoken.indices.lastOrNull { lines[spoken[it]].endMs <= blackMs + BLACK_SLACK_MS } ?: return null
        var found: Stretch? = null
        for (first in last downTo 0) {
            if (blackMs - lines[spoken[first]].startMs > MAX_LENGTH_MS) break
            follow(first) { until, gain ->
                if (until == last && gain > (found?.gain ?: NEVER)) found = Stretch(first, last, gain)
            }
        }
        return found?.takeIf { it.gain >= MIN_GAIN_BEFORE_BLACK }?.let { found(it, certain = true) }
    }

    /** Goes on line by line from a preview's [first] one, with what speaks for all of it until there. */
    private inline fun follow(first: Int, visit: (last: Int, gain: Float) -> Unit) {
        val startMs = lines[spoken[first]].startMs
        var known = entering(first)
        var other = known + NEW_CLIP_START + NEW_CLIP_LINE
        known += evidence[first]
        var last = first
        while (lines[spoken[last]].endMs - startMs <= MAX_LENGTH_MS) {
            visit(last, max(known, other))
            last++
            if (last >= spoken.size) return
            val staying = STAY + PAUSE_INSIDE[classOf(pauseBefore(last), PAUSE_CLASSES)]
            val nextKnown = staying + max(known + continues[last], other) + evidence[last]
            other = staying + max(known + NEW_CLIP_START, other) + NEW_CLIP_LINE
            known = nextKnown
        }
    }

    private class Stretch(val first: Int, val last: Int, val gain: Float)

    /**
     * The best division of the episode into scenes and previews. A preview is made of clips; most
     * are of scenes that come later in the episode, but some are not, or have other words there.
     */
    private fun divide(): List<Stretch> {
        val n = spoken.size
        // For every line: the best total when it is in a scene, in a clip that is seen again, and
        // in a clip that is not, and which of the three the line before it was in then.
        val total = Array(n) { FloatArray(STATES) }
        val from = Array(n) { IntArray(STATES) }
        for (k in 0 until n) {
            val before = if (k > 0) total[k - 1] else floatArrayOf(0f, NEVER, NEVER)
            val entering = before[SCENE] + entering(k)
            val leaving = leaving(k)
            val staying = STAY + PAUSE_INSIDE[classOf(pauseBefore(k), PAUSE_CLASSES)]
            fun best(state: Int, scene: Float, known: Float, other: Float, own: Float) {
                val value = max(scene, max(known, other))
                total[k][state] = value + own
                from[k][state] = if (value == scene) SCENE else if (value == known) KNOWN_CLIP else NEW_CLIP
            }
            best(SCENE, before[SCENE], before[KNOWN_CLIP] + leaving, before[NEW_CLIP] + leaving, 0f)
            best(
                KNOWN_CLIP, entering, before[KNOWN_CLIP] + staying + continues[k], before[NEW_CLIP] + staying, evidence[k],
            )
            best(
                NEW_CLIP, entering + NEW_CLIP_START, before[KNOWN_CLIP] + staying + NEW_CLIP_START, before[NEW_CLIP] + staying,
                NEW_CLIP_LINE,
            )
        }
        val out = ArrayList<Stretch>()
        val final = total[n - 1]
        var state = SCENE
        var gainHere = final[SCENE]
        for (s in KNOWN_CLIP..NEW_CLIP) if (final[s] + leaving(n) > gainHere) {
            state = s
            gainHere = final[s] + leaving(n)
        }
        var last = n - 1
        for (k in n - 1 downTo 0) {
            val previous = from[k][state]
            if (state == SCENE) {
                if (k > 0 && previous != SCENE) last = k - 1
            } else if (previous == SCENE) {
                val untilHere = if (k > 0) total[k - 1][SCENE] else 0f
                val untilEnd = total[last].let { max(it[KNOWN_CLIP], it[NEW_CLIP]) } + leaving(last + 1)
                out.add(Stretch(k, last, untilEnd - untilHere))
            }
            state = previous
        }
        out.reverse()
        return out
    }

    private fun entering(k: Int): Float =
        START + PAUSE_BEFORE[classOf(pauseBefore(k), PAUSE_CLASSES)] + sentenceBreak(k)

    private fun leaving(k: Int): Float =
        END + PAUSE_AFTER[classOf(pauseBefore(k), PAUSE_CLASSES)] + sentenceBreak(k)

    /** A preview hardly ever starts or ends in the middle of a sentence. */
    private fun sentenceBreak(k: Int): Float =
        if (k in 1 until spoken.size && pauseBefore(k) < 1_000L && lines[spoken[k - 1]].isUnfinished) MID_SENTENCE else 0f

    private fun classOf(value: Float, limits: FloatArray): Int {
        for (i in limits.indices) if (value < limits[i]) return i
        return limits.size
    }

    private fun classOf(value: Long, limits: LongArray): Int {
        for (i in limits.indices) if (value < limits[i]) return i
        return limits.size
    }

    private companion object {
        /** A preview is never closer than this to the scenes it shows. */
        const val MIN_DISTANCE_MS = 45_000L
        const val EDGE_PAUSE_MS = 60_000L
        const val FOLLOWED_SCORE = 0.5f
        const val SAME_CLIP_PAUSE_MS = 1_000L
        const val SAME_CLIP_SLACK_MS = 1_000L

        /** From this gain on it is a preview whatever is around it; below [MIN_GAIN] it is not one. */
        const val CLEAR_GAIN = 10f
        const val FAINT_GAIN = 6f
        const val MIN_GAIN = 2f
        const val MIN_CLEAR = 2
        const val SHORT_PAUSE_MS = 2_000L
        const val FAINT_PAUSE_BEFORE_MS = 2_500L
        const val FAINT_PAUSE_AFTER_MS = 6_000L

        /** The least and the most that lies between two previews. */
        const val MIN_SPACING_MS = 180_000L
        const val MAX_WITHOUT_MS = 750_000L
        const val MAX_WITHOUT_AT_START_MS = 1_260_000L
        const val FIRST_AFTER_MS = 480_000L

        const val MAX_LENGTH_MS = 70_000L

        /** The last words can still be on screen when it goes black. */
        const val BLACK_SLACK_MS = 500L

        /** All of 923 known previews get at least this much, and 2 in 100 of the other pauses. */
        const val MIN_GAIN_BEFORE_BLACK = -2f
        const val MIN_GUESS_GAIN = -0.5f
        const val GUESS_PAUSE_BEFORE_MS = 3_000L
        const val GUESS_PAUSE_AFTER_MS = 8_000L

        // Natural logarithms of how often a preview starts, goes on and ends from line to line.
        const val START = -5.12f
        const val STAY = -0.16f
        const val END = -1.92f
        const val MID_SENTENCE = -2.4f

        /** For a clip that is not seen again, and for every line in it. */
        const val NEW_CLIP_START = -2f
        const val NEW_CLIP_LINE = -0.35f

        const val STATES = 3
        const val SCENE = 0
        const val KNOWN_CLIP = 1
        const val NEW_CLIP = 2
        const val NEVER = -1e9f

        // Upper limits of the classes the figures below are for; the last class has none.
        val INFORMATION_CLASSES = floatArrayOf(0.5f, 1f, 1.6f, 2.2f, 3f, 4f, 5.5f)
        val SCORE_CLASSES = floatArrayOf(0.25f, 0.4f, 0.5f, 0.6f, 0.7f, 0.8f, 0.9f, 0.97f)
        val PAUSE_CLASSES = longArrayOf(500, 1_000, 2_000, 3_000, 4_000, 6_000, 8_000, 11_000, 15_000, 20_000, 30_000)

        /** Per class of information, then per class of how well the line is found again later. */
        val EVIDENCE = arrayOf(
            floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
            floatArrayOf(-0.3f, -0.3f, -0.3f, -0.3f, -0.3f, -0.2f, 0f, 0.1f, 0.15f),
            floatArrayOf(-1.4f, -1.5f, -1.3f, -1.2f, -1.2f, -1.1f, -0.5f, 0.1f, 1.4f),
            floatArrayOf(-1.8f, -2.2f, -1.8f, -1.6f, -1.4f, -0.7f, 0.1f, 1.0f, 2.8f),
            floatArrayOf(-2.4f, -2.8f, -2.3f, -2.0f, -0.9f, 0.1f, 1.3f, 2.2f, 4.4f),
            floatArrayOf(-2.8f, -2.8f, -2.4f, -1.7f, -0.2f, 1.3f, 2.6f, 3.4f, 5.1f),
            floatArrayOf(-3.0f, -2.8f, -1.9f, -0.7f, 1.1f, 2.3f, 3.9f, 4.4f, 5.8f),
            floatArrayOf(-3.0f, -2.5f, -1.8f, 0.5f, 1.8f, 3.2f, 4.3f, 5.1f, 5.8f),
        )
        val PAUSE_BEFORE = floatArrayOf(-3.2f, -2.8f, -1.8f, 0f, 1f, 1.9f, 2.1f, 2.1f, 2.2f, 2f, 2f, 2.1f)
        val PAUSE_INSIDE = floatArrayOf(0.08f, 0.06f, -0.15f, -0.05f, -0.04f, 0f, -0.2f, -0.6f, -1.5f, -2.3f, -6f, -30f)
        val PAUSE_AFTER = floatArrayOf(-4.8f, -4.4f, -3.5f, -2.6f, -1.8f, -0.8f, 0.1f, 1.5f, 2.5f, 3.2f, 3.5f, 3.2f)
    }
}
