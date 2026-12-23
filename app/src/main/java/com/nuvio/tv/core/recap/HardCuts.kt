package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.VideoPictureLog.Picture
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Finds hard cuts in the sizes of the pictures. The first picture of a new shot has little in
 * common with the ones before it, so it takes far more to store than they do, and nearly as much
 * as a key picture, which is stored without any others.
 */
internal object HardCuts {
    class Cut(val timeMs: Long, /** From about 1 for a guess to 3 for an unmistakable one. */ val strength: Float)

    /** How much has to be known around a stretch to find the cuts in it. */
    const val NEEDS_BEFORE_MS = 900L
    const val NEEDS_AFTER_MS = 300L

    /** The cuts between two times in [pictures], which are in the order they are shown. */
    fun find(pictures: List<Picture>, fromMs: Long, untilMs: Long): List<Cut> {
        val strengths = FloatArray(pictures.size)
        val keysMarkCuts = keysMarkCuts(pictures)
        val near = pictures.indices.filter { pictures[it].timeMs in fromMs - BESIDE_MS..untilMs + BESIDE_MS }
        for (i in near) strengths[i] = strengthAt(pictures, i, keysMarkCuts)
        // The ones behind a key picture at a cut are large next to the shot before it, but that is over.
        for (key in near) if (pictures[key].isKey && strengths[key] > 0f) {
            for (i in key + 1 until pictures.size) {
                if (pictures[i].timeMs - pictures[key].timeMs > BESIDE_MS || pictures[i].isKey) break
                strengths[key] = max(strengths[key], strengths[i])
                strengths[i] = 0f
            }
        }
        return near.filter { i ->
            pictures[i].timeMs in fromMs..untilMs && strengths[i] >= MIN_STRENGTH &&
                // Only the clearest of several close together: a shot is not that short.
                near.none { abs(pictures[it].timeMs - pictures[i].timeMs) <= BESIDE_MS && strengths[it] > strengths[i] }
        }.map { Cut(pictures[it].timeMs, strengths[it]) }
    }

    /** True when a new shot can start [within] these times, as far as the pictures there are in the [log]. */
    fun isAnyIn(log: VideoPictureLog, within: LongRange): Boolean =
        find(log.between(within.first - NEEDS_BEFORE_MS, within.last + NEEDS_AFTER_MS), within.first, within.last).isNotEmpty()

    private fun strengthAt(pictures: List<Picture>, i: Int, keysMarkCuts: Boolean): Float {
        val picture = pictures[i]
        if (picture.isKey) return if (keysMarkCuts && !isAtLongestGap(pictures, i)) KEY_STRENGTH else 0f
        var most = 0
        var second = 0
        var compared = 0
        for (k in max(0, i - COMPARED) until i) {
            if (pictures[k].isKey) continue
            compared++
            val bytes = pictures[k].bytes
            if (bytes > most) {
                second = most
                most = bytes
            } else if (bytes > second) second = bytes
        }
        if (compared < COMPARED / 2 || second <= 0) return 0f
        val key = (i + 1 until pictures.size).firstOrNull { pictures[it].isKey } ?: (i - 1 downTo 0).firstOrNull { pictures[it].isKey }
        val shareOfKey = if (key == null) USUAL_SHARE else picture.bytes.toFloat() / max(pictures[key].bytes, 1)
        return picture.bytes.toFloat() / second * sqrt(shareOfKey)
    }

    /** Some videos have a key picture at every cut, others only every so many seconds. */
    private fun keysMarkCuts(pictures: List<Picture>): Boolean {
        val gaps = keyGaps(pictures)
        val longest = gaps.maxOrNull() ?: return false
        return gaps.count { it < longest * SAME_GAP } * 4 >= gaps.size
    }

    private fun isAtLongestGap(pictures: List<Picture>, i: Int): Boolean {
        val before = (i - 1 downTo 0).firstOrNull { pictures[it].isKey } ?: return true
        return pictures[i].timeMs - pictures[before].timeMs >= (keyGaps(pictures).maxOrNull() ?: 0L) * SAME_GAP
    }

    /** The times between the key pictures, where all pictures in between are known. */
    private fun keyGaps(pictures: List<Picture>): List<Long> {
        val gaps = ArrayList<Long>()
        var keyMs = -1L
        for (i in pictures.indices) {
            if (i > 0 && pictures[i].timeMs - pictures[i - 1].timeMs > BlackScreens.HOLE_MS) keyMs = -1L
            if (!pictures[i].isKey) continue
            if (keyMs >= 0L) gaps.add(pictures[i].timeMs - keyMs)
            keyMs = pictures[i].timeMs
        }
        return gaps
    }

    /** Half a second of pictures. */
    private const val COMPARED = 13
    private const val BESIDE_MS = 300L
    private const val MIN_STRENGTH = 1.1f
    private const val KEY_STRENGTH = 2f
    private const val USUAL_SHARE = 0.55f
    private const val SAME_GAP = 0.95f
}
