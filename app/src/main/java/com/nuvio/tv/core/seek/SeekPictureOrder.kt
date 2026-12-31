package com.nuvio.tv.core.seek

import kotlin.math.abs

/** Tells which picture is made next, so that there is soon one for every place, if not a close one, and in the end one every ten seconds. */
internal class SeekPictureOrder(
    /** When the key pictures of the video are shown, in their order. */
    private val timesMs: LongArray,
    /** The time of the picture closest to a place that is there already, if it is at most so far away. */
    private val nearest: (timeMs: Long, withinMs: Long) -> Long?,
) {
    /** Those that are being made, and those that could not be. */
    private val taken = HashSet<Long>()
    private var isAllThere = false

    /**
     * The next one, or null when there are enough of them. The place that the viewer looks for, [soughtMs], comes first, and
     * then what is close to the [positionMs] that they watch.
     */
    @Synchronized
    fun next(positionMs: Long, soughtMs: Long?): Long? {
        if (timesMs.isEmpty()) return null
        if (soughtMs != null) {
            for (awayMs in AROUND_MS) missingAt(soughtMs + awayMs, STEP_MS)?.let { return take(it) }
        }
        if (isAllThere) return null
        missingNear(positionMs, STEP_MS, positionMs - CLOSE_MS..positionMs + CLOSE_MS)?.let { return take(it) }
        for (stepMs in STEPS_MS) missingNear(positionMs, stepMs, 0L..timesMs.last())?.let { return take(it) }
        isAllThere = true
        return null
    }

    /** The one at [timeMs] was not made after all, because something else had to go first. */
    @Synchronized
    fun giveBack(timeMs: Long) {
        taken.remove(timeMs)
        isAllThere = false
    }

    private fun take(timeMs: Long): Long = timeMs.also { taken.add(it) }

    /** The missing one closest to [positionMs], with one place every [stepMs], counted from the beginning of the video. */
    private fun missingNear(positionMs: Long, stepMs: Long, within: LongRange): Long? {
        val first = maxOf(within.first, 0L) / stepMs
        // Up to the place behind the last one, as that can be nearly a step away from the one before.
        val last = (minOf(within.last, timesMs.last()) + stepMs - 1) / stepMs
        if (last < first) return null
        val middle = (positionMs / stepMs).coerceIn(first, last)
        for (away in 0..maxOf(middle - first, last - middle)) {
            if (middle + away <= last) missingAt((middle + away) * stepMs, stepMs)?.let { return it }
            if (away > 0 && middle - away >= first) missingAt((middle - away) * stepMs, stepMs)?.let { return it }
        }
        return null
    }

    private fun missingAt(placeMs: Long, stepMs: Long): Long? {
        if (placeMs < 0L || nearest(placeMs, stepMs / 2) != null) return null
        val timeMs = timesMs[nearestIndex(placeMs)]
        return timeMs.takeIf { it !in taken && nearest(it, 0L) == null }
    }

    private fun nearestIndex(timeMs: Long): Int {
        val at = timesMs.binarySearch(timeMs)
        if (at >= 0) return at
        val behind = -at - 1
        return when {
            behind == 0 -> 0
            behind == timesMs.size -> behind - 1
            else -> if (timeMs - timesMs[behind - 1] <= timesMs[behind] - timeMs) behind - 1 else behind
        }
    }

    companion object {
        /** As far as one press on the remote goes. */
        const val STEP_MS = 10_000L
        private val STEPS_MS = longArrayOf(120_000L, 60_000L, 30_000L, STEP_MS)
        private val AROUND_MS = longArrayOf(0L, STEP_MS, -STEP_MS)
        private const val CLOSE_MS = 60_000L
    }
}
