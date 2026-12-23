package com.nuvio.tv.core.recap

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Learns the [PreviewSign] of a show from its previews.
 *
 * Where nearly all of them start can be told without a sign, see [StartFinder]. When the same box
 * comes up in the same way with the first shot of two of them, it is their sign, and tells for
 * certain where the others start. A box that is like the first one but has other letters is not the
 * same: the names of people look like that.
 *
 * Tried out on 22 previews in six episodes of four seasons, with any two shots in place of the first
 * ones: it found the sign of the season each time, and never anything else.
 */
internal class SignLearner {
    private class Start(val looks: List<PictureLook>, val timeMs: Long) {
        /** While a sign stands: the mean of each field, and how far it goes from that. */
        val mean = FloatArray(PictureLook.FIELDS)
        val spread = FloatArray(PictureLook.FIELDS)

        /** False when too few pictures show the first shot. */
        val isSeen: Boolean

        init {
            val standing = looks.filter { it.timeMs - timeMs in STANDS_FROM_MS..STANDS_TO_MS }
            isSeen = standing.size >= FEWEST_PICTURES
            if (isSeen) for (field in mean.indices) {
                val numbers = standing.map { it.fields[field].toInt() and 0xFF }
                mean[field] = numbers.average().toFloat()
                spread[field] = max(numbers.max() - mean[field], mean[field] - numbers.min())
            }
        }
    }

    private val starts = ArrayList<Start>()

    /**
     * The sign that comes up with the preview at [startMs] and with an earlier one, or null when there is
     * none. [looks] are of all the pictures around the start, and of some before them.
     */
    fun learnFrom(looks: List<PictureLook>, startMs: Long): PreviewSign? {
        // The same preview can be told of twice.
        if (starts.any { abs(it.timeMs - startMs) < PREVIEWS_APART_MS }) return null
        val start = Start(looks.filter { it.timeMs in startMs - BEFORE_MS..startMs + BEHIND_MS }, startMs)
        if (!start.isSeen) return null
        val sign = starts.firstNotNullOfOrNull { signOf(start, it) }
        starts.add(start)
        return sign
    }

    private fun signOf(a: Start, b: Start): PreviewSign? {
        val box = boxIn(a, b) ?: return null
        val upA = upWith(box, a) ?: return null
        val upB = upWith(box, b) ?: return null
        val isAlike = abs(upA.fromMs - upB.fromMs) <= OPENING_OFF_MS &&
            (upA.untilMs - upB.untilMs <= STANDING_OFF_MS || !upB.isWhole) && (upB.untilMs - upA.untilMs <= STANDING_OFF_MS || !upA.isWhole)
        if (!isAlike) return null
        val untilMs = max(upA.untilMs, upB.untilMs) + FLICKERS_MS
        return box(
            a, b, box.row, box.column, box.brightness.size, min(upA.fromMs, upB.fromMs)..max(upA.fromMs, upB.fromMs),
            standsUntilMs = if (upA.isWhole || upB.isWhole) untilMs else max(untilMs, USUAL_STAND_MS),
        )
    }

    /** The longest row of fields that have the same numbers in both, all of them in a strong colour. */
    private fun boxIn(a: Start, b: Start): PreviewSign? {
        var best: PreviewSign? = null
        var most = 0f
        for (row in PictureLook.ROWS / 2 until PictureLook.ROWS) {
            var column = 0
            while (column < PictureLook.COLUMNS) {
                val from = column
                while (column < PictureLook.COLUMNS && isSame(a, b, row, column)) column++
                val fields = (from until column).map { row * PictureLook.COLUMNS + it }
                // What is behind the edge of a box can be alike by chance, but not as much.
                val alike = fields.size - (fields.map { abs(a.mean[it] - b.mean[it]) }.average().toFloat())
                if (fields.size >= FEWEST_FIELDS && alike > most) {
                    val box = box(a, b, row, from, fields.size)
                    if (box.blue.size >= FEWEST_COLOURS && isStrong(box)) {
                        best = box
                        most = alike
                    }
                }
                column++
            }
        }
        return best
    }

    private fun isSame(a: Start, b: Start, row: Int, column: Int): Boolean {
        fun isSame(field: Int, mostOff: Float, mostSpread: Float) =
            abs(a.mean[field] - b.mean[field]) <= mostOff && max(a.spread[field], b.spread[field]) <= mostSpread
        val blue = PictureLook.BRIGHTNESS_FIELDS + row / 2 * PictureLook.COLUMNS / 2 + column / 2
        return isSame(row * PictureLook.COLUMNS + column, BRIGHTNESS_OFF, BRIGHTNESS_SPREAD) &&
            isSame(blue, COLOUR_OFF, COLOUR_SPREAD) && isSame(blue + PictureLook.COLOUR_FIELDS, COLOUR_OFF, COLOUR_SPREAD)
    }

    /** With the means of both, and of the colours only the fields that are all in the box. */
    private fun box(a: Start, b: Start, row: Int, column: Int, fields: Int, opensInMs: LongRange = 0L..0L, standsUntilMs: Long = 0): PreviewSign {
        fun numbers(from: Int, count: Int) = IntArray(max(0, count)) { ((a.mean[from + it] + b.mean[from + it]) / 2 + 0.5f).toInt() }
        val colourColumn = (column + 1) / 2
        val colours = (column + fields) / 2 - colourColumn
        val blue = PictureLook.BRIGHTNESS_FIELDS + row / 2 * PictureLook.COLUMNS / 2 + colourColumn
        return PreviewSign(
            row, column, numbers(row * PictureLook.COLUMNS + column, fields),
            colourColumn, numbers(blue, colours), numbers(blue + PictureLook.COLOUR_FIELDS, colours), opensInMs, standsUntilMs,
        )
    }

    /** Walls and skies are hardly ever this far from grey. */
    private fun isStrong(sign: PreviewSign): Boolean =
        (sign.blue + sign.red).sumOf { abs(it - GREY) } >= STRONG * sign.blue.size

    /** From when to when a box is there, in milliseconds after the first picture. */
    private class Up(val fromMs: Long, val untilMs: Long, /** False when no more pictures are known. */ val isWhole: Boolean)

    /** When the [box] is there, or null when it is not like a sign: that comes up shortly after the first picture, and only there. */
    private fun upWith(box: PreviewSign, start: Start): Up? {
        val seen = start.looks.filter { box.isIn(it) }.map { it.timeMs - start.timeMs }
        val fromMs = seen.firstOrNull { it >= 0 }?.takeIf { it in SHORTEST_OPENING_MS..LONGEST_OPENING_MS } ?: return null
        var untilMs = fromMs
        for (ageMs in seen) if (ageMs in untilMs..untilMs + FLICKERS_MS) untilMs = ageMs
        // It goes a little at a time, so it can look like itself again for a picture.
        val elsewhere = seen.count { it !in fromMs..untilMs + GOING_MS }
        if (untilMs - fromMs < SHORTEST_STAND_MS || elsewhere > 1) return null
        return Up(fromMs, untilMs, isWhole = start.looks.last().timeMs - start.timeMs > untilMs + FLICKERS_MS)
    }

    private companion object {
        /** When a sign is complete, and has not begun to go. */
        const val STANDS_FROM_MS = 1_000L
        const val STANDS_TO_MS = 1_750L
        const val FEWEST_PICTURES = 6

        /** Which pictures are kept. */
        const val PREVIEWS_APART_MS = 60_000L
        const val BEFORE_MS = 100_000L
        const val BEHIND_MS = 5_000L

        /** The same sign differs by one or two from preview to preview, as what is behind it shines through. */
        const val BRIGHTNESS_OFF = 6f
        const val BRIGHTNESS_SPREAD = 12f
        const val COLOUR_OFF = 4f
        const val COLOUR_SPREAD = 6f
        const val FEWEST_FIELDS = 6
        const val FEWEST_COLOURS = 2
        const val GREY = 128
        const val STRONG = 30

        const val SHORTEST_OPENING_MS = 150L
        const val LONGEST_OPENING_MS = 1_100L
        const val SHORTEST_STAND_MS = 900L
        const val FLICKERS_MS = 300L
        const val GOING_MS = 1_000L

        /** The ones that were seen stood until 2.0 to 3.5 seconds after the first picture. */
        const val USUAL_STAND_MS = 4_000L
        const val OPENING_OFF_MS = 600L
        const val STANDING_OFF_MS = 600L
    }
}
