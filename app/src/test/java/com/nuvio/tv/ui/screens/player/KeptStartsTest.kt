package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.recap.ByteRangeSource
import com.nuvio.tv.core.recap.MatroskaSubtitleTextReader
import com.nuvio.tv.core.recap.RecapTestVideo
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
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
        directory.mkdirs()
        File(directory, "a.start.tmp").writeBytes(file)
        assertNull(starts.load("a", "Show.S01E02.mkv"))

        store("b")

        assertEquals(listOf("b.start"), directory.list()!!.toList())
    }

    @Test
    fun `two of them can be stored at the same time, but not two of the same episode`() {
        starts.write("a", "Show.S01E02.mkv", 10L, 2L, 10L)!!.use { a ->
            a.add(piece(0, 5_000))
            assertNull(KeptStarts(directory).write("a", "Show.S01E02.mkv", 10L, 3L, 10L))
            assertEquals(true, store("b"))
            assertTrue(a.finish())
        }

        assertEquals(2L, starts.load("a", "Show.S01E02.mkv")?.startMs)
        assertEquals(152_152L, starts.load("b", "Show.S01E02.mkv")?.startMs)
        assertEquals("the next one can be stored", true, store("a"))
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

    /** A video of a minute, with a key picture every two seconds. */
    private val video by lazy {
        RecapTestVideo.build(pictures = List(60 * 24) { RecapTestVideo.Picture(it * 1_001L / 24, if (it % 48 == 0) 20_000 else 2_000, isKey = it % 48 == 0) })
    }
    private val head by lazy { LinkHead("http://served", video.size.toLong(), video.copyOf(256 * 1024)) }
    private val inMemory = ByteRangeSource { start, length -> video.copyOfRange(start.toInt(), minOf(video.size, start.toInt() + length)) }

    /** Where in the file is what a player reads to begin at [placeMs], and to go on for as long as a start is. */
    private fun bytesAt(placeMs: Long): LongRange = runBlocking {
        MatroskaSubtitleTextReader(inMemory).run { open(); bytesToPlay(placeMs, 20_000)!! }
    }

    @Test
    fun `a start is all that a player reads to begin at a place`() = runBlocking {
        val placeMs = 20_020L
        val read = ArrayList<KeptWindow>()

        val stored = starts.store("a", "Show.S01E02.mkv", head, listOf(placeMs..placeMs + 20_000), inMemory, read::add)

        assertTrue(stored.isWhole && stored.isOnDevice)
        assertEquals(read.sumOf { it.bytes.size.toLong() }, stored.bytes)
        val start = starts.load("a", "Show.S01E02.mkv")!!
        assertEquals(placeMs, start.startMs)
        assertTrue(start.isOf(head))
        val place = start.windows.single { bytesAt(placeMs).first in it.startPosition until it.endPosition }
        assertTrue("from a moment before the place", place.startPosition in bytesAt(placeMs - 2_100).first until bytesAt(placeMs).first)
        assertEquals(bytesAt(placeMs).last + 1, place.endPosition)
        for (window in start.windows) assertArrayEquals(video.copyOfRange(window.startPosition.toInt(), window.endPosition.toInt()), window.bytes)
    }

    @Test
    fun `half of a start is still stored, but not less`() = runBlocking {
        val all = bytesAt(19_000L)
        for ((share, isKept) in listOf(0.9 to true, 0.2 to false, 0.0 to false)) {
            val end = all.first + ((all.last - all.first) * share).toLong()
            // The rest of it comes in pieces that are smaller than what is asked for.
            val broken = ByteRangeSource { start, length ->
                if (start >= end) null else video.copyOfRange(start.toInt(), minOf(end, start + length, start + 100_000).toInt())
            }

            val stored = starts.store("a$share", "Show.S01E02.mkv", head, listOf(20_020L..40_020L), broken)

            assertFalse(stored.isWhole)
            assertEquals("$share", isKept, stored.isOnDevice)
            assertEquals("$share", isKept, starts.load("a$share", "Show.S01E02.mkv") != null)
        }
    }

    @Test
    fun `what is behind a part that is soon skipped belongs to the start`() = runBlocking {
        val played = listOf(10_010L..14_000L, 40_040L..56_000L)
        val placesInFile = played.map { bytesAt(it.first).first }

        assertTrue(starts.store("a", "Show.S01E02.mkv", head, played, inMemory).isWhole)

        val start = starts.load("a", "Show.S01E02.mkv")!!
        assertEquals(10_010L, start.startMs)
        val windows = placesInFile.map { place -> start.windows.single { place in it.startPosition until it.endPosition } }
        assertTrue("without the part itself", windows[0].endPosition < windows[1].startPosition)

        // The part can end where nothing is loaded, and the TV is off by now.
        val untilThere = ByteRangeSource { from, length -> if (from in windows[0].endPosition..placesInFile[1]) null else inMemory.read(from, length) }
        val stored = starts.store("b", "Show.S01E02.mkv", head, played, untilThere)
        assertTrue(stored.isOnDevice && !stored.isWhole)
    }

    @Test
    fun `what is skipped is not what the viewer sees first`() {
        val parts = listOf(0L..125_000L, 746_000L..782_000L, 784_000L..800_000L, 1_500_000L..1_530_000L)

        assertEquals(listOf(0L..20_000L), KeptStarts.playedFrom(0L, emptyList()))
        assertEquals(listOf(125_000L..145_000L), KeptStarts.playedFrom(125_000L, parts))
        assertEquals("it begins too late", listOf(726_000L..746_000L), KeptStarts.playedFrom(726_000L, parts))
        assertEquals(listOf(740_000L..746_000L, 782_000L..784_000L, 800_000L..812_000L), KeptStarts.playedFrom(740_000L, parts))
        assertEquals("its last moment is played", listOf(1_529_500L..1_549_500L), KeptStarts.playedFrom(1_529_500L, parts))
    }

    @Test
    fun `a file that is no such video is not stored`() = runBlocking {
        val other = LinkHead("http://served", file.size.toLong(), file)

        assertFalse(starts.store("a", "Show.S01E02.mkv", other, listOf(20_020L..40_020L), { _, _ -> file }).isOnDevice)

        assertEquals(emptyList<String>(), directory.list()!!.toList())
    }

    @Test
    fun `the place that the viewer leaves is stored from what the player has loaded`() {
        val isClosed = CompletableFuture<Unit>()
        val loaded = object : ParallelRangeDataSource.LoadedVideo {
            override fun read(start: Long, length: Int): ByteArray? {
                assertFalse("it is read while it is held", isClosed.isDone)
                return runBlocking { inMemory.read(start, length) }
            }

            override fun close() {
                isClosed.complete(Unit)
            }
        }
        val keeper = PlaceKeeper("link", "a", "Show.S01E02.mkv", head, emptyList()) { ByteRangeSource { _, _ -> error("nobody has to ask the server") } }

        keeper.keep(starts, listOf(30_030L..50_030L), loaded)

        isClosed.get(5, TimeUnit.SECONDS)
        val start = starts.load("a", "Show.S01E02.mkv")!!
        assertEquals(30_030L, start.startMs)
        assertTrue(bytesAt(30_030L).first in start.windows.last().run { startPosition until endPosition })
    }

    @Test
    fun `an index at the very end of a file is not read again`() {
        val small = RecapTestVideo.build(pictures = List(60) { RecapTestVideo.Picture(it * 1_001L, 500, isKey = true) })
        val beginning = LinkHead("http://served", small.size.toLong(), small.copyOf(1_000))
        val isClosed = CompletableFuture<Unit>()
        val nothing = object : ParallelRangeDataSource.LoadedVideo {
            override fun read(start: Long, length: Int): ByteArray? = null
            override fun close() {
                isClosed.complete(Unit)
            }
        }
        val asked = ArrayList<Long>()
        val keeper = PlaceKeeper("link", "a", "Show.S01E02.mkv", beginning, listOf(KeptWindow(0L, small, isEnd = true))) {
            ByteRangeSource { start, _ -> asked.add(start).let { null } }
        }

        keeper.keep(starts, listOf(30_030L..50_030L), nothing)

        isClosed.get(5, TimeUnit.SECONDS)
        assertEquals(emptyList<Long>(), asked)
        assertEquals(30_030L, starts.load("a", "Show.S01E02.mkv")?.startMs)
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
