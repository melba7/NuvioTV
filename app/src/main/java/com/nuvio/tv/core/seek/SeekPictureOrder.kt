package com.nuvio.tv.core.seek

import kotlin.math.abs

/** What a picture is made for, the most urgent first. */
internal enum class PictureNeed {
    /** The viewer looks for that place right now. */
    SOUGHT,

    /** It is where the viewer may get to in a moment. */
    NEAR,

    /** It is one of few that are spread over the whole video. */
    SPARSE,

    /** It fills a gap between those. */
    GAP;

    /** True when the viewer may see that it is missing. */
    val isUrgent: Boolean get() = this <= NEAR
}

/** Tells which picture is made next, so that there is soon one for every place, if not a close one, and in the end one every ten seconds. */
internal class SeekPictureOrder(
    /** When the key pictures of the video are shown, in their order. */
    private val timesMs: LongArray,
    /** The time of the picture closest to a place that is there already, if it is at most so far away. */
    private val nearest: (timeMs: Long, withinMs: Long) -> Long?,
) {
    class Next(val timeMs: Long, val need: PictureNeed)

    /** Those that are being made, and those that could not be. */
    private val taken = HashSet<Long>()
    private var isAllThere = false

    /**
     * The next one, or null when there are enough of them. The place that the viewer looks at comes first, which is the first
     * of [soughtMs], then the others of these, which are where that may move, and then what is close to the [positionMs] that they watch. Nothing is made that it [isTimeFor] not yet.
     */
    @Synchronized
    fun next(positionMs: Long, soughtMs: List<Long> = emptyList(), isTimeFor: (PictureNeed) -> Boolean = { true }): Next? {
        if (timesMs.isEmpty()) return null
        if (soughtMs.isNotEmpty() && isTimeFor(PictureNeed.SOUGHT)) {
            missingAt(soughtMs[0], STEP_MS)?.let { return take(it, PictureNeed.SOUGHT) }
        }
        val isTimeForNear = isTimeFor(PictureNeed.NEAR)
        if (isTimeForNear) for (placeMs in soughtMs) missingAt(placeMs, STEP_MS)?.let { return take(it, PictureNeed.NEAR) }
        if (isAllThere) return null
        if (isTimeForNear) {
            // The remote goes ten seconds from the very place that is watched.
            for (away in 1..CLOSE_STEPS) for (awayMs in longArrayOf(away * STEP_MS, -away * STEP_MS)) {
                missingAt(positionMs + awayMs, STEP_MS)?.let { return take(it, PictureNeed.NEAR) }
            }
        }
        if (!isTimeFor(PictureNeed.SPARSE)) return null
        for (stepMs in STEPS_MS) {
            val need = if (stepMs >= SPARSE_MS) PictureNeed.SPARSE else PictureNeed.GAP
            missingNear(positionMs, stepMs, 0L..timesMs.last())?.let { return take(it, need) }
        }
        isAllThere = true
        return null
    }

    /** The one at [timeMs] was not made after all, because something else had to go first. */
    @Synchronized
    fun giveBack(timeMs: Long) {
        taken.remove(timeMs)
        isAllThere = false
    }

    private fun take(timeMs: Long, need: PictureNeed): Next {
        taken.add(timeMs)
        return Next(timeMs, need)
    }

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
        private const val SPARSE_MS = 60_000L
        private const val CLOSE_STEPS = 6
    }
}
