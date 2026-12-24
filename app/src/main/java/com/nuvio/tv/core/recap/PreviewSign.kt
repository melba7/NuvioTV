package com.nuvio.tv.core.recap

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The sign with which every preview begins. It says that something is coming up, opens with the
 * first picture and then stands still for a second and a half or more, while the shots behind it
 * change. So it tells the start to the picture, however long it takes until somebody talks.
 *
 * It is a box in a strong colour at the bottom left, which goes by the show and the season. In a
 * [PictureLook] it fills some fields next to each other.
 */
internal class PreviewSign(
    /** One of the rows of the brightness, counted from 0. There are half as many of the colours. */
    val row: Int,
    /** The first field of the brightness that shows nothing but the box, and the numbers from there on. */
    val column: Int,
    val brightness: IntArray,
    /** The same for the colours. */
    val colourColumn: Int,
    val blue: IntArray,
    val red: IntArray,
    /** How long it can take from the first picture of the preview until the box is as it should be. */
    val opensInMs: LongRange,
    /** How long after the first picture it can still be there. */
    val standsUntilMs: Long,
    /** How the brightness changes from [FADES_FROM_MS] on, in steps of [FADE_STEP_MS], when it does. */
    private val fading: List<IntArray> = emptyList(),
    /** How far the brightness of a picture can be from [brightness], on average. */
    private val mostBrightnessOff: Int = MOST_BRIGHTNESS_OFF,
) {
    private val brightnessAt = row * PictureLook.COLUMNS + column
    private val blueAt = PictureLook.BRIGHTNESS_FIELDS + row / 2 * PictureLook.COLUMNS / 2 + colourColumn
    private val redAt = blueAt + PictureLook.COLOUR_FIELDS

    fun isIn(look: PictureLook): Boolean =
        hasColours(look) && off(look, brightnessAt, brightness) <= mostBrightnessOff * brightness.size

    private fun hasColours(look: PictureLook): Boolean =
        off(look, blueAt, blue) + off(look, redAt, red) <= MOST_COLOUR_OFF * (blue.size + red.size)

    private fun off(look: PictureLook, at: Int, numbers: IntArray): Int {
        var off = 0
        for (i in numbers.indices) off += abs((look.fields[at + i].toInt() and 0xFF) - numbers[i])
        return off
    }

    /**
     * When the preview can have begun that picture number [i] of the [looks] is from, or null when the sign is not in
     * it. The last one before it without the sign tells something as well: there it had not come up yet.
     */
    fun startSeenIn(looks: List<PictureLook>, i: Int): LongRange? {
        val within = startSeenIn(looks[i]) ?: return null
        var before = i - 1
        // It can be missing in a picture or two in between, too.
        while (before >= 0 && looks[i].timeMs - looks[before].timeMs < FLICKERS_MS && isMissingIn(looks[before])) before--
        if (before < 0 || !isMissingIn(looks[before])) return within
        val fromMs = max(within.first, looks[before].timeMs - opensInMs.last - UNNOTICED_MS)
        return if (fromMs <= within.last) fromMs..within.last else within
    }

    /** Not only too far off to tell the time by it. */
    private fun isMissingIn(look: PictureLook): Boolean = !isIn(look) && startSeenIn(look) == null

    /** When the preview can have begun that this picture is from, or null when the sign is not in it. */
    fun startSeenIn(look: PictureLook): LongRange? {
        if (fading.isEmpty()) return if (isIn(look)) look.timeMs - standsUntilMs..look.timeMs - opensInMs.first + SLACK_MS else null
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
            val off = off(look, brightnessAt, now)
            if (off < least) {
                least = off
                best = step
            }
        }
        return if (least <= MOST_FADED_OFF * brightness.size) FADES_FROM_MS + best * FADE_STEP_MS / STEPS_BETWEEN else null
    }

    /**
     * Which of the pictures [near] is the first of the shot that this sign comes up with, or null when it
     * does not. [cuts] are the first pictures of all shots.
     */
    fun firstWith(near: List<PictureLook>, cuts: List<Int>): Int? {
        val openingMs = (opensInMs.first + opensInMs.last) / 2
        val possibleMs = max(SHORTEST_OPENING_MS, opensInMs.first - OPENING_OFF_MS)..opensInMs.last + OPENING_OFF_MS
        var from = -1
        var lastMs = 0L
        for ((i, look) in near.withIndex()) {
            if (!isIn(look)) continue
            // What is behind the box shines through a little, which can be too much in a picture or two.
            if (from < 0 || look.timeMs - lastMs > FLICKERS_MS) from = i
            lastMs = look.timeMs
            val seenMs = near[from].timeMs
            if (look.timeMs - seenMs < STANDS_MS) continue
            val firstMs = seenMs - openingMs
            return cuts.filter { seenMs - near[it].timeMs in possibleMs }.minByOrNull { abs(near[it].timeMs - firstMs) }
                ?: near.indexOfFirst { it.timeMs >= firstMs }
        }
        return null
    }

    /** Without the way it fades, which is only known of some that the app comes with. */
    fun encode(): String =
        listOf(listOf(row, column, colourColumn, opensInMs.first, opensInMs.last, standsUntilMs), brightness.toList(), blue.toList(), red.toList())
            .joinToString(PARTS) { it.joinToString(NUMBERS) }

    companion object {
        private const val PARTS = ";"
        private const val NUMBERS = ","

        /** Null when [encoded] is not from [encode]. */
        fun decode(encoded: String): PreviewSign? {
            val parts = encoded.split(PARTS).map { part -> part.split(NUMBERS).map { it.toIntOrNull() ?: return null } }
            if (parts.size != 4 || parts[0].size != 6) return null
            val (row, column, colourColumn) = parts[0]
            val (opensFromMs, opensUntilMs, standsUntilMs) = parts[0].drop(3).map { it.toLong() }
            val (brightness, blue, red) = parts.drop(1).map { it.toIntArray() }
            val isInside = row in 0 until PictureLook.ROWS && column >= 0 && column + brightness.size <= PictureLook.COLUMNS &&
                colourColumn >= 0 && colourColumn + blue.size <= PictureLook.COLUMNS / 2 && red.size == blue.size
            return if (isInside) PreviewSign(row, column, brightness, colourColumn, blue, red, opensFromMs..opensUntilMs, standsUntilMs) else null
        }

        /** The ones that have been seen so far, so that nothing has to be learned to know them. */
        val KNOWN = listOf(
            // Orange. The numbers were the same in all seven previews of two episodes, give or take one.
            PreviewSign(
                15, 4, intArrayOf(158, 164, 164, 169, 151, 167, 146, 139), 2, intArrayOf(79, 78, 78, 69), intArrayOf(165, 166, 166, 176),
                opensInMs = 300L..300L, standsUntilMs = 3_500,
            ),
            // Red. It can come up half a second behind the first picture.
            PreviewSign(
                15, 3, intArrayOf(98, 127, 143, 125, 124, 104, 133, 114, 97), 2, intArrayOf(120, 116, 110, 106), intArrayOf(189, 190, 198, 220),
                opensInMs = 450L..1_000L, standsUntilMs = 4_000,
            ),
            // Blue. It gets darker very slowly.
            PreviewSign(
                15, 3, intArrayOf(105, 130, 171, 145, 119, 171, 122), 2, intArrayOf(139, 155, 157), intArrayOf(114, 100, 95),
                opensInMs = 550L..600L, standsUntilMs = 3_500,
            ),
            // Crimson, a bit higher up and smaller. Its letters hardly stand out, so the numbers have to be closer.
            PreviewSign(
                14, 3, intArrayOf(80, 78, 99, 106, 91, 78, 84), 2, intArrayOf(127, 126, 126), intArrayOf(147, 161, 159),
                opensInMs = 500L..650L, standsUntilMs = 2_300, mostBrightnessOff = 5,
            ),
            // Orange to yellow. It gets a little darker while it stands, and did so in the same way in fourteen
            // previews of two episodes.
            PreviewSign(
                15, 3, intArrayOf(175, 182, 189, 193, 187, 203, 194, 185), 1, intArrayOf(101, 98, 94, 81), intArrayOf(150, 151, 151, 152),
                opensInMs = 500L..500L, standsUntilMs = 2_100,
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

        private const val SLACK_MS = 50L

        /** Not all of the first pictures with the sign are looked at. */
        private const val OPENING_OFF_MS = 400L
        private const val SHORTEST_OPENING_MS = 100L

        /** It is one when it has been there for this long. */
        const val STANDS_MS = 500L
        private const val FLICKERS_MS = 300L

        /** At first it can look a little different, so that it is only known somewhat later. */
        private const val UNNOTICED_MS = 150L
    }
}
