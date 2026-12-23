package com.nuvio.tv.core.recap

import kotlin.math.abs

/**
 * Moves the lines of a downloaded subtitle file onto the timing of the subtitle track inside the
 * video. The track's timing is always right for the video being played; a downloaded file can be
 * for another cut and run early, late, or drift apart after each break.
 */
object SubtitleTimingTransfer {

    class Result(
        val cues: List<RecapCue>,
        /** Share of the file's lines that landed on a line of the video's own track. */
        val matchedShare: Float,
        /** True when one shift fits the whole episode. */
        val uniform: Boolean,
    )

    fun retime(cues: List<RecapCue>, trackStartsMs: LongArray): Result? {
        if (cues.size < MIN_LINES || trackStartsMs.size < MIN_LINES) return null
        val reference = trackStartsMs.copyOf().also { it.sort() }
        val starts = LongArray(cues.size) { cues[it].startMs }

        val whole = bestShift(starts, 0, starts.size, reference) ?: return null
        if (whole.share >= UNIFORM_SHARE) {
            return Result(cues.map { it.shifted(whole.shiftMs) }, whole.share, uniform = true)
        }

        // Different cuts keep the same lines but move them after each break. Collect the shifts
        // that fit some stretch of the episode.
        val candidates = ArrayList<Long>()
        var from = 0
        while (from < cues.size) {
            var to = from
            while (to < cues.size && cues[to].startMs - cues[from].startMs < WINDOW_MS) to++
            if (to - from >= MIN_WINDOW_LINES) {
                val local = bestShift(starts, from, to, reference)
                if (local != null && local.share >= WINDOW_SHARE &&
                    candidates.none { abs(it - local.shiftMs) <= FIT_MS }
                ) {
                    candidates.add(local.shiftMs)
                }
            }
            // Overlap the windows so a break in the middle of one is still covered by the next.
            var next = from
            while (next < to && cues[next].startMs - cues[from].startMs < WINDOW_MS / 2) next++
            from = if (next > from) next else to
        }
        if (candidates.isEmpty() || candidates.size > MAX_CANDIDATE_SHIFTS) return null

        // Give each line the shift that also fits the lines around it. One line can land on the
        // track by chance; a run of neighbours cannot.
        val fits = Array(candidates.size) { c ->
            BooleanArray(cues.size) { i -> isOnTrack(starts[i] + candidates[c], reference) }
        }
        val shiftOfCue = arrayOfNulls<Long>(cues.size)
        for (i in cues.indices) {
            var bestCandidate = -1
            var bestSupport = 0
            for (c in candidates.indices) {
                if (!fits[c][i]) continue
                var support = 0
                for (k in maxOf(0, i - NEIGHBOURS)..minOf(cues.size - 1, i + NEIGHBOURS)) if (fits[c][k]) support++
                if (support > bestSupport) {
                    bestSupport = support
                    bestCandidate = c
                }
            }
            if (bestCandidate >= 0 && bestSupport >= MIN_NEIGHBOUR_SUPPORT) shiftOfCue[i] = candidates[bestCandidate]
        }
        // A line between two lines that agree on the shift moves with them.
        var lastKnown: Long? = null
        var lastKnownAt = -1
        for (i in cues.indices) {
            val known = shiftOfCue[i]
            if (known != null) {
                if (lastKnown == known) for (k in lastKnownAt + 1 until i) shiftOfCue[k] = known
                lastKnown = known
                lastKnownAt = i
            }
        }
        val placed = ArrayList<RecapCue>(cues.size)
        for (i in cues.indices) shiftOfCue[i]?.let { placed.add(cues[i].shifted(it)) }
        val share = placed.size.toFloat() / cues.size
        if (share < PIECEWISE_SHARE) return null
        return Result(placed.sortedBy { it.startMs }, share, uniform = false)
    }

    private class Shift(val shiftMs: Long, val share: Float)

    private fun bestShift(starts: LongArray, from: Int, to: Int, reference: LongArray): Shift? {
        // Every pairing of a file line with a nearby track line votes for the shift between them.
        val votes = IntArray((2 * MAX_SHIFT_MS / BIN_MS).toInt() + 2)
        for (i in from until to) {
            val earliest = starts[i] - MAX_SHIFT_MS
            var k = lowerBound(reference, earliest)
            while (k < reference.size && reference[k] <= starts[i] + MAX_SHIFT_MS) {
                votes[((reference[k] - earliest) / BIN_MS).toInt()]++
                k++
            }
        }
        val peak = (0 until votes.size - 1).maxBy { if (votes[it] > 0) votes[it] + votes[it + 1] else 0 }
        if (votes[peak] == 0) return null
        val rough = (peak + 1) * BIN_MS - MAX_SHIFT_MS
        // Refine to the median difference of the lines that fit.
        val differences = ArrayList<Long>()
        for (i in from until to) {
            val nearest = nearest(reference, starts[i] + rough) ?: continue
            val difference = nearest - starts[i]
            if (abs(difference - rough) <= BIN_MS * 2) differences.add(difference)
        }
        if (differences.isEmpty()) return null
        differences.sort()
        val shift = differences[differences.size / 2]
        var fits = 0
        for (i in from until to) if (isOnTrack(starts[i] + shift, reference)) fits++
        return Shift(shift, fits.toFloat() / (to - from))
    }

    private fun isOnTrack(timeMs: Long, reference: LongArray): Boolean {
        val nearest = nearest(reference, timeMs) ?: return false
        return abs(nearest - timeMs) <= FIT_MS
    }

    private fun nearest(sorted: LongArray, value: Long): Long? {
        if (sorted.isEmpty()) return null
        val at = lowerBound(sorted, value)
        val after = if (at < sorted.size) sorted[at] else null
        val before = if (at > 0) sorted[at - 1] else null
        return when {
            after == null -> before
            before == null -> after
            else -> if (after - value < value - before) after else before
        }
    }

    private fun lowerBound(sorted: LongArray, value: Long): Int {
        var low = 0
        var high = sorted.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (sorted[middle] < value) low = middle + 1 else high = middle
        }
        return low
    }

    private fun RecapCue.shifted(byMs: Long): RecapCue =
        if (byMs == 0L) this else copy(startMs = startMs + byMs, endMs = endMs + byMs)

    private const val MIN_LINES = 40
    private const val MAX_SHIFT_MS = 180_000L
    private const val BIN_MS = 200L
    private const val FIT_MS = 350L
    private const val UNIFORM_SHARE = 0.75f
    private const val WINDOW_MS = 240_000L
    private const val MIN_WINDOW_LINES = 12
    private const val WINDOW_SHARE = 0.6f
    private const val PIECEWISE_SHARE = 0.7f
    private const val MAX_CANDIDATE_SHIFTS = 24
    private const val NEIGHBOURS = 4
    private const val MIN_NEIGHBOUR_SUPPORT = 5
}
