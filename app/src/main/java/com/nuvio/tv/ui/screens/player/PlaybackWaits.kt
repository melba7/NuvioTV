package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import androidx.media3.common.Player

/**
 * Tells how often and for how long the video was waited for once it was on the screen. After a jump that is up to the
 * server, while a video that stops by itself tells of a fault.
 */
internal class PlaybackWaits(
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val onStopped: (tookMs: Long) -> Unit,
) : Player.Listener {
    private var waitsSinceMs: Long? = null
    private var hasJumped = false
    private var jumps = 0
    private var jumpsMs = 0L
    private var stops = 0
    private var stopsMs = 0L

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK) hasJumped = true
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_BUFFERING) {
            if (waitsSinceMs == null) waitsSinceMs = nowMs()
            return
        }
        val tookMs = nowMs() - (waitsSinceMs ?: return)
        waitsSinceMs = null
        if (hasJumped) {
            hasJumped = false
            jumps++
            jumpsMs += tookMs
        } else {
            stops++
            stopsMs += tookMs
            onStopped(tookMs)
        }
    }

    override fun toString() = "$jumps jumps that took $jumpsMs ms to load, stopped $stops times by itself, for $stopsMs ms"
}
