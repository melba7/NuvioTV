package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.VideoPictureLog.Picture
import kotlin.math.max
import kotlin.math.min

/**
 * Finds out where previews start by the [PreviewSign] they begin with.
 *
 * One picture with the sign is enough to know about when that was, so nearly all of them are found
 * among the few pictures that are looked at everywhere. Once all of those around the start have been
 * looked at as well, it is sure to the picture.
 */
internal class SignedStarts(
    known: Map<Long, Boolean>,
    private val signs: PreviewSigns,
    private val note: (String) -> Unit = {},
) {
    private class Start(
        val timeMs: Long,
        /** When it can have been, by the pictures with the sign. */
        val within: LongRange,
        val isSure: Boolean,
        /** How many pictures around it had been looked at. */
        val seen: Int = 0,
    )

    /** In order, and minutes apart. */
    private val starts = ArrayList<Start>()

    init {
        for ((timeMs, isSure) in known.toSortedMap()) {
            starts.add(Start(timeMs, timeMs - PreviewSign.TOLD_LATE_MS..timeMs + PreviewSign.TOLD_EARLY_MS, isSure))
        }
    }

    /** All of them, and whether they are sure. */
    val all: Map<Long, Boolean> get() = starts.associate { it.timeMs to it.isSure }

    /** Grows with every start that is found, and once more when it is sure. */
    val count: Int get() = starts.size + starts.count { it.isSure }

    /** The last one between two times, or null when there is none. */
    fun lastIn(fromMs: Long, untilMs: Long): Long? = starts.lastOrNull { it.timeMs in fromMs..untilMs }?.timeMs

    /** Where all pictures have to be looked at to be sure of the start at [timeMs], or null when it is. */
    fun stretchToSee(timeMs: Long): LongRange? = starts.firstOrNull { it.timeMs == timeMs && !it.isSure }?.let { stretchAround(it.within) }

    /** True when it is not sure that a preview starts at [timeMs], and it can as well be the start at [otherMs]. */
    fun canBe(timeMs: Long, otherMs: Long): Boolean = starts.any { start ->
        start.timeMs == timeMs && !start.isSure && otherMs in start.within.first - CUT_LATE_MS..start.within.last + CUT_LATE_MS
    }

    /** Goes through what the pictures look like, as far as that is known. [pictures] have the sizes of all of them. */
    fun lookIn(looks: List<PictureLook>, pictures: List<Picture>) {
        for (within in startsSeenIn(looks)) {
            val before = starts.firstOrNull { it.within.first < within.last + LONGEST_SIGN_MS && within.first < it.within.last + LONGEST_SIGN_MS }
            if (before?.isSure == true) continue
            val stretch = stretchAround(within)
            val around = looks.filter { it.timeMs in stretch }
            if (before != null && before.seen == around.size) continue
            val sureMs = if (isWhole(around, stretch)) StartFinder(around, signs).startWithSign() else null
            val timeMs = sureMs?.let { pictures.lastWholeGroup(it) } ?: likelyStart(within, pictures) ?: continue
            if (before?.timeMs != timeMs || sureMs != null) {
                note("a sign tells of a preview from $timeMs on, " + if (sureMs != null) "with the shot at $sureMs" else "seen in ${around.size} pictures")
            }
            starts.remove(before)
            starts.add(Start(timeMs, within, isSure = sureMs != null, around.size))
            starts.sortBy { it.timeMs }
        }
    }

    /** When the previews can have started whose sign is in one of the [looks]. Each more that shows it leaves less open. */
    private fun startsSeenIn(looks: List<PictureLook>): List<LongRange> {
        val out = ArrayList<LongRange>()
        var signMs = 0L
        for (look in looks) {
            val within = signs.startSeenIn(look) ?: continue
            val last = out.lastOrNull()
            if (last == null || look.timeMs - signMs > LONGEST_SIGN_MS) out.add(within) else {
                val both = max(last.first, within.first)..min(last.last, within.last)
                if (!both.isEmpty()) out[out.lastIndex] = both
            }
            signMs = look.timeMs
        }
        return out
    }

    /** True when there is no gap between the pictures [around] a start, as long as others need them. */
    private fun isWhole(around: List<PictureLook>, stretch: LongRange): Boolean =
        around.size > 1 && around.first().timeMs - stretch.first <= StartFinder.MAX_GAP_MS && stretch.last - around.last().timeMs <= StartFinder.MAX_GAP_MS &&
            (1 until around.size).all { around[it].timeMs - around[it - 1].timeMs <= StartFinder.MAX_GAP_MS }

    /** The clearest cut by the sizes of the pictures, or null when not all of them are known. */
    private fun likelyStart(within: LongRange, pictures: List<Picture>): Long? {
        val untilMs = within.last + CUT_LATE_MS
        if (!pictures.areLoaded(within.first - HardCuts.NEEDS_BEFORE_MS, untilMs + HardCuts.NEEDS_AFTER_MS)) return null
        val cut = HardCuts.find(pictures, within.first, untilMs).maxByOrNull { it.strength }
        return pictures.lastWholeGroup(cut?.timeMs ?: ((within.first + within.last) / 2))
    }

    companion object {
        /** Where all pictures have to be looked at to find the sign of a preview that starts [within] these times. */
        fun stretchAround(within: LongRange): LongRange = within.first - SCENE_MS..within.last + SIGN_MS

        /** The sizes show a cut up to this long after the first picture behind it. */
        private const val CUT_LATE_MS = 150L

        /** How much has to be seen of the scene before the start, and of the sign behind it. */
        private const val SCENE_MS = 900L
        private const val SIGN_MS = 1_700L
        private const val LONGEST_SIGN_MS = 4_000L
    }
}
