package com.nuvio.tv.core.recap

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** An episode that was on before the one that is searched. */
internal class EarlierEpisode(
    val text: RecapEpisodeText,
    /** 1 for the one right before it. */
    val episodesBack: Int,
) {
    companion object {
        /** Of an earlier season, which a recap hardly ever goes back to. */
        const val OF_EARLIER_SEASON = 100
    }
}

/** What tells how an episode opens, besides its own words and those of earlier episodes. */
internal class OpeningHints(
    showName: String? = null,
    /** How long the recaps in other episodes of the season are. */
    val lengths: List<RecapLength.Known> = emptyList(),
    /** Where the viewer went on watching, if they did not leave that to the app. */
    val wentOn: WentOn? = null,
) {
    private val showName = showName?.let(RecapText::words).orEmpty()

    /** The narrator says it, and sometimes that is all that the subtitles have of the announcement. */
    fun isShowName(words: List<String>): Boolean =
        words.size >= MIN_NAME_WORDS && showName.windowed(words.size).any { it == words }

    private companion object {
        const val MIN_NAME_WORDS = 2
    }
}

/**
 * How likely a line is found in one of the episodes that are known, when it belongs to a recap and when
 * it belongs to a new scene. Recaps are mostly made of the two episodes before them. So with only older
 * ones to go by, a line that is not found says next to nothing.
 */
internal class FoundAgain(episodesBack: Collection<Int>) {
    private val inRecap = oneOf(episodesBack, IN_RECAP)
    private val inNewScene = oneOf(episodesBack, IN_NEW_SCENE)

    /** What a line that is found, and one that is not, says for the recap, as a natural logarithm. */
    class Evidence(val ofHit: Float, val ofMiss: Float)

    /** Of the first [sampled] lines of the recap, [hits] have been found. */
    fun evidence(hits: Int, sampled: Int): Evidence {
        if (inRecap == 0f) return Evidence(0f, 0f)
        val share = ((hits + USUAL_COUNTS_FOR * inRecap) / (sampled + USUAL_COUNTS_FOR)).coerceIn(MIN_SHARE, MAX_SHARE)
        // Neighbouring lines are found together or not at all, so each one counts for less than it seems to.
        return Evidence(
            ofHit = HIT_COUNTS_FOR * max(0f, ln(share / inNewScene)),
            ofMiss = MISS_COUNTS_FOR * min(0f, ln((1 - share) / (1 - inNewScene))),
        )
    }

    /** How much likelier the first lines of an episode are, as a natural logarithm, if they belong to a recap. */
    fun forRecap(hits: Int, misses: Int): Float =
        if (inRecap == 0f) 0f else hits * ln(inRecap / inNewScene) + misses * ln((1 - inRecap) / (1 - inNewScene))

    private fun oneOf(episodesBack: Collection<Int>, share: FloatArray): Float =
        1f - episodesBack.fold(1f) { none, back -> none * (1f - share.getOrElse(back - 1) { share.last() }) }

    private companion object {
        /** Measured in 129 episodes: the share of lines found in the episode before, in the one before that, and so on. */
        val IN_RECAP = floatArrayOf(0.73f, 0.37f, 0.12f, 0.07f, 0.06f, 0.06f, 0.02f)
        val IN_NEW_SCENE = floatArrayOf(0.05f, 0.023f, 0.019f, 0.022f, 0.015f, 0.012f, 0.012f)

        const val USUAL_COUNTS_FOR = 4f
        const val MIN_SHARE = 0.06f
        const val MAX_SHARE = 0.95f
        const val HIT_COUNTS_FOR = 0.8f
        const val MISS_COUNTS_FOR = 0.3f
    }
}

/**
 * The viewer went on watching at [atMs]: they jumped over what was left of the recap, or [wentBack] for what
 * they had missed. They can also have done that for another reason, so it is one more thing to weigh.
 */
internal data class WentOn(val atMs: Long, val wentBack: Boolean) {
    /** What it says for a recap whose last words end at [lastWordMs], with the next ones at [nextMs], as a natural logarithm. */
    fun fitOf(lastWordMs: Long, nextMs: Long): Float {
        val newSceneMs = min(lastWordMs + USUAL_TITLE_MS, max(lastWordMs, nextMs))
        val apart = (atMs - newSceneMs - if (wentBack) SHORT_OF_MS else BEYOND_MS) / SPREAD_MS
        val meant = if (wentBack) MEANT_BACK else MEANT_AHEAD
        return ln(meant * CLOSE * exp(-0.5f * apart * apart) + 1f - meant)
    }

    private companion object {
        const val USUAL_TITLE_MS = 7_000L

        /** The remote goes in steps of ten seconds, and people stop at the first one that is far enough. */
        const val BEYOND_MS = 4_000L
        const val SHORT_OF_MS = -4_000L
        const val SPREAD_MS = 7_000f

        /** How much more often they stop there than anywhere else in the first two minutes. */
        const val CLOSE = 7f

        /** How often it is the recap that they meant. */
        const val MEANT_AHEAD = 0.9f
        const val MEANT_BACK = 0.6f
    }
}

/** How long the recap of an episode is likely to be, from its first word to its last. */
internal class RecapLength(others: List<Known>) {
    /** The length of the recap in another episode of the season; [isSure] when its words prove where it ends. */
    class Known(val lengthMs: Long, val isSure: Boolean)

    private val usualMs: Float
    private val spreadMs: Float

    init {
        // The usual length of all seasons counts for as much as a few episodes of this one.
        val prior = WITHIN_SEASON_MS * WITHIN_SEASON_MS / (BETWEEN_SEASONS_MS * BETWEEN_SEASONS_MS)
        var weight = prior
        var sum = prior * USUAL_MS
        for (other in others) {
            val counts = if (other.isSure) 1f else UNSURE_COUNTS_FOR
            weight += counts
            sum += counts * other.lengthMs
        }
        usualMs = sum / weight
        spreadMs = WITHIN_SEASON_MS * sqrt(1f + 1f / weight)
    }

    /** Where the title card behind the recap is likely to be, when that is all there is to go by. */
    val usualEndMs: Long get() = usualMs.toLong() + CARD_BEHIND_WORDS_MS

    /** As a natural logarithm. */
    fun fitOf(lengthMs: Long): Float {
        val apart = (lengthMs - usualMs) / if (lengthMs < usualMs) spreadMs else spreadMs * LONGER
        return -0.5f * COUNTS_FOR * apart * apart
    }

    private companion object {
        const val USUAL_MS = 116_000f
        const val WITHIN_SEASON_MS = 20_000f
        const val BETWEEN_SEASONS_MS = 18_000f

        /** There are more recaps that are much longer than usual than there are much shorter ones. */
        const val LONGER = 1.25f
        const val COUNTS_FOR = 1.3f
        const val UNSURE_COUNTS_FOR = 0.5f

        /** The first word is said after a second or two, and the card stands some seconds behind the last one. */
        const val CARD_BEHIND_WORDS_MS = 6_000L
    }
}
