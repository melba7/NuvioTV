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
    private var isTimeFor: (PictureNeed) -> Boolean = { hasRoom }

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
        val needs = ArrayList<PictureNeed>()
        var takesMs = 80L
        override suspend fun shrink(coding: PictureCoding, stored: ByteArray, need: PictureNeed): ByteArray {
            needs += need
            delay(takesMs)
            return stored + 7
        }
        override fun hurry() = Unit
        override suspend fun rest() {
            rests++
        }
    }

    private fun TestScope.maker(source: Source, shrinker: Shrinker) =
        SeekPictureMaker(source, store, shrinker, { positionMs }, { soughtMs?.let { listOf(it, it + 10_000, it - 10_000) }.orEmpty() }, { isTimeFor(it) }, { currentTime })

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
    fun `half of the time at least is a rest when they take long`() = runTest {
        // What is close by is there.
        for (timeMs in 0L..60_000L step 10_000L) store.add(timeMs, byteArrayOf(1))
        val source = Source(canReadMany = false)
        val job = launch { maker(source, Shrinker().apply { takesMs = 400 }).run() }
        testScheduler.advanceTimeBy(10_000)
        assertTrue("${source.asked.size}", source.asked.size in 9..11)
        assertEquals(1, source.mostAtOnce)
        job.cancel()
    }

    @Test
    fun `what the next presses lead to is there within a moment, without a rest`() = runTest {
        positionMs = 300_000
        isTimeFor = { it == PictureNeed.NEAR || currentTime > 2_000 }
        val shrinker = Shrinker()
        val job = launch { maker(Source(), shrinker).run() }
        // Two are read at once, and made one after the other.
        testScheduler.advanceTimeBy(270)
        assertTrue(store.nearest(310_000, 0) != null && store.nearest(290_000, 0) != null)
        testScheduler.advanceTimeBy(1_000)
        for (timeMs in 240_000L..360_000L step 10_000L) assertTrue("$timeMs", store.nearest(timeMs, 10_000) != null)
        assertEquals(12, store.size)
        assertEquals(setOf(PictureNeed.NEAR), shrinker.needs.toSet())
        job.cancel()
    }

    @Test
    fun `the place that is looked at does not wait for more than the one that is being made`() = runTest {
        // One at a time, as on the TV, and as slow as in 4K.
        val lock = kotlinx.coroutines.sync.Mutex()
        val shrinker = object : PictureShrinker {
            override suspend fun shrink(coding: PictureCoding, stored: ByteArray, need: PictureNeed): ByteArray {
                lock.lock()
                delay(500)
                lock.unlock()
                return stored
            }
            override fun hurry() = Unit
            override suspend fun rest() = Unit
        }
        val maker = SeekPictureMaker(Source(), store, shrinker, { positionMs }, { listOfNotNull(soughtMs) }, { true }, { currentTime })
        val job = launch { maker.run() }
        testScheduler.advanceTimeBy(2_350)
        soughtMs = 400_000
        maker.hurry()
        testScheduler.advanceTimeBy(1_010)
        assertTrue("$currentTime", store.nearest(400_000, 0) != null)
        testScheduler.advanceTimeBy(60_000)
        assertEquals(60, store.size)
        job.cancel()
    }

    @Test
    fun `nobody rests or waits once the viewer looks for a place`() = runTest {
        val source = Source(canReadMany = false)
        val shrinker = Shrinker().apply { takesMs = 1_500 }
        val maker = maker(source, shrinker)
        val job = launch { maker.run() }
        // It rests after one of those that are far away.
        while (PictureNeed.SPARSE !in shrinker.needs) testScheduler.advanceTimeBy(100)
        testScheduler.advanceTimeBy(1_600)
        val asked = source.asked.size
        soughtMs = 400_000
        testScheduler.advanceTimeBy(50)
        assertEquals(asked, source.asked.size)
        maker.hurry()
        testScheduler.advanceTimeBy(1)
        assertEquals(400_000L, source.asked.last())
        job.cancel()
    }

    @Test
    fun `what is being read makes way for a jump and is read later`() = runTest {
        // What is close by is there. That would be read on.
        for (timeMs in 0L..60_000L step 10_000L) store.add(timeMs, byteArrayOf(1))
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
        assertFalse(PictureNeed.SOUGHT in shrinker.needs)
        soughtMs = 400_000
        testScheduler.advanceTimeBy(1_000)
        assertTrue(store.nearest(400_000, 0) != null && store.nearest(410_000, 0) != null && store.nearest(390_000, 0) != null)
        assertTrue(PictureNeed.SOUGHT in shrinker.needs)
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
