package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.VideoPictureLog.Picture
import java.util.TreeMap
import kotlin.math.max
import kotlin.math.min

/** A part to skip, with its edges as well as they are known by now. */
data class PlannedPart(
    val kind: RecapSegmentKind,
    val startMs: Long,
    val endMs: Long,
    /** The pictures at its end have been loaded, and one of them can be shown without the ones before it. */
    val canBeLeftOut: Boolean,
    /** The screen goes black where it ends, so the end is exact. */
    val endsInBlack: Boolean,
)

/**
 * Turns the parts found in the words into the ones to skip.
 *
 * The words only say in which pauses a part starts and ends. The pictures say the rest: a part
 * starts with a hard cut, and a preview ends in a black screen, which shows as soon as the player
 * has loaded it. It also works the other way round: where the screen goes black and no known
 * preview ends, the words before it are looked at again.
 */
internal class PartPlanner(
    /** True when it is known from earlier that the previews of this show end in a black screen. */
    private val previewsEndInBlack: Boolean = false,
    /** What the pictures showed when this video was played before. */
    seenBefore: SeenEdges? = null,
) {
    // What the pictures have settled. It stays when those pictures are long gone.
    private val blacks = TreeMap<Long, BlackScreen>()
    private val starts = HashMap<RecapSegment.Talk, Long>()
    private val scenes = HashSet<RecapSegment.Talk>()

    init {
        if (seenBefore != null) {
            seenBefore.blacks.forEach { blacks[it.fromMs] = it }
            starts.putAll(seenBefore.starts)
            scenes.addAll(seenBefore.scenes)
        }
    }

    /** What the pictures have shown so far, and a number that grows whenever there is more to it. */
    val seen: SeenEdges get() = SeenEdges(ArrayList(blacks.values), HashMap(starts), HashSet(scenes))
    val seenCount: Int get() = blacks.size + starts.size + scenes.size

    /** What was found by looking again before a black screen, by the time of that screen. */
    private val foundBefore = HashMap<Long, RecapSegment?>()
    private var search: ((Long) -> RecapSegment?)? = null

    /** How many of the previews that the words are sure of were seen to end in a black screen. */
    var seenToEndInBlack = 0
        private set

    /**
     * The parts to skip, in order. [previewEndingAt] looks for a preview in the words before a
     * black screen; it is asked once for each of them, as long as it is the same function.
     */
    fun plan(
        parts: List<RecapSegment>,
        previewEndingAt: (blackMs: Long) -> RecapSegment?,
        log: VideoPictureLog,
        positionMs: Long,
    ): List<PlannedPart> {
        if (previewEndingAt !== search) {
            search = previewEndingAt
            foundBefore.clear()
        }
        val pictures = log.between(positionMs - BEHIND_MS, positionMs + AHEAD_MS)
        for (black in BlackScreens.find(pictures)) {
            if (blacks.values.none { it.fromMs < black.untilMs && black.fromMs < it.untilMs }) blacks[black.fromMs] = black
        }

        val left = parts.toMutableList()
        val planned = ArrayList<PlannedPart>()
        seenToEndInBlack = 0
        for (black in blacks.values) {
            val named = left.firstOrNull { endsIn(it, black) }
            val part = if (named != null && named.isCertain) named.also { seenToEndInBlack++ } else {
                if (black.fromMs > positionMs && black.fromMs !in foundBefore) {
                    foundBefore[black.fromMs] = previewEndingAt(black.fromMs)
                }
                foundBefore[black.fromMs] ?: named ?: continue
            }
            val overlapping = left.filter { it.startMs < part.endMs && part.startMs < it.endMs }
            left.removeAll(overlapping)
            val first = overlapping.filter { it.isCertain && it.startMs < part.startMs }.minByOrNull { it.startMs } ?: part
            planned.add(planned(first, pictures, black.untilMs, endsInBlack = true))
        }
        // Not every release of a show has the black screens, so this one has to show it as well.
        val blackIsMissed = seenToEndInBlack >= if (previewsEndInBlack) 1 else ENOUGH_TO_EXPECT_BLACK
        for (part in left) {
            // The words of some parts are not enough by themselves.
            if (!part.isCertain) continue
            if (blackIsMissed && part.kind == RecapSegmentKind.PREVIEW && isScene(part, pictures)) continue
            planned.add(planned(part, pictures, part.endMs, endsInBlack = false))
        }
        planned.sortBy { it.startMs }
        val out = ArrayList<PlannedPart>(planned.size)
        for (part in planned) {
            if (part.endMs - part.startMs >= MIN_LENGTH_MS && part.startMs >= (out.lastOrNull()?.endMs ?: 0L)) out.add(part)
        }
        return out
    }

    private fun planned(part: RecapSegment, pictures: List<Picture>, endMs: Long, endsInBlack: Boolean): PlannedPart {
        val startMs = startOf(part, pictures)
        return PlannedPart(part.kind, startMs, endMs, hasKeyPictureBefore(endMs, startMs, pictures), endsInBlack)
    }

    /** True when nothing is said between the part and the black screen. */
    private fun endsIn(part: RecapSegment, black: BlackScreen): Boolean {
        val talk = part.talk ?: return false
        return black.fromMs in talk.lastWordMs - WORDS_SLACK_MS..latestEnd(talk)
    }

    private fun latestEnd(talk: RecapSegment.Talk): Long = min(talk.nextMs, talk.lastWordMs + LONGEST_TAIL_MS)

    /** True when there is no black screen behind the part, although all the pictures there are known. */
    private fun isScene(part: RecapSegment, pictures: List<Picture>): Boolean {
        val talk = part.talk ?: return false
        if (talk in scenes) return true
        val isScene = areLoaded(pictures, talk.lastWordMs - WORDS_SLACK_MS, latestEnd(talk) + LONGEST_BLACK_MS)
        if (isScene) scenes.add(talk)
        return isScene
    }

    /**
     * The first picture of a part. It is the last clear cut before its first word: a part is cut so
     * tightly that somebody talks within a second or two, while a scene often ends with a few looks
     * in which nothing is said.
     */
    private fun startOf(part: RecapSegment, pictures: List<Picture>): Long {
        val talk = part.talk ?: return part.startMs
        if (part.startMs == 0L) return 0L
        starts[talk]?.let { return it }
        val pauseMs = talk.firstWordMs - talk.beforeEndMs
        val fromMs = max(talk.beforeEndMs + min(SCENE_GOES_ON_MS, pauseMs / 2), talk.firstWordMs - LONGEST_LEAD_MS)
        val untilMs = talk.firstWordMs + FIRST_WORD_SLACK_MS
        if (!areLoaded(pictures, fromMs - HardCuts.NEEDS_BEFORE_MS, untilMs + HardCuts.NEEDS_AFTER_MS)) return part.startMs
        val cuts = HardCuts.find(pictures, fromMs, untilMs)
        val clearest = cuts.maxOfOrNull { it.strength } ?: 0f
        val startMs = cuts.lastOrNull { it.strength >= clearest * NEARLY_AS_CLEAR }?.timeMs ?: part.startMs
        return lastWholeGroup(pictures, startMs).also { starts[talk] = it }
    }

    /**
     * Pictures are not stored in the order they are shown, and lean on ones that are shown later.
     * This gives the first picture that is lost when nothing is decoded from the one at [timeMs] on.
     */
    private fun lastWholeGroup(pictures: List<Picture>, timeMs: Long): Long {
        val near = pictures.filter { it.timeMs in timeMs - GROUP_MS..timeMs + GROUP_MS }
        val order = near.filter { it.timeMs >= timeMs }.minOfOrNull { it.order } ?: return timeMs
        return min(timeMs, near.filter { it.order >= order }.minOf { it.timeMs })
    }

    /** True when there is a picture to start decoding from inside the part, not long before its end. */
    private fun hasKeyPictureBefore(endMs: Long, startMs: Long, pictures: List<Picture>): Boolean {
        val key = pictures.lastOrNull { it.isKey && it.timeMs <= endMs } ?: return false
        return key.timeMs > startMs && endMs - key.timeMs <= LONGEST_DECODED_MS && areLoaded(pictures, key.timeMs, endMs)
    }

    private fun areLoaded(pictures: List<Picture>, fromMs: Long, untilMs: Long): Boolean {
        val first = pictures.indexOfLast { it.timeMs <= fromMs }
        val last = pictures.indexOfFirst { it.timeMs >= untilMs }
        if (first < 0 || last < 0) return false
        for (i in first + 1..last) if (pictures[i].timeMs - pictures[i - 1].timeMs > BlackScreens.HOLE_MS) return false
        return true
    }

    private companion object {
        /** Far enough back for the start of a preview whose end has just been loaded. */
        const val BEHIND_MS = 60_000L
        const val AHEAD_MS = 150_000L
        const val WORDS_SLACK_MS = 700L
        const val LONGEST_TAIL_MS = 15_000L
        const val LONGEST_BLACK_MS = 7_000L
        const val MIN_LENGTH_MS = 3_000L
        const val ENOUGH_TO_EXPECT_BLACK = 3

        /** A scene goes on for at least this long after its last word. */
        const val SCENE_GOES_ON_MS = 1_200L

        /** A preview shows pictures for at most this long before its first word. */
        const val LONGEST_LEAD_MS = 5_500L
        const val FIRST_WORD_SLACK_MS = 100L
        const val NEARLY_AS_CLEAR = 0.7f
        const val GROUP_MS = 700L

        /** Decoding more pictures than this without showing them would take longer than a jump. */
        const val LONGEST_DECODED_MS = 5_000L
    }
}
