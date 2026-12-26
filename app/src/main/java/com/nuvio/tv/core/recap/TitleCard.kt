package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.VideoPictureLog.Picture
import kotlin.math.abs
import kotlin.math.max

/**
 * The picture with the title of a show that stands for some seconds between the recap and the first new
 * scene. It is the same in all episodes of a season, so it tells where a recap ends whatever is said.
 *
 * Its letters fly in and then hardly move. It only grows a little while it stands, which makes no
 * difference in the few numbers that it takes to know it again.
 */
internal class TitleCard(
    /** How bright 8 x 6 fields are, then the two parts of the colour of 4 x 3 fields each. */
    private val numbers: IntArray,
) {
    /** True when [other] was made of a picture that shows this card. */
    fun isIn(other: TitleCard): Boolean = isLike(other, MOST_BRIGHTNESS_OFF, MOST_COLOUR_OFF)

    /** True when the two are the same picture, seen in two episodes. Neither is known to be a card. */
    fun isSameAs(other: TitleCard): Boolean = isLike(other, SAME_BRIGHTNESS_OFF, SAME_COLOUR_OFF)

    /** False for a black screen and the like, which can stand anywhere. */
    val showsSomething: Boolean
        get() = numbers.take(BRIGHTNESS_FIELDS).let { it.max() - it.min() } >= LEAST_CONTRAST

    private fun isLike(other: TitleCard, brightnessOff: Int, colourOff: Int): Boolean =
        off(other, 0, BRIGHTNESS_FIELDS) <= brightnessOff * BRIGHTNESS_FIELDS &&
            off(other, BRIGHTNESS_FIELDS, FIELDS) <= colourOff * (FIELDS - BRIGHTNESS_FIELDS)

    private fun off(other: TitleCard, from: Int, until: Int): Int {
        var off = 0
        for (i in from until until) off += abs(numbers[i] - other.numbers[i])
        return off
    }

    fun encode(): String = numbers.joinToString(",")

    companion object {
        private const val COLUMNS = 8
        private const val ROWS = 6
        private const val BRIGHTNESS_FIELDS = COLUMNS * ROWS
        private const val COLOUR_FIELDS = BRIGHTNESS_FIELDS / 4
        private const val FIELDS = BRIGHTNESS_FIELDS + 2 * COLOUR_FIELDS

        fun of(look: PictureLook): TitleCard {
            val numbers = IntArray(FIELDS)
            average(look, 0, PictureLook.COLUMNS, PictureLook.ROWS, numbers, 0, COLUMNS, ROWS)
            for (part in 0..1) average(
                look, PictureLook.BRIGHTNESS_FIELDS + part * PictureLook.COLOUR_FIELDS, PictureLook.COLUMNS / 2, PictureLook.ROWS / 2,
                numbers, BRIGHTNESS_FIELDS + part * COLOUR_FIELDS, COLUMNS / 2, ROWS / 2,
            )
            return TitleCard(numbers)
        }

        private fun average(look: PictureLook, at: Int, columns: Int, rows: Int, out: IntArray, to: Int, outColumns: Int, outRows: Int) {
            for (row in 0 until rows) for (column in 0 until columns) {
                out[to + row * outRows / rows * outColumns + column * outColumns / columns] +=
                    look.fields[at + row * columns + column].toInt() and 0xFF
            }
            val each = columns / outColumns * (rows / outRows)
            for (i in to until to + outColumns * outRows) out[i] = (out[i] + each / 2) / each
        }

        /** Null when [encoded] is not from [encode]. */
        fun decode(encoded: String): TitleCard? {
            val numbers = encoded.split(",").map { it.toIntOrNull() ?: return null }
            return if (numbers.size == FIELDS) TitleCard(numbers.toIntArray()) else null
        }

        /** Those of the shows in [OpeningHabits.MEASURED] that have been seen so far, so that nothing has to be learned to know them. */
        val KNOWN = listOf(
            // Orange, with a sky behind the letters.
            TitleCard(intArrayOf(
                172, 179, 181, 182, 181, 179, 172, 166, 169, 173, 176, 178, 177, 175, 171, 167,
                160, 167, 167, 169, 177, 174, 170, 160, 147, 136, 139, 143, 148, 147, 142, 145,
                138, 134, 133, 132, 133, 139, 137, 141, 128, 129, 130, 130, 132, 134, 133, 132,
                46, 50, 50, 45, 61, 78, 79, 64, 63, 64, 62, 61, 166, 163, 163, 169, 171, 163, 161, 170, 179, 180, 180, 182,
            )),
            // A darker orange. It was the same in two seasons.
            TitleCard(intArrayOf(
                137, 145, 150, 151, 149, 144, 136, 125, 137, 145, 149, 162, 159, 143, 135, 123,
                148, 175, 177, 181, 170, 152, 134, 121, 146, 178, 175, 190, 182, 181, 182, 128,
                123, 136, 137, 138, 140, 135, 124, 111, 111, 115, 118, 119, 117, 112, 106, 98,
                50, 47, 49, 57, 63, 65, 69, 69, 64, 61, 65, 72, 184, 187, 189, 189, 171, 164, 171, 184, 187, 193, 193, 193,
            )),
            // Blue. It gets brighter while it stands, and these are the numbers in between.
            TitleCard(intArrayOf(
                93, 105, 113, 115, 112, 107, 95, 77, 94, 102, 120, 126, 131, 115, 87, 70,
                93, 99, 143, 125, 141, 134, 78, 65, 90, 91, 119, 117, 120, 121, 74, 61,
                86, 82, 97, 105, 104, 96, 70, 59, 83, 75, 70, 70, 70, 67, 65, 61,
                162, 162, 159, 157, 161, 146, 144, 152, 162, 156, 153, 152, 91, 88, 90, 98, 94, 109, 112, 104, 97, 105, 107, 107,
            )),
            // Crimson and dark.
            TitleCard(intArrayOf(
                45, 49, 52, 52, 52, 51, 42, 30, 45, 48, 50, 59, 68, 47, 36, 28,
                44, 67, 88, 87, 98, 72, 31, 25, 40, 45, 59, 77, 58, 66, 42, 24,
                35, 35, 34, 39, 43, 44, 28, 24, 31, 31, 30, 28, 26, 24, 24, 23,
                128, 130, 131, 133, 127, 128, 130, 132, 130, 130, 131, 132, 196, 203, 200, 165, 183, 170, 159, 149, 165, 160, 149, 143,
            )),
        )

        /**
         * How far the numbers of a picture can be from those of a card, on average. Of 19,000 pictures in eight
         * episodes none but the card itself came closer than 14 and 10, and two seasons differ by 20 and 8.
         */
        private const val MOST_BRIGHTNESS_OFF = 12
        private const val MOST_COLOUR_OFF = 8

        /** The same card in two episodes, seen at other moments, was up to 4 and 2 apart. */
        private const val SAME_BRIGHTNESS_OFF = 6
        private const val SAME_COLOUR_OFF = 4
        private const val LEAST_CONTRAST = 40
    }
}

/** The cards that can stand behind the recaps of a show: those the app comes with, and those it has learned. */
internal class TitleCards(
    /** What stood right before the first new scene in episodes of this show. */
    seen: List<Seen> = emptyList(),
    private val season: Int = 0,
    private val episode: Int = 0,
    /** Those the app comes with, see [OpeningHabits.cards]. The pictures of another show can only look like one of them by chance. */
    known: List<TitleCard> = TitleCard.KNOWN,
) {
    class Seen(val season: Int, val episode: Int, val card: TitleCard) {
        fun isOfSameEpisodeAs(other: Seen): Boolean = season == other.season && episode == other.episode

        fun encode(): String = "$season:$episode:${card.encode()}"

        companion object {
            /** Null when [encoded] is not from [encode]. */
            fun decode(encoded: String): Seen? {
                val parts = encoded.split(':').takeIf { it.size == 3 } ?: return null
                return Seen(parts[0].toIntOrNull() ?: return null, parts[1].toIntOrNull() ?: return null, TitleCard.decode(parts[2]) ?: return null)
            }
        }
    }

    /** What is the same in two episodes is no scene from either of them. */
    private val cards: List<TitleCard> = known +
        seen.filter { one -> seen.any { !it.isOfSameEpisodeAs(one) && it.card.isSameAs(one.card) } }.map { it.card }

    /** False when it makes no sense to look for one. */
    val isAnyKnown: Boolean get() = cards.isNotEmpty()

    /** True when another episode of the season has shown its card, so that this one will do so as well. */
    val isOneExpected: Boolean = seen.any { it.season == season && it.episode != episode && cards.any { card -> card.isIn(it.card) } }

    /** The length of a video of this episode that shows none of them, once all of its opening has been searched. */
    @Volatile
    var isNoneInVideoOfMs: Long? = null

    /** What stands right before the first new scene of this episode, once that is known. */
    @Volatile
    var ofThisEpisode: Seen? = null
        private set

    fun isOneIn(look: PictureLook): Boolean = TitleCard.of(look).let { picture -> cards.any { it.isIn(picture) } }

    /** Told what is shown right before the first new scene of this episode. */
    fun learnFrom(look: PictureLook) {
        val card = TitleCard.of(look)
        if (card.showsSomething) ofThisEpisode = Seen(season, episode, card)
    }

    companion object {
        private const val MAX_SEEN = 12

        /** Adds [one] to those [seen] in other episodes, the latest first. */
        fun added(seen: List<Seen>, one: Seen): List<Seen> = (listOf(one) + seen.filterNot { it.isOfSameEpisodeAs(one) }).take(MAX_SEEN)
    }
}

/** Finds the first picture behind the title card, which is where the new scenes begin. */
internal class BehindTitleCard(
    knownMs: Long?,
    private val cards: TitleCards,
    private val note: (String) -> Unit = {},
) {
    /** That picture, or null as long as no card was seen. */
    var timeMs: Long? = knownMs
        private set

    /** Goes through what the pictures of the opening look like, as far as that is known. [log] has the sizes of all of them. */
    fun find(looks: PictureLooks, log: VideoPictureLog): Long? {
        if (timeMs != null) return timeMs
        val opening = looks.between(EARLIEST_MS, LATEST_MS)
        val firstMs = opening.firstOrNull { cards.isOneIn(it) }?.timeMs ?: return null
        val last = opening.indexOfLast { it.timeMs <= firstMs + LONGEST_CARD_MS && cards.isOneIn(it) }
        val cardMs = opening[last].timeMs
        // It may go on as long as nothing else was seen behind it.
        val otherMs = opening.getOrNull(last + 1)?.timeMs ?: return null
        val pictures = log.between(cardMs - LONGEST_GROUP_MS, otherMs + 1)
        if (!pictures.areLoaded(cardMs, otherMs)) return null
        // After a jump back, what comes later was looked at first. The card can still be in the one that is about to be.
        if (pictures.any { it.isKey && it.timeMs > cardMs && it.timeMs < otherMs }) return null
        timeMs = firstBehind(cardMs, pictures) ?: otherMs
        note("a title card at $cardMs ms, new scenes from $timeMs ms on")
        return timeMs
    }

    /** Next to nothing changes from one picture of the card to the next, so the one behind it takes far more to store. */
    private fun firstBehind(cardMs: Long, pictures: List<Picture>): Long? {
        val keyAt = pictures.indexOfLast { it.isKey && it.timeMs <= cardMs }
        if (keyAt < 0) return null
        val keyBytes = pictures[keyAt].bytes
        var most = 0
        for (i in keyAt + 1 until pictures.size) {
            val picture = pictures[i]
            val standsOut = picture.bytes >= keyBytes * CLEAR_SHARE_OF_KEY ||
                i - keyAt > SETTLED_AFTER && picture.bytes >= keyBytes * LEAST_SHARE_OF_KEY && picture.bytes >= most * STANDS_OUT
            if (picture.timeMs > cardMs && (picture.isKey || standsOut)) return picture.timeMs
            most = max(most, picture.bytes)
        }
        return null
    }

    companion object {
        /** The recaps of 153 episodes ended between 58 and 200 seconds after the beginning, and the card comes right behind. */
        const val EARLIEST_MS = 45_000L
        const val LATEST_MS = 230_000L

        /** For how long the card can go on. */
        const val LONGEST_CARD_MS = 8_000L

        /** Key pictures are not further apart than this. */
        const val LONGEST_GROUP_MS = 12_000L

        /** In the card a picture took a fifth of what the key picture takes at most, and the first one behind it more than all of that. */
        private const val CLEAR_SHARE_OF_KEY = 0.5f
        private const val LEAST_SHARE_OF_KEY = 0.25f
        private const val STANDS_OUT = 2.5f

        /** How many pictures of the card have to be known to tell what stands out. */
        private const val SETTLED_AFTER = 3
    }
}
