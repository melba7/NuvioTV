package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.data.repository.SkipInterval

/**
 * Decides when a part found from subtitles is skipped. Everything in such a part is shown at
 * another place too, so it is skipped every time playback gets there, without a button.
 *
 * After a jump it waits a moment first: somebody stepping back through the episode passes over the
 * part in several presses, and must not be thrown forward again in between.
 */
internal class SubtitleSkipGate {
    private var lastPositionMs = NOT_SEEN
    private var lastTimeMs = 0L
    private var waitUntilMs = 0L
    private var triedStartTime = Double.NaN
    private var tries = 0

    fun reset() {
        lastPositionMs = NOT_SEEN
        waitUntilMs = 0L
        triedStartTime = Double.NaN
        tries = 0
    }

    /** Called on every progress tick; returns the part to skip now, if any. */
    fun partToSkip(
        intervals: List<SkipInterval>,
        positionMs: Long,
        nowMs: Long,
        isPlaying: Boolean,
        playbackSpeed: Float = 1f,
    ): SkipInterval? {
        if (lastPositionMs != NOT_SEEN) {
            val moved = positionMs - lastPositionMs
            val possible = ((nowMs - lastTimeMs).coerceAtLeast(0L) * playbackSpeed.coerceAtLeast(1f)).toLong()
            if (moved < -JUMP_SLACK_MS || moved > possible + JUMP_SLACK_MS) waitUntilMs = nowMs + WAIT_AFTER_JUMP_MS
        }
        lastPositionMs = positionMs
        lastTimeMs = nowMs

        val part = intervals.firstOrNull {
            it.isFoundFromSubtitles && positionMs >= it.startTime * 1000 && positionMs < it.endTime * 1000 - WORTH_SKIPPING_MS
        }
        if (part == null) {
            tries = 0
            triedStartTime = Double.NaN
            return null
        }
        if (!isPlaying || nowMs < waitUntilMs) return null
        if (part.startTime != triedStartTime) {
            triedStartTime = part.startTime
            tries = 0
        }
        // A stream that cannot jump would otherwise be asked to over and over.
        if (tries >= MAX_TRIES) return null
        tries++
        waitUntilMs = nowMs + WAIT_AFTER_SKIP_MS
        return part
    }

    private companion object {
        const val NOT_SEEN = -1L
        const val JUMP_SLACK_MS = 1_000L
        const val WAIT_AFTER_JUMP_MS = 1_500L
        const val WAIT_AFTER_SKIP_MS = 4_000L
        const val WORTH_SKIPPING_MS = 500L
        const val MAX_TRIES = 3
    }
}
