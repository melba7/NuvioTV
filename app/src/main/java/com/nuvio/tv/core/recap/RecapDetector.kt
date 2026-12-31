package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.RecapEpisodeText.Line
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Finds the parts of an episode that only show other material, using nothing but subtitle text:
 *
 *  - the opening recap, see [OpeningFinder];
 *  - the previews before the breaks, see [PreviewFinder].
 *
 * A trailer that an episode opens with is not one of them, see [SeasonOpening] and [Reunion].
 *
 * The words say which lines belong to such a part. Its pictures start a little before the first
 * line and end a little after the last one, so each part also carries the times of the talk around
 * it: the player looks at the pictures in between to find the exact cut.
 */
object RecapDetector {

    data class Options(
        val findOpeningRecap: Boolean = true,
        val findPreviews: Boolean = true,
    )

    /** What was found in the words of an episode. */
    class Result internal constructor(
        val segments: List<RecapSegment>,
        /** See [Search.canMissRecap]. */
        internal val canMissRecap: Boolean,
        private val lines: List<Line>,
        private val previews: PreviewFinder?,
        private val isCareful: Boolean,
    ) {
        /** The preview that ends where the screen goes black at [blackMs], if the words before it are those of one. */
        internal fun previewEndingAt(blackMs: Long): RecapSegment? =
            previews?.endingAt(blackMs)?.let { preview(lines, it, isCareful) }?.takeIf { it.startMs >= SeasonOpening.OVER_MS }
    }

    internal fun search(
        current: RecapEpisodeText,
        earlierEpisodes: List<EarlierEpisode>,
        options: Options = Options(),
        hints: OpeningHints = OpeningHints(),
    ): Result = Search(current, earlierEpisodes, options, hints).finish()

    /**
     * The search in two steps. The recap comes first in the episode, and finding it takes a small
     * part of the time that the previews take.
     */
    internal class Search(
        current: RecapEpisodeText,
        earlierEpisodes: List<EarlierEpisode>,
        private val options: Options = Options(),
        private val hints: OpeningHints = OpeningHints(),
    ) {
        private val lines = current.lines
        private val isWorthIt = lines.size >= MIN_LINES_TO_JUDGE
        private val vocabulary = RecapVocabulary()
        private val earlier = if (!isWorthIt) emptyList() else {
            earlierEpisodes.filter { it.text.lines.isNotEmpty() }.map { RecapWordStream(it.text, vocabulary) to it.episodesBack }
        }
        private val stream = RecapWordStream(current, vocabulary)

        private val openings = OpeningFinder(lines, stream, vocabulary, earlier, hints)

        val opening: RecapSegment? = if (isWorthIt && options.findOpeningRecap) openings.find()?.let { opening(lines, it) } else null

        /**
         * True when no recap was found although there can be one, whose title card may still tell of it. Nearly all of a recap that
         * nothing announces is found in the episode right before it, so without that one the words cannot tell.
         */
        val canMissRecap: Boolean = opening == null && options.findOpeningRecap &&
            (openings.isAnnounced || openings.canBeUnannounced && earlierEpisodes.none { it.episodesBack == 1 })

        fun finish(): Result {
            val isCareful = hints.habits.isCareful
            val finder = if (isWorthIt && options.findPreviews) PreviewFinder(lines, stream, vocabulary, isCareful) else null
            val previews = finder?.find().orEmpty().map { preview(lines, it, isCareful) }
            // What the episode opens with can show lines that are said again in it.
            val fromMs = max(SeasonOpening.OVER_MS, opening?.endMs ?: 0L)
            val parts = listOfNotNull(opening) + previews.filter { it.startMs >= fromMs }
            return Result(parts, canMissRecap, lines, finder, isCareful)
        }
    }

    internal fun opening(lines: List<Line>, found: OpeningFinder.Found): RecapSegment {
        val talk = talkAround(lines, found.first, found.last)
        val startMs = if (talk.firstWordMs < SNAP_TO_START_MS) 0L else talk.firstWordMs
        return RecapSegment(
            startMs = startMs,
            endMs = end(talk, OPENING_TAIL_MS),
            kind = RecapSegmentKind.RECAP,
            matchedLines = found.matched,
            judgedLines = found.judged,
            talk = talk,
        )
    }

    private fun preview(lines: List<Line>, found: PreviewFinder.Found, isCareful: Boolean): RecapSegment {
        val talk = talkAround(lines, found.first, found.last)
        return RecapSegment(
            startMs = RecapSegment.Start(talk.beforeEndMs, talk.firstWordMs, 0f).usualMs,
            endMs = end(talk, if (isCareful) SHORT_TAIL_MS else PREVIEW_TAIL_MS),
            kind = RecapSegmentKind.PREVIEW,
            matchedLines = found.matched,
            judgedLines = found.judged,
            isCertain = found.certain,
            talk = talk,
            starts = found.starts.map {
                // Rounded, so that it is still the same after it has been stored as text.
                RecapSegment.Start(talkEndBefore(lines, it.line), lines[it.line].startMs, (it.fit * 100f).roundToInt() / 100f)
            },
        )
    }

    /** Pictures go on for a moment after the last word, but not into the next words. */
    private fun end(talk: RecapSegment.Talk, tailMs: Long): Long =
        max(talk.lastWordMs, min(talk.lastWordMs + tailMs, talk.nextMs - LEAD_IN_MS))

    /** End of the last words before line [first], or 0. */
    private fun talkEndBefore(lines: List<Line>, first: Int): Long {
        val before = (first - 1 downTo 0).firstOrNull { lines[it].isSpoken } ?: return 0L
        return min(lines[before].endMs, lines[first].startMs)
    }

    private fun talkAround(lines: List<Line>, first: Int, last: Int): RecapSegment.Talk {
        val next = (last + 1 until lines.size).firstOrNull { lines[it].isSpoken }
        val lastWordMs = lines[last].endMs
        return RecapSegment.Talk(
            beforeEndMs = talkEndBefore(lines, first),
            firstWordMs = lines[first].startMs,
            lastWordMs = lastWordMs,
            nextMs = if (next != null) max(lines[next].startMs, lastWordMs) else Long.MAX_VALUE,
        )
    }

    private const val MIN_LINES_TO_JUDGE = 20
    private const val SNAP_TO_START_MS = 16_000L

    /** Measured on the pictures of an episode: how long they go on after the last word. */
    private const val PREVIEW_TAIL_MS = 6_000L

    /** Where that is not known: a moment of the preview is better than to miss the next scene. */
    private const val SHORT_TAIL_MS = 1_500L
    private const val OPENING_TAIL_MS = 5_000L

    private const val LEAD_IN_MS = 1_000L
}
