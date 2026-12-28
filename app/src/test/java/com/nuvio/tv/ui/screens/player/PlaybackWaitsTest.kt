package com.nuvio.tv.ui.screens.player

import androidx.media3.common.Player
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackWaitsTest {
    private var nowMs = 0L
    private val stops = ArrayList<Long>()
    private val waits = PlaybackWaits({ nowMs }) { stops.add(it) }
    private val place = mockk<Player.PositionInfo>()

    private fun jump() {
        waits.onPositionDiscontinuity(place, place, Player.DISCONTINUITY_REASON_SEEK)
        waits.onPlaybackStateChanged(Player.STATE_BUFFERING)
    }

    private fun readyAfter(ms: Long) {
        nowMs += ms
        waits.onPlaybackStateChanged(Player.STATE_READY)
    }

    @Test
    fun `tells waiting after a jump from a video that stops by itself`() {
        jump()
        readyAfter(4_500)
        waits.onPlaybackStateChanged(Player.STATE_BUFFERING)
        readyAfter(700)
        assertEquals(listOf(700L), stops)
        assertEquals("1 jumps that took 4500 ms to load, stopped 1 times by itself, for 700 ms", waits.toString())
    }

    @Test
    fun `several jumps before the video is there are one wait`() {
        jump()
        nowMs += 1_000
        jump()
        readyAfter(2_000)
        assertEquals("1 jumps that took 3000 ms to load, stopped 0 times by itself, for 0 ms", waits.toString())
    }

    @Test
    fun `a jump out of a video that had stopped is a jump`() {
        waits.onPlaybackStateChanged(Player.STATE_BUFFERING)
        nowMs += 5_000
        jump()
        readyAfter(1_000)
        assertEquals(emptyList<Long>(), stops)
        assertEquals("1 jumps that took 6000 ms to load, stopped 0 times by itself, for 0 ms", waits.toString())
    }

    @Test
    fun `a part that is left out is no jump, and what was not seen to begin does not count`() {
        readyAfter(500)
        waits.onPositionDiscontinuity(place, place, Player.DISCONTINUITY_REASON_INTERNAL)
        waits.onPlaybackStateChanged(Player.STATE_BUFFERING)
        readyAfter(300)
        assertEquals("0 jumps that took 0 ms to load, stopped 1 times by itself, for 300 ms", waits.toString())
    }
}
