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
 * What is said again is not always a preview. When a story goes on after a while, the episode
 * often shows the end of its last scene once more, and that scene can end right before a preview.
 *
 * The figures were measured on the subtitles of 160 reality show episodes.
 */
internal class PreviewFinder(
    private val lines: List<Line>,
    /** For every line of speech where it is said again later, null for the other lines. */
    saidAgain: List<SaidAgain?>,
    private val isCareful: Boolean = false,
) {
    constructor(lines: List<Line>, stream: RecapWordStream, vocabulary: RecapVocabulary, isCareful: Boolean = false) :
        this(lines, SaidAgain.find(lines, stream, vocabulary), isCareful)

    /** Lines [first] to [last] are a preview; [matched] of the [judged] lines in it come again later. */
    class Found(
        val first: Int,
        val last: Int,
        val gain: Float,
        val certain: Boolean,
        val matched: Int,
        val judged: Int,
        /** The lines it can start with, [first] among them, when others fit nearly as well. */
        val starts: List<Start>,
    )

    /** A line a preview can start with, and how well that fits, as a natural logarithm. */
    class Start(val line: Int, val fit: Float)

    /** The lines with talk in them; everything below counts in these. */
    private val spoken: IntArray = lines.indices.filter { lines[it].isSpoken }.toIntArray()

    /** How much more likely the line is in a preview than in a scene, as a natural logarithm. */
    private val evidence = FloatArray(spoken.size)

    /** What the place where it is said again adds when the line is the first of a preview ... */
    private val nearness = FloatArray(spoken.size)

    /** ... and what it adds after other lines, whose place says already where to expect it. */
    private val continues = FloatArray(spoken.size)

    /** What speaks for it that a scene ends here with lines that are shown again, when they start with this one ... */
    private val startsAgain = FloatArray(spoken.size) { SHOWN_AGAIN_START }

    /** ... and when they go on with it. They are shown again in one place. */
    private val goesOnAgain = FloatArray(spoken.size) { SHOWN_AGAIN_LINE }

    /** The lines that announce a preview. */
    private val announces = BooleanArray(spoken.size) { isCareful && isAnnouncement(lines[spoken[it]].words) }

    init {
        var before = -1
        for (k in spoken.indices) {
            val said = saidAgain[spoken[k]] ?: continue
            val line = lines[spoken[k]]
            var weight = EVIDENCE[classOf(said.information, INFORMATION_CLASSES)][classOf(said.score, SCORE_CLASSES)]
            if (line.words.size < RecapMatcher.MIN_LINE_WORDS) weight = weight.coerceIn(-1f, 1.5f)
            // What a preview shows comes once. What is said time and again belongs to a vote, a countdown or a ceremony.
            if (isCareful && said.otherPlaces > 1) weight = minOf(weight, if (said.otherPlaces > 2) 0f else 1.5f)
            evidence[k] = weight
            if (weight < TELLING) continue
            nearness[k] = NEARNESS[classOf(said.copyMs - line.startMs, DISTANCE_CLASSES)]
            val previous = if (before >= 0 && line.startMs - lines[spoken[before]].endMs < SAME_PART_MS) saidAgain[spoken[before]] else null
            val apartMs = if (previous == null) Long.MAX_VALUE else abs(said.copyMs - previous.copyMs)
            val goingOn = when {
                !said.goesOn -> 0f
                line.words.size < RecapMatcher.MIN_LINE_WORDS -> 2.3f
                said.information < 2.2f -> 2f
                else -> 1f
            }
            continues[k] = when {
                said.goesOn -> goingOn
                apartMs <= SAME_ACT_MS -> max(0f, nearness[k])
                else -> nearness[k]
            }
            // They are shown again where the same story goes on.
            startsAgain[k] += ((said.sameStory - USUAL_LIKENESS) * PER_LIKENESS).coerceIn(OTHER_STORY, SAME_STORY)
            goesOnAgain[k] += if (apartMs > SAME_SCENE_MS) SHOWN_AGAIN_ELSEWHERE else goingOn
            before = k
        }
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
        val early = ArrayList<Stretch>()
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
            // The first scenes go on for longer, but the end of a recap can look like a preview.
            if (startOf(stretch) < if (announces[stretch.first]) FIRST_ANNOUNCED_AFTER_MS else FIRST_AFTER_MS) {
                early.add(stretch)
                continue
            }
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
        return (clear.map { found(it, certain = isProven(it)) } + (early + guesses).map { found(it, certain = false) }).sortedBy { it.first }
    }

    /** One preview alone can be a vote or a countdown that comes again, unless it is announced. */
    private fun isProven(stretch: Stretch): Boolean = !isCareful || hasPreviews || announces[stretch.first]

    private fun found(stretch: Stretch, certain: Boolean) = Found(
        first = spoken[stretch.first],
        last = spoken[stretch.last],
        gain = stretch.gain,
        certain = certain,
        matched = (stretch.first..stretch.last).count { evidence[it] > 0f },
        judged = stretch.last - stretch.first + 1,
        starts = startsOf(stretch),
    )

    private fun startsOf(stretch: Stretch): List<Start> {
        val out = ArrayList<Start>()
        for (first in stretch.last downTo 0) {
            if (startOf(stretch) - lines[spoken[first]].startMs > OTHER_START_MS) break
            follow(first) { last, gain ->
                if (last == stretch.last) out.add(Start(spoken[first], gain + max(0f, shownAgain[first])))
            }
        }
        val chosen = out.firstOrNull { it.line == spoken[stretch.first] }?.fit ?: return emptyList()
        return out.filter { it.fit > chosen - OTHER_START_FIT }.sortedBy { it.line }
    }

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
        var bestFit = NEVER
        for (first in last downTo 0) {
            if (blackMs - lines[spoken[first]].startMs > MAX_LENGTH_MS) break
            follow(first) { until, gain ->
                val fit = gain + max(0f, shownAgain[first])
                if (until == last && fit > bestFit) {
                    bestFit = fit
                    found = Stretch(first, last, gain)
                }
            }
        }
        return found?.takeIf { it.gain >= leastBeforeBlack(it) }?.let { found(it, certain = true) }
    }

    private fun leastBeforeBlack(stretch: Stretch): Float = when {
        !isCareful -> MIN_GAIN_BEFORE_BLACK
        isProven(stretch) -> MIN_CAREFUL_GAIN_BEFORE_BLACK
        else -> FAINT_GAIN
    }

    /** Goes on line by line from a preview's [first] one, with what speaks for all of it until there. */
    private inline fun follow(first: Int, visit: (last: Int, gain: Float) -> Unit) {
        val startMs = lines[spoken[first]].startMs
        var known = entering(first)
        var other = known + NEW_CLIP_START + NEW_CLIP_LINE
        known += nearness[first] + evidence[first]
        var last = first
        while (true) {
            val lengthMs = lines[spoken[last]].endMs - startMs
            if (lengthMs > MAX_LENGTH_MS) return
            visit(last, max(known, other) + TOO_LONG_PER_SECOND * max(0L, lengthMs - USUAL_LENGTH_MS) / 1000f)
            last++
            if (last >= spoken.size) return
            val staying = STAY + PAUSE_INSIDE[classOf(pauseBefore(last), PAUSE_CLASSES)]
            val nextKnown = staying + max(known + continues[last], other + nearness[last]) + evidence[last]
            other = staying + max(known + NEW_CLIP_START, other) + NEW_CLIP_LINE
            known = nextKnown
            if (max(known, other) < HOPELESS_GAIN) return
        }
    }

    private class Stretch(val first: Int, val last: Int, val gain: Float)

    private val divided: List<Stretch> by lazy { divide() }

    /** An episode without a single clear preview has none, so a faint one is a coincidence. */
    private val hasPreviews: Boolean by lazy { divided.count { it.gain >= CLEAR_GAIN } >= MIN_CLEAR }

    /**
     * How well it fits, up to the line before each one, that a scene ends there with lines that are
     * shown again later. It is compared with a scene of which nothing is shown again.
     */
    private val shownAgain: FloatArray by lazy {
        val out = FloatArray(spoken.size + 1) { NEVER }
        for (k in spoken.indices) {
            out[k + 1] = max(startsAgain[k], out[k] + goesOnAgain[k]) + max(evidence[k], SHOWN_AGAIN_GAP)
        }
        out
    }

    /** One way to divide the lines so far: how well it fits, and the last of its previews. */
    private class Division(val fit: Float, val preview: Stretch? = null, val before: Division? = null) {
        fun plus(more: Float) = Division(fit + more, preview, before)
        fun plus(preview: Stretch) = Division(fit + preview.gain, preview, this)
    }

    /**
     * The best division of the episode into scenes and previews. A preview is made of clips; most
     * are of scenes that come later in the episode, but some are not, or have other words there.
     */
    private fun divide(): List<Stretch> {
        // The best division up to every line, when a scene goes on there, and when it is in lines
        // that are shown again later.
        val scene = arrayOfNulls<Division>(spoken.size + 1)
        val again = arrayOfNulls<Division>(spoken.size + 1)
        scene[0] = Division(0f)
        for (k in 0 until spoken.size) {
            val inScene = scene[k]!!
            val inAgain = again[k]
            scene[k + 1] = better(better(scene[k + 1], inScene), inAgain?.plus(if (nearness[k - 1] < 0f) SHOWN_AGAIN_FAR_OFF else SHOWN_AGAIN_SOON))
            again[k + 1] = goOnAgain(k, inScene, inAgain)
            // Breaks are minutes apart, so what follows a preview soon is another clip of the same
            // one, and not a preview of its own.
            var from = k
            while (from > 0 && lines[spoken[k]].startMs - lines[spoken[from - 1]].endMs < SAME_BREAK_MS) from--
            val afterScene = scene[from]!!
            var afterAgain = again[from]
            for (i in from until k) afterAgain = goOnAgain(i, afterScene, afterAgain)
            follow(k) { last, gain ->
                val preview = Stretch(k, last, gain + leaving(last + 1))
                scene[last + 1] = better(scene[last + 1], afterScene.plus(preview))
                if (preview.gain >= FAINT_GAIN) scene[last + 1] = better(scene[last + 1], afterAgain?.plus(preview))
            }
        }
        return generateSequence(scene[spoken.size]) { it.before }.mapNotNull { it.preview }.toList().asReversed()
    }

    /** The best division up to and including line [k] when that is one of the lines that are shown again. */
    private fun goOnAgain(k: Int, inScene: Division, inAgain: Division?): Division =
        better(inScene.plus(startsAgain[k]), inAgain?.plus(goesOnAgain[k]))!!.plus(max(evidence[k], SHOWN_AGAIN_GAP))

    private fun better(a: Division?, b: Division?) = if (a == null || (b != null && b.fit > a.fit)) b else a

    private fun entering(k: Int): Float =
        if (announces[k]) ANNOUNCED else START + PAUSE_BEFORE[classOf(pauseBefore(k), PAUSE_CLASSES)] + sentenceBreak(k)

    /** "Coming up", but not on a number: that is a countdown. */
    private fun isAnnouncement(words: List<String>): Boolean =
        words.size >= 2 && words[0] == "coming" && words[1] == "up" &&
            !(words.getOrNull(2) == "on" && words.drop(3).any { word -> word.all { it.isDigit() } || word == "seconds" || word == "minutes" })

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
        const val EDGE_PAUSE_MS = 60_000L

        /** Lines that say less than this are said again all over the place. */
        const val TELLING = 2f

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
        const val SAME_BREAK_MS = 60_000L
        const val MAX_WITHOUT_MS = 750_000L
        const val MAX_WITHOUT_AT_START_MS = 1_260_000L
        const val FIRST_AFTER_MS = 480_000L
        const val FIRST_ANNOUNCED_AFTER_MS = 180_000L

        const val MAX_LENGTH_MS = 100_000L

        /** How much earlier another start may be, and how much worse it may fit. */
        const val OTHER_START_MS = 40_000L
        const val OTHER_START_FIT = 4f

        /** One in ten is longer than this, and few are much longer. */
        const val USUAL_LENGTH_MS = 40_000L
        const val TOO_LONG_PER_SECOND = -0.15f

        /** The last words can still be on screen when it goes black. */
        const val BLACK_SLACK_MS = 500L

        /** All of 923 known previews get at least this much, and 2 in 100 of the other pauses. */
        const val MIN_GAIN_BEFORE_BLACK = -2f
        const val MIN_CAREFUL_GAIN_BEFORE_BLACK = 3f
        const val MIN_GUESS_GAIN = -0.5f
        const val GUESS_PAUSE_BEFORE_MS = 3_000L
        const val GUESS_PAUSE_AFTER_MS = 8_000L

        // Natural logarithms of how often a preview starts, goes on and ends from line to line.
        const val START = -5.12f
        const val ANNOUNCED = 5f
        const val STAY = -0.16f
        const val END = -1.92f
        const val MID_SENTENCE = -2.4f

        /** For a clip that is not seen again, and for every line in it. */
        const val NEW_CLIP_START = -2f
        const val NEW_CLIP_LINE = -0.35f

        /** For the last lines of a scene that are shown again after the preview behind it. */
        const val SHOWN_AGAIN_START = -3.0f
        const val SHOWN_AGAIN_LINE = -0.4f
        const val SHOWN_AGAIN_ELSEWHERE = -2.5f
        const val SHOWN_AGAIN_GAP = -1.2f

        /** From how much two places have in common to what that says about their being one story. */
        const val USUAL_LIKENESS = 0.09f
        const val PER_LIKENESS = 60f
        const val SAME_STORY = 2.3f
        const val OTHER_STORY = -0.9f

        /** For lines that are shown again when no preview follows. That happens to old scenes. */
        const val SHOWN_AGAIN_FAR_OFF = -5.2f
        const val SHOWN_AGAIN_SOON = -8.5f

        /** How close together two places are that belong together. */
        const val SAME_PART_MS = 30_000L
        const val SAME_SCENE_MS = 60_000L
        const val SAME_ACT_MS = 300_000L

        const val NEVER = -1e9f
        const val HOPELESS_GAIN = -25f

        // Upper limits of the classes the figures below are for; the last class has none.
        val INFORMATION_CLASSES = floatArrayOf(0.5f, 1f, 1.6f, 2.2f, 3f, 4f, 5.5f)
        val SCORE_CLASSES = floatArrayOf(0.25f, 0.4f, 0.5f, 0.6f, 0.7f, 0.8f, 0.9f, 0.97f)
        val DISTANCE_CLASSES = longArrayOf(60_000, 120_000, 180_000, 780_000, 1_020_000, 2_400_000)

        /** Per class of distance: most previews show what comes in the next ten minutes. */
        val NEARNESS = floatArrayOf(-0.6f, -0.2f, 0.5f, 1f, -0.5f, -1.8f, -2.6f)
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
        val PAUSE_INSIDE = floatArrayOf(0.08f, 0.06f, -0.15f, -0.05f, -0.04f, 0f, -0.2f, -0.6f, -1.5f, -3.7f, -6f, -30f)
        val PAUSE_AFTER = floatArrayOf(-4.8f, -4.4f, -3.5f, -2.6f, -1.8f, -0.8f, 0.1f, 1.5f, 2.5f, 3.2f, 3.5f, 3.2f)
    }
}
