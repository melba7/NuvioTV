package com.nuvio.tv.core.recap

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Lets the player have the connection to itself while it needs it. The words of an episode are
 * read from the same file that is being played, so reading waits while the video is loading.
 *
 * It never waits for good: a player that keeps little in store still leaves room for one read
 * every [longestWaitMs].
 */
class PlaybackFirst(
    private val longestWaitMs: Long = LONGEST_WAIT_MS,
    /** True when the player has enough of the video in store. */
    private val hasRoom: () -> Boolean,
) {
    private val queue = Mutex()

    suspend fun await(atMostMs: Long = longestWaitMs) {
        if (hasRoom()) return
        // One at a time, so that running out of patience lets a single read through, not all.
        queue.withLock {
            var waitedMs = 0L
            while (waitedMs < atMostMs && !hasRoom()) {
                delay(CHECK_EVERY_MS)
                waitedMs += CHECK_EVERY_MS
            }
        }
    }

    private companion object {
        const val LONGEST_WAIT_MS = 2_000L
        const val CHECK_EVERY_MS = 250L
    }
}
