package com.nuvio.tv.ui.screens.player

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class KeptStartsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file = Random(7).nextBytes(100_000)
    private val directory by lazy { File(folder.root, "starts") }
    private val starts by lazy { KeptStarts(directory) }

    private fun piece(from: Int, until: Int) = KeptWindow(from.toLong(), file.copyOfRange(from, until))

    private fun store(episode: String, startMs: Long = 152_152L, name: String = "Show.S01E02.mkv", in_: KeptStarts = starts): Boolean? =
        in_.write(episode, name, file.size.toLong(), startMs, mostBytes = 50_000L)?.use { writer ->
            for ((from, until) in listOf(0 to 5_000, 90_000 to 95_000, 95_000 to 100_000, 40_000 to 45_000, 45_000 to 60_000)) writer.add(piece(from, until))
            writer.finish()
        }

    @After
    fun tearDown() = AwaitedAddress.forget()

    @Test
    fun `what was stored of an episode is there again`() {
        assertEquals(true, store("tt1:x-S1E2"))

        val start = starts.load("tt1:x-S1E2", "show.s01e02.MKV ")!!
        assertEquals(file.size.toLong(), start.totalBytes)
        assertEquals(152_152L, start.startMs)
        // Pieces that follow each other are one window.
        assertEquals(listOf(0L to 5_000, 90_000L to 10_000, 40_000L to 20_000), start.windows.map { it.startPosition to it.bytes.size })
        for (window in start.windows) assertArrayEquals(file.copyOfRange(window.startPosition.toInt(), window.endPosition.toInt()), window.bytes)
        assertTrue(starts.has("tt1:x-S1E2", 152_152L))
        assertFalse(starts.has("tt1:x-S1E2", 140_000L))
        assertFalse(starts.has("tt1:x-S1E3", 152_152L))
    }

    @Test
    fun `nothing is taken from another file of the episode`() {
        store("a")

        assertNull(starts.load("a", "Show.S01E02.Other.mkv"))
        assertNull(starts.load("a", null))
        assertNull(starts.load("b", "Show.S01E02.mkv"))
        starts.delete("a")
        assertNull(starts.load("a", "Show.S01E02.mkv"))
    }

    @Test
    fun `a file without a name is not stored`() {
        assertNull(starts.write("a", null, 100L, 0L, 10L))
        assertNull(starts.write("a", " ", 100L, 0L, 10L))
    }

    @Test
    fun `the video that a link leads to is known by its size and its beginning`() {
        store("a")
        val start = starts.load("a", "Show.S01E02.mkv")!!

        assertTrue(start.isOf(LinkHead("http://x/1", file.size.toLong(), file.copyOf(4_000))))
        assertTrue(start.isOf(LinkHead("http://x/1", file.size.toLong(), file.copyOf(6_000))))
        assertFalse(start.isOf(LinkHead("http://x/1", file.size + 1L, file.copyOf(4_000))))
        assertFalse(start.isOf(LinkHead("http://x/1", file.size.toLong(), file.copyOf(4_000).also { it[3_999]++ })))
    }

    @Test
    fun `what was not finished leaves the one before it as it was`() {
        store("a", startMs = 1L)

        starts.write("a", "Show.S01E02.mkv", 10L, 2L, 10L)!!.use { it.add(piece(0, 5_000)) }

        assertEquals(1L, starts.load("a", "Show.S01E02.mkv")?.startMs)
        assertEquals(listOf("a.start"), directory.list()!!.toList())
    }

    @Test
    fun `what an app left behind that was closed while it wrote is removed`() {
        starts.write("a", "Show.S01E02.mkv", 10L, 2L, 10L)!!.add(piece(0, 5_000))
        assertNull(starts.load("a", "Show.S01E02.mkv"))

        store("b")

        assertEquals(listOf("b.start"), directory.list()!!.toList())
    }

    @Test
    fun `a damaged file is not used`() {
        store("a")
        val stored = File(directory, "a.start")
        val bytes = stored.readBytes()
        for (at in listOf(0, 30, 3_000, 20_000, bytes.size - 60)) {
            stored.writeBytes(bytes.copyOf().also { it[at] = (it[at] + 1).toByte() })
            assertNull("damaged at $at", starts.load("a", "Show.S01E02.mkv"))
        }
        for (length in listOf(0, 3, 27, 5_000, bytes.size - 1)) {
            stored.writeBytes(bytes.copyOf(length))
            assertNull("cut off at $length", starts.load("a", "Show.S01E02.mkv"))
        }
        stored.writeBytes(bytes)
        assertNotNull(starts.load("a", "Show.S01E02.mkv"))
    }

    @Test
    fun `only the last ones are kept`() {
        for ((i, name) in listOf("a", "b", "c", "d", "e").withIndex()) {
            store(name)
            File(directory, "$name.start").setLastModified(1_000_000L * (i + 1))
        }
        store("f")

        assertEquals(listOf("c.start", "d.start", "e.start", "f.start"), directory.list()!!.sorted())
    }

    @Test
    fun `a device that is short of space is left alone`() {
        val full = object : File(folder.root, "full") {
            override fun getUsableSpace() = 100L * 1024 * 1024
        }
        assertNull(store("a", in_ = KeptStarts(full)))
    }

    @Test
    fun `whoever needs more of the video waits until its link has answered`() {
        assertNull("nobody asks", AwaitedAddress.of("link"))
        AwaitedAddress.ask("link")
        assertTrue(AwaitedAddress.isAsked("link"))
        assertFalse(AwaitedAddress.isAsked("another"))
        assertNull(AwaitedAddress.of("another"))

        val waiting = CompletableFuture.supplyAsync { AwaitedAddress.of("link") }
        Thread.sleep(200)
        assertFalse(waiting.isDone)
        AwaitedAddress.answer("another", "http://wrong")
        AwaitedAddress.answer("link", "http://served")

        assertEquals("http://served", waiting.get(2, TimeUnit.SECONDS))
        assertFalse(AwaitedAddress.isAsked("link"))
        assertEquals("http://served", AwaitedAddress.of("link"))
    }

    @Test
    fun `nobody goes on waiting for a link that is no longer asked`() {
        for (giveUp in listOf<() -> Unit>({ AwaitedAddress.forget() }, { AwaitedAddress.ask("another") })) {
            AwaitedAddress.ask("link")
            val waiting = CompletableFuture.supplyAsync { runCatching { AwaitedAddress.of("link") }.exceptionOrNull() }
            Thread.sleep(200)

            giveUp()

            assertTrue(waiting.get(2, TimeUnit.SECONDS) is IOException)
            assertNull(AwaitedAddress.of("link"))
        }
    }

    @Test
    fun `the player can stop a thread that waits`() {
        AwaitedAddress.ask("link")
        var failure: Throwable? = null
        var isInterrupted = false
        val waiting = thread {
            failure = runCatching { AwaitedAddress.of("link") }.exceptionOrNull()
            isInterrupted = Thread.currentThread().isInterrupted
        }
        Thread.sleep(200)

        waiting.interrupt()
        waiting.join(2_000)

        assertTrue("$failure", failure is InterruptedIOException)
        assertTrue("it is told to whoever looks next", isInterrupted)
        assertTrue(AwaitedAddress.isAsked("link"))
    }
}
