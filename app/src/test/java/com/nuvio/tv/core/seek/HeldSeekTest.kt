package com.nuvio.tv.core.seek

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HeldSeekTest {
    private val episodeMs = 45 * 60_000L
    private val filmMs = 150 * 60_000L

    @Test
    fun `it starts from where the first press led to`() {
        assertEquals(0L, HeldSeek.distanceMs(0, episodeMs))
        assertEquals(0L, HeldSeek.distanceMs(400, episodeMs))
        assertTrue(HeldSeek.distanceMs(450, episodeMs) in 1_000..3_000)
    }

    @Test
    fun `it is slow enough to follow at first and gets faster without steps`() {
        var last = 0L
        var lastSpeed = 0L
        for (heldMs in 450L..12_000L step 50) {
            val distance = HeldSeek.distanceMs(heldMs, filmMs)
            val speed = distance - last
            assertTrue("at $heldMs", speed >= lastSpeed - 1)
            assertTrue("at $heldMs", lastSpeed == 0L || speed <= lastSpeed * 1.05 + 2)
            last = distance
            lastSpeed = speed
        }
        assertTrue(HeldSeek.distanceMs(1_400, filmMs) in 50_000..70_000)
    }

    @Test
    fun `a long hold goes through a video of any length`() {
        assertTrue(HeldSeek.distanceMs(11_500, episodeMs) >= episodeMs)
        assertTrue(HeldSeek.distanceMs(13_000, filmMs) >= filmMs)
        assertTrue("not at once", HeldSeek.distanceMs(5_000, filmMs) < filmMs / 3)
    }

    @Test
    fun `a video of unknown or no length is no problem`() {
        assertTrue(HeldSeek.distanceMs(5_000, 0) in 1..2_000_000)
    }
}
