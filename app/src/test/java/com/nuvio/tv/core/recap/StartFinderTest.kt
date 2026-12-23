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
    fun `looks at other places before it belong to the scene when they go on for long`() {
        film.scene(untilMs = 188_000, place = 1)
        for (i in 0 until 5) film.shot(191_000L + i * 3_000, place = 3 + i, camera = 1)
        film.preview(untilMs = 230_000, place = 2)

        assertEquals(203_000L, start(pause(187_000, 203_300)))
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

        assertEquals(187_000L..206_000L, StartFinder.stretchToSee(pauses))
        val partly = StartFinder(film.looks(everythingIn = 195_000L..206_000L))
        assertFalse(partly.knowsAll(pauses))
        assertEquals(202_000.0, partly.find(pauses, END_MS)!!.toDouble(), 42.0)
        assertTrue(StartFinder(film.looks(everythingIn = 187_000L..206_000L)).knowsAll(pauses))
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

    private fun start(vararg pauses: RecapSegment.Start): Long? {
        val stretch = StartFinder.stretchToSee(pauses.toList())
        val found = StartFinder(film.looks(everythingIn = stretch)).find(pauses.toList(), END_MS) ?: return null
        // To the picture.
        val shot = film.shots.minBy { abs(it.fromMs - found) }.fromMs
        assertTrue("$found is not at a cut", found - shot in 0..42)
        return shot
    }

    private fun pause(beforeEndMs: Long, firstWordMs: Long, fit: Float = 10f) = RecapSegment.Start(beforeEndMs, firstWordMs, fit)

    private companion object {
        const val END_MS = 230_000L
    }
}
