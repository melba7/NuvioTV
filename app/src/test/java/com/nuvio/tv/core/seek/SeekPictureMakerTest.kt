@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.nuvio.tv.core.seek

import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SeekPictureMakerTest {
    @get:Rule
    val folder = TemporaryFolder()
    private lateinit var store: SeekPictureStore

    private var positionMs = 0L
    private var soughtMs: Long? = null
    private var hasRoom = true

    @Before
    fun open() {
        store = checkNotNull(SeekPictureStore.open(File(folder.root, "test.pictures")))
    }

    @After
    fun close() = store.close()

    private class Source(override val canReadMany: Boolean = true, lengthMs: Long = 600_000L) : KeyPictureSource {
        override val coding = PictureCoding("h264", ByteArray(0))
        override val timesMs = LongArray((lengthMs / 5_000).toInt()) { it * 5_000L }
        override val mark = 1L
        var readsMs = 100L
        var isGone = false
        val asked = ArrayList<Long>()
        val finished = ArrayList<Long>()
        var atOnce = 0
        var mostAtOnce = 0

        override suspend fun read(timeMs: Long): ByteArray? {
            asked += timeMs
            mostAtOnce = maxOf(mostAtOnce, ++atOnce)
            try {
                delay(readsMs)
            } finally {
                atOnce--
            }
            finished += timeMs
            return if (isGone) null else byteArrayOf((timeMs / 5_000).toByte())
        }
    }

    private class Shrinker : PictureShrinker {
        var rests = 0
        val awaited = ArrayList<Boolean>()
        override suspend fun shrink(coding: PictureCoding, stored: ByteArray, isAwaited: Boolean): ByteArray {
            awaited += isAwaited
            delay(80)
            return stored + 7
        }
        override suspend fun rest() {
            rests++
        }
    }

    private fun TestScope.maker(source: Source, shrinker: Shrinker) =
        SeekPictureMaker(source, store, shrinker, { positionMs }, { soughtMs }, { hasRoom }, { currentTime })

    @Test
    fun `all pictures are made while there is room, and then it rests`() = runTest {
        val source = Source()
        val shrinker = Shrinker()
        val maker = maker(source, shrinker)
        val job = launch { maker.run() }
        testScheduler.advanceTimeBy(60_000)
        assertEquals(60, store.size)
        assertEquals(60, maker.made)
        assertEquals(60L, maker.readBytes)
        assertArrayEquals(byteArrayOf(20, 7), store.read(100_000))
        assertEquals(2, source.mostAtOnce)
        assertTrue(shrinker.rests in 1..2)
        job.cancel()
    }

    @Test
    fun `nothing is read while the video needs everything`() = runTest {
        hasRoom = false
        val source = Source()
        val maker = maker(source, Shrinker())
        val job = launch { maker.run() }
        testScheduler.advanceTimeBy(30_000)
        assertEquals(0, source.asked.size)
        hasRoom = true
        testScheduler.advanceTimeBy(1_000)
        assertTrue(source.asked.isNotEmpty())
        job.cancel()
    }

    @Test
    fun `half of the time at least is a rest`() = runTest {
        val source = Source(canReadMany = false)
        val job = launch { maker(source, Shrinker()).run() }
        testScheduler.advanceTimeBy(3_600)
        // Each takes 180 ms.
        assertTrue("${source.asked.size}", source.asked.size in 9..11)
        assertEquals(1, source.mostAtOnce)
        job.cancel()
    }

    @Test
    fun `what is being read makes way for a jump and is read later`() = runTest {
        val source = Source().apply { readsMs = 1_000 }
        val maker = maker(source, Shrinker())
        val job = launch { maker.run() }
        testScheduler.advanceTimeBy(500)
        val stopped = source.asked.toList()
        assertEquals(2, stopped.size)
        hasRoom = false
        maker.stopReading()
        testScheduler.advanceTimeBy(5_000)
        assertEquals(stopped, source.asked)
        assertTrue(source.finished.isEmpty())
        hasRoom = true
        testScheduler.advanceTimeBy(120_000)
        assertTrue(source.finished.containsAll(stopped))
        job.cancel()
    }

    @Test
    fun `the place that the viewer looks for comes next, without a rest`() = runTest {
        val source = Source()
        val shrinker = Shrinker()
        val job = launch { maker(source, shrinker).run() }
        testScheduler.advanceTimeBy(1_000)
        assertFalse(true in shrinker.awaited)
        soughtMs = 400_000
        testScheduler.advanceTimeBy(1_000)
        assertTrue(store.nearest(400_000, 0) != null && store.nearest(410_000, 0) != null && store.nearest(390_000, 0) != null)
        assertTrue(true in shrinker.awaited)
        job.cancel()
    }

    @Test
    fun `it gives up on a server that does not answer, but not at once`() = runTest {
        val source = Source().apply { isGone = true }
        launch { maker(source, Shrinker()).run() }.join()
        assertTrue("${source.asked.size}", source.asked.size in 6..7)
        assertTrue("$currentTime", currentTime > 5_000)
        assertEquals(0, store.size)
    }

    @Test
    fun `one bad answer does not end it`() = runTest {
        val source = Source().apply { isGone = true }
        val job = launch { maker(source, Shrinker()).run() }
        testScheduler.advanceTimeBy(1_500)
        source.isGone = false
        testScheduler.advanceTimeBy(120_000)
        assertTrue("${store.size}", store.size >= 55)
        job.cancel()
    }
}
