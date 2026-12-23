package com.nuvio.tv.core.recap

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StartFinderTest {
    private val film = LookFilm()

    @Test
    fun `it starts with a look at the new place in which nobody talks yet`() {
        film.scene(untilMs = 200_000, place = 1)
        film.shot(203_000, place = 2, camera = 1)
        film.preview(untilMs = 230_000, place = 2)

        assertEquals(200_000L, start(pause(198_000, 204_500)))
    }

    @Test
    fun `a last look at the scene is not part of it`() {
        film.scene(untilMs = 198_500, place = 1)
        film.shot(201_000, place = 1, camera = 2)
        film.shot(203_500, place = 1, camera = 1)
        film.preview(untilMs = 230_000, place = 2)

        assertEquals(203_500L, start(pause(198_000, 204_000)))
    }

    @Test
    fun `another pause than the likeliest one is taken when the pictures say so`() {
        film.scene(untilMs = 212_000, place = 1)
        film.preview(untilMs = 230_000, place = 2)

        assertEquals(212_000L, start(pause(198_000, 202_000, fit = 10f), pause(210_500, 212_600, fit = 8f)))
    }

    @Test
    fun `it starts a moment behind its first word when the words come too early`() {
        film.scene(untilMs = 204_500, place = 1)
        film.preview(untilMs = 230_000, place = 2)

        assertEquals(204_500L, start(pause(198_000, 204_050)))
    }

    @Test
    fun `it can begin with looks at many places in which nobody talks`() {
        film.scene(untilMs = 188_000, place = 1)
        for ((i, place) in listOf(3, 5, 13, 34).withIndex()) film.shot(191_000L + i * 3_000, place, camera = 1)
        film.preview(untilMs = 230_000, place = 2)

        assertEquals(188_000L, start(pause(187_000, 200_300)))
    }

    @Test
    fun `it starts with the shot that a sign comes up with, however long nobody talks`() {
        for (isLater in listOf(false, true)) {
            val film = LookFilm()
            film.scene(untilMs = 182_000, place = 1)
            // The last look at the scene shows another place already.
            film.shot(184_000, place = 9, camera = 1)
            film.sign(isLater)
            for (i in 0 until 6) film.shot(186_000L + i * 3_000, place = 3 + i, camera = 1)
            film.preview(untilMs = 230_000, place = 2)

            assertEquals(184_000L, film.start(pause(180_000, 203_300)))
        }
    }

    @Test
    fun `a sign counts where the words have no pause`() {
        film.scene(untilMs = 202_400, place = 1)
        film.sign()
        film.preview(untilMs = 230_000, place = 2)

        assertEquals(202_400L, start(pause(198_000, 201_000), pause(204_000, 205_000)))
    }

    @Test
    fun `what shines through a sign for a moment does not matter`() {
        film.scene(untilMs = 184_000, place = 1)
        film.sign(isLater = true, flickers = true)
        for (i in 0 until 6) film.shot(186_000L + i * 3_000, place = 3 + i, camera = 1)
        film.preview(untilMs = 230_000, place = 2)

        assertEquals(184_000L, start(pause(180_000, 203_300)))
    }

    @Test
    fun `a box in another colour is no sign`() {
        film.scene(untilMs = 196_000, place = 1)
        film.sign(isPale = true)
        film.scene(untilMs = 203_000, place = 1)
        film.preview(untilMs = 230_000, place = 2)

        assertEquals(203_000L, start(pause(195_000, 204_000)))
    }

    @Test
    fun `a flash between two shots says next to nothing`() {
        film.scene(untilMs = 200_000, place = 1)
        film.preview(untilMs = 204_000, place = 2)
        for (i in 1..3) film.shot(204_000L + i * 84, place = 1, camera = i)
        film.preview(untilMs = 230_000, place = 2)

        assertEquals(200_000L, start(pause(199_000, 204_600)))
    }

    @Test
    fun `an effect that a preview begins with goes as well`() {
        for (hasSign in listOf(false, true)) {
            val film = LookFilm()
            film.scene(untilMs = 200_000, place = 1)
            if (hasSign) film.sign()
            film.shot(200_050, place = 4, camera = 2)
            film.preview(untilMs = 230_000, place = 2)

            assertEquals(200_000L, film.start(pause(198_000, 200_700)))
        }
    }

    @Test
    fun `without all the pictures there is no answer`() {
        film.scene(untilMs = 200_000, place = 1)
        film.preview(untilMs = 230_000, place = 2)
        val pauses = listOf(pause(198_000, 200_500))

        assertNull(StartFinder(film.looks(everythingIn = 198_000L..204_000L)).find(pauses, END_MS))
        assertNull(StartFinder(emptyList()).find(pauses, END_MS))
    }

    @Test
    fun `the beginning of a long pause can be missing, but not what comes shortly before the first word`() {
        film.scene(untilMs = 202_000, place = 1)
        film.preview(untilMs = 230_000, place = 2)
        val pauses = listOf(pause(170_000, 204_000))

        assertEquals(181_000L..206_000L, StartFinder.stretchToSee(pauses))
        val partly = StartFinder(film.looks(everythingIn = 195_000L..206_000L))
        assertFalse(partly.knowsAll(pauses))
        assertEquals(202_000.0, partly.find(pauses, END_MS)!!.toDouble(), 42.0)
        assertTrue(StartFinder(film.looks(everythingIn = 181_000L..206_000L)).knowsAll(pauses))
        assertNull(StartFinder(film.looks(everythingIn = 200_000L..206_000L)).find(pauses, END_MS))
        // It could have started in the pause before that one.
        assertNull(StartFinder(film.looks(everythingIn = 195_000L..206_000L)).find(listOf(pause(188_000, 192_000)) + pauses, END_MS))
    }

    @Test
    fun `nothing is found where there is no cut`() {
        film.shot(230_000, place = 1, camera = 1)

        assertNull(start(pause(198_000, 200_500)))
    }

    @Test
    fun `a stretch to look at is as long as its pauses, but not endless`() {
        assertEquals(197_000L..202_500L, StartFinder.stretchToSee(listOf(pause(198_000, 200_500))))
        assertEquals(269_000L..302_000L, StartFinder.stretchToSee(listOf(pause(198_000, 200_500), pause(250_000, 300_000))))
    }

    private fun start(vararg pauses: RecapSegment.Start): Long? = film.start(*pauses)

    private fun LookFilm.start(vararg pauses: RecapSegment.Start): Long? {
        val stretch = StartFinder.stretchToSee(pauses.toList())
        val found = StartFinder(looks(everythingIn = stretch)).find(pauses.toList(), END_MS) ?: return null
        // To the picture, right behind the one before it.
        val shot = shots.minBy { abs(it.fromMs - found) }.fromMs
        assertTrue("$found is not at a cut", shot - found in 0..42)
        return shot
    }

    private fun pause(beforeEndMs: Long, firstWordMs: Long, fit: Float = 10f) = RecapSegment.Start(beforeEndMs, firstWordMs, fit)

    private companion object {
        const val END_MS = 230_000L
    }
}
