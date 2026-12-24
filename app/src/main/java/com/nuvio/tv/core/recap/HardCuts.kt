package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.VideoPictureLog.Picture
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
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
        val keys = Keys(pictures)
        val near = pictures.indices.filter { pictures[it].timeMs in fromMs - BESIDE_MS..untilMs + BESIDE_MS }
        for (i in near) strengths[i] = strengthAt(pictures, i, keys)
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

    private fun strengthAt(pictures: List<Picture>, i: Int, keys: Keys): Float {
        val picture = pictures[i]
        if (picture.isKey) return if (keys.isAtCut(i)) KEY_STRENGTH else 0f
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

    /**
     * Tells which key pictures are at a cut. Some videos have one at every cut, and others when none has come for
     * the longest time that they allow. The rest only have those.
     */
    private class Keys(private val pictures: List<Picture>) {
        /** How many pictures each of them comes behind the one before, where all in between are known. */
        private val gaps = HashMap<Int, Int>()

        init {
            var key = -1
            for (i in pictures.indices) {
                if (i > 0 && pictures[i].timeMs - pictures[i - 1].timeMs > BlackScreens.HOLE_MS) key = -1
                if (!pictures[i].isKey) continue
                if (key >= 0) gaps[i] = i - key
                key = i
            }
        }

        private val longest = gaps.values.maxOrNull() ?: 0
        private val shorter = gaps.values.count { isShorter(it) }

        fun isAtCut(i: Int): Boolean {
            val gap = gaps[i] ?: return false
            return shorter * 4 >= gaps.size && (isShorter(gap) || !isLongestAllowed(i, gap))
        }

        private fun isShorter(gap: Int) = gap < longest * SAME_GAP

        /** After a jump only a few gaps are known, and the longest one of those is mostly just a long shot. */
        private fun isLongestAllowed(i: Int, gap: Int): Boolean {
            val perSecond = (gap * 1_000f / (pictures[i].timeMs - pictures[i - gap].timeMs)).roundToInt()
            return gaps.size - shorter > 1 || gap % max(perSecond, 1) == 0 || gap in USUALLY_ALLOWED
        }
    }

    /** Half a second of pictures. */
    private const val COMPARED = 13
    private const val BESIDE_MS = 300L
    private const val MIN_STRENGTH = 1.1f
    private const val KEY_STRENGTH = 2f
    private const val USUAL_SHARE = 0.55f
    private const val SAME_GAP = 0.95f

    /** Encoders have these unless told otherwise. Most of the others are a whole number of seconds. */
    private val USUALLY_ALLOWED = setOf(250, 300, 500)
}
