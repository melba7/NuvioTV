package com.nuvio.tv.core.recap

import java.nio.ByteBuffer
import java.util.TreeMap

/**
 * What a picture looks like, in few numbers: how bright 32 x 18 fields of it are and what colour
 * 16 x 9 fields have. That is enough to tell a new shot from the one before it, and to know a
 * place again.
 */
internal class PictureLook(
    val timeMs: Long,
    /** Brightness, then the two parts of the colour; every number from 0 to 255. */
    val fields: ByteArray,
) {
    companion object {
        const val COLUMNS = 32
        const val ROWS = 18
        const val BRIGHTNESS_FIELDS = COLUMNS * ROWS
        const val COLOUR_FIELDS = BRIGHTNESS_FIELDS / 4
        const val FIELDS = BRIGHTNESS_FIELDS + 2 * COLOUR_FIELDS

        /** One of the three planes a decoded picture consists of. */
        class Plane(val bytes: ByteBuffer, val rowStride: Int, val pixelStride: Int)

        fun of(timeMs: Long, width: Int, height: Int, brightness: Plane, blue: Plane, red: Plane): PictureLook {
            val fields = ByteArray(FIELDS)
            average(brightness, width, height, COLUMNS, ROWS, fields, 0)
            average(blue, width / 2, height / 2, COLUMNS / 2, ROWS / 2, fields, BRIGHTNESS_FIELDS)
            average(red, width / 2, height / 2, COLUMNS / 2, ROWS / 2, fields, BRIGHTNESS_FIELDS + COLOUR_FIELDS)
            return PictureLook(timeMs, fields)
        }

        /** Averages some points of every field; looking at all of them would take much longer. */
        private fun average(plane: Plane, width: Int, height: Int, columns: Int, rows: Int, out: ByteArray, at: Int) {
            val x = IntArray(columns * POINTS) { (2 * it + 1) * width / (2 * columns * POINTS) * plane.pixelStride }
            for (row in 0 until rows) {
                val sums = IntArray(columns)
                for (point in 0 until POINTS) {
                    val line = (2 * (row * POINTS + point) + 1) * height / (2 * rows * POINTS) * plane.rowStride
                    for (i in x.indices) sums[i / POINTS] += plane.bytes.get(line + x[i]).toInt() and 0xFF
                }
                for (column in 0 until columns) out[at + row * columns + column] = (sums[column] / (POINTS * POINTS)).toByte()
            }
        }

        private const val POINTS = 6
    }
}

/** The looks of the pictures that have been loaded and looked at, by their time. */
internal class PictureLooks {
    private val looks = TreeMap<Long, PictureLook>()

    /** Grows with every picture, so a reader can tell whether there is anything new. */
    @get:Synchronized
    var count = 0
        private set

    @Synchronized
    fun add(look: PictureLook) {
        looks[look.timeMs] = look
        count++
        while (looks.size > MAX_LOOKS) looks.pollFirstEntry()
    }

    /** All of them at once, so that nobody sees a part of them. */
    @Synchronized
    fun addAll(looks: List<PictureLook>) = looks.forEach(::add)

    /** Those of the pictures shown inside [fromMs, untilMs), in order. */
    @Synchronized
    fun between(fromMs: Long, untilMs: Long): List<PictureLook> =
        if (untilMs <= fromMs) emptyList() else ArrayList(looks.subMap(fromMs, untilMs).values)

    private companion object {
        /** Some 10 MB. */
        const val MAX_LOOKS = 12_000
    }
}

/**
 * Adds what pictures look like that are looked at one after the other, up to the one at [lastMs]. What comes behind
 * them can be known already, and a few missing pictures are no gap, as some are never looked at. So the last ones
 * are kept back until there are all of them. Otherwise a shot behind them would seem to start before its time.
 */
internal class LooksInTurn(private val looks: PictureLooks, lastMs: Long) {
    private val keptBackFromMs = lastMs - StartFinder.MAX_GAP_MS
    private val keptBack = ArrayList<PictureLook>()

    fun add(look: PictureLook) {
        if (look.timeMs < keptBackFromMs) looks.add(look) else keptBack.add(look)
    }

    /** Told behind the last one. */
    fun finish() = looks.addAll(keptBack)
}
