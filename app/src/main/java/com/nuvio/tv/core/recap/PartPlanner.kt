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
    /** It begins with the sign of previews. */
    val hasSign: Boolean = false,
) {
    /** True when not only the words tell of it. */
    val isSeen: Boolean get() = endsInBlack || hasSign
}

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
    private val seenBefore: SeenEdges? = null,
    /** Those that its previews can begin with. More are learned while planning. */
    private val signs: PreviewSigns = PreviewSigns(),
    /** Those that can stand behind its recap. They are learned as well. */
    private val cards: TitleCards = TitleCards(),
    /** True when nobody has measured how long the previews of this show go on after their last word. */
    private val isCareful: Boolean = false,
    /** What looks like a preview before that is none, see [SeasonOpening]. */
    private val previewsFromMs: Long = 0L,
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

    /** Where the shots of the last words of previews end, see [endOfShot]. */
    private val shotEnds = HashMap<RecapSegment.Talk, Long>()

    /** Previews that begin with a sign, whether the words know of them or not. */
    private val signed = SignedStarts(seenBefore?.signed.orEmpty(), signs, note)
    private val behindCard = BehindTitleCard(seenBefore?.behindCardMs, cards, note)

    /** The picture that was last taken for the title card of this episode. */
    private var cardMs = -1L

    /** True once the pictures at the end of the recap have been looked at, as far as that is possible. */
    var isCardLookedFor = seenBefore?.isCardLookedFor == true

    init {
        if (seenBefore != null) {
            seenBefore.blacks.forEach { blacks[it.fromMs] = it }
            starts.putAll(seenBefore.starts)
            scenes.addAll(seenBefore.scenes)
            ends.putAll(seenBefore.ends)
        }
    }

    /** What the pictures have shown so far, and a number that grows whenever there is more to it. */
    val seen: SeenEdges
        get() = SeenEdges(
            ArrayList(blacks.values), HashMap(starts), HashSet(scenes), HashMap(ends), signed.all, behindCard.timeMs, isCardLookedFor,
        )
    val seenCount: Int
        get() = blacks.size + starts.size + scenes.size + ends.size + signed.count +
            (if (behindCard.timeMs != null) 1 else 0) + if (isCardLookedFor) 1 else 0

    /**
     * True once the pictures have told all they can about where the recap among the [parts] ends. The sizes can
     * tell it first, but a title card behind the end that they give shows that they are wrong. So nothing is
     * settled before the [looks] have got to where it would have been seen. [keyPictures] are all there are in the
     * video, as far as that is known.
     */
    fun isEndSettled(parts: List<RecapSegment>, looks: PictureLooks?, keyPictures: List<MatroskaSubtitleTextReader.KeyPicture> = emptyList()): Boolean {
        if (behindCard.timeMs != null) return true
        val talk = parts.firstOrNull { it.kind == RecapSegmentKind.RECAP }?.talk ?: return false
        val endMs = ends[talk] ?: return false
        if (looks == null || seenBefore?.isEndSureOf(talk) == true) return true
        // All episodes of a season have the card. If a key picture could show it and does not, the words have the end at a wrong place.
        val canCardBeSeen = keyPictures.isEmpty() || keyPictures.any { it.timeMs in endMs - CARD_STANDS_MS..endMs - SIZES_LATE_MS }
        if (cards.isOneExpected && canCardBeSeen) return false
        val untilMs = talk.lastWordMs + CARD_COMES_WITHIN_MS
        return looks.between(untilMs, untilMs + AHEAD_MS).isNotEmpty()
    }

    /**
     * Where the pictures still have to be looked at to know in which of them the [parts] start, and those that
     * only a sign tells of.
     */
    fun stretchesToSee(parts: List<RecapSegment>): List<LongRange> =
        signed.stretchesToSee + parts.mapNotNull { part ->
            val knownMs = starts[part.talk]
            when {
                signIn(part) != null -> null
                knownMs == null -> part.pauses?.let { StartFinder.stretchToSee(it) }
                // A sign that is known by now makes sure of what was found without one.
                part.talk !in judgedWith -> SignedStarts.stretchAround(knownMs..knownMs)
                else -> null
            }
        }

    /** Those of them where a sign has been seen, the most urgent place first. */
    val stretchesAtSigns: List<LongRange> get() = signed.stretchesInTurn

    /**
     * Where a sign is looked for, too: there can be previews that the words miss. Breaks are minutes
     * apart, so that is not close to one of the [parts]. But one of those can also begin well before
     * the pauses that the words leave for it.
     */
    fun stretchesForSigns(parts: List<RecapSegment>): List<LongRange> {
        val out = ArrayList<LongRange>()
        var fromMs = previewsFromMs
        for (part in parts.filter { it.isCertain }.sortedBy { it.startMs }) {
            if (part.startMs - BREAKS_APART_MS > fromMs) out.add(fromMs..part.startMs - BREAKS_APART_MS)
            fromMs = max(fromMs, part.endMs + BREAKS_APART_MS)
            val talk = part.talk ?: continue
            if (part.kind != RecapSegmentKind.RECAP && signIn(part) == null) out.add(talk.firstWordMs - LONGEST_SILENCE_MS..talk.firstWordMs)
        }
        return out + listOf(fromMs..Long.MAX_VALUE)
    }

    /**
     * Where a sign can have been missed when the parts were last planned: before every black screen that nothing
     * explains so far. What the player has not got to yet comes first.
     */
    var stretchesToSearch: List<LongRange> = emptyList()
        private set

    /** What was found by looking again before a black screen, by the time of that screen. */
    private val foundBefore = HashMap<Long, RecapSegment?>()
    private var search: ((Long) -> RecapSegment?)? = null

    /** How many of the previews that the words are sure of were seen to end in a black screen. */
    var seenToEndInBlack = 0
        private set

    /**
     * The parts to skip, in order. [previewEndingAt] looks for a preview in the words before a
     * black screen; it is asked once for each of them, as long as it is the same function.
     * [looks] is null when nobody looks at the pictures of this video. [canMissRecap] is true when
     * the words cannot tell for certain that there is no recap. Somebody else has seen its title card at
     * [cardSeenMs], so it goes on until there at least.
     */
    fun plan(
        parts: List<RecapSegment>,
        previewEndingAt: (blackMs: Long) -> RecapSegment?,
        log: VideoPictureLog,
        positionMs: Long,
        looks: PictureLooks? = null,
        canMissRecap: Boolean = false,
        cardSeenMs: Long? = null,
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
        if (looks != null) signed.lookIn(looks.between(positionMs - BEHIND_MS, positionMs + AHEAD_MS), pictures)

        val left = parts.toMutableList()
        val planned = ArrayList<PlannedPart>()
        val recap = parts.firstOrNull { it.kind == RecapSegmentKind.RECAP }
        val behindCardMs = if (recap == null && !canMissRecap) null else {
            if (looks != null) behindCard.find(looks, log) else behindCard.timeMs
        }
        if (behindCardMs != null) {
            left.removeAll { it.startMs < behindCardMs }
            planned.add(planned(recap ?: RecapSegment(0L, behindCardMs, RecapSegmentKind.RECAP, 0, 0), now, behindCardMs, endsInBlack = false))
        } else if (cardSeenMs != null && (recap != null || canMissRecap)) {
            left.removeAll { it.startMs < cardSeenMs }
            planned.add(PlannedPart(RecapSegmentKind.RECAP, recap?.startMs ?: 0L, cardSeenMs, canBeLeftOut = false, endsInBlack = false))
        }
        seenToEndInBlack = 0
        val unexplained = ArrayList<BlackScreen>()
        for (black in blacks.values) {
            if (behindCardMs != null && black.fromMs < behindCardMs) continue
            val named = left.firstOrNull { endsIn(it, black) }
            val part = if (named != null && named.isCertain) named.also { seenToEndInBlack++ } else {
                if (black.fromMs > positionMs && black.fromMs !in foundBefore) {
                    foundBefore[black.fromMs] = previewEndingAt(black.fromMs)
                }
                foundBefore[black.fromMs] ?: named
            }
            if (part == null) {
                val startMs = signedStart(black.fromMs - LONGEST_PREVIEW_MS, black.fromMs - MIN_LENGTH_MS)
                if (startMs == null) {
                    if (black.fromMs > max(positionMs, FIRST_BREAK_MS)) unexplained.add(black)
                    continue
                }
                left.removeAll { it.startMs < black.untilMs && startMs < it.endMs }
                val canBeLeftOut = hasKeyPictureBefore(black.untilMs, startMs, pictures)
                planned.add(PlannedPart(RecapSegmentKind.PREVIEW, startMs, black.untilMs, canBeLeftOut, endsInBlack = true, hasSign = true))
                continue
            }
            val overlapping = left.filter { it.startMs < part.endMs && part.startMs < it.endMs }
            left.removeAll(overlapping)
            val first = overlapping.filter { it.isCertain && it.startMs < part.startMs }.minByOrNull { it.startMs } ?: part
            // A title card that does not move at all takes as little to store as a black screen.
            if (first.kind == RecapSegmentKind.RECAP) first.talk?.let { ends[it] = black.untilMs }
            planned.add(planned(first, now, black.untilMs, endsInBlack = true))
        }
        val possible = unexplained.map(::startsBefore)
        stretchesToSearch = (possible.map { max(it.first, positionMs)..it.last } + possible.map { it.first..min(it.last, positionMs) }).filterNot { it.isEmpty() }
        // Not every release of a show has the black screens, so this one has to show it as well.
        val blackIsMissed = seenToEndInBlack >= if (previewsEndInBlack) 1 else ENOUGH_TO_EXPECT_BLACK
        for (part in left) {
            // The words of some parts are not enough by themselves.
            if (!part.isCertain && signIn(part) == null) continue
            if (blackIsMissed && part.kind == RecapSegmentKind.PREVIEW && isScene(part, pictures)) continue
            if (part.kind == RecapSegmentKind.RECAP) {
                planned.add(planned(part, now, endOfRecap(part, pictures), endsInBlack = false))
            } else {
                val blinkEndMs = endInBlink(part, pictures)
                planned.add(planned(part, now, blinkEndMs ?: endOfShot(part, pictures) ?: part.endMs, endsInBlack = blinkEndMs != null))
            }
        }
        if (looks != null) learnCard(behindCardMs ?: ends[recap?.talk], looks)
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
        val signMs = signIn(part)
        // One picture with a sign tells less than all those that were looked at before.
        val knownMs = starts[part.talk]?.takeIf { signMs == null || signed.canBe(signMs, it) }
        val startMs = knownMs ?: signMs ?: startOf(part, now)
        return PlannedPart(part.kind, startMs, endMs, hasKeyPictureBefore(endMs, startMs, now.pictures), endsInBlack, hasSign = signMs != null)
    }

    /** Where the part starts by its sign, which also knows better than the words in which pause that is. */
    private fun signIn(part: RecapSegment): Long? {
        val talk = part.talk?.takeIf { part.kind != RecapSegmentKind.RECAP } ?: return null
        return signedStart(talk.firstWordMs - LONGEST_SILENCE_MS, talk.lastWordMs)
    }

    /** The last start that a sign was seen for between two times. After a black screen, it is another preview. */
    private fun signedStart(fromMs: Long, untilMs: Long): Long? {
        val startMs = signed.lastIn(max(fromMs, previewsFromMs), untilMs) ?: return null
        return startMs.takeIf { blacks.subMap(it, untilMs).isEmpty() }
    }

    /** Where a preview can start that ends in the [black] screen. There is no other one inside a preview. */
    private fun startsBefore(black: BlackScreen): LongRange =
        max(black.fromMs - USUALLY_LONGEST_MS, blacks.lowerEntry(black.fromMs)?.value?.untilMs ?: 0L)..black.fromMs - MIN_LENGTH_MS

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
        val isScene = pictures.areLoaded(talk.lastWordMs - WORDS_SLACK_MS, latestEnd(talk) + LONGEST_BLACK_MS)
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
        if (pictures.areLoaded(blink.untilMs, untilMs)) ends[talk] = blink.untilMs
        return blink.untilMs
    }

    /**
     * The first picture behind the shot in which the last word of a preview is said, when nothing else tells where the
     * preview ends. What comes there can be its next shot, but the next scene as well.
     */
    private fun endOfShot(part: RecapSegment, pictures: List<Picture>): Long? {
        val talk = part.talk?.takeIf { isCareful } ?: return null
        shotEnds[talk]?.let { return it }
        val fromMs = talk.lastWordMs - FIRST_WORD_SLACK_MS
        val untilMs = min(talk.nextMs, talk.lastWordMs + LONGEST_SHOT_MS)
        if (!pictures.areLoaded(fromMs - HardCuts.NEEDS_BEFORE_MS, untilMs + HardCuts.NEEDS_AFTER_MS)) return null
        return HardCuts.find(pictures, fromMs, untilMs).firstOrNull { it.strength >= CLEAR }?.timeMs?.also { shotEnds[talk] = it }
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
        val known = pictures.loadedAround(part.endMs) ?: return part.endMs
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

    /** What stands right before the first new scene at [endMs] is the title card, if there is one. */
    private fun learnCard(endMs: Long?, looks: PictureLooks) {
        val look = looks.between((endMs ?: return) - CARD_STANDS_MS, endMs - SIZES_LATE_MS).lastOrNull() ?: return
        isCardLookedFor = true
        if (look.timeMs == cardMs) return
        cardMs = look.timeMs
        cards.learnFrom(look)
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
        // Until they have been looked at it is the last of the possible ones: better to see a moment of
        // the preview than to lose the scene before it.
        val pause = pauses?.maxByOrNull { it.firstWordMs } ?: RecapSegment.Start(talk.beforeEndMs, talk.firstWordMs, 0f)
        val guessed = startBySizes(pause, now.pictures) ?: return if (pause.firstWordMs > talk.firstWordMs) pause.usualMs else part.startMs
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
        // In some previews hardly anything is said, so what has to be seen can go on after the last word.
        val untilMs = max(talk.lastWordMs, StartFinder.stretchToSee(pauses).last)
        val known = looks.between(pauses.minOf { it.beforeEndMs } - StartFinder.SCENE_MS, untilMs + 1)
        if (known.isEmpty() || judgedWith[talk] == known.size) return null
        val finder = StartFinder(known, signs)
        val isComplete = known.last().timeMs >= lastToSee(talk, now.pictures) && finder.knowsAll(pauses)
        val isLastMoment = now.positionMs > StartFinder.likelyFrom(pauses) - NOTICE_MS
        if (!isComplete && (!isLastMoment || talk in judgedTooEarly)) return null
        // It takes some time, so not again and again with the same pictures.
        judgedWith[talk] = known.size
        val seen = finder.find(pauses, talk.lastWordMs, note) ?: return null
        val startMs = now.pictures.lastWholeGroup(seen)
        if (isComplete) {
            starts[talk] = startMs
            signs.learnFrom(known, seen)
        } else {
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
    private fun startBySizes(pause: RecapSegment.Start, pictures: List<Picture>): Long? {
        val pauseMs = pause.firstWordMs - pause.beforeEndMs
        val fromMs = max(pause.beforeEndMs + min(SCENE_GOES_ON_MS, pauseMs / 2), pause.firstWordMs - LONGEST_LEAD_MS)
        val untilMs = pause.firstWordMs + FIRST_WORD_SLACK_MS
        if (!pictures.areLoaded(fromMs - HardCuts.NEEDS_BEFORE_MS, untilMs + HardCuts.NEEDS_AFTER_MS)) return null
        val cuts = HardCuts.find(pictures, fromMs, untilMs)
        val clearest = cuts.maxOfOrNull { it.strength } ?: return null
        val clear = cuts.filter { it.strength >= clearest * NEARLY_AS_CLEAR }
        val first = clear.first { clear.last().timeMs - it.timeMs <= SHORTEST_SHOT_MS }
        return pictures.lastWholeGroup(first.timeMs)
    }

    /** True when there is a picture to start decoding from inside the part, not long before its end. */
    private fun hasKeyPictureBefore(endMs: Long, startMs: Long, pictures: List<Picture>): Boolean {
        val key = pictures.lastOrNull { it.isKey && it.timeMs <= endMs } ?: return false
        return key.timeMs > startMs && endMs - key.timeMs <= LONGEST_DECODED_MS && pictures.areLoaded(key.timeMs, endMs)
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

        /** The longest title sequence that was seen had its card up 16 seconds after the last word of the recap. */
        private const val CARD_COMES_WITHIN_MS = 20_000L

        /** There were cards of only two seconds as well. Key pictures are mostly two seconds apart. */
        const val CARD_STANDS_MS = 2_100L

        /** The sizes show a cut up to this long after the first picture behind it. */
        private const val SIZES_LATE_MS = 150L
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
        private const val USUALLY_LONGEST_MS = 52_000L

        /** No preview was seen to start before 8:45. */
        private const val FIRST_BREAK_MS = 480_000L

        /** It can be this long until the first word of a preview that the words know. */
        private const val LONGEST_SILENCE_MS = 40_000L
        private const val BREAKS_APART_MS = 180_000L
        private const val ENOUGH_TO_EXPECT_BLACK = 3

        /** The player reads the sound some six seconds before it is heard. */
        private const val NOTICE_MS = 8_000L

        /** A scene goes on for at least this long after its last word. */
        private const val SCENE_GOES_ON_MS = 1_200L

        /** A preview shows pictures for at most this long before its first word. */
        private const val LONGEST_LEAD_MS = 5_500L
        private const val FIRST_WORD_SLACK_MS = 100L

        /** A preview shows nothing for longer than this after its last word. */
        private const val LONGEST_SHOT_MS = 6_000L
        private const val NEARLY_AS_CLEAR = 0.7f

        /** Two cuts closer together than this are one change of scene. */
        private const val SHORTEST_SHOT_MS = 500L

        /** Decoding more pictures than this without showing them would take longer than a jump. */
        private const val LONGEST_DECODED_MS = 12_000L
    }
}
