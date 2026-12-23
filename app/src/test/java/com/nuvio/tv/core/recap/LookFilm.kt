package com.nuvio.tv.core.recap

import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

/** A film in numbers: places with their own light, each with a few cameras, and people who move. */
internal class LookFilm {
    class Shot(val fromMs: Long, val untilMs: Long, val place: Int, val camera: Int, /** Set for a title card. */ val card: List<Int>? = null)

    /** It opens from left to right, in the first [opensInMs]. */
    private class Sign(
        val fromMs: Long,
        val untilMs: Long,
        val opensInMs: Int,
        val column: Int,
        /** Each row is for one time in ms since the first picture. In between it changes evenly. */
        val brightness: Map<Int, List<Int>>,
        val blue: List<Int>,
        val red: List<Int>,
    ) {
        fun brightnessAt(ageMs: Long): List<Int> {
            val before = brightness.entries.lastOrNull { it.key <= ageMs } ?: brightness.entries.first()
            val after = brightness.entries.firstOrNull { it.key > ageMs } ?: return before.value
            val share = ((ageMs - before.key).toFloat() / max(1, after.key - before.key)).coerceIn(0f, 1f)
            return before.value.zip(after.value) { a, b -> (a + (b - a) * share).toInt() }
        }
    }

    val shots = ArrayList<Shot>()
    private val signs = ArrayList<Sign>()

    /** Here something bright shines through a sign for a moment. */
    private var flickerMs = Long.MIN_VALUE
    private val random = Random(4)

    /** A sign that comes up with the next shot, as in the previews of one season or the other. */
    fun sign(isLater: Boolean = false, isPale: Boolean = false, flickers: Boolean = false) {
        val fromMs = shots.lastOrNull()?.untilMs ?: 0L
        if (flickers) flickerMs = fromMs + 800
        val pale = if (isPale) 20 else 0
        signs += if (isLater) {
            // It gets darker from the left to the right.
            val brightness = mapOf(
                625 to listOf(100, 179, 188, 195, 201, 197, 208, 197, 186, 95),
                1_000 to listOf(100, 176, 184, 192, 197, 193, 207, 197, 186, 95),
                1_250 to listOf(100, 174, 181, 189, 193, 187, 204, 197, 186, 95),
                1_500 to listOf(100, 173, 179, 186, 190, 181, 200, 194, 185, 95),
                1_750 to listOf(100, 173, 179, 184, 187, 177, 196, 188, 182, 95),
                2_000 to listOf(100, 173, 179, 183, 185, 173, 193, 181, 173, 95),
            )
            Sign(fromMs, fromMs + 2_100, opensInMs = 650, column = 2, brightness, listOf(101, 98, 94, 81, 100).map { it + pale }, listOf(150, 151, 151, 152, 140))
        } else {
            val brightness = mapOf(0 to listOf(158, 164, 164, 169, 151, 167, 146, 139))
            Sign(fromMs, fromMs + 3_400, opensInMs = 400, column = 4, brightness, listOf(79, 78, 78, 69).map { it + pale }, listOf(165, 166, 166, 176))
        }
    }

    /**
     * A sign that nobody knows yet and that comes up with the next shot, [lateMs] behind it. [letters] are what is
     * written on it: the same for all previews, and others for the name of a person. A faint one hardly has a
     * colour, and what is behind it [shines] through.
     */
    fun newSign(letters: Int = 0, lateMs: Long = 0, standsMs: Long = 3_000, isFaint: Boolean = false, shines: Int = 0) {
        val fromMs = (shots.lastOrNull()?.untilMs ?: 0L) + lateMs
        val written = Random(letters)
        val brightness = mapOf(0 to List(9) { 80 + written.nextInt(90) })
        val blue = if (isFaint) listOf(127, 126, 126, 126) else listOf(90, 92, 94, 96)
        val red = if (isFaint) listOf(150, 156, 158, 156) else listOf(80, 78, 76, 74)
        signs += Sign(
            fromMs, fromMs + standsMs, opensInMs = 400, column = 4, brightness, blue.map { it + shines }, red.map { it - shines },
        )
    }

    fun shot(untilMs: Long, place: Int, camera: Int) {
        shots += Shot(shots.lastOrNull()?.untilMs ?: 0L, untilMs, place, camera)
    }

    /** A title card with the numbers of a [TitleCard]. */
    fun card(untilMs: Long, card: TitleCard) {
        shots += Shot(shots.lastOrNull()?.untilMs ?: 0L, untilMs, place = 0, camera = 0, card.encode().split(",").map { it.toInt() })
    }

    fun scene(untilMs: Long, place: Int) = cutUp(untilMs, place, 2_000L..5_000L)

    fun preview(untilMs: Long, place: Int) = cutUp(untilMs, place, 1_000L..3_000L)

    private fun cutUp(untilMs: Long, place: Int, lengths: LongRange) {
        while ((shots.lastOrNull()?.untilMs ?: 0L) < untilMs) {
            val other = (1..CAMERAS).filter { it != shots.lastOrNull()?.camera || place != shots.last().place }.random(random)
            shot(minOf(untilMs, (shots.lastOrNull()?.untilMs ?: 0L) + random.nextLong(lengths.first, lengths.last)), place, other)
        }
    }

    /** A picture every two seconds, and all of them inside [everythingIn]. */
    fun looks(everythingIn: LongRange): List<PictureLook> {
        val out = ArrayList<PictureLook>()
        var number = 0
        while (true) {
            val timeMs = number * 1_001L / 24
            val shot = shots.firstOrNull { timeMs < it.untilMs } ?: return out
            if (number % 48 == 0 || timeMs in everythingIn) out += look(timeMs, shot)
            number++
        }
    }

    private fun look(timeMs: Long, shot: Shot): PictureLook {
        val noise = Random(timeMs)
        if (shot.card != null) return look(timeMs, shot.card, noise)
        val walls = Random(shot.place * 100 + shot.camera)
        val lights = Random(shot.place)
        val blue = 110 + lights.nextInt(36)
        val red = 110 + lights.nextInt(36)
        val blocks = IntArray(8 * 5) { 40 + walls.nextInt(160) }
        val blues = IntArray(8 * 5) { blue + walls.nextInt(-6, 7) }
        val reds = IntArray(8 * 5) { red + walls.nextInt(-6, 7) }
        val person = 12 + (3 * sin(timeMs / 900.0)).toInt()
        val fields = ByteArray(PictureLook.FIELDS)
        for (row in 0 until PictureLook.ROWS) for (column in 0 until PictureLook.COLUMNS) {
            val wall = blocks[row / 4 * 8 + column / 4]
            val value = if (row in 6..15 && column in person..person + 5) 150 else wall
            fields[row * PictureLook.COLUMNS + column] = (value + noise.nextInt(-4, 5)).toByte()
        }
        for (row in 0 until PictureLook.ROWS / 2) for (column in 0 until PictureLook.COLUMNS / 2) {
            val at = row * PictureLook.COLUMNS / 2 + column
            val block = row / 2 * 8 + column / 2
            fields[PictureLook.BRIGHTNESS_FIELDS + at] = blues[block].toByte()
            fields[PictureLook.BRIGHTNESS_FIELDS + PictureLook.COLOUR_FIELDS + at] = reds[block].toByte()
        }
        for (sign in signs) if (timeMs in sign.fromMs until sign.untilMs) {
            val opened = (timeMs - sign.fromMs).toFloat() / sign.opensInMs
            val brightness = sign.brightnessAt(timeMs - sign.fromMs)
            for (i in brightness.indices) if (i < opened * brightness.size) for (row in 14..15) {
                val brighter = if (timeMs in flickerMs..flickerMs + 100) 15 else 0
                fields[row * PictureLook.COLUMNS + sign.column + i] = (brightness[i] + brighter + noise.nextInt(-2, 3)).toByte()
            }
            for (i in sign.blue.indices) if (i < opened * sign.blue.size) {
                val at = PictureLook.BRIGHTNESS_FIELDS + 7 * PictureLook.COLUMNS / 2 + sign.column / 2 + i
                fields[at] = sign.blue[i].toByte()
                fields[at + PictureLook.COLOUR_FIELDS] = sign.red[i].toByte()
            }
        }
        return PictureLook(timeMs, fields)
    }

    private fun look(timeMs: Long, card: List<Int>, noise: Random): PictureLook {
        val fields = ByteArray(PictureLook.FIELDS)
        for (i in 0 until PictureLook.BRIGHTNESS_FIELDS) {
            fields[i] = (card[i / PictureLook.COLUMNS / 3 * 8 + i % PictureLook.COLUMNS / 4] + noise.nextInt(-3, 4)).toByte()
        }
        val columns = PictureLook.COLUMNS / 2
        for (i in 0 until 2 * PictureLook.COLOUR_FIELDS) {
            val at = i % PictureLook.COLOUR_FIELDS
            fields[PictureLook.BRIGHTNESS_FIELDS + i] =
                (card[48 + i / PictureLook.COLOUR_FIELDS * 12 + at / columns / 3 * 4 + at % columns / 4] + noise.nextInt(-3, 4)).toByte()
        }
        return PictureLook(timeMs, fields)
    }

    private companion object {
        const val CAMERAS = 5
    }
}
