@file:androidx.annotation.OptIn(UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.DefaultAllocator

/**
 * Goes on loading when [delegate] has enough, up to the place [neededUntilUs] names for the current
 * position: a part of the video can only be left out if what comes after it is there in time.
 * Decides nothing else, and stops at [maxBytes] in memory.
 */
internal class LoadThroughControl(
    private val delegate: LoadControl,
    private val maxBytes: Long,
    private val neededUntilUs: (positionUs: Long) -> Long,
) : LoadControl {

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        if (delegate.shouldContinueLoading(parameters)) return true
        // For an item that has not started yet the position is negative.
        val positionUs = parameters.playbackPositionUs
        if (positionUs < 0L || positionUs + parameters.bufferedDurationUs >= neededUntilUs(positionUs)) return false
        return (delegate.allocator as? DefaultAllocator)?.let { it.totalBytesAllocated < maxBytes } ?: false
    }

    override fun onPrepared(playerId: PlayerId) = delegate.onPrepared(playerId)

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>,
    ) = delegate.onTracksSelected(parameters, trackGroups, trackSelections)

    override fun onStopped(playerId: PlayerId) = delegate.onStopped(playerId)

    override fun onReleased(playerId: PlayerId) = delegate.onReleased(playerId)

    override fun getAllocator(): Allocator = delegate.allocator

    override fun getBackBufferDurationUs(playerId: PlayerId): Long = delegate.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean =
        delegate.retainBackBufferFromKeyframe(playerId)

    override fun shouldContinuePreloading(
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long,
    ): Boolean = delegate.shouldContinuePreloading(timeline, mediaPeriodId, bufferedDurationUs)

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean =
        delegate.shouldStartPlayback(parameters)
}
