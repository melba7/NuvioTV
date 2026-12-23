package com.nuvio.tv.core.recap

import kotlin.math.abs
import kotlin.math.min

/**
 * The sign with which every preview of some seasons begins. It says that something is coming up,
 * slides in with the first picture and stands still for about three seconds, while the shots behind
 * it change. So it tells the start to the picture, however long it takes until somebody talks.
 *
 * It is known by some [fields] of a [PictureLook], and by the [values] they have where it stands.
 */
internal class PreviewSign(private val fields: IntArray, private val values: IntArray) {

    fun isIn(look: PictureLook): Boolean {
        var off = 0
        for (i in fields.indices) off += abs(look.at(fields[i]) - values[i])
        return off <= MOST_OFF * fields.size
    }

    companion object {
        /**
         * An orange box at the bottom left, from 0.11 to 0.375 of the width and from 0.79 to 0.89 of the
         * height. These numbers were the same, give or take one, in seven previews of two episodes.
         */
        val ORANGE = PreviewSign(
            fields = IntArray(8) { brightness(15, 4 + it) } + IntArray(4) { blue(7, 2 + it) } + IntArray(4) { red(7, 2 + it) },
            values = intArrayOf(158, 164, 164, 169, 151, 167, 146, 139, 79, 78, 78, 69, 165, 166, 166, 176),
        )

        /**
         * The sign that comes up in the shot which starts with picture [first] of [near], or null when
         * there is none. [cuts] are the first pictures of all shots. It is taken for a sign when some
         * part of the picture was not there before that shot, stands still over the next cut, and is in
         * none of the [others], which are shown well before or after it.
         */
        fun comingUp(near: List<PictureLook>, first: Int, cuts: List<Int>, others: List<PictureLook>): PreviewSign? {
            val startMs = near[first].timeMs
            val shown = near.filter { it.timeMs in startMs + SLIDES_IN_MS..startMs + STANDS_FOR_MS }
            if (first < 2 || shown.isEmpty() || shown.last().timeMs - shown.first().timeMs < SEEN_FOR_MS) return null
            if (cuts.none { near[it].timeMs > shown.first().timeMs && near[it].timeMs < shown.last().timeMs }) return null

            val middle = IntArray(PictureLook.FIELDS)
            val stands = BooleanArray(PictureLook.FIELDS) { field ->
                val low = shown.minOf { it.at(field) }
                val high = shown.maxOf { it.at(field) }
                middle[field] = (low + high) / 2
                val change = min(abs(middle[field] - near[first - 1].at(field)), abs(middle[field] - near[first - 2].at(field)))
                val isColour = field >= PictureLook.BRIGHTNESS_FIELDS
                high - low <= (if (isColour) STILL_COLOUR else STILL_BRIGHTNESS) && change >= (if (isColour) NEW_COLOUR else NEW_BRIGHTNESS)
            }
            var best = emptyList<Int>()
            for (row in 0..PictureLook.ROWS - ROWS) for (column in 0..PictureLook.COLUMNS - COLUMNS) {
                val bright = ArrayList<Int>()
                for (r in row until row + ROWS) for (c in column until column + COLUMNS) brightness(r, c).let { if (stands[it]) bright += it }
                if (bright.size < FEWEST_BRIGHTNESS) continue
                val coloured = ArrayList<Int>()
                for (r in row / 2..(row + ROWS - 1) / 2) for (c in column / 2..(column + COLUMNS - 1) / 2) {
                    blue(r, c).let { if (stands[it]) coloured += it }
                    red(r, c).let { if (stands[it]) coloured += it }
                }
                if (coloured.size >= FEWEST_COLOUR && bright.size + coloured.size > best.size) best = bright + coloured
            }
            if (best.isEmpty()) return null
            val sign = PreviewSign(best.toIntArray(), IntArray(best.size) { middle[best[it]] })
            return sign.takeIf { others.none(sign::isIn) }
        }

        private fun brightness(row: Int, column: Int) = row * PictureLook.COLUMNS + column
        private fun blue(row: Int, column: Int) = PictureLook.BRIGHTNESS_FIELDS + row * PictureLook.COLUMNS / 2 + column
        private fun red(row: Int, column: Int) = blue(row, column) + PictureLook.COLOUR_FIELDS

        /** How far the numbers of a picture can be from those of the sign, on average. Without it they were at least 10 off. */
        private const val MOST_OFF = 6

        /** It needs 0.3 seconds to slide in, and slides out again after 2.8 to 3.5 seconds. */
        const val SLIDES_IN_MS = 400L
        private const val STANDS_FOR_MS = 2_700L
        private const val SEEN_FOR_MS = 1_000L

        /** The size of the part of the picture in which one is looked for. */
        private const val ROWS = 2
        private const val COLUMNS = 8
        private const val STILL_BRIGHTNESS = 10
        private const val STILL_COLOUR = 8
        private const val NEW_BRIGHTNESS = 12
        private const val NEW_COLOUR = 6
        private const val FEWEST_BRIGHTNESS = 8
        private const val FEWEST_COLOUR = 7
    }
}
