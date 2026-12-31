package com.nuvio.tv.core.seek

import java.util.TreeSet
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeekPictureOrderTest {
    private val there = TreeSet<Long>()

    private fun order(times: List<Long>) = SeekPictureOrder(times.toLongArray()) { timeMs, withinMs ->
        listOfNotNull(there.floor(timeMs), there.ceiling(timeMs)).minByOrNull { abs(it - timeMs) }?.takeIf { abs(it - timeMs) <= withinMs }
    }

    private fun SeekPictureOrder.make(positionMs: Long, soughtMs: Long? = null): Long? = next(positionMs, around(soughtMs))?.timeMs?.also { there.add(it) }

    private fun around(placeMs: Long?) = placeMs?.let { listOf(it, it + 10_000, it - 10_000) }.orEmpty()

    /** Every two seconds, for an hour. */
    private val often = (0L until 3_600_000L step 2_000L).toList()

    @Test
    fun `it begins around the position and goes on over the whole video`() {
        val order = order(often)
        val first = List(12) { checkNotNull(order.make(1_000_000)) }
        assertEquals((940_000L..1_060_000L step 10_000).toList() - 1_000_000L, first.sorted())
        assertEquals("where the next press goes comes first", listOf(1_010_000L, 990_000L, 1_020_000L), first.take(3))
        // These are two minutes apart, from the beginning to the end, and one of them is there already.
        repeat(30) { order.make(1_000_000) }
        for (placeMs in 0L until 3_600_000L step 10_000L) assertTrue("$placeMs", there.any { abs(it - placeMs) <= 120_000 })
    }

    @Test
    fun `in the end there is one for every ten seconds, and no more`() {
        val order = order(often)
        while (order.make(500_000) != null) assertTrue(there.size <= 361)
        assertEquals("one at both ends", 361, there.size)
        for (placeMs in 0L until 3_600_000L step 10_000L) assertTrue("$placeMs", there.any { abs(it - placeMs) <= 5_000 })
    }

    @Test
    fun `the place that is looked for goes before everything else`() {
        val order = order(often)
        repeat(3) { order.make(1_000_000) }
        assertEquals(3_000_000L, order.make(1_000_000, soughtMs = 3_001_000))
        assertEquals(setOf(2_990_000L, 3_010_000L), setOf(order.make(1_000_000, 3_000_000), order.make(1_000_000, 3_000_000)))
        assertEquals("then it goes on around the position", true, checkNotNull(order.make(1_000_000, 3_000_000)) < 1_100_000)
    }

    @Test
    fun `one that is being made is not made twice, and one that was given back is`() {
        val order = order(often)
        val first = checkNotNull(order.next(1_000_000)).timeMs
        assertTrue(order.next(1_000_000)?.timeMs != first)
        order.giveBack(first)
        assertEquals(first, order.next(1_000_000)?.timeMs)
    }

    @Test
    fun `it comes to an end when all are there, until one is given back`() {
        val order = order(often)
        var last = 0L
        while (true) last = order.make(0) ?: break
        assertNull(order.next(2_000_000))
        there.remove(last)
        order.giveBack(last)
        assertEquals(last, order.next(0)?.timeMs)
    }

    @Test
    fun `only what there is time for is made`() {
        val order = order(often)
        assertNull(order.next(1_000_000, around(3_000_000)) { false })
        assertEquals(3_000_000L, order.next(1_000_000, around(3_000_000)) { it == PictureNeed.SOUGHT }?.timeMs)
        assertNull(order.next(1_000_000) { it == PictureNeed.SOUGHT })
        val near = generateSequence { order.next(1_000_000) { it == PictureNeed.NEAR }?.also { there.add(it.timeMs) } }.toList()
        assertEquals(12, near.size)
        assertTrue(near.all { it.need == PictureNeed.NEAR })
        val needs = generateSequence { order.next(1_000_000)?.also { there.add(it.timeMs) }?.need }.toList()
        assertEquals("few that are far apart come first", needs.sorted(), needs)
        assertEquals(setOf(PictureNeed.SPARSE, PictureNeed.GAP), needs.toSet())
        // One a minute, but for what is there already.
        assertTrue("${needs.count { it == PictureNeed.SPARSE }}", needs.count { it == PictureNeed.SPARSE } in 57..61)
    }

    @Test
    fun `key pictures that are far apart are all made`() {
        val seldom = listOf(0L, 25_000L, 61_000L, 200_000L, 205_000L)
        val order = order(seldom)
        while (order.make(100_000) != null) Unit
        assertEquals(seldom, there.toList())
        assertNull(order(emptyList()).next(0))
    }
}
