package com.nuvio.tv.ui.screens.player

import androidx.media3.common.Format
import com.nuvio.tv.core.recap.PictureLooks
import com.nuvio.tv.ui.screens.player.PictureGroup.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureQueueTest {
    private val queue = PictureQueue(maxBytes = 100_000)
    private val everywhere = listOf(0L..Long.MAX_VALUE)

    @Test
    fun `key pictures come first, then those in which a sign can show, and the rest at the end`() {
        queue.add(group(0, isAtCut = true))
        queue.add(group(2_000, isKeyOnly = true))
        queue.add(group(4_000, isClose = true, isAtCut = true))
        queue.add(group(6_000, isClose = true))
        queue.add(group(8_000, isClose = true))

        assertEquals(
            listOf(
                8_000L to Step.KEY, 6_000L to Step.KEY, 4_000L to Step.KEY,
                4_000L to Step.SIGN, 8_000L to Step.SIGN, 6_000L to Step.SIGN,
                0L to Step.KEY, 2_000L to Step.KEY,
                8_000L to Step.ALL, 6_000L to Step.ALL, 4_000L to Step.ALL,
                0L to Step.SIGN,
            ),
            work(everywhere),
        )
        assertTrue(queue.isEmpty)
    }

    @Test
    fun `what is not wanted any more is left out, but for the key pictures`() {
        for (i in 0L..4L) queue.add(group(i * 2_000, isClose = true))
        repeat(6) { queue.onDone(queue.next(everywhere)!!) }

        // The sign has been seen, and only the pictures around the start are still needed.
        assertEquals(listOf(4_000L to Step.SIGN, 4_000L to Step.ALL), work(listOf(4_500L..5_000L)))
        assertTrue(queue.isEmpty)
        queue.add(group(10_000, isClose = true))
        assertEquals(listOf(10_000L to Step.KEY), work(emptyList()))
    }

    @Test
    fun `a sign is looked for in the pictures shown soon after the key picture`() {
        // They are not stored in the order they are shown.
        val group = group(10_000, isClose = true, times = listOf(10_000, 10_160, 10_080, 10_640, 10_560, 11_120, 10_800))
        queue.add(group)

        assertEquals(listOf(10_000L), next().pictures.map { it.timeMs })
        assertEquals(listOf(10_000L, 10_160L, 10_080L, 10_640L, 10_560L), next().pictures.map { it.timeMs })
        assertEquals(group.pictures, next().pictures)
    }

    @Test
    fun `a few pictures at the end are not left for later`() {
        val short = group(0, isClose = true, times = listOf(0, 200, 640, 960))
        val shorter = group(1_000, isClose = true, times = listOf(1_000, 1_160, 1_080, 1_400))
        queue.add(short)
        queue.add(shorter)

        val work = generateSequence { queue.next(everywhere)?.also { queue.onDone(it) } }.toList()
        assertEquals(listOf(1_000L to Step.KEY, 0L to Step.KEY, 0L to Step.SIGN), work.map { it.group.keyMs to it.step })
        assertEquals(listOf(shorter.pictures, short.pictures.take(1), short.pictures), work.map { it.pictures })
        // Elsewhere nobody wants to know exactly.
        queue.add(group(2_000, isAtCut = true, times = listOf(2_000, 2_200, 2_640, 2_720)))
        assertEquals(listOf(1, 3), List(2) { next().pictures.size })
        assertTrue(queue.isEmpty)
    }

    @Test
    fun `where key pictures are far apart a sign is only looked for behind those at a cut`() {
        queue.add(group(0, isClose = true, isShort = false))
        queue.add(group(10_000, isClose = true, isShort = false, isAtCut = true))

        assertEquals(
            listOf(10_000L to Step.KEY, 0L to Step.KEY, 10_000L to Step.SIGN, 10_000L to Step.ALL, 0L to Step.ALL),
            work(everywhere),
        )
    }

    @Test
    fun `when there is no room left the key pictures have to do, and then nothing`() {
        repeat(3) { queue.add(group(it * 2_000L, isClose = true, bytes = 8_000)) }
        val steps = work(everywhere).groupBy({ it.first }, { it.second })
        assertEquals(listOf(Step.KEY, Step.SIGN, Step.ALL), steps[0L])
        assertEquals(listOf(Step.KEY), steps[2_000L])
        assertEquals(listOf(Step.KEY), steps[4_000L])

        repeat(20) { queue.add(group(it * 2_000L, isKeyOnly = true, bytes = 8_000)) }
        assertEquals(15, work(everywhere).size)
        // What is done makes room again.
        queue.add(group(0, isClose = true, bytes = 8_000))
        assertEquals(3, work(everywhere).size)
    }

    @Test
    fun `nothing is left after a jump, not even of what is being looked at`() {
        queue.add(group(0, isClose = true, bytes = 8_000))
        val work = next(isDone = false)
        queue.clear()
        queue.onDone(work)

        assertNull(queue.next(everywhere))
        queue.add(group(60_000, isClose = true, bytes = 8_000))
        assertEquals(3, work(everywhere).size)
    }

    @Test
    fun `where a sign turns up all pictures that were kept are looked at, once`() {
        for (i in 0L..5L) {
            queue.keep(group(i * 2_000, isClose = true))
            queue.add(group(i * 2_000, isKeyOnly = true))
        }
        // Nobody wants more than the key pictures until one of them shows a sign.
        assertEquals(List(6) { it * 2_000L to Step.KEY }, work(emptyList()))
        assertTrue(queue.isEmpty)

        val around = listOf(3_500L..7_500L)
        val first = queue.next(around)!!
        assertEquals(6_000L to Step.ALL, first.group.keyMs to first.step)
        assertEquals(8, first.pictures.size)
        queue.onDone(first)
        assertEquals(listOf(4_000L to Step.ALL, 2_000L to Step.ALL), work(around))
        assertNull(queue.next(around))
        // The rest is still there.
        assertEquals(listOf(8_000L to Step.ALL), work(listOf(8_500L..9_000L)))
    }

    @Test
    fun `where a sign has been seen the pictures come first with which the preview can begin`() {
        for (i in 0L..3L) queue.add(group(i * 2_000, isClose = true))
        queue.add(group(8_000, isKeyOnly = true))
        // The key picture at 4 seconds shows the sign of a preview that began before it.
        val atSigns = listOf(2_300L..3_800L, 1_400L..4_500L)
        val work = work(atSigns.takeLast(1), atSigns)

        assertEquals(
            listOf(6_000L to Step.KEY, 4_000L to Step.KEY, 2_000L to Step.KEY, 0L to Step.KEY) +
                listOf(2_000L to Step.ALL, 4_000L to Step.ALL, 0L to Step.ALL, 8_000L to Step.KEY),
            work.map { it.group.keyMs to it.step },
        )
        // No more than it takes to see the sign come up.
        assertEquals(listOf(8, 3, 8), work.subList(4, 7).map { it.pictures.size })
        assertTrue(queue.isEmpty)
    }

    @Test
    fun `of the pictures that were kept only those are looked at that tell of the start`() {
        for (i in 0L..3L) queue.keep(group(i * 6_000, isClose = true, times = List(24) { i * 6_000 + it * 250L }))
        fun pictures(vararg atSigns: LongRange) =
            work(atSigns.toList(), atSigns.toList()).map { work -> work.group.keyMs to work.pictures.last().timeMs }

        assertEquals(listOf(6_000L to 9_000L), pictures(7_000L..7_400L, 6_100L..9_100L))
        assertTrue(pictures(7_000L..7_400L, 6_100L..8_900L).isEmpty())
        // It turns out to go on for longer, and to have begun earlier.
        assertEquals(listOf(6_000L to 10_000L, 0L to 5_750L), pictures(7_000L..7_400L, 5_500L..10_100L))
        assertTrue(pictures(0L..10_000L).isEmpty())
        assertEquals(listOf(6_000L to 11_750L), pictures(10_500L..11_700L))
    }

    @Test
    fun `where key pictures are far apart a sign is searched for between them`() {
        val times = List(24) { it * 250L }
        for (i in 0L..3L) queue.keep(group(i * 6_000, isClose = true, times = times.map { i * 6_000 + it }))
        queue.keep(group(24_000, isClose = true, times = listOf(24_000, 24_500, 25_000)))
        val searched = listOf(7_000L..30_000L, 0L..7_000L)

        val found = generateSequence { queue.next(emptyList(), searched)?.also { queue.onDone(it) } }.toList()
        // The next key picture shows those that come up later, and has been looked at already where they are close together.
        assertEquals(listOf(6_000L, 12_000L, 18_000L, 0L).map { it to Step.SEARCH }, found.map { it.group.keyMs to it.step })
        assertEquals(List(18) { 6_000 + it * 250L }, found[0].pictures.map { it.timeMs }.toList())

        // Around the sign all have to be known. Where they have been looked at that is so by now.
        assertNull(queue.next(listOf(12_500L..15_500L), searched))
        assertEquals(listOf(12_000L to Step.ALL), work(listOf(13_000L..16_500L)))
        assertNull(queue.next(listOf(13_000L..16_500L), searched))
        // What is new comes first.
        queue.keep(group(30_000, isClose = true, times = times.map { 30_000 + it }))
        queue.add(group(36_000, isAtCut = true))
        val next = generateSequence { queue.next(listOf(5_000L..6_500L), listOf(0L..40_000L))?.also { queue.onDone(it) } }.toList()
        assertEquals(
            listOf(36_000L to Step.KEY, 0L to Step.ALL, 36_000L to Step.SIGN, 30_000L to Step.SEARCH),
            next.map { it.group.keyMs to it.step },
        )
    }

    @Test
    fun `the last pictures are kept as long as those that wait leave room`() {
        for (i in 0L..19L) queue.keep(group(i * 2_000, isClose = true, bytes = 1_000))
        val all = listOf(0L..60_000L)
        queue.add(group(40_000, isClose = true, bytes = 5_000))

        assertEquals(listOf(40_000L to Step.KEY, 40_000L to Step.SIGN, 40_000L to Step.ALL), work(listOf(40_000L..41_000L)))
        assertEquals(listOf(38_000L, 36_000L, 34_000L, 32_000L, 30_000L, 28_000L, 26_000L), work(all).map { it.first })
        // Nothing of it is left after a jump.
        queue.keep(group(60_000, isClose = true))
        queue.clear()
        assertNull(queue.next(all))

        val smaller = PictureQueue(maxBytes = 100_000, maxKeptBytes = 20_000)
        for (i in 0L..19L) smaller.keep(group(i * 2_000, isClose = true, bytes = 1_000))
        assertEquals(listOf(38_000L, 36_000L), generateSequence { smaller.next(all)?.also { smaller.onDone(it) } }.map { it.group.keyMs }.toList())
    }

    @Test
    fun `what comes before the place where playback begins is not looked at`() {
        for (i in 0L..4L) queue.add(group(i * 2_000, isClose = i == 1L, isAtCut = i == 2L))

        val looked = generateSequence { queue.next(everywhere, fromMs = 5_500L)?.also { queue.onDone(it) } }.map { it.group.keyMs to it.step }.toList()

        // That place is shown in the third group.
        assertEquals(listOf(4_000L to Step.KEY, 6_000L to Step.KEY, 8_000L to Step.KEY, 4_000L to Step.SIGN), looked)
        assertTrue(queue.isEmpty)
    }

    private fun next(isDone: Boolean = true): PictureQueue.Work = queue.next(everywhere)!!.also { if (isDone) queue.onDone(it) }

    private fun work(closely: List<LongRange>, atSigns: List<LongRange>): List<PictureQueue.Work> =
        generateSequence { queue.next(closely, atSigns = atSigns)?.also { queue.onDone(it) } }.toList()

    /** Does all there is to do. */
    private fun work(closely: List<LongRange>): List<Pair<Long, Step>> =
        generateSequence { queue.next(closely)?.also { queue.onDone(it) } }.map { it.group.keyMs to it.step }.toList()

    private fun group(
        keyMs: Long,
        isClose: Boolean = false,
        isShort: Boolean = true,
        isAtCut: Boolean = false,
        isKeyOnly: Boolean = false,
        times: List<Long> = if (isKeyOnly) listOf(keyMs) else List(8) { keyMs + it * 240 },
        bytes: Int = 100,
    ) = PictureGroup(Format.Builder().build(), ByteArray(0), PictureLooks(), isClose, isShort).also { group ->
        group.isAtCut = isAtCut
        for (timeMs in times) group.add(PictureGroup.Picture(timeMs, ByteArray(bytes)))
    }
}
