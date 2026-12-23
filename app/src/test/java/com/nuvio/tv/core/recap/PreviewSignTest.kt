package com.nuvio.tv.core.recap

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewSignTest {

    /** A picture that is grey but for some fields in a [row] of the brightness and the row of the colours that belongs to it. */
    private fun look(row: Int, column: Int, brightness: List<Int>, colourColumn: Int, blue: List<Int>, red: List<Int>): PictureLook {
        val fields = ByteArray(PictureLook.FIELDS) { 128.toByte() }
        brightness.forEachIndexed { i, number -> fields[row * PictureLook.COLUMNS + column + i] = number.toByte() }
        val colours = PictureLook.BRIGHTNESS_FIELDS + row / 2 * PictureLook.COLUMNS / 2 + colourColumn
        blue.forEachIndexed { i, number -> fields[colours + i] = number.toByte() }
        red.forEachIndexed { i, number -> fields[colours + PictureLook.COLOUR_FIELDS + i] = number.toByte() }
        return PictureLook(0L, fields)
    }

    private fun isKnown(look: PictureLook) = PreviewSign.KNOWN.any { it.startSeenIn(look) != null }

    @Test
    fun `the crimson box is known in both previews it was measured in`() {
        // From when it is complete until it goes.
        val first = listOf(listOf(82, 80, 100, 107, 90, 81, 87), listOf(81, 79, 99, 107, 91, 76, 84), listOf(77, 75, 96, 104, 90, 76, 83))
        val second = listOf(listOf(81, 80, 100, 109, 94, 83, 92), listOf(78, 77, 98, 106, 91, 77, 83), listOf(78, 74, 97, 104, 88, 77, 84))

        for (brightness in first) assertTrue(isKnown(look(14, 3, brightness, 2, listOf(126, 123, 123), listOf(148, 163, 161))))
        for (brightness in second) assertTrue(isKnown(look(14, 3, brightness, 2, listOf(130, 129, 129), listOf(145, 158, 156))))
    }

    @Test
    fun `a sofa in the colour of a box is not one`() {
        for (brightness in 60..120 step 4) {
            assertFalse(isKnown(look(14, 3, List(7) { brightness }, 2, listOf(127, 126, 126), listOf(147, 161, 159))))
        }
        for (brightness in 100..220 step 4) {
            assertFalse(isKnown(look(15, 3, List(9) { brightness }, 2, listOf(120, 116, 110, 106), listOf(189, 190, 198, 220))))
        }
    }
}
