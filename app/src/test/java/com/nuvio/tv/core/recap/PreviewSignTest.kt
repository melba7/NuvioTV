package com.nuvio.tv.core.recap

import org.junit.Assert.assertEquals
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

    @Test
    fun `a picture in which the sign has not come up yet tells when the preview begins`() {
        for (isLater in listOf(false, true)) {
            val film = LookFilm()
            film.shot(untilMs = 10_000, place = 1, camera = 1)
            film.sign(isLater, flickers = !isLater)
            film.shot(untilMs = 14_000, place = 2, camera = 1)
            val looks = film.looks(everythingIn = 9_000L..14_000L).filter { it.timeMs >= 9_000 }
            val told = looks.indices.mapNotNull { i -> PreviewSigns().startSeenIn(looks, i) }

            assertTrue("${told.filter { 10_000 !in it }}", told.size > 30 && told.all { 10_000 in it })
            assertTrue("${told.first()}", told.first().last - told.first().first <= 700)
            // It has been there before when it is only missing for a moment.
            if (!isLater) assertEquals(listOf(3_250L), told.drop(1).map { it.last - it.first }.distinct())
        }
    }

    @Test
    fun `a key picture without the sign leaves less open where the next one has it`() {
        val film = LookFilm()
        film.shot(untilMs = 10_000, place = 1, camera = 1)
        film.sign()
        film.shot(untilMs = 14_000, place = 2, camera = 1)
        val looks = film.looks(everythingIn = 0L..0L).filter { it.timeMs in 9_000..13_000 }
        assertEquals(listOf(10_010L, 12_012L), looks.map { it.timeMs })

        assertEquals(12_012L - 3_500..12_012L - 250, PreviewSigns().startSeenIn(looks.takeLast(1), 0))
        assertEquals(10_010L - 450..12_012L - 250, PreviewSigns().startSeenIn(looks, 1))
    }

    @Test
    fun `a sign that something shines through is there all the same`() {
        val film = LookFilm()
        film.shot(untilMs = 10_000, place = 1, camera = 1)
        film.sign(isLater = true)
        film.shot(untilMs = 14_000, place = 2, camera = 1)
        // For half a second it is too far off to tell the time by it.
        val looks = film.looks(everythingIn = 9_000L..11_500L).filter { it.timeMs in 9_000..11_500 }.map { look ->
            val fields = look.fields.copyOf()
            for (i in 0 until 8) if (look.timeMs in 10_500..11_100) {
                val at = 15 * PictureLook.COLUMNS + 3 + i
                fields[at] = (fields[at] + if (i % 2 == 0) 6 else -6).toByte()
            }
            PictureLook(look.timeMs, fields)
        }

        val first = looks.indices.first { PreviewSigns().startSeenIn(looks, it) != null }
        assertTrue("${looks[first].timeMs}", looks[first].timeMs > 11_100)
        assertTrue(10_000L in PreviewSigns().startSeenIn(looks, first)!!)
    }
}
