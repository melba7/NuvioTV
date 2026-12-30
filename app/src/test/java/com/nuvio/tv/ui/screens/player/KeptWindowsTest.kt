package com.nuvio.tv.ui.screens.player

import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class KeptWindowsTest {
    private val file = Random(5).nextBytes(10_000)
    private fun read(from: Int, until: Int) = KeptWindow(from.toLong(), file.copyOfRange(from, until), isEnd = until == file.size)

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

    @Test
    fun `what is read of a video while it opens is kept, once somebody is about to open it`() {
        KeptWindows.add("next", read(0, 1_000))
        assertNull(KeptWindows.at("next", 0L))

        KeptWindows.expect("next")
        KeptWindows.add("next", read(0, 1_000))
        KeptWindows.add("another", read(2_000, 3_000))
        KeptWindows.add("next", read(9_000, 10_000))
        // The link is asked a second time, as its answer takes so long.
        KeptWindows.expect("next")

        assertArrayEquals(file.copyOf(1_000), KeptWindows.at("next", 0L)?.bytes)
        assertNotNull(KeptWindows.at("next", 9_500L))
        assertNull(KeptWindows.at("next", 2_000L))
        KeptWindows.expect("another")
        assertNull("another video is opened now", KeptWindows.at("next", 0L))
    }

    @Test
    fun `the player waits for the end of the file when that is on its way`() {
        KeptWindows.expect("next")
        assertNull("nobody has asked for it", KeptWindows.await("next", 9_500L, totalBytes = 10_000L))

        val asking = CompletableFuture<Unit>()
        KeptWindows.expectEnd("next", asking)
        thread {
            Thread.sleep(200)
            KeptWindows.add("next", read(9_000, 10_000))
            asking.complete(Unit)
        }
        assertArrayEquals(file.copyOfRange(9_000, 10_000), KeptWindows.await("next", 9_500L, totalBytes = 10_000L)?.bytes)
        assertNull("it is not in there", KeptWindows.await("next", 8_500L, totalBytes = 10_000L))
        assertNull("it is the end of another video", KeptWindows.await("next", 9_500L, totalBytes = 12_000L))
    }

    @Test
    fun `nobody waits for a place that cannot be in the end of the file`() {
        KeptWindows.expect("next")
        KeptWindows.expectEnd("next", CompletableFuture())

        assertNull(KeptWindows.await("next", 0L, totalBytes = 100L * 1024 * 1024))
        assertNull(KeptWindows.await("another", 9_500L, totalBytes = 10_000L))
        // The player goes to another place in the meantime.
        Thread.currentThread().interrupt()
        assertThrows(InterruptedIOException::class.java) { KeptWindows.await("next", 9_500L, totalBytes = 10_000L) }
        assertTrue("the thread is to end what it does", Thread.interrupted())
    }

    @Test
    fun `the search finds the same pieces, and nobody asks for more than there is`() = runBlocking {
        KeptWindows.expect("next")
        KeptWindows.add("next", read(0, 1_000))
        assertArrayEquals(file.copyOfRange(200, 900), KeptWindows.read("next", 200L, 700))
        assertNull("only a part of it is there", KeptWindows.read("next", 200L, 900))
        assertNull(KeptWindows.read("next", 9_600L, 5_000))

        val asking = CompletableFuture<Unit>()
        KeptWindows.expectEnd("next", asking)
        val index = async { KeptWindows.read("next", 9_600L, 5_000) }
        delay(100)
        assertFalse("it is on its way", index.isCompleted)
        KeptWindows.add("next", read(9_000, 10_000))
        asking.complete(Unit)
        assertArrayEquals("nothing is behind the end of the file", file.copyOfRange(9_600, 10_000), index.await())
        assertNull(KeptWindows.read("next", 8_900L, 200))
        assertNull(KeptWindows.read("another", 200L, 700))
    }
}
