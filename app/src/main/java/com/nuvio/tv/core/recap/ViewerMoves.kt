package com.nuvio.tv.core.recap

/**
 * Follows where the viewer goes with the remote, and what that says about the parts that are skipped.
 *
 * It takes a few jumps to get somewhere, and some lead a step too far and back again. So those that come
 * soon after each other are one move, which is over once the episode has played on for a while.
 */
internal class ViewerMoves {
    /** The viewer left the episode at [fromMs], and went on watching at [toMs]. */
    data class Move(
        val fromMs: Long,
        val toMs: Long,
        /** The part that playback had gone past right before they left. */
        val skipped: PlannedPart?,
        /** True when it was for the second time, as they had come back to before it already. */
        val isInsisted: Boolean = false,
    )

    private var openedAtMs = NOT_SEEN
    private var lastPositionMs = NOT_SEEN
    private var lastTimeMs = 0L

    private var skipped: PlannedPart? = null
    private var skippedAtMs = 0L

    /** The move that is under way, if there is one: it has led to [arrivedMs] so far. */
    private var move: Move? = null
    private var arrivedMs = 0L

    /** The part that playback had gone past right before the last move. */
    private var leftBehind: PlannedPart? = null

    /**
     * The part that is not to be skipped the next time: the viewer has gone back to before it, only to see it
     * skipped again. Whoever goes back once more wants to see what is there.
     */
    var insistedOn: PlannedPart? = null
        private set

    /**
     * To be called again and again with the place where playback is, and the [parts] it goes past by itself.
     * Returns a move once it is over.
     */
    fun look(positionMs: Long, nowMs: Long, parts: List<PlannedPart>, playbackSpeed: Float = 1f): Move? {
        val beforeMs = lastPositionMs
        val possibleMs = ((nowMs - lastTimeMs).coerceAtLeast(0L) * playbackSpeed.coerceAtLeast(1f)).toLong() + SLACK_MS
        lastPositionMs = positionMs
        lastTimeMs = nowMs
        if (beforeMs == NOT_SEEN) {
            openedAtMs = positionMs
            skippedAtMs = nowMs
            return null
        }
        insistedOn?.let { if (nowMs - skippedAtMs > RETURN_WITHIN_MS && positionMs !in it.startMs - SLACK_MS..it.endMs) insistedOn = null }

        val movedMs = positionMs - beforeMs
        if (movedMs in -SLACK_MS..possibleMs) {
            val over = move?.takeIf { positionMs - arrivedMs >= SETTLED_AFTER_MS } ?: return null
            move = null
            return over.copy(toMs = arrivedMs, isInsisted = over.skipped != null && insistedOn?.overlaps(over.skipped) == true)
        }
        val passed = parts.firstOrNull { beforeMs in it.startMs - possibleMs..it.endMs && positionMs - it.endMs in -SLACK_MS..possibleMs }
        if (passed != null && movedMs > 0) {
            onSkipped(passed, nowMs)
            return null
        }
        if (move == null) {
            leftBehind = skippedRightBefore(beforeMs, nowMs, parts)
            move = Move(fromMs = beforeMs, toMs = positionMs, leftBehind)
        }
        arrivedMs = positionMs
        return null
    }

    private fun onSkipped(part: PlannedPart, nowMs: Long) {
        val hasReturned = leftBehind?.overlaps(part) == true
        // They did not get to see what they went back for.
        if (hasReturned) move = null
        insistedOn = part.takeIf { hasReturned && nowMs - skippedAtMs <= RETURN_WITHIN_MS }
        leftBehind = null
        skipped = part
        skippedAtMs = nowMs
    }

    private fun skippedRightBefore(positionMs: Long, nowMs: Long, parts: List<PlannedPart>): PlannedPart? {
        if (nowMs - skippedAtMs > RIGHT_AFTER_MS) return null
        // An episode can be opened right behind its recap, or behind the preview that the viewer had stopped in.
        val part = skipped ?: parts.firstOrNull { openedAtMs - it.endMs in -SLACK_MS..OPENED_BEHIND_MS }
        return part?.takeIf { positionMs >= it.endMs - SLACK_MS }
    }

    private companion object {
        const val NOT_SEEN = -1L
        const val SLACK_MS = 1_500L
        const val OPENED_BEHIND_MS = 4_000L

        /** After this much without another jump, the viewer has arrived. */
        const val SETTLED_AFTER_MS = 8_000L

        /** Somebody who misses something, or sees more of the same, reacts within this time. */
        const val RIGHT_AFTER_MS = 20_000L
        const val RETURN_WITHIN_MS = 60_000L
    }
}

/** True when the two have something in common, so they are one part whose edges have become clearer. */
internal fun PlannedPart.overlaps(other: PlannedPart): Boolean = startMs < other.endMs && other.startMs < endMs
