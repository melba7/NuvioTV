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

    private fun next(isDone: Boolean = true): PictureQueue.Work = queue.next(everywhere)!!.also { if (isDone) queue.onDone(it) }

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
