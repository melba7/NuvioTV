package com.nuvio.tv.core.recap

import kotlin.math.abs

/**
 * The sign with which every preview begins. It says that something is coming up, opens with the
 * first picture and then stands still for a second and a half or more, while the shots behind it
 * change. So it tells the start to the picture, however long it takes until somebody talks.
 *
 * It is a box in a strong colour at the bottom left, which goes by the season. In a [PictureLook]
 * it fills some fields of the 16th row of the brightness and of the 8th row of the colours.
 */
internal class PreviewSign private constructor(
    /** The first field of the brightness that shows nothing but the box, and the numbers from there on. */
    private val column: Int,
    private val brightness: IntArray,
    /** The same for the colours. */
    private val colourColumn: Int,
    private val blue: IntArray,
    private val red: IntArray,
    /** How long it takes from the first picture of the preview until the box is as it should be. */
    private val openingMs: Long,
) {
    fun isIn(look: PictureLook): Boolean =
        off(look, BRIGHTNESS_AT + column, brightness) <= MOST_BRIGHTNESS_OFF * brightness.size &&
            off(look, BLUE_AT + colourColumn, blue) + off(look, RED_AT + colourColumn, red) <= MOST_COLOUR_OFF * (blue.size + red.size)

    private fun off(look: PictureLook, at: Int, numbers: IntArray): Int {
        var off = 0
        for (i in numbers.indices) off += abs((look.fields[at + i].toInt() and 0xFF) - numbers[i])
        return off
    }

    companion object {
        /**
         * The ones that have been seen so far. The numbers of the first were the same in all seven
         * previews of two episodes, give or take one. The second gets a little darker while it stands,
         * by 5 in each direction, and was the same in ten previews of two episodes.
         */
        val KNOWN = listOf(
            PreviewSign(4, intArrayOf(158, 164, 164, 169, 151, 167, 146, 139), 2, intArrayOf(79, 78, 78, 69), intArrayOf(165, 166, 166, 176), openingMs = 350),
            PreviewSign(3, intArrayOf(175, 182, 189, 193, 187, 203, 194, 185), 1, intArrayOf(101, 98, 94, 81), intArrayOf(150, 151, 151, 152), openingMs = 540),
        )

        /**
         * Which of the pictures [near] is the first of a shot that a sign comes up with, or null when none
         * is. [cuts] are the first pictures of all shots.
         */
        fun firstWithOne(near: List<PictureLook>, cuts: List<Int>): Int? = KNOWN.firstNotNullOfOrNull { sign -> firstWith(sign, near, cuts) }

        private fun firstWith(sign: PreviewSign, near: List<PictureLook>, cuts: List<Int>): Int? {
            var from = -1
            for ((i, look) in near.withIndex()) {
                if (!sign.isIn(look)) from = -1 else if (from < 0) from = i
                if (from < 0 || look.timeMs - near[from].timeMs < STANDS_MS) continue
                val firstMs = near[from].timeMs - sign.openingMs
                return cuts.filter { it <= from && abs(near[it].timeMs - firstMs) <= OPENING_OFF_MS }.minByOrNull { abs(near[it].timeMs - firstMs) }
                    ?: near.indexOfFirst { it.timeMs >= firstMs }
            }
            return null
        }

        private const val BRIGHTNESS_AT = 15 * PictureLook.COLUMNS
        private const val BLUE_AT = PictureLook.BRIGHTNESS_FIELDS + 7 * PictureLook.COLUMNS / 2
        private const val RED_AT = BLUE_AT + PictureLook.COLOUR_FIELDS

        /**
         * How far the numbers of a picture can be from those of a sign, on average. The names of people
         * stand in the same kind of box at the same place, but with other letters and often a shorter one.
         */
        private const val MOST_BRIGHTNESS_OFF = 6
        private const val MOST_COLOUR_OFF = 5

        private const val OPENING_OFF_MS = 250L
        private const val STANDS_MS = 500L
    }
}
