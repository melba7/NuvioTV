package com.nuvio.tv.core.recap

/**
 * What the recaps of a show are usually like. Their ends are weighed by it, so it matters most when
 * there is no earlier episode to compare the words with. The previews go by [isCareful] as well.
 */
internal class OpeningHabits private constructor(
    /** How long they are, from the first word to the last one. */
    val usualMs: Float,
    /** How far the usual length of a season is from that, and a recap from the usual length of its season. */
    val betweenSeasonsMs: Float,
    val withinSeasonMs: Float,
    /** There are more that are much longer than usual than there are much shorter ones, by this factor. */
    val longer: Float,
    val shortestMs: Long,
    /** What a pause of each class in [PAUSES] says for being the end of the recap, as a natural logarithm. */
    private val endPause: FloatArray,
    /** The same for being inside of it. */
    private val innerPause: FloatArray,
    /**
     * Neighbouring lines are found in an earlier episode together or not at all, so each one counts for less
     * than it seems to.
     */
    val hitCountsFor: Float,
    val missCountsFor: Float,
    /** Whether something is only skipped when that is better than to skip nothing, as the show itself was not measured. */
    val isCareful: Boolean,
    /** So many tenths of its lines have to be found in earlier episodes where nothing else shows that a recap ends. */
    val leastFound: Int,
    /** Whether the caption credit is only ever shown over the title card behind the recap. */
    val isCreditAtEnd: Boolean,
    /** What goes for a recap that nothing announces, where that is another matter. */
    val unannounced: OpeningHabits?,
    /** What goes for a trailer that an episode opens with instead of a recap. Null where nobody has measured any. */
    val trailer: OpeningHabits?,
    /** Whether all episodes but the first of a season open with one. */
    val isInEveryEpisode: Boolean,
    /** What stands behind them, as far as that was seen when this was measured. */
    val cards: List<TitleCard>,
    /** Goes up whenever these figures, or what is made of them, change. What was found with others is not used again. */
    val version: Int,
) {
    fun ofEnd(pauseMs: Long): Float = endPause[classOf(pauseMs)]

    fun ofInside(pauseMs: Long): Float = innerPause[classOf(pauseMs)]

    private fun classOf(pauseMs: Long): Int = PAUSES.indexOfFirst { pauseMs < it }.let { if (it >= 0) it else PAUSES.size }

    companion object {
        /** Upper limits of the classes of pause; the last class has none. */
        private val PAUSES = longArrayOf(3_000, 6_000, 8_000, 10_000, 12_000, 15_000, 18_000, 22_000, 30_000)

        /** Of the shows below: what a pause of each class says there for being the end of the recap, and for being inside of it. */
        private val END_PAUSE = floatArrayOf(-5.5f, -5.5f, -3.6f, -2.7f, -1.4f, 0f, 0.9f, 1.6f, 2.8f, 3.4f)
        private val INNER_PAUSE = floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, -0.4f, -0.6f, -1f, -2f)

        /**
         * Of those of their episodes in which nothing announces a recap. One of the shows never does, and has one in every fourth
         * episode only. Measured in 84 episodes, 25 of them with a recap. They differ more in length, and go back further.
         */
        private val UNANNOUNCED = OpeningHabits(
            usualMs = 120_000f, betweenSeasonsMs = 10_000f, withinSeasonMs = 33_000f, longer = 1.2f, shortestMs = 25_000L,
            endPause = END_PAUSE, innerPause = INNER_PAUSE,
            hitCountsFor = 0.8f, missCountsFor = 0.4f, isCareful = false, leastFound = 3, isCreditAtEnd = true,
            unannounced = null, trailer = null,
            isInEveryEpisode = true, cards = TitleCard.KNOWN, version = 0,
        )

        /**
         * Of the trailers that the first episodes of their seasons open with, and some reunions as well, measured in 27 episodes.
         * What is said in them is looked for in the episode itself, see [TrailerFinder].
         */
        private val TRAILER = OpeningHabits(
            usualMs = 150_000f, betweenSeasonsMs = 18_000f, withinSeasonMs = 18_000f, longer = 1f, shortestMs = 40_000L,
            endPause = END_PAUSE, innerPause = FloatArray(END_PAUSE.size),
            hitCountsFor = 1f, missCountsFor = 1f, isCareful = false, leastFound = 1, isCreditAtEnd = true,
            unannounced = null, trailer = null,
            isInEveryEpisode = true, cards = TitleCard.KNOWN, version = 0,
        )

        /**
         * Of the shows that this was first made for, measured in 129 episodes. Nobody talks for a long time while
         * their title is up, but their recaps have long pauses as well.
         */
        val MEASURED = OpeningHabits(
            usualMs = 116_000f, betweenSeasonsMs = 18_000f, withinSeasonMs = 20_000f, longer = 1.25f, shortestMs = 25_000L,
            endPause = END_PAUSE, innerPause = INNER_PAUSE,
            hitCountsFor = 0.8f, missCountsFor = 0.3f, isCareful = false, leastFound = 6, isCreditAtEnd = true,
            unannounced = UNANNOUNCED, trailer = TRAILER,
            isInEveryEpisode = true, cards = TitleCard.KNOWN, version = 0,
        )

        /**
         * Of all others, measured in 188 episodes of 25 shows. Their recaps are shorter and hardly pause, and some go
         * straight on into a new scene. Those of one season are much alike, but one show differs a lot from the next.
         */
        val OTHERS = OpeningHabits(
            usualMs = 75_000f, betweenSeasonsMs = 36_000f, withinSeasonMs = 15_000f, longer = 1.5f, shortestMs = 18_000L,
            endPause = floatArrayOf(-7.5f, -2.5f, -0.8f, -0.6f, -0.3f, 0f, 0.8f, 0.8f, 0.8f, 2f),
            innerPause = floatArrayOf(0f, -0.4f, -1f, -1f, -1.4f, -1.4f, -2f, -2f, -2f, -2f),
            hitCountsFor = 0.8f, missCountsFor = 0.5f, isCareful = true, leastFound = 6, isCreditAtEnd = false,
            unannounced = null, trailer = null,
            isInEveryEpisode = false, cards = emptyList(), version = 1,
        )

        /** The shows that open every season with a trailer of it, by the hash of their whole name. All 17 first episodes that were measured do. */
        private val WITH_TRAILERS = setOf(770_268_735, 314_888_399, -875_525_263, 1_603_163_006)

        /** Two words in a row that the names of the measured shows have in them, as their hash. */
        private val NAMES = setOf(1_677_243_155, 454_930_368, 33_154_765, -608_205_963)

        fun of(showName: String?): OpeningHabits {
            val words = showName?.let(RecapText::words).orEmpty()
            return if (words.windowed(2).any { RecapText.join(it).hashCode() in NAMES }) MEASURED else OTHERS
        }

        /** Whether the first episode of each season opens with a trailer of all of it. */
        fun opensSeasonsWithTrailer(showName: String?): Boolean =
            showName != null && RecapText.join(RecapText.words(showName)).hashCode() in WITH_TRAILERS
    }
}
