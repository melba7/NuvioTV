package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.data.repository.SkipInterval

/**
 * Decides when a part found from subtitles is skipped. Everything in such a part is shown at
 * another place too, so it is skipped every time playback gets there, without a button.
 *
 * Somebody who goes back into a part wants to see it, or is on the way to what is before it, and
 * must not be thrown forward again: it is played this once. After any other jump it waits a moment,
 * in case another one follows.
 */
internal class SubtitleSkipGate {
    private var lastPositionMs = NOT_SEEN
    private var lastTimeMs = 0L
    private var waitUntilMs = 0L
    private var triedStartTime = Double.NaN
    private var tries = 0

    /** Where the jump leads that it has asked for, until playback is there. */
    private var skippingToMs = NOT_SEEN

    /** True from the moment the viewer goes back into a part until playback has left it. */
    var isWanted = false
        private set

    fun reset() {
        lastPositionMs = NOT_SEEN
        waitUntilMs = 0L
        isWanted = false
        triedStartTime = Double.NaN
        tries = 0
        skippingToMs = NOT_SEEN
    }

    /** The part that playback is in, or turns out to be in, is played this once. */
    fun stayInPart() {
        isWanted = true
    }

    /**
     * Called again and again while playing; returns the part to jump over now, if any. A part that
     * [isLeftOut] of the video needs no jump: playback goes past it by itself.
     */
    fun partToSkip(
        intervals: List<SkipInterval>,
        positionMs: Long,
        nowMs: Long,
        isPlaying: Boolean,
        playbackSpeed: Float = 1f,
        isLeftOut: (SkipInterval) -> Boolean = { false },
    ): SkipInterval? {
        var wentBack = false
        if (lastPositionMs != NOT_SEEN) {
            val moved = positionMs - lastPositionMs
            val possible = ((nowMs - lastTimeMs).coerceAtLeast(0L) * playbackSpeed.coerceAtLeast(1f)).toLong()
            wentBack = moved < -JUMP_SLACK_MS
            if (skippingToMs != NOT_SEEN && positionMs in skippingToMs..skippingToMs + possible + JUMP_SLACK_MS) {
                // The part can turn out to be longer, now that its end is being loaded. That is no reason to wait.
                skippingToMs = NOT_SEEN
                waitUntilMs = nowMs
            } else if (wentBack || moved > possible + JUMP_SLACK_MS) {
                skippingToMs = NOT_SEEN
                waitUntilMs = nowMs + WAIT_AFTER_JUMP_MS
            }
        }
        lastPositionMs = positionMs
        lastTimeMs = nowMs

        val part = intervals.firstOrNull {
            it.isFoundFromSubtitles && positionMs >= it.startTime * 1000 - EARLY_MS && positionMs < it.endTime * 1000 - WORTH_SKIPPING_MS
        }
        if (part == null) {
            tries = 0
            triedStartTime = Double.NaN
            isWanted = false
            return null
        }
        // At its very beginning it is a new start, for example of the episode with its recap.
        if (wentBack && positionMs > part.startTime * 1000 + BEGINNING_MS) isWanted = true
        if (isWanted || !isPlaying || nowMs < waitUntilMs) return null
        // The position is an estimate between two updates, and can run on into the part a little.
        if (positionMs < part.startTime * 1000 + LEAVE_OUT_SLACK_MS && isLeftOut(part)) return null
        if (part.startTime != triedStartTime) {
            triedStartTime = part.startTime
            tries = 0
        }
        // A stream that cannot jump would otherwise be asked to over and over.
        if (tries >= MAX_TRIES) return null
        tries++
        waitUntilMs = nowMs + WAIT_AFTER_SKIP_MS
        skippingToMs = (part.endTime * 1000).toLong()
        return part
    }

    companion object {
        /**
         * The picture stands still until the jump is over. This much before the part that is one of
         * the scene, and not the first one of the part.
         */
        const val EARLY_MS = 100L

        private const val NOT_SEEN = -1L
        private const val JUMP_SLACK_MS = 1_000L
        private const val WAIT_AFTER_JUMP_MS = 1_500L
        private const val BEGINNING_MS = 1_500L
        private const val WAIT_AFTER_SKIP_MS = 4_000L
        private const val LEAVE_OUT_SLACK_MS = 1_000L

        /** A jump takes nearly this long itself. */
        const val WORTH_SKIPPING_MS = 1_000L
        private const val MAX_TRIES = 3
    }
}
