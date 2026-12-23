package com.nuvio.tv.core.recap

import kotlin.math.abs
import kotlinx.coroutines.CancellationException

/**
 * Reads pictures of an opening out of the video file, so that it can open with the first one behind the
 * recap. The player gets to them later, or not at all when the episode is only played another time.
 */
internal class OpeningPictures(
    private val request: RecapSkipEngine.Request,
    private val reader: MatroskaSubtitleTextReader,
    seenBefore: SeenEdges? = null,
) {
    private val pictures = VideoPictureLog()
    private val looks = PictureLooks()
    private val planner = PartPlanner(seenBefore = seenBefore, cards = request.cards, note = request.note)

    /** What they have shown. */
    val seen: SeenEdges get() = planner.seen

    /**
     * Looks at the pictures behind the [recap]. When the title card is not where the words have its end, the
     * words are wrong, and it is looked for elsewhere. Returns the first picture behind it, if that was found.
     */
    suspend fun seeEndOf(recap: RecapSegment): Long? {
        val talk = recap.talk ?: return null
        val stretch = PartPlanner.stretchToSeeEndOf(talk)
        val isRead = see(stretch.first, stretch.last, listOf(recap))
        if (planner.seen.behindCardMs == null && looks.count > 0) {
            var cardMs = looks.between(stretch.first, stretch.last).firstOrNull { request.cards.isOneIn(it) }?.timeMs
            if (cardMs == null && request.cards.isOneExpected) {
                // The words have the end too early more often than too late.
                val later = (stretch.last..BehindTitleCard.LATEST_MS step SEARCH_MS).map { it..it + SEARCH_MS }
                val earlier = (BehindTitleCard.EARLIEST_MS..stretch.first step SEARCH_MS).map { it..it + SEARCH_MS }.reversed()
                cardMs = findCard(later + earlier)
                request.note("no title card where the words have the end, " + if (cardMs == null) "nor anywhere else" else "but one at $cardMs ms")
            }
            if (cardMs != null) see(cardMs, cardMs + LONGEST_CARD_MS, listOf(recap))
        }
        if (isRead) planner.isCardLookedFor = true
        val endMs = planner.seen.behindCardMs ?: planner.seen.ends[talk]
        request.note(
            "the recap ends at ${endMs ?: "an unknown time"} ms, ${pictures.size} pictures read" + (if (isRead) "" else ", not all") +
                ", ${looks.count} looked at"
        )
        return endMs
    }

    /**
     * Looks for the title card in an episode without any words, from where it [usually][usualMs] is on. That there is
     * one tells that there is a recap. Returns the first picture behind it, or null when there is none.
     */
    suspend fun findEnd(usualMs: Long): Long? {
        val stretches = (BehindTitleCard.EARLIEST_MS..BehindTitleCard.LATEST_MS step SEARCH_MS).map { it..it + SEARCH_MS }
        val cardMs = findCard(stretches.sortedBy { abs(it.first + SEARCH_MS / 2 - usualMs) })
        if (cardMs != null) see(cardMs, cardMs + LONGEST_CARD_MS, emptyList())
        request.note(if (cardMs == null) "no title card, ${looks.count} pictures looked at" else "a title card at $cardMs ms, although there are no words")
        return planner.seen.behindCardMs
    }

    /** Reads a stretch and goes by what it shows. Returns false when not all of it could be read. */
    private suspend fun see(fromMs: Long, untilMs: Long, parts: List<RecapSegment>): Boolean {
        val keys = LinkedHashMap<Long, ByteArray>()
        val isRead = quietly {
            reader.readPictureSizes(fromMs, untilMs, pictures, keys::put) { request.playbackFirst.await() }
        } == true
        lookAt(keys)
        planner.plan(parts, { null }, pictures, positionMs = fromMs, looks, canMissRecap = true)
        return isRead
    }

    /** The first key picture with the title card in one of the [stretches], which are gone through in this order. */
    private suspend fun findCard(stretches: List<LongRange>): Long? {
        for (stretch in stretches) {
            val keys = LinkedHashMap<Long, ByteArray>()
            quietly { reader.readKeyPictures(stretch.first, stretch.last, { request.playbackFirst.await() }, keys::put) }
            lookAt(keys)
            keys.keys.firstOrNull { timeMs -> looks.between(timeMs, timeMs + 1).any { request.cards.isOneIn(it) } }?.let { return it }
        }
        return null
    }

    private suspend fun lookAt(keys: Map<Long, ByteArray>) {
        quietly { request.looksOf?.invoke(reader.videoFormat ?: return@quietly, keys)?.forEach { looks.add(it) } }
    }

    private suspend fun <T> quietly(block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private companion object {
        /** How much is looked through at a time for a title card, and for how long one can go on at most. */
        const val SEARCH_MS = 16_000L
        const val LONGEST_CARD_MS = 8_000L
    }
}
