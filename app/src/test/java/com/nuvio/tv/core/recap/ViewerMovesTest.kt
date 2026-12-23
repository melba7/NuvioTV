package com.nuvio.tv.core.recap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerMovesTest {
    private val recap = PlannedPart(RecapSegmentKind.RECAP, 0L, 137_000L, canBeLeftOut = false, endsInBlack = false)
    private val preview = PlannedPart(RecapSegmentKind.PREVIEW, 840_000L, 890_000L, canBeLeftOut = true, endsInBlack = true)
    private val parts = listOf(recap, preview)
    private val moves = ViewerMoves()
    private var nowMs = 1_000_000L
    private var positionMs = 0L
    private val over = ArrayList<ViewerMoves.Move>()

    /** Plays on for a while, and goes past the parts by itself as the app does. */
    private fun play(forMs: Long, skips: List<PlannedPart> = parts) {
        val untilMs = nowMs + forMs
        while (nowMs < untilMs) {
            moves.look(positionMs, nowMs, parts)?.let { over += it }
            nowMs += 250
            positionMs += 250
            skips.firstOrNull { positionMs in it.startMs until it.endMs && it != moves.insistedOn }?.let { positionMs = it.endMs }
        }
    }

    private fun open(atMs: Long) {
        positionMs = atMs
    }

    /** One press of a key. */
    private fun jump(byMs: Long) {
        positionMs = maxOf(0L, positionMs + byMs)
    }

    @Test
    fun `playback that goes past the parts is no move`() {
        open(800_000)
        play(forMs = 120_000)

        assertTrue(over.isEmpty())
        assertNull(moves.insistedOn)
    }

    @Test
    fun `several jumps in a row are one move`() {
        open(300_000)
        play(forMs = 5_000)
        repeat(3) {
            jump(10_000)
            play(forMs = 1_000)
        }
        jump(-10_000)
        play(forMs = 30_000)

        assertEquals(1, over.size)
        assertEquals(305_000.0, over[0].fromMs.toDouble(), 500.0)
        // Three steps ahead and one back, with a second of playback after each of the first three.
        assertEquals(328_000.0, over[0].toMs.toDouble(), 500.0)
        assertNull(over[0].skipped)
    }

    @Test
    fun `jumping ahead right after a part tells that there was more of it`() {
        open(137_200)
        play(forMs = 6_000)
        repeat(2) { jump(10_000) }
        play(forMs = 20_000)

        assertEquals(recap, over.single().skipped)
        assertEquals(163_200.0, over.single().toMs.toDouble(), 500.0)
    }

    @Test
    fun `going back into a part tells that something was missed`() {
        open(830_000)
        play(forMs = 14_000)
        repeat(3) { jump(-10_000) }
        play(forMs = 30_000, skips = emptyList())

        val move = over.single()
        assertEquals(preview, move.skipped)
        assertTrue(move.toMs in preview.startMs..preview.endMs)
    }

    @Test
    fun `who goes back to before a part a second time gets to see it`() {
        open(830_000)
        play(forMs = 13_000)
        jump(-60_000)
        play(forMs = 12_000)
        // It was skipped again.
        assertTrue(positionMs > preview.endMs)
        assertEquals(preview, moves.insistedOn)

        jump(-60_000)
        play(forMs = 40_000)

        assertTrue(positionMs in preview.startMs..preview.endMs)
        val move = over.single()
        assertEquals(preview, move.skipped)
        assertTrue(move.toMs < preview.startMs)
        assertTrue(move.isInsisted)
    }

    @Test
    fun `it is the same for who sees some of the scene before it first`() {
        open(830_000)
        play(forMs = 13_000)
        jump(-85_000)
        play(forMs = 35_000)
        assertTrue(positionMs > preview.endMs)
        assertEquals(preview, moves.insistedOn)

        jump(-85_000)
        play(forMs = 40_000)

        assertTrue(positionMs in preview.startMs..preview.endMs)
        assertEquals(listOf(false, true), over.map { it.isInsisted })
        assertEquals(listOf(preview, preview), over.map { it.skipped })
    }

    @Test
    fun `a part is skipped again when nobody comes back for it`() {
        open(830_000)
        play(forMs = 13_000)
        jump(-60_000)
        play(forMs = 12_000)
        assertEquals(preview, moves.insistedOn)

        play(forMs = 120_000)
        assertNull(moves.insistedOn)
    }

    @Test
    fun `a jump long after a part has nothing to do with it`() {
        open(830_000)
        play(forMs = 60_000)
        jump(-100_000)
        play(forMs = 12_000)

        assertNull(over.single().skipped)
    }

    @Test
    fun `a jump to before another part is a move of its own`() {
        open(300_000)
        play(forMs = 5_000)
        jump(530_000)
        play(forMs = 30_000)

        assertEquals(835_000.0, over.single().toMs.toDouble(), 500.0)
        assertNull(over.single().skipped)
        assertNull(moves.insistedOn)
    }
}
