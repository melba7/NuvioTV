package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.MatroskaSubtitleTextReader.Group
import com.nuvio.tv.core.recap.MatroskaSubtitleTextReader.StoredPicture
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.takeWhile

/** When somebody talks in an opening, and where its recap ends, as far as the words have told that by now. */
internal class OpeningTalk(
    /** When each line is spoken, in their order. */
    private val lines: List<LongRange>,
    private val lastWordOfRecapMs: Long? = null,
) {
    /** True as long as there are no words to go by. */
    val isUnknown: Boolean get() = lines.isEmpty()

    /** True once they have told where the recap ends, which makes the first one of [placesOfCard] far likelier than the others. */
    val isEndKnown: Boolean get() = lastWordOfRecapMs != null

    /**
     * Where the title card can stand, the likeliest places first. Nobody talks while it does, so it is mostly
     * right behind the last words of the recap. When that is not known, or not true, it is in a long pause
     * after about as many words as other recaps have.
     */
    fun placesOfCard(length: RecapLength): List<LongRange> {
        val firstWordMs = lines.firstOrNull()?.first ?: return emptyList()
        val pauses = ArrayList<LongRange>()
        var silentFromMs = firstWordMs
        for (line in lines) {
            if (line.first - silentFromMs >= SHORTEST_PAUSE_MS) pauses.add(silentFromMs..line.first)
            silentFromMs = max(silentFromMs, line.last)
        }
        return pauses.filter { it.last > BehindTitleCard.EARLIEST_MS && it.first < BehindTitleCard.LATEST_MS }
            .sortedByDescending { pause ->
                if (lastWordOfRecapMs != null && lastWordOfRecapMs in pause.first - SLACK_MS..pause.last) Float.MAX_VALUE
                else length.fitOf(pause.first - firstWordMs) + LONG_COUNTS * ln((pause.last - pause.first) / 1_000f)
            }
            .map { max(it.first, BehindTitleCard.EARLIEST_MS)..min(it.last + NEXT_KEY_PICTURE_MS, it.first + COMES_WITHIN_MS) }
    }

    private companion object {
        /** Behind 153 recaps, nobody talked for at least this long. */
        const val SHORTEST_PAUSE_MS = 4_000L
        const val LONG_COUNTS = 2f
        const val SLACK_MS = 500L

        /** The picture behind the card is needed as well, and can be the first one with a word in it. */
        const val NEXT_KEY_PICTURE_MS = 2_500L

        /** The longest title sequence that was seen had its card up 16 seconds after the last word. */
        const val COMES_WITHIN_MS = 20_000L
    }
}

/**
 * Reads pictures of an opening out of the video file, so that it can open with the first one behind the
 * recap. The player gets to them later, or not at all when the episode is only played another time.
 */
internal class OpeningPictures(
    private val request: RecapSkipEngine.Request,
    private val reader: MatroskaSubtitleTextReader,
    /** How long the recaps of the season are. */
    private val length: RecapLength,
    seenBefore: SeenEdges? = null,
    /** Told where the title card stands as soon as it is seen, while the first picture behind it is still to be found. */
    private val onCard: (cardMs: Long) -> Unit = {},
    /** Asked again and again, as more words can have been read in the meantime. */
    private val talk: () -> OpeningTalk,
) {
    private val pictures = VideoPictureLog()
    private val looks = PictureLooks()
    private val planner = PartPlanner(seenBefore = seenBefore, cards = request.cards, note = request.note)

    /** The key pictures that were read, or could not be. */
    private val tried = HashSet<Long>()

    /** How many of them were guesses, made before there were any words. */
    private var guessed = 0
    private val aimedAt: Int get() = tried.size - guessed

    /** False once it has turned out that nothing tells what the pictures of this video look like. */
    private var canLook = request.looksOf != null

    /** The key pictures from which on everything was looked at, and false once that did not work. */
    private val lookedCloserFrom = HashSet<Long>()
    private var canLookCloser = request.lookThrough != null

    /** What they have shown. */
    val seen: SeenEdges get() = planner.seen

    /** True once all key pictures of the opening have been looked at, and none of them shows a card. */
    var isWithoutCard = false
        private set

    /**
     * Looks for the title card, which stands right before the first new scene whatever the words say. That there
     * is one tells that there is a recap. It looks at the likely places until it has seen [most] key pictures,
     * or [everywhere]. Returns the first picture behind the card, or null when it was not found.
     */
    suspend fun findEnd(most: Int = LIKELY, everywhere: Boolean = false): Long? = coroutineScope {
        /** Has the next ones read, when there are any left to look at. */
        suspend fun ask(): Reading? {
            val talk = talk()
            if (!canLook || !everywhere && !talk.isUnknown && aimedAt >= most) return null
            return next(talk, everywhere).takeIf { it.isNotEmpty() }?.let { read(it, isGuess = talk.isUnknown) }
        }

        var cardMs: Long? = null
        val readings = ArrayDeque<Reading>()
        // A slow server is asked for all that is likely at once.
        repeat(if (request.isSlowToAnswer) 2 else 1) { ask()?.let(readings::add) }
        while (cardMs == null && canLook) {
            val keys = (readings.removeFirstOrNull() ?: break).keys.await()
            // The next ones are on their way while these are looked at.
            ask()?.let(readings::add)
            look(keys)
            cardMs = lastCardAmong(keys.keys)
        }
        isWithoutCard = everywhere && canLook && cardMs == null && readings.isEmpty() && tried.isNotEmpty() && tried.all(::isLookedAt)
        if (cardMs != null) {
            onCard(cardMs)
            seeBehind(cardMs, readings)
        }
        for (reading in readings) {
            reading.keys.cancel()
            tried -= reading.timesMs.filterNot(::isLookedAt).toSet()
        }
        request.note("${cardMs?.let { "found the title card at $it ms" } ?: "no title card"}, ${looks.count} pictures looked at")
        planner.seen.behindCardMs
    }

    /**
     * Key pictures can be so far apart that the card comes and goes between two of them. This looks at what is there as
     * well, at the likeliest [places], or anywhere when there has to be a card and no words tell of a place. It takes a
     * TV some seconds for each group, as a picture can need all of those before it. Returns the first picture behind the
     * card, or null when it was not found.
     */
    suspend fun lookCloser(places: Int, isUrgent: Boolean = false): Long? {
        val opening = groupsWithRoomIn(BehindTitleCard.EARLIEST_MS..BehindTitleCard.LATEST_MS).sortedBy { it.bytesPerSecond }
        val likely = talk().placesOfCard(length).take(places).flatMap { place -> groupsWithRoomIn(place).sortedBy { it.bytesPerSecond } }
            .ifEmpty { if (request.cards.isOneExpected) opening else emptyList() }
        // Nothing moves while the card stands, so it takes less to store than most of the rest does.
        val little = LITTLE * (opening.getOrNull(opening.size / 2)?.bytesPerSecond ?: 0L)
        val cardMs = likely.distinctBy { it.fromMs }.filter { it.fromMs !in lookedCloserFrom }.sortedBy { it.bytesPerSecond > little }
            .take(MOST_GROUPS).asFlow()
            .onEach { lookedCloserFrom += it.fromMs }
            .mapNotNull { quietly { reader.readGroup(it.fromMs) { if (!isUrgent) request.playbackFirst.await() } } }
            // The next one is on its way while one is looked at.
            .buffer(Channel.RENDEZVOUS)
            .takeWhile { canLookCloser }
            .mapNotNull(::lookThrough)
            .firstOrNull() ?: return null
        onCard(cardMs)
        if (plan(cardMs, emptyList()) == null) coroutineScope { seeBehind(cardMs, emptyList()) }
        request.note("found the title card at $cardMs ms, between two key pictures, ${looks.count} pictures looked at")
        return planner.seen.behindCardMs
    }

    /** True when the card can come and go between two key pictures at the likeliest place. */
    suspend fun canMissCard(): Boolean = talk().placesOfCard(length).firstOrNull()?.let { groupsWithRoomIn(it).isNotEmpty() } == true

    /** The groups of this [stretch] that are long enough for the card to be in none of their key pictures. */
    private suspend fun groupsWithRoomIn(stretch: LongRange): List<Group> =
        if (!canLook || !canLookCloser) emptyList()
        else reader.groupsIn(stretch).filter { it.untilMs - it.fromMs > PartPlanner.CARD_STANDS_MS }

    /** Returns the last picture in the [group] that shows the card, if one of them does. */
    private suspend fun lookThrough(group: List<StoredPicture>): Long? {
        for (picture in group) pictures.add(picture.timeMs, picture.bytes.size, picture.isKey)
        var cardMs: Long? = null
        val isDone = quietly {
            request.lookThrough?.invoke(reader.videoFormat ?: return@quietly, group) { look ->
                looks.add(look)
                if (request.cards.isOneIn(look)) cardMs = look.timeMs
                cardMs?.let { look.timeMs < it + FLASH_MS } ?: true
            }
        }
        // A TV that is too slow for these is too slow for others.
        if (isDone == null) canLookCloser = false
        return cardMs
    }

    /**
     * Looks at the end of the [recap]. Without a title card that is known, the sizes of the pictures there tell it.
     * Returns the first picture behind it, if that was found.
     */
    suspend fun seeEndOf(recap: RecapSegment): Long? {
        val talk = recap.talk ?: return null
        if (findEnd() == null && lookCloser(if (request.cards.isOneExpected) LIKELY_PLACES else 1) == null && request.cards.isOneExpected) {
            findEnd(everywhere = true)
        }
        if (planner.seen.behindCardMs == null) seeSizesBehind(recap, talk)
        val endMs = planner.seen.behindCardMs ?: planner.seen.ends[talk]
        request.note("the recap ends at ${endMs ?: "an unknown time"} ms, ${pictures.size} pictures read, ${looks.count} looked at")
        return endMs
    }

    /**
     * What stands right before the first new scene is the title card, also when nobody knows it yet. Where a key picture
     * shows it, the player comes by it. Where none does, [lookCloser] has been there, and the sizes of the pictures behind
     * the [recap] tell which of those that it saw is the last one before that scene.
     */
    suspend fun learnCardBehind(recap: RecapSegment) {
        val talk = recap.talk ?: return
        if (lookedCloserFrom.isEmpty() || !canLookCloser || request.cards.ofThisEpisode != null) return
        seeSizesBehind(recap, talk)
        request.note("the title card behind this recap is ${if (request.cards.ofThisEpisode == null) "still not known" else "known for other episodes"}")
    }

    private suspend fun seeSizesBehind(recap: RecapSegment, talk: RecapSegment.Talk) {
        val stretch = PartPlanner.stretchToSeeEndOf(talk)
        val keys = LinkedHashMap<Long, ByteArray>()
        if (readAll(stretch.first, stretch.last, isUrgent = false, keys::put)) planner.isCardLookedFor = true
        lookAt(keys.filterKeys { it !in tried })
        plan(stretch.first, listOf(recap))
    }

    /** The key pictures to look at next. As long as there are no words, those are where other recaps end. */
    private suspend fun next(talk: OpeningTalk, everywhere: Boolean): List<Long> {
        val others = if (everywhere || talk.isUnknown) ANYWHERE.sortedBy { abs(it.first + it.last - 2 * length.usualEndMs) } else emptyList()
        val places = (talk.placesOfCard(length) + others).map { reader.timesOfKeyPictures(it) }
        // Most cards stand for four seconds and more, so there is no need to see every picture of a place before going to the next one.
        val likely = places.take(SPREAD_PLACES)
        val first = if (talk.isEndKnown) likely.take(1).flatten() else emptyList()
        return (first + likely.flatMap(::spreadOut) + places.flatten()).distinct().filter { it !in tried }.take(AT_ONCE)
    }

    /** Some of the [timesMs], beginning with the first one, so that nothing which takes [SPREAD_MS] is missed. */
    private fun spreadOut(timesMs: List<Long>): List<Long> {
        val out = ArrayList<Long>()
        for (timeMs in timesMs) if (out.isEmpty() || timeMs - out.last() >= SPREAD_MS) out.add(timeMs)
        return out
    }

    /** The last one of the pictures at the [timesMs] that show the title card. */
    private fun lastCardAmong(timesMs: Collection<Long>): Long? {
        val cards = timesMs.filter(::isCard).sorted()
        return cards.lastOrNull { it <= cards.first() + BehindTitleCard.LONGEST_CARD_MS }
    }

    /** Finds the first picture behind the title card that is up at [cardMs]. The next ones may be on their way already, in one of the [readings]. */
    private suspend fun CoroutineScope.seeBehind(cardMs: Long, readings: Collection<Reading>) {
        var lastMs = cardMs
        for (timeMs in reader.timesOfKeyPictures(cardMs + 1..cardMs + BehindTitleCard.LONGEST_CARD_MS + BehindTitleCard.LONGEST_GROUP_MS)) {
            if (timeMs - lastMs > BehindTitleCard.LONGEST_GROUP_MS) return
            if (isCard(timeMs)) {
                lastMs = timeMs
                continue
            }
            // It is most likely one of those between these two, so they are read while this one is looked at.
            val fromMs = lastMs
            val keysBetween = LinkedHashMap<Long, ByteArray>()
            val between = async { areRead(fromMs, timeMs) || readAll(fromMs, timeMs - 1, onKeyPicture = keysBetween::put) }
            if (!isLookedAt(timeMs)) {
                val keys = (readings.firstOrNull { timeMs in it.timesMs } ?: read(listOf(timeMs))).keys.await()
                look(keys.filterKeys { it == timeMs })
            }
            if (!isCard(timeMs)) {
                between.await()
                // Not every file has all of them in its index.
                lookAt(keysBetween.filterKeys { !isLookedAt(it) })
                plan(fromMs, emptyList())
                return
            }
            between.cancel()
            lastMs = timeMs
        }
    }

    private fun isCard(timeMs: Long): Boolean = looks.between(timeMs, timeMs + 1).any { request.cards.isOneIn(it) }

    private fun isLookedAt(timeMs: Long): Boolean = looks.between(timeMs, timeMs + 1).isNotEmpty()

    /** Key pictures that are being read, all of them together. */
    private class Reading(val timesMs: List<Long>, val keys: Deferred<Map<Long, ByteArray>>)

    private fun CoroutineScope.read(timesMs: List<Long>, isGuess: Boolean = false): Reading {
        // Where the start waits for the first ones, the player has no use for the connection.
        val isUrgent = request.isPlaying && request.isAwaited &&
            (if (isGuess) guessed else aimedAt) < if (request.cards.isOneExpected) MOST_URGENT else LIKELIEST
        tried += timesMs
        if (isGuess) guessed += timesMs.size
        return Reading(timesMs, async {
            quietly { reader.readKeyPictures(timesMs) { if (!isUrgent) request.playbackFirst.await() } }.orEmpty()
        })
    }

    /** True when the sizes of all pictures between two key pictures are known. */
    private fun areRead(fromMs: Long, untilMs: Long): Boolean =
        pictures.between(fromMs, untilMs).loadedAround(fromMs)?.let { untilMs - it.last <= BlackScreens.HOLE_MS } == true

    private suspend fun look(keys: Map<Long, ByteArray>) {
        for ((timeMs, bytes) in keys) pictures.add(timeMs, bytes.size, isKey = true)
        lookAt(keys)
        if (keys.isNotEmpty() && looks.count == 0) canLook = false
    }

    private suspend fun lookAt(keys: Map<Long, ByteArray>) {
        quietly { request.looksOf?.invoke(reader.videoFormat ?: return@quietly, keys)?.forEach { looks.add(it) } }
    }

    /** Reads the sizes of all pictures of a stretch. Returns false when that was not possible. */
    private suspend fun readAll(
        fromMs: Long,
        untilMs: Long,
        isUrgent: Boolean = request.isPlaying,
        onKeyPicture: ((Long, ByteArray) -> Unit)? = null,
    ): Boolean = quietly {
        reader.readPictureSizes(fromMs, untilMs, pictures, onKeyPicture) { if (!isUrgent) request.playbackFirst.await() }
    } == true

    /** Returns the first picture behind the title card, once that is known. */
    private fun plan(positionMs: Long, parts: List<RecapSegment>): Long? {
        planner.plan(parts, { null }, pictures, positionMs, looks, canMissRecap = true)
        return planner.seen.behindCardMs
    }

    private suspend fun <T> quietly(block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    companion object {
        /**
         * With the end that the words give, the card was among the first 4 key pictures in 88 of 100 episodes, and
         * among the first 16 in 98. So many are enough to see all of one pause, and to have been to the likely ones.
         */
        const val LIKELIEST = 8
        const val LIKELY = 16
        const val LIKELY_PLACES = 4
        private const val MOST_URGENT = 32

        /** How many are read together. */
        private const val AT_ONCE = 4

        /**
         * With every second one of the likely places first, where they are two seconds apart, the card was among the first 8
         * in 82 of 100 episodes instead of 69, as long as nothing but the times of the lines was known.
         */
        private const val SPREAD_MS = 3_500L
        private const val SPREAD_PLACES = 3

        /** The groups with a card in them took 0.6 to 0.9 of what those around them did. */
        private const val LITTLE = 0.9f

        /** So many keep a TV busy for up to a minute. */
        private const val MOST_GROUPS = 8

        /** The card is over when nothing was seen of it for this long. */
        private const val FLASH_MS = 200L
        private const val SEARCH_MS = 16_000L

        /** Without words, or when they have a pause at another place than the card, it can be anywhere. */
        private val ANYWHERE = (BehindTitleCard.EARLIEST_MS..BehindTitleCard.LATEST_MS step SEARCH_MS).map { it..it + SEARCH_MS }
    }
}
