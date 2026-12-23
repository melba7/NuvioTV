package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleSkipOpeningTest {
    @Test
    fun `the end of a recap is waited for only while its pictures come in fast enough`() {
        // It takes a moment until there is anything at all.
        assertTrue(isWorthWaitingForEnd(loadedMs = 0, elapsedMs = 0))
        assertTrue(isWorthWaitingForEnd(loadedMs = 0, elapsedMs = 1_000))
        assertFalse(isWorthWaitingForEnd(loadedMs = 0, elapsedMs = 1_500))
        // A link that is hardly faster than the video plays, and one that is ten times as fast.
        assertFalse(isWorthWaitingForEnd(loadedMs = 2_000, elapsedMs = 1_500))
        assertTrue(isWorthWaitingForEnd(loadedMs = 10_000, elapsedMs = 1_500))
        assertTrue(isWorthWaitingForEnd(loadedMs = 25_000, elapsedMs = 3_000))
    }
}
