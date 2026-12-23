package com.nuvio.tv.core.recap

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignLearnerTest {
    private val film = LookFilm()
    private val learner = SignLearner()

    @Test
    fun `the box that comes up with two previews is their sign`() {
        val first = preview { film.newSign() }
        val second = preview { film.newSign() }
        val third = preview { film.newSign() }
        val none = preview { }

        assertNull(learn(first))
        val sign = checkNotNull(learn(second))

        val looks = film.looks(everythingIn = 0L..Long.MAX_VALUE)
        for (startMs in listOf(first, second, third)) {
            val told = looks.filter { it.timeMs in startMs - 20_000..startMs + 20_000 }.mapNotNull { sign.startSeenIn(it) }
            assertTrue("${told.size}", told.size > 40)
            assertTrue("$told", told.all { startMs in it })
        }
        assertTrue(looks.none { it.timeMs in none - 20_000..none + 20_000 && sign.isIn(it) })
        assertTrue("${sign.opensInMs}", sign.opensInMs.first in 300L..450L && sign.opensInMs.last in 300L..450L)
        assertTrue("${sign.standsUntilMs}", sign.standsUntilMs in 3_000L..3_400L)
    }

    @Test
    fun `it can come up later in one of them`() {
        learn(preview { film.newSign() })
        val sign = checkNotNull(learn(preview { film.newSign(lateMs = 450) }))

        assertTrue("${sign.opensInMs}", sign.opensInMs.first in 300L..450L && sign.opensInMs.last in 750L..900L)
        val latest = preview { film.newSign(lateMs = 300) }
        val near = film.looks(everythingIn = latest - 5_000..latest + 5_000).filter { it.timeMs in latest - 5_000..latest + 5_000 }
        val cut = near.indexOfFirst { it.timeMs >= latest }
        assertEquals(cut, sign.firstWith(near, listOf(cut - 60, cut, cut + 90)))
    }

    @Test
    fun `a faint box is learned too, even if what is behind it shines through`() {
        val first = preview { film.newSign(isFaint = true) }
        val second = preview { film.newSign(isFaint = true, shines = 5) }

        assertNull(learn(first))
        val sign = checkNotNull(learn(second))

        val looks = film.looks(everythingIn = first - 5_000..second + 5_000)
        for (startMs in listOf(first, second)) {
            assertTrue(looks.filter { it.timeMs in startMs - 5_000..startMs + 5_000 }.mapNotNull { sign.startSeenIn(it) }.let { told -> told.size > 40 && told.all { startMs in it } })
        }
    }

    @Test
    fun `the names of two people are not a sign`() {
        assertNull(learn(preview { film.newSign(letters = 1) }))
        assertNull(learn(preview { film.newSign(letters = 2) }))
        assertNull(learn(preview { film.newSign(letters = 3, isFaint = true) }))
        assertNull(learn(preview { film.newSign(letters = 4, isFaint = true) }))
        // This one has been seen before.
        assertNotNull(learn(preview { film.newSign(letters = 1) }))
    }

    @Test
    fun `nothing is learned from previews without a sign, or from one that is only there for a moment`() {
        repeat(3) { assertNull(learn(preview { })) }
        repeat(2) { assertNull(learn(preview { film.newSign(standsMs = 900) })) }
    }

    @Test
    fun `a box that is there before the preview as well is not its sign`() {
        repeat(2) {
            film.scene(untilMs = endMs + 40_000, place = 1)
            film.newSign(standsMs = 14_000)
            film.scene(untilMs = endMs + 10_000, place = 1)
            val startMs = endMs
            film.preview(untilMs = startMs + 20_000, place = 2)
            assertNull(learn(startMs))
        }
    }

    @Test
    fun `the same preview does not count twice`() {
        val startMs = preview { film.newSign() }

        assertNull(learn(startMs))
        assertNull(learn(startMs + 42))
    }

    @Test
    fun `without all the pictures nothing is learned`() {
        repeat(2) {
            val startMs = preview { film.newSign() }
            assertNull(learner.learnFrom(film.looks(everythingIn = startMs - 5_000..startMs + 1_100), startMs))
        }
    }

    @Test
    fun `what is learned can be kept`() {
        learn(preview { film.newSign() })
        val sign = checkNotNull(learn(preview { film.newSign() }))

        val kept = checkNotNull(PreviewSign.decode(sign.encode()))

        assertEquals(sign.encode(), kept.encode())
        assertArrayEquals(sign.brightness, kept.brightness)
        assertEquals(sign.opensInMs, kept.opensInMs)
        for (broken in listOf("", "1;2;3;4", sign.encode() + ";1", sign.encode().replaceFirst("${sign.row},", "99,"), sign.encode().dropLast(4), "a" + sign.encode())) {
            assertNull(broken, PreviewSign.decode(broken))
        }
    }

    private val endMs: Long get() = film.shots.lastOrNull()?.untilMs ?: 0L

    /** A scene and a preview behind it, which begins with what [sign] does. Returns its start. */
    private fun preview(sign: () -> Unit): Long {
        film.scene(untilMs = endMs + 100_000, place = film.shots.size + 1)
        val startMs = endMs
        sign()
        film.preview(untilMs = startMs + 25_000, place = film.shots.size + 1)
        return startMs
    }

    private fun learn(startMs: Long): PreviewSign? {
        val looks = film.looks(everythingIn = startMs - 15_000..startMs + 6_000).filter { it.timeMs <= startMs + 20_000 }
        assertFalse(looks.isEmpty())
        return learner.learnFrom(looks, startMs)
    }
}
