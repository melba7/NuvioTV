package com.nuvio.tv.ui.screens.player

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class KeptWindowsTest {
    private val file = Random(5).nextBytes(10_000)
    private fun read(from: Int, until: Int) = KeptWindow(from.toLong(), file.copyOfRange(from, until))

    @After
    fun tearDown() {
        KeptWindows.letGo("next")
        KeptWindows.letGo("another")
    }

    @Test
    fun `pieces that follow each other are one window`() {
        KeptWindows.keep("next", listOf(read(0, 1_000), read(9_000, 9_100), read(5_000, 6_000), read(9_100, 10_000), read(900, 1_500), read(200, 300)))

        for ((from, until) in listOf(0 to 1_500, 5_000 to 6_000, 9_000 to 10_000)) {
            for (position in listOf(from, until - 1)) {
                val window = KeptWindows.at("next", position.toLong())!!
                assertEquals(from.toLong(), window.startPosition)
                assertArrayEquals(file.copyOfRange(from, until), window.bytes)
            }
            assertNull(KeptWindows.at("next", until.toLong()))
        }
        assertNull(KeptWindows.at("another", 0L))
    }

    @Test
    fun `only those of the last video are kept`() {
        KeptWindows.keep("next", listOf(read(0, 1_000)))
        KeptWindows.keep("another", listOf(read(0, 1_000)))

        assertNull(KeptWindows.at("next", 0L))
        KeptWindows.letGo("next")
        assertNotNull(KeptWindows.at("another", 0L))
        KeptWindows.letGo("another")
        assertNull(KeptWindows.at("another", 0L))
    }

    @Test
    fun `they are good for another round when the link still leads to the same video`() {
        assertFalse("there are none", KeptWindows.renew("next", file.copyOf(500)))
        KeptWindows.keep("next", listOf(read(0, 1_000), read(9_000, 10_000)))

        assertTrue(KeptWindows.renew("next", file.copyOf(500)))
        assertTrue(KeptWindows.renew("next", file.copyOf(1_000)))
        assertFalse("another video", KeptWindows.renew("next", Random(6).nextBytes(500)))
        assertFalse("not enough of it to tell", KeptWindows.renew("next", file.copyOf(1_001)))
        assertFalse("another link", KeptWindows.renew("another", file.copyOf(500)))
    }
}
