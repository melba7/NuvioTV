package com.nuvio.tv.core.recap

import kotlin.math.sin
import kotlin.random.Random

/** A film in numbers: places with their own light, each with a few cameras, and people who move. */
internal class LookFilm {
    class Shot(val fromMs: Long, val untilMs: Long, val place: Int, val camera: Int)

    /** It opens from left to right, in the first [opensInMs]. */
    private class Sign(
        val fromMs: Long,
        val untilMs: Long,
        val opensInMs: Int,
        val column: Int,
        val brightness: List<Int>,
        val blue: List<Int>,
        val red: List<Int>,
    )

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
            val brightness = listOf(100, 175, 182, 189, 193, 187, 203, 194, 185, 95)
            Sign(fromMs, fromMs + 2_100, opensInMs = 650, column = 2, brightness, listOf(101, 98, 94, 81, 100).map { it + pale }, listOf(150, 151, 151, 152, 140))
        } else {
            val brightness = listOf(158, 164, 164, 169, 151, 167, 146, 139)
            Sign(fromMs, fromMs + 3_400, opensInMs = 400, column = 4, brightness, listOf(79, 78, 78, 69).map { it + pale }, listOf(165, 166, 166, 176))
        }
    }

    fun shot(untilMs: Long, place: Int, camera: Int) {
        shots += Shot(shots.lastOrNull()?.untilMs ?: 0L, untilMs, place, camera)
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
            for (i in sign.brightness.indices) if (i < opened * sign.brightness.size) for (row in 14..15) {
                val brighter = if (timeMs in flickerMs..flickerMs + 100) 15 else 0
                fields[row * PictureLook.COLUMNS + sign.column + i] = (sign.brightness[i] + brighter + noise.nextInt(-2, 3)).toByte()
            }
            for (i in sign.blue.indices) if (i < opened * sign.blue.size) {
                val at = PictureLook.BRIGHTNESS_FIELDS + 7 * PictureLook.COLUMNS / 2 + sign.column / 2 + i
                fields[at] = sign.blue[i].toByte()
                fields[at + PictureLook.COLOUR_FIELDS] = sign.red[i].toByte()
            }
        }
        return PictureLook(timeMs, fields)
    }

    private companion object {
        const val CAMERAS = 5
    }
}
