package com.nuvio.tv.core.recap

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** How the previews of a video are made. That goes by the year and the release of a show. */
internal enum class PreviewStyle {
    /** The screen is black for two seconds behind each of them, and soon after its start somebody talks. */
    BLACK_BREAKS,

    /** Just a blink of black is left of the break, and it can take many seconds until somebody talks. */
    BLINKS,
}

/**
 * Finds the first picture of a preview in what the pictures look like.
 *
 * The words leave a pause or two in which it can start, and in most of them there are several
 * cuts: a scene often ends with a few looks in which nothing is said, and a preview can begin with
 * one. Which side such a shot belongs to shows in the pictures. The scene has shown most of its
 * camera angles before, and the shots of the preview are of another place, in other colours, which
 * is shown again in the rest of the preview.
 *
 * So every cut is tried in turn: the better the shots before it look like the scene and like each
 * other, and the ones behind it like the rest of the preview, the likelier it is the right one.
 * Where a sign comes up with a shot, as the previews of some seasons have it, there is no doubt.
 *
 * The figures were measured on the pictures around the previews of two reality show episodes.
 */
internal class StartFinder(
    looks: List<PictureLook>,
    /** The signs that can come up with a preview. A new one is added when it is found. */
    private val signs: MutableList<PreviewSign> = arrayListOf(PreviewSign.ORANGE),
) {
    private val looks: List<PictureLook> = looks.sortedBy { it.timeMs }
    private val compared = HashMap<Long, ComparedLook>()

    private class Shot(
        val pictures: List<PictureLook>,
        /** How much of the picture changes its colour at the cut that the shot starts with, 0 when it does not start with one. */
        val cut: Float,
        /** The pause it starts in, or null when something is said while it starts. */
        val pause: RecapSegment.Start?,
    ) {
        val startMs = pictures.first().timeMs
        val endMs = pictures.last().timeMs

        /** Some that stand for all of them. */
        val shown: List<PictureLook> =
            sortedSetOf(min(pictures.lastIndex, 2), pictures.size / 2, max(0, pictures.size - 3)).map { pictures[it] }
    }

    /** How well some pictures match the likest ones among others. From 0 to 1, where 1 is the same. */
    private class Likeness(
        /** The same things in the same places. */
        val angle: Float,
        /** The same colours, wherever they are. */
        val colours: Float,
        /** The same without regard to how bright they are. */
        val tint: Float,
    ) {
        val sum = ANGLE_WEIGHT * angle + COLOURS_WEIGHT * colours + TINT_WEIGHT * tint
    }

    /** True when all the pictures are known with which the part can start. */
    fun knowsAll(starts: List<RecapSegment.Start>): Boolean =
        (near(starts) ?: return false).first().timeMs <= stretchToSee(starts).first + MAX_GAP_MS

    /**
     * The pictures with which the part can start, without a gap, or null when too few are known. The
     * first ones can be missing, as they are never loaded when the viewer jumps to a place behind
     * them, but not the ones shortly before a word that can be the first one of the part.
     */
    private fun near(starts: List<RecapSegment.Start>): List<PictureLook>? {
        val stretch = stretchToSee(starts)
        val near = looks.filter { it.timeMs in stretch }
        if (near.size < 2 || near.last().timeMs < stretch.last - MAX_GAP_MS) return null
        var first = near.lastIndex
        while (first > 0 && near[first].timeMs - near[first - 1].timeMs <= MAX_GAP_MS) first--
        return if (near[first].timeMs <= likelyFrom(starts) + MAX_GAP_MS) near.subList(first, near.size) else null
    }

    private fun shots(near: List<PictureLook>, cuts: List<Pair<Int, Float>>, starts: List<RecapSegment.Start>): List<Shot> {
        val edges = listOf(0 to 0f) + cuts + (near.size to 0f)
        return edges.zipWithNext { (first, cut), (end, _) ->
            val startMs = near[first].timeMs
            val pause = starts.filter { startMs in it.beforeEndMs - WORDS_SLACK_MS..it.firstWordMs + FIRST_WORD_SLACK_MS }
                .minByOrNull { max(0L, startMs - it.firstWordMs) }
            Shot(near.subList(first, end), cut, pause)
        }
    }

    /**
     * The first picture of a part that goes on until [untilMs] at least and can start in the pauses
     * [starts], or null when the pictures do not tell. [style] is how the previews of this video are
     * made, as far as it is known. [note] is told what was seen.
     */
    fun find(starts: List<RecapSegment.Start>, untilMs: Long, style: PreviewStyle? = null, note: (String) -> Unit = {}): Long? {
        val near = near(starts) ?: return null
        val cuts = cutsIn(near)
        withSign(near, cuts.map { it.first }, style)?.let { first ->
            note("a sign comes up with the shot at ${near[first].timeMs}")
            return near[first].timeMs
        }
        val shots = shots(near, cuts, starts)
        val firstMs = near.first().timeMs
        val alike = Alike(
            shots,
            scene = apart(looks.filter { it.timeMs in firstMs - SCENE_MS until firstMs }),
            preview = apart(looks.filter { it.timeMs in near.last().timeMs + 1..untilMs }),
            areBlinks = style == PreviewStyle.BLINKS,
        )
        val scores = shots.indices.map { first ->
            val pause = shots[first].pause
            if (pause == null || shots[first].cut == 0f) Float.NEGATIVE_INFINITY else {
                pause.fit + alike.fitOf(first) - unusualLead((pause.firstWordMs - shots[first].startMs) / 1_000f, style)
            }
        }
        val best = scores.indices.maxBy { scores[it] }.takeIf { scores[it] > Float.NEGATIVE_INFINITY }
        for ((i, shot) in shots.withIndex()) note(alike.describe(i, best ?: shots.size, scores[i]) + if (i == best) ", the first one" else "")
        return best?.let { shots[it].startMs }
    }

    /** The first picture of the shot with which a sign comes up, or null when there is none. [cuts] are those of all shots. */
    private fun withSign(near: List<PictureLook>, cuts: List<Int>, style: PreviewStyle?): Int? {
        for (sign in signs) firstWith(sign, near, cuts)?.let { return it }
        // Previews behind which the screen is black for long have none.
        if (style != PreviewStyle.BLINKS) return null
        for (first in cuts) {
            val startMs = near[first].timeMs
            val others = looks.filter { it.timeMs < startMs || it.timeMs > startMs + SIGN_IS_GONE_MS }
            signs.add(PreviewSign.comingUp(near, first, cuts, others) ?: continue)
            return first
        }
        return null
    }

    private fun firstWith(sign: PreviewSign, near: List<PictureLook>, cuts: List<Int>): Int? {
        var from = -1
        for ((i, look) in near.withIndex()) {
            if (!sign.isIn(look)) from = -1 else if (from < 0) from = i
            if (from < 0 || look.timeMs - near[from].timeMs < SIGN_STANDS_MS) continue
            // It takes a moment to slide in.
            val slidMs = near[from].timeMs - PreviewSign.SLIDES_IN_MS
            return cuts.lastOrNull { it <= from && near[it].timeMs > slidMs - PreviewSign.SLIDES_IN_MS } ?: near.indexOfFirst { it.timeMs >= slidMs }
        }
        return null
    }

    /** As a natural logarithm: how unlikely it is that a part starts [leadS] seconds before its first word. */
    private fun unusualLead(leadS: Float, style: PreviewStyle?): Float = when {
        leadS < 0f -> leadS * leadS / (2 * WORDS_OFF_S * WORDS_OFF_S)
        style == PreviewStyle.BLINKS -> leadS / USUAL_LEAD_WITH_BLINKS_S
        else -> leadS / USUAL_LEAD_S
    }

    /** How much the [shots] look like each other, like the [scene] before them and like the [preview] behind them. */
    private inner class Alike(
        private val shots: List<Shot>,
        scene: List<PictureLook>,
        preview: List<PictureLook>,
        private val areBlinks: Boolean,
    ) {
        /** What they are compared with, in order: the scene, then every shot, then the preview. */
        private val groups = listOf(scene) + shots.map { shot -> (apart(shot.pictures.drop(2)) + shot.shown).distinct() } + listOf(preview)

        /** For every shot and every picture it shows, the likest one in each group, in three ways. */
        private val likest: List<List<Array<FloatArray>>> = shots.mapIndexed { i, shot ->
            shot.shown.map { look -> Array(groups.size) { group -> if (group == i + 1) NOTHING else likest(look, groups[group]) } }
        }

        private fun likest(look: PictureLook, among: List<PictureLook>): FloatArray {
            val here = compared(look)
            val out = FloatArray(3)
            for (other in among) {
                val there = compared(other)
                out[0] = max(out[0], here.sameAngle(there))
                out[1] = max(out[1], here.colours.shared(there.colours))
                out[2] = max(out[2], here.tint.shared(there.tint))
            }
            return out
        }

        /** How much shot [i] looks like the [among] ones, or null when there are too few pictures to say. */
        private fun likeness(i: Int, among: IntRange): Likeness? {
            if (among.sumOf { if (it == i + 1) 0 else groups[it].size } < FEWEST_REFERENCES) return null
            fun mean(way: Int) = likest[i].map { picture -> among.maxOf { picture[it][way] } }.average().toFloat()
            return Likeness(mean(0), mean(1), mean(2))
        }

        private fun likeScene(i: Int, first: Int) = likeness(i, 0..first)

        private fun likePreview(i: Int, first: Int) = likeness(i, first + 1..shots.size + 1)

        /** As a natural logarithm: how well it fits that the part starts with shot [first]. */
        fun fitOf(first: Int): Float {
            var fit = 0f
            for (i in shots.indices) {
                val rather = sceneRatherThanPreview(shots[i], likeScene(i, first), likePreview(i, first))
                fit += if (i < first) rather else -rather
            }
            // Between two starts, every shot changes sides.
            return fit / 2
        }

        /** As a natural logarithm: how much likelier such a shot is in the scene than in the preview. */
        private fun sceneRatherThanPreview(shot: Shot, scene: Likeness?, preview: Likeness?): Float {
            if (scene == null || preview == null) return 0f
            var rather = scene.sum - preview.sum + LIKE_NEITHER
            // Those previews begin with looks at many places, which are like nothing else in them either.
            if (areBlinks) rather += UNLIKE_SCENE_WEIGHT * ((scene.sum - LIKE_SCENE).coerceIn(-MOST_UNLIKE, MOST_PER_SHOT) - rather)
            // A few pictures between two shots can be an effect that looks like nothing else.
            val weight = min(1f, (shot.endMs - shot.startMs) / SHORT_SHOT_MS)
            return rather.coerceIn(-MOST_PER_SHOT, MOST_PER_SHOT) * weight
        }

        fun describe(i: Int, first: Int, score: Float): String {
            fun Likeness?.show() = if (this == null) "-" else String.format(Locale.US, "%.2f %.2f %.2f", angle, colours, tint)
            return String.format(
                Locale.US, "shot %d-%d cut %.2f, like the scene %s, like the preview %s, %s", shots[i].startMs, shots[i].endMs, shots[i].cut,
                likeScene(i, first).show(), likePreview(i, first).show(), if (score.isInfinite()) "-" else String.format(Locale.US, "%.1f", score),
            )
        }
    }

    /** Those of [pictures] that are half a second or more apart. The ones in between show the same. */
    private fun apart(pictures: List<PictureLook>): List<PictureLook> {
        val out = ArrayList<PictureLook>()
        for (look in pictures) if (out.isEmpty() || look.timeMs - out.last().timeMs >= REFERENCE_EVERY_MS) out.add(look)
        return out
    }

    private fun compared(look: PictureLook) = compared.getOrPut(look.timeMs) { ComparedLook(look) }

    /**
     * Which of [near] start a new shot, and how clearly. When people or the camera move, much of
     * the picture changes, but its colours stay.
     */
    private fun cutsIn(near: List<PictureLook>): List<Pair<Int, Float>> {
        val changes = FloatArray(near.size)
        for (i in 1 until near.size) changes[i] = 1f - compared(near[i - 1]).colours.shared(compared(near[i]).colours)
        val cuts = ArrayList<Pair<Int, Float>>()
        for (i in 1 until near.size) {
            if (changes[i] < CLEAR_CHANGE) continue
            val around = (max(1, i - BESIDE)..min(near.size - 1, i + BESIDE)).filter { it != i }.map { changes[it] }.sorted()
            val usual = around[around.size / 2]
            if (changes[i] - 2 * usual >= CLEAR_CHANGE && difference(near[i - 1], near[i]) >= LEAST_DIFFERENCE) cuts.add(i to changes[i])
        }
        return cuts
    }

    private fun difference(a: PictureLook, b: PictureLook): Float {
        var brightness = 0
        var colour = 0
        for (i in 0 until PictureLook.BRIGHTNESS_FIELDS) brightness += abs((a.fields[i].toInt() and 0xFF) - (b.fields[i].toInt() and 0xFF))
        for (i in PictureLook.BRIGHTNESS_FIELDS until PictureLook.FIELDS) colour += abs((a.fields[i].toInt() and 0xFF) - (b.fields[i].toInt() and 0xFF))
        return brightness.toFloat() / PictureLook.BRIGHTNESS_FIELDS + 2f * colour / PictureLook.COLOUR_FIELDS
    }

    companion object {
        /** Where all the pictures should be known to find a start in one of the pauses [starts]. */
        fun stretchToSee(starts: List<RecapSegment.Start>): LongRange {
            val firstMs = starts.minOf { max(it.beforeEndMs, it.firstWordMs - LONGEST_LEAD_MS) }
            val lastMs = starts.maxOf { it.firstWordMs }
            return max(firstMs, lastMs - LONGEST_STRETCH_MS) - AROUND_MS..lastMs + BEHIND_MS
        }

        /** From when on the part is likely to start: long pauses are part of the scene, except for their end. */
        fun likelyFrom(starts: List<RecapSegment.Start>): Long =
            max(stretchToSee(starts).first, starts.minOf { max(it.beforeEndMs - AROUND_MS, it.firstWordMs - LIKELY_LEAD_MS) })

        /** How much of the scene before a pause it is compared with. */
        const val SCENE_MS = 100_000L

        /** The first word of a preview comes this soon after its first picture, on average. */
        private const val USUAL_LEAD_S = 1.8f
        private const val USUAL_LEAD_WITH_BLINKS_S = 8f

        /** The first word can also be heard before the first picture. */
        private const val WORDS_OFF_S = 0.4f

        private const val ANGLE_WEIGHT = 4f
        private const val COLOURS_WEIGHT = 10f
        private const val TINT_WEIGHT = 6f

        /** For a shot of something that is not seen anywhere else. Previews have more of those. */
        private const val LIKE_NEITHER = -0.4f
        private const val MOST_PER_SHOT = 5f

        /** Where scenes and previews of the seasons with blinks are equally likely, and what that is worth. */
        private const val LIKE_SCENE = 12.3f
        private const val MOST_UNLIKE = 2f
        private const val UNLIKE_SCENE_WEIGHT = 0.4f
        private const val SHORT_SHOT_MS = 500f

        /**
         * What is said in a preview does not always show in the words: some of it is only written on
         * the screen. Looking at more than this would take too long on a TV.
         */
        private const val LONGEST_LEAD_MS = 22_000L
        private const val LIKELY_LEAD_MS = 6_000L
        private const val LONGEST_STRETCH_MS = 30_000L
        private const val AROUND_MS = 1_000L

        /** The first pictures behind the first word are the ones that those before it look like. */
        private const val BEHIND_MS = 2_000L

        /** Pictures that no other needs are not looked at; there can be a few of them in a row. */
        private const val MAX_GAP_MS = 400L
        private const val WORDS_SLACK_MS = 300L
        private const val FIRST_WORD_SLACK_MS = 800L

        /** How long a sign has to be seen, and when it is gone again. */
        private const val SIGN_STANDS_MS = 500L
        private const val SIGN_IS_GONE_MS = 5_500L
        private const val REFERENCE_EVERY_MS = 480L
        private const val FEWEST_REFERENCES = 3

        /** A cut changes the colours of at least 0.14 more of the picture, and anything else 0.05. */
        private const val CLEAR_CHANGE = 0.1f
        private const val LEAST_DIFFERENCE = 9f
        private const val BESIDE = 7
        private val NOTHING = FloatArray(3)
    }
}

/** A look in the form in which it is quick to compare. */
private class ComparedLook(look: PictureLook) {
    private val brightness = FloatArray(PictureLook.BRIGHTNESS_FIELDS) { (look.fields[it].toInt() and 0xFF).toFloat() }

    /** The middle of the picture, without its mean and in units of its contrast. */
    private val middle: FloatArray by lazy(LazyThreadSafetyMode.NONE) {
        val mean = meanAt(MAX_ROWS, MAX_COLUMNS)
        val scale = scales[scales.size / 2]
        FloatArray(MIDDLE_ROWS * MIDDLE_COLUMNS) {
            (brightness[at(MAX_ROWS + it / MIDDLE_COLUMNS, MAX_COLUMNS + it % MIDDLE_COLUMNS)] - mean) * scale
        }
    }

    /** One divided by the contrast of what is in the middle when the camera has moved a little. */
    private val scales: FloatArray by lazy(LazyThreadSafetyMode.NONE) {
        FloatArray(ROW_SHIFTS * COLUMN_SHIFTS) { shift ->
            val top = shift / COLUMN_SHIFTS
            val left = shift % COLUMN_SHIFTS
            val mean = meanAt(top, left)
            var square = 0f
            for (row in top until top + MIDDLE_ROWS) for (column in left until left + MIDDLE_COLUMNS) {
                val apart = brightness[at(row, column)] - mean
                square += apart * apart
            }
            1f / (sqrt(square) + LEAST_CONTRAST)
        }
    }

    val colours: Mixture
    val tint: Mixture

    init {
        val bright = FloatArray(PictureLook.COLOUR_FIELDS) {
            val row = it / (PictureLook.COLUMNS / 2) * 2
            val column = it % (PictureLook.COLUMNS / 2) * 2
            (brightness[at(row, column)] + brightness[at(row, column + 1)] + brightness[at(row + 1, column)] + brightness[at(row + 1, column + 1)]) / 4
        }
        fun plane(from: Int) = FloatArray(PictureLook.COLOUR_FIELDS) { (look.fields[from + it].toInt() and 0xFF).toFloat() }
        val blue = plane(PictureLook.BRIGHTNESS_FIELDS)
        val red = plane(PictureLook.BRIGHTNESS_FIELDS + PictureLook.COLOUR_FIELDS)
        colours = Mixture(bright to 32f, blue to 7f, red to 7f)
        tint = Mixture(blue to 4f, red to 4f)
    }

    /** How much the two pictures are shot from the same place; the camera may have moved a little. */
    fun sameAngle(other: ComparedLook): Float {
        var best = -1f
        for (top in 0 until ROW_SHIFTS) for (left in 0 until COLUMN_SHIFTS) {
            var sum = 0f
            var here = 0
            for (row in 0 until MIDDLE_ROWS) {
                val there = at(top + row, left)
                for (column in 0 until MIDDLE_COLUMNS) sum += middle[here++] * other.brightness[there + column]
            }
            best = max(best, sum * other.scales[top * COLUMN_SHIFTS + left])
        }
        return best
    }

    private fun meanAt(top: Int, left: Int): Float {
        var sum = 0f
        for (row in top until top + MIDDLE_ROWS) for (column in left until left + MIDDLE_COLUMNS) sum += brightness[at(row, column)]
        return sum / (MIDDLE_ROWS * MIDDLE_COLUMNS)
    }

    private fun at(row: Int, column: Int) = row * PictureLook.COLUMNS + column

    private companion object {
        const val MAX_ROWS = 2
        const val MAX_COLUMNS = 3
        const val ROW_SHIFTS = 2 * MAX_ROWS + 1
        const val COLUMN_SHIFTS = 2 * MAX_COLUMNS + 1
        const val MIDDLE_ROWS = PictureLook.ROWS - 2 * MAX_ROWS
        const val MIDDLE_COLUMNS = PictureLook.COLUMNS - 2 * MAX_COLUMNS

        /** Keeps a grey wall from looking like any other grey wall. */
        const val LEAST_CONTRAST = 40f
    }
}

/**
 * How much of a picture has which colour. Each number of [planes] is taken in steps of the size
 * that comes with it, and what lies between two steps counts for both of them, in part.
 */
private class Mixture(vararg planes: Pair<FloatArray, Float>) {
    private val colours: IntArray
    private val shares: IntArray

    init {
        val fields = planes[0].first.size
        val corners = 1 shl planes.size
        // The colour in the upper half and its share in the lower one, so that sorting puts the
        // same colours together.
        val parts = LongArray(fields * corners)
        for (field in 0 until fields) for (corner in 0 until corners) {
            var colour = 0
            var share = WHOLE.toFloat() / fields
            for (number in planes.indices) {
                val value = planes[number].first[field] / planes[number].second
                val above = corner shr number and 1
                val rest = value - value.toInt()
                colour = colour * STEPS + value.toInt() + above
                share *= if (above == 1) rest else 1f - rest
            }
            parts[field * corners + corner] = (colour.toLong() shl 32) + share.toLong()
        }
        parts.sort()
        val colours = IntArray(parts.size)
        val shares = IntArray(parts.size)
        var count = 0
        for (part in parts) {
            val colour = (part shr 32).toInt()
            val share = part.toInt()
            if (share == 0) continue
            if (count == 0 || colours[count - 1] != colour) colours[count++] = colour
            shares[count - 1] += share
        }
        this.colours = colours.copyOf(count)
        this.shares = shares.copyOf(count)
    }

    /** From 0 to 1: how much of the two pictures can be put together from the same colours. */
    fun shared(other: Mixture): Float {
        var here = 0
        var there = 0
        var sum = 0
        while (here < colours.size && there < other.colours.size) {
            val colour = colours[here]
            val otherColour = other.colours[there]
            if (colour == otherColour) sum += min(shares[here], other.shares[there])
            if (colour <= otherColour) here++
            if (otherColour <= colour) there++
        }
        return sum.toFloat() / WHOLE
    }

    private companion object {
        const val STEPS = 128
        const val WHOLE = 1 shl 24
    }
}
