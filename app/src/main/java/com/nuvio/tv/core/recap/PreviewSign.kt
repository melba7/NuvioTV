package com.nuvio.tv.core.recap

import kotlin.math.abs
import kotlin.math.min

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
    /** How the brightness changes from [FADES_FROM_MS] on, in steps of [FADE_STEP_MS], when it does. */
    private val fading: List<IntArray> = emptyList(),
) {
    fun isIn(look: PictureLook): Boolean =
        hasColours(look) && off(look, BRIGHTNESS_AT + column, brightness) <= MOST_BRIGHTNESS_OFF * brightness.size

    private fun hasColours(look: PictureLook): Boolean =
        off(look, BLUE_AT + colourColumn, blue) + off(look, RED_AT + colourColumn, red) <= MOST_COLOUR_OFF * (blue.size + red.size)

    private fun off(look: PictureLook, at: Int, numbers: IntArray): Int {
        var off = 0
        for (i in numbers.indices) off += abs((look.fields[at + i].toInt() and 0xFF) - numbers[i])
        return off
    }

    /** When the preview can have begun that this picture is from, or null when the sign is not in it. */
    private fun startSeenIn(look: PictureLook): LongRange? {
        if (fading.isEmpty()) return if (isIn(look)) look.timeMs - STANDS_UNTIL_MS..look.timeMs - openingMs + SLACK_MS else null
        val startMs = look.timeMs - (ageIn(look) ?: return null)
        return startMs - TOLD_LATE_MS..startMs + TOLD_EARLY_MS
    }

    /** How long the preview has been on in this picture, by how much the sign has faded. */
    private fun ageIn(look: PictureLook): Long? {
        if (!hasColours(look)) return null
        var best = -1
        var least = Int.MAX_VALUE
        val now = IntArray(brightness.size)
        for (step in 0..(fading.size - 1) * STEPS_BETWEEN) {
            val before = fading[step / STEPS_BETWEEN]
            val after = fading[min(step / STEPS_BETWEEN + 1, fading.size - 1)]
            for (i in now.indices) now[i] = before[i] + (after[i] - before[i]) * (step % STEPS_BETWEEN) / STEPS_BETWEEN
            val off = off(look, BRIGHTNESS_AT + column, now)
            if (off < least) {
                least = off
                best = step
            }
        }
        return if (least <= MOST_FADED_OFF * brightness.size) FADES_FROM_MS + best * FADE_STEP_MS / STEPS_BETWEEN else null
    }

    companion object {
        /**
         * The ones that have been seen so far. The numbers of the first were the same in all seven
         * previews of two episodes, give or take one. The second gets a little darker while it stands,
         * and did so in the same way in fourteen previews of two episodes.
         */
        val KNOWN = listOf(
            PreviewSign(4, intArrayOf(158, 164, 164, 169, 151, 167, 146, 139), 2, intArrayOf(79, 78, 78, 69), intArrayOf(165, 166, 166, 176), openingMs = 300),
            PreviewSign(
                3, intArrayOf(175, 182, 189, 193, 187, 203, 194, 185), 1, intArrayOf(101, 98, 94, 81), intArrayOf(150, 151, 151, 152), openingMs = 500,
                fading = listOf(
                    intArrayOf(179, 188, 195, 201, 197, 208, 197, 186),
                    intArrayOf(179, 187, 195, 201, 197, 208, 197, 186),
                    intArrayOf(177, 186, 194, 199, 195, 208, 197, 186),
                    intArrayOf(176, 184, 192, 197, 193, 207, 197, 186),
                    intArrayOf(174, 183, 190, 195, 190, 206, 197, 186),
                    intArrayOf(174, 181, 189, 193, 187, 204, 197, 186),
                    intArrayOf(173, 180, 187, 191, 184, 202, 196, 186),
                    intArrayOf(173, 179, 186, 190, 181, 200, 194, 185),
                    intArrayOf(173, 179, 185, 188, 179, 198, 191, 184),
                    intArrayOf(173, 179, 184, 187, 177, 196, 188, 182),
                    intArrayOf(173, 179, 183, 186, 174, 195, 184, 178),
                    intArrayOf(173, 179, 183, 185, 173, 193, 181, 173),
                ),
            ),
        )

        /**
         * Which of the pictures [near] is the first of a shot that a sign comes up with, or null when none
         * is. [cuts] are the first pictures of all shots.
         */
        fun firstWithOne(near: List<PictureLook>, cuts: List<Int>): Int? = KNOWN.firstNotNullOfOrNull { sign -> firstWith(sign, near, cuts) }

        /** When the preview can have begun that this picture is from, or null when there is no sign in it. */
        fun startSeenIn(look: PictureLook): LongRange? = KNOWN.firstNotNullOfOrNull { it.startSeenIn(look) }

        private fun firstWith(sign: PreviewSign, near: List<PictureLook>, cuts: List<Int>): Int? {
            var from = -1
            var lastMs = 0L
            for ((i, look) in near.withIndex()) {
                if (!sign.isIn(look)) continue
                // What is behind the box shines through a little, which can be too much in a picture or two.
                if (from < 0 || look.timeMs - lastMs > FLICKERS_MS) from = i
                lastMs = look.timeMs
                val seenMs = near[from].timeMs
                if (look.timeMs - seenMs < STANDS_MS) continue
                val firstMs = seenMs - sign.openingMs
                return cuts.filter { seenMs - near[it].timeMs in SHORTEST_OPENING_MS..LONGEST_OPENING_MS }.minByOrNull { abs(near[it].timeMs - firstMs) }
                    ?: near.indexOfFirst { it.timeMs >= firstMs }
            }
            return null
        }

        private const val BRIGHTNESS_AT = 15 * PictureLook.COLUMNS
        private const val BLUE_AT = PictureLook.BRIGHTNESS_FIELDS + 7 * PictureLook.COLUMNS / 2
        private const val RED_AT = BLUE_AT + PictureLook.COLOUR_FIELDS

        /**
         * How far the numbers of a picture can be from those of a sign, on average. The names of people
         * stand in the same kind of box at the same place, but with other letters, which makes the
         * brightness differ by 20. Nothing else came closer than 10 in both.
         */
        private const val MOST_BRIGHTNESS_OFF = 8
        private const val MOST_COLOUR_OFF = 6

        /** How far the numbers can be from those of a sign that fades, at the time that fits best. */
        private const val MOST_FADED_OFF = 4
        private const val FADES_FROM_MS = 625L
        private const val FADE_STEP_MS = 125L
        private const val STEPS_BETWEEN = 5

        /** What one picture with a sign that fades told was up to 0.17 seconds late and 0.25 early. */
        const val TOLD_LATE_MS = 200L
        const val TOLD_EARLY_MS = 300L

        /** One that does not fade was last seen 3.4 seconds after the first picture. */
        private const val STANDS_UNTIL_MS = 3_500L
        private const val SLACK_MS = 50L

        private const val SHORTEST_OPENING_MS = 100L
        private const val LONGEST_OPENING_MS = 900L
        private const val STANDS_MS = 500L
        private const val FLICKERS_MS = 300L
    }
}
