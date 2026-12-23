@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LoadThroughControlTest {
    private val stock = DefaultLoadControl.Builder().build()
    private var neededUntilUs = 0L
    private val control = LoadThroughControl(stock, maxBytes = 1_000_000L) { neededUntilUs }

    @Before
    fun prepare() = control.onPrepared(PlayerId.UNSET)

    @Test
    fun `loads what the player's own rules want`() {
        assertTrue(control.shouldContinueLoading(at(positionUs = 100_000_000, bufferedUs = 20_000_000)))
        assertFalse(control.shouldContinueLoading(at(positionUs = 100_000_000, bufferedUs = 50_000_000)))
    }

    @Test
    fun `goes on until the end of a part is there`() {
        neededUntilUs = 170_000_000
        assertTrue(control.shouldContinueLoading(at(positionUs = 100_000_000, bufferedUs = 50_000_000)))
        assertTrue(control.shouldContinueLoading(at(positionUs = 100_000_000, bufferedUs = 69_000_000)))
        assertFalse(control.shouldContinueLoading(at(positionUs = 100_000_000, bufferedUs = 70_000_000)))
    }

    @Test
    fun `stops when it takes too much memory`() {
        neededUntilUs = 170_000_000
        val taken = List(20) { control.allocator.allocate() }
        assertTrue(control.allocator.totalBytesAllocated > 1_000_000)
        assertFalse(control.shouldContinueLoading(at(positionUs = 100_000_000, bufferedUs = 50_000_000)))
        taken.forEach { control.allocator.release(it) }
        assertTrue(control.shouldContinueLoading(at(positionUs = 100_000_000, bufferedUs = 50_000_000)))
    }

    @Test
    fun `leaves everything else to the player's own rules`() {
        neededUntilUs = 170_000_000
        assertEquals(stock.getBackBufferDurationUs(PlayerId.UNSET), control.getBackBufferDurationUs(PlayerId.UNSET))
        assertFalse(control.shouldStartPlayback(at(positionUs = 0, bufferedUs = 100_000)))
        assertTrue(control.shouldStartPlayback(at(positionUs = 0, bufferedUs = 10_000_000)))
    }

    @Test
    fun `a part that comes up is needed as a whole, and what comes after it`() {
        val cuts = SeamlessCuts()
        cuts.expected = listOf(SeamlessCut(140_000_000, 190_000_000), SeamlessCut(500_000_000, 530_000_000))
        assertEquals("nothing is looked for in this video", 0L, cuts.neededUntilUs(100_000_000))

        cuts.isLooking = true
        assertTrue("too early for the first part", cuts.neededUntilUs(50_000_000) < 190_000_000)
        assertTrue("the first part", cuts.neededUntilUs(100_000_000) > 190_000_000)
        assertTrue("past the first part", cuts.neededUntilUs(200_000_000) < 500_000_000)
    }

    private fun at(positionUs: Long, bufferedUs: Long) = LoadControl.Parameters(
        PlayerId.UNSET,
        Timeline.EMPTY,
        LoadControl.EMPTY_MEDIA_PERIOD_ID,
        positionUs,
        bufferedUs,
        1f,
        true,
        false,
        C.TIME_UNSET,
        C.TIME_UNSET,
    )
}
