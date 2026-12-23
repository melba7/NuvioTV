package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.VideoPictureLog.Picture
import java.util.TreeMap
import java.util.TreeSet
import kotlin.math.abs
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
    private val note: (String) -> Unit = {},
) {
    // What the pictures have settled. It stays when those pictures are long gone.
    private val blacks = TreeMap<Long, BlackScreen>()
    private val starts = HashMap<RecapSegment.Talk, Long>()
    private val startsForNow = HashMap<RecapSegment.Talk, Long>()

    /** How many looks there were to go by when the start of a part was last searched for. */
    private val judgedWith = HashMap<RecapSegment.Talk, Int>()
    private val judgedTooEarly = HashSet<RecapSegment.Talk>()
    private val scenes = HashSet<RecapSegment.Talk>()
    private val ends = HashMap<RecapSegment.Talk, Long>()

    /** Where previews start by the sign that was seen in them, whether the words know of them or not. */
    private val signed = TreeSet<Long>()

    init {
        if (seenBefore != null) {
            seenBefore.blacks.forEach { blacks[it.fromMs] = it }
            starts.putAll(seenBefore.starts)
            scenes.addAll(seenBefore.scenes)
            ends.putAll(seenBefore.ends)
            signed.addAll(seenBefore.signed)
        }
    }

    /** What the pictures have shown so far, and a number that grows whenever there is more to it. */
    val seen: SeenEdges get() = SeenEdges(ArrayList(blacks.values), HashMap(starts), HashSet(scenes), HashMap(ends), ArrayList(signed))
    val seenCount: Int get() = blacks.size + starts.size + scenes.size + ends.size + signed.size

    /** Where the pictures still have to be looked at to know in which of them the [parts] start. */
    fun stretchesToSee(parts: List<RecapSegment>): List<LongRange> =
        parts.filter { it.talk !in starts }.mapNotNull { part -> part.pauses?.let { StartFinder.stretchToSee(it) } }

    /**
     * Where there can be a preview that the words miss. Only its sign tells of it there, so no moment
     * must go by without a look. Breaks are minutes apart, so it is not close to one of the [parts].
     */
    fun stretchesWithoutParts(parts: List<RecapSegment>): List<LongRange> {
        val out = ArrayList<LongRange>()
        var fromMs = 0L
        for (part in parts.filter { it.isCertain }.sortedBy { it.startMs }) {
            if (part.startMs - BREAKS_APART_MS > fromMs) out.add(fromMs..part.startMs - BREAKS_APART_MS)
            fromMs = max(fromMs, part.endMs + BREAKS_APART_MS)
        }
        return out + listOf(fromMs..Long.MAX_VALUE)
    }

    /** What was found by looking again before a black screen, by the time of that screen. */
    private val foundBefore = HashMap<Long, RecapSegment?>()
    private var search: ((Long) -> RecapSegment?)? = null

    /** How many of the previews that the words are sure of were seen to end in a black screen. */
    var seenToEndInBlack = 0
        private set

    /**
     * The parts to skip, in order. [previewEndingAt] looks for a preview in the words before a
     * black screen; it is asked once for each of them, as long as it is the same function.
     * [looks] is null when nobody looks at the pictures of this video.
     */
    fun plan(
        parts: List<RecapSegment>,
        previewEndingAt: (blackMs: Long) -> RecapSegment?,
        log: VideoPictureLog,
        positionMs: Long,
        looks: PictureLooks? = null,
    ): List<PlannedPart> {
        if (previewEndingAt !== search) {
            search = previewEndingAt
            foundBefore.clear()
        }
        val pictures = log.between(positionMs - BEHIND_MS, positionMs + AHEAD_MS)
        val now = Now(pictures, looks, positionMs)
        for (black in BlackScreens.find(pictures)) {
            if (blacks.values.none { it.fromMs < black.untilMs && black.fromMs < it.untilMs }) blacks[black.fromMs] = black
        }
        lookForSigns(now)

        val left = parts.toMutableList()
        val planned = ArrayList<PlannedPart>()
        seenToEndInBlack = 0
        for (black in blacks.values) {
            val named = left.firstOrNull { endsIn(it, black) }
            val part = if (named != null && named.isCertain) named.also { seenToEndInBlack++ } else {
                if (black.fromMs > positionMs && black.fromMs !in foundBefore) {
                    foundBefore[black.fromMs] = previewEndingAt(black.fromMs)
                }
                foundBefore[black.fromMs] ?: named
            }
            if (part == null) {
                val startMs = signedStart(black.fromMs - LONGEST_PREVIEW_MS, black.fromMs - MIN_LENGTH_MS) ?: continue
                left.removeAll { it.startMs < black.untilMs && startMs < it.endMs }
                val canBeLeftOut = hasKeyPictureBefore(black.untilMs, startMs, pictures)
                planned.add(PlannedPart(RecapSegmentKind.PREVIEW, startMs, black.untilMs, canBeLeftOut, endsInBlack = true))
                continue
            }
            val overlapping = left.filter { it.startMs < part.endMs && part.startMs < it.endMs }
            left.removeAll(overlapping)
            val first = overlapping.filter { it.isCertain && it.startMs < part.startMs }.minByOrNull { it.startMs } ?: part
            planned.add(planned(first, now, black.untilMs, endsInBlack = true))
        }
        // Not every release of a show has the black screens, so this one has to show it as well.
        val blackIsMissed = seenToEndInBlack >= if (previewsEndInBlack) 1 else ENOUGH_TO_EXPECT_BLACK
        for (part in left) {
            // The words of some parts are not enough by themselves.
            if (!part.isCertain) continue
            if (blackIsMissed && part.kind == RecapSegmentKind.PREVIEW && isScene(part, pictures)) continue
            if (part.kind == RecapSegmentKind.RECAP) {
                planned.add(planned(part, now, endOfRecap(part, pictures), endsInBlack = false))
            } else {
                val blinkEndMs = endInBlink(part, pictures)
                planned.add(planned(part, now, blinkEndMs ?: part.endMs, endsInBlack = blinkEndMs != null))
            }
        }
        planned.sortBy { it.startMs }
        val out = ArrayList<PlannedPart>(planned.size)
        for (part in planned) {
            if (part.endMs - part.startMs >= MIN_LENGTH_MS && part.startMs >= (out.lastOrNull()?.endMs ?: 0L)) out.add(part)
        }
        return out
    }

    /** What is known at the moment of planning. */
    private class Now(val pictures: List<Picture>, val looks: PictureLooks?, val positionMs: Long)

    private fun planned(part: RecapSegment, now: Now, endMs: Long, endsInBlack: Boolean): PlannedPart {
        val talk = part.talk
        val signMs = if (talk == null || part.kind == RecapSegmentKind.RECAP) null else {
            signedStart(talk.firstWordMs - LONGEST_SILENCE_MS, talk.lastWordMs)
        }
        // Both know the first picture. The sign also knows which of the pauses it is in.
        val startMs = startOf(part, now).let { if (signMs == null || abs(it - signMs) <= SAME_START_MS) it else signMs }
        return PlannedPart(part.kind, startMs, endMs, hasKeyPictureBefore(endMs, startMs, now.pictures), endsInBlack)
    }

    /** Looks for the signs of previews in all pictures that have been looked at. */
    private fun lookForSigns(now: Now) {
        val looks = now.looks ?: return
        val told = ArrayList<ArrayList<Long>>()
        for (look in looks.between(now.positionMs - BEHIND_MS, now.positionMs + AHEAD_MS)) {
            val startMs = PreviewSign.startSeenIn(look) ?: continue
            val before = told.lastOrNull()?.takeIf { startMs - it.last() < LONGEST_SIGN_MS } ?: ArrayList<Long>().also { told.add(it) }
            before.add(startMs)
        }
        for (starts in told) {
            val seenMs = starts.average().toLong()
            if (signed.any { abs(it - seenMs) < LONGEST_SIGN_MS }) continue
            val startMs = cutNear(seenMs, now.pictures) ?: continue
            note("a sign tells of a preview from $startMs on, seen in ${starts.size} pictures")
            signed.add(startMs)
        }
    }

    /** The first picture of the shot that starts about [timeMs], or null when not all pictures there are known. */
    private fun cutNear(timeMs: Long, pictures: List<Picture>): Long? {
        val near = timeMs - SIGN_LATE_MS..timeMs + SIGN_EARLY_MS
        if (!areLoaded(pictures, near.first - HardCuts.NEEDS_BEFORE_MS, near.last + HardCuts.NEEDS_AFTER_MS)) return null
        return lastWholeGroup(pictures, HardCuts.find(pictures, near.first, near.last).maxByOrNull { it.strength }?.timeMs ?: timeMs)
    }

    /** The last start that a sign was seen for between two times. After a black screen, it is another preview. */
    private fun signedStart(fromMs: Long, untilMs: Long): Long? {
        if (fromMs >= untilMs) return null
        val startMs = signed.floor(untilMs)?.takeIf { it >= fromMs } ?: return null
        return startMs.takeIf { blacks.subMap(startMs, untilMs).isEmpty() }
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
     * The first picture after a preview behind which the screen is black for less than a moment. It can
     * be so between two shots of the preview as well, so the last time counts.
     */
    private fun endInBlink(part: RecapSegment, pictures: List<Picture>): Long? {
        val talk = part.talk ?: return null
        ends[talk]?.let { return it }
        val untilMs = latestEnd(talk) + SOUND_AHEAD_MS
        val blink = BlackScreens.findBlinks(pictures, talk.lastWordMs - WORDS_SLACK_MS, untilMs).lastOrNull() ?: return null
        if (areLoaded(pictures, blink.untilMs, untilMs)) ends[talk] = blink.untilMs
        return blink.untilMs
    }

    /**
     * The first picture after a recap. A title card stands between it and the first new scene. That
     * hardly moves, so its pictures take little to store, and the one behind it stands out.
     */
    private fun endOfRecap(part: RecapSegment, pictures: List<Picture>): Long {
        val talk = part.talk ?: return part.endMs
        ends[talk]?.let { return it }
        val untilMs = latestEndOfRecap(talk)
        // What comes before the end that the words give is not loaded when the episode opens there.
        val known = loadedAround(pictures, part.endMs) ?: return part.endMs
        val lastKey = pictures.last { it.isKey && it.timeMs <= known.last || it.timeMs <= known.first }
        val fromMs = max(talk.lastWordMs + SHORTEST_TITLE_MS, known.first + HardCuts.NEEDS_BEFORE_MS)
        val cuts = HardCuts.find(
            pictures,
            fromMs = max(fromMs - SHORTEST_CARD_MS, known.first + HardCuts.NEEDS_BEFORE_MS),
            untilMs = min(untilMs, lastKey.timeMs - HardCuts.NEEDS_AFTER_MS),
        ).filter { it.strength >= CLEAR }
        val possible = cuts.filter { it.timeMs >= fromMs && it.strength >= UNMISTAKABLE }
        val cut = possible.firstOrNull { !isInsideRecap(it, cuts, pictures) }
        if (cut == null && known.last < untilMs + HardCuts.NEEDS_AFTER_MS) return part.endMs
        return ((cut ?: possible.firstOrNull())?.timeMs ?: part.endMs).also { ends[talk] = it }
    }

    /**
     * True for a cut that cannot be the end of the title card. There is none in the card, which stands
     * for some seconds, and nothing takes less to store than the card does.
     */
    private fun isInsideRecap(cut: HardCuts.Cut, cuts: List<HardCuts.Cut>, pictures: List<Picture>): Boolean {
        if (cuts.any { cut.timeMs - it.timeMs in 1 until SHORTEST_CARD_MS }) return true
        val before = usualBytes(pictures, cut.timeMs - CARD_SEEN_MS until cut.timeMs)
        val after = usualBytes(pictures, cut.timeMs + 1..cut.timeMs + CARD_SEEN_MS)
        return after < before * CALMER
    }

    private fun usualBytes(pictures: List<Picture>, within: LongRange): Double =
        pictures.filter { !it.isKey && it.timeMs in within }.map { it.bytes }.average().takeUnless { it.isNaN() } ?: 0.0

    /**
     * The first picture of a part. What the pictures look like tells it best. Until that is known,
     * or when it never is, their sizes have to do.
     */
    private fun startOf(part: RecapSegment, now: Now): Long {
        val talk = part.talk ?: return part.startMs
        if (part.startMs == 0L) return 0L
        starts[talk]?.let { return it }
        val pauses = part.pauses?.takeIf { now.looks != null }
        if (now.looks != null && pauses != null) startByLooks(talk, pauses, now.looks, now)?.let { return it }
        startsForNow[talk]?.let { return it }
        val guessed = startBySizes(talk, now.pictures) ?: return part.startMs
        when {
            pauses == null -> starts[talk] = guessed
            // The player reads what comes there by now.
            now.positionMs > guessed - NOTICE_MS -> startsForNow[talk] = guessed
        }
        return guessed
    }

    /**
     * What it looks like is only judged once the rest of the preview has been looked at too, as
     * that is what its start is compared with. When time is running out, what is there has to do.
     */
    private fun startByLooks(
        talk: RecapSegment.Talk,
        pauses: List<RecapSegment.Start>,
        looks: PictureLooks,
        now: Now,
    ): Long? {
        val known = looks.between(pauses.minOf { it.beforeEndMs } - StartFinder.SCENE_MS, talk.lastWordMs + 1)
        if (known.isEmpty() || judgedWith[talk] == known.size) return null
        val finder = StartFinder(known)
        val isComplete = known.last().timeMs >= lastToSee(talk, now.pictures) && finder.knowsAll(pauses)
        val isLastMoment = now.positionMs > StartFinder.likelyFrom(pauses) - NOTICE_MS
        if (!isComplete && (!isLastMoment || talk in judgedTooEarly)) return null
        // It takes some time, so not again and again with the same pictures.
        judgedWith[talk] = known.size
        val seen = finder.find(pauses, talk.lastWordMs, note) ?: return null
        val startMs = lastWholeGroup(now.pictures, seen)
        if (isComplete) starts[talk] = startMs else {
            startsForNow[talk] = startMs
            judgedTooEarly.add(talk)
        }
        return startMs
    }

    /** The last picture of a part that will be looked at, or never as long as not all of them are loaded. */
    private fun lastToSee(talk: RecapSegment.Talk, pictures: List<Picture>): Long {
        if (pictures.isEmpty() || pictures.last().timeMs < talk.lastWordMs) return Long.MAX_VALUE
        return pictures.lastOrNull { it.isKey && it.timeMs <= talk.lastWordMs }?.timeMs ?: Long.MAX_VALUE
    }

    /**
     * It is the last clear cut before the first word: a part is cut so tightly that somebody talks
     * within a second or two, while a scene often ends with a few looks in which nothing is said.
     */
    private fun startBySizes(talk: RecapSegment.Talk, pictures: List<Picture>): Long? {
        val pauseMs = talk.firstWordMs - talk.beforeEndMs
        val fromMs = max(talk.beforeEndMs + min(SCENE_GOES_ON_MS, pauseMs / 2), talk.firstWordMs - LONGEST_LEAD_MS)
        val untilMs = talk.firstWordMs + FIRST_WORD_SLACK_MS
        if (!areLoaded(pictures, fromMs - HardCuts.NEEDS_BEFORE_MS, untilMs + HardCuts.NEEDS_AFTER_MS)) return null
        val cuts = HardCuts.find(pictures, fromMs, untilMs)
        val clearest = cuts.maxOfOrNull { it.strength } ?: return null
        val clear = cuts.filter { it.strength >= clearest * NEARLY_AS_CLEAR }
        val first = clear.first { clear.last().timeMs - it.timeMs <= SHORTEST_SHOT_MS }
        return lastWholeGroup(pictures, first.timeMs)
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

    /** From when to when all pictures around [timeMs] are known, or null when that one is not. */
    private fun loadedAround(pictures: List<Picture>, timeMs: Long): LongRange? {
        val at = pictures.indexOfLast { it.timeMs <= timeMs }
        if (at < 0 || timeMs - pictures[at].timeMs > BlackScreens.HOLE_MS) return null
        var first = at
        while (first > 0 && pictures[first].timeMs - pictures[first - 1].timeMs <= BlackScreens.HOLE_MS) first--
        var last = at
        while (last < pictures.lastIndex && pictures[last + 1].timeMs - pictures[last].timeMs <= BlackScreens.HOLE_MS) last++
        return pictures[first].timeMs..pictures[last].timeMs
    }

    private fun areLoaded(pictures: List<Picture>, fromMs: Long, untilMs: Long): Boolean {
        val first = pictures.indexOfLast { it.timeMs <= fromMs }
        val last = pictures.indexOfFirst { it.timeMs >= untilMs }
        if (first < 0 || last < 0) return false
        for (i in first + 1..last) if (pictures[i].timeMs - pictures[i - 1].timeMs > BlackScreens.HOLE_MS) return false
        return true
    }

    companion object {
        /** After its last word a recap goes on for at least this long, title card included. */
        private const val SHORTEST_TITLE_MS = 2_000L
        private const val LONGEST_TITLE_MS = 14_000L

        /** The sound of a new scene can begin before its picture. */
        private const val SOUND_AHEAD_MS = 600L

        /** Cuts between two moving shots are hardly ever this clear. */
        private const val UNMISTAKABLE = 3f

        /** The title card behind the recap was up for 4.5 to 5.4 seconds. */
        private const val SHORTEST_CARD_MS = 2_500L
        private const val CARD_SEEN_MS = 1_000L
        private const val CLEAR = 2f
        private const val CALMER = 0.9

        /** Which pictures have to be known to see where the recap with this [talk] ends. */
        fun stretchToSeeEndOf(talk: RecapSegment.Talk): LongRange =
            talk.lastWordMs + SHORTEST_TITLE_MS - HardCuts.NEEDS_BEFORE_MS..latestEndOfRecap(talk) + HardCuts.NEEDS_AFTER_MS

        private fun latestEndOfRecap(talk: RecapSegment.Talk): Long =
            min(talk.nextMs, talk.lastWordMs + LONGEST_TITLE_MS) + SOUND_AHEAD_MS

        /** Far enough back for the start of a preview whose end has just been loaded. */
        private const val BEHIND_MS = 60_000L
        private const val AHEAD_MS = 150_000L
        private const val WORDS_SLACK_MS = 700L
        private const val LONGEST_TAIL_MS = 15_000L
        private const val LONGEST_BLACK_MS = 7_000L
        private const val MIN_LENGTH_MS = 3_000L

        /** The longest one that was measured took 50 seconds. */
        private const val LONGEST_PREVIEW_MS = 100_000L

        /** It can be this long until the first word of a preview that the words know. */
        private const val LONGEST_SILENCE_MS = 40_000L
        private const val BREAKS_APART_MS = 180_000L

        /**
         * What a sign tells was up to 0.25 seconds early and 0.17 late, and the sizes show the cut up to
         * 0.13 seconds behind the first picture.
         */
        private const val SIGN_EARLY_MS = 450L
        private const val SIGN_LATE_MS = 200L
        private const val LONGEST_SIGN_MS = 3_000L
        private const val SAME_START_MS = 500L
        private const val ENOUGH_TO_EXPECT_BLACK = 3

        /** The player reads the sound some six seconds before it is heard. */
        private const val NOTICE_MS = 8_000L

        /** A scene goes on for at least this long after its last word. */
        private const val SCENE_GOES_ON_MS = 1_200L

        /** A preview shows pictures for at most this long before its first word. */
        private const val LONGEST_LEAD_MS = 5_500L
        private const val FIRST_WORD_SLACK_MS = 100L
        private const val NEARLY_AS_CLEAR = 0.7f

        /** Two cuts closer together than this are one change of scene. */
        private const val SHORTEST_SHOT_MS = 500L
        private const val GROUP_MS = 700L

        /** Decoding more pictures than this without showing them would take longer than a jump. */
        private const val LONGEST_DECODED_MS = 12_000L
    }
}
