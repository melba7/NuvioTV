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
        private val lines: List<Line>,
        private val previews: PreviewFinder?,
    ) {
        /** The preview that ends where the screen goes black at [blackMs], if the words before it are those of one. */
        internal fun previewEndingAt(blackMs: Long): RecapSegment? = previews?.endingAt(blackMs)?.let { preview(lines, it) }
    }

    fun detect(
        current: RecapEpisodeText,
        earlierEpisodes: List<RecapEpisodeText>,
        options: Options = Options(),
    ): List<RecapSegment> = search(current, earlierEpisodes, options).segments

    fun search(
        current: RecapEpisodeText,
        earlierEpisodes: List<RecapEpisodeText>,
        options: Options = Options(),
    ): Result = Search(current, earlierEpisodes, options).finish()

    /**
     * The search in two steps. The recap comes first in the episode, and finding it takes a small
     * part of the time that the previews take.
     */
    class Search(
        current: RecapEpisodeText,
        earlierEpisodes: List<RecapEpisodeText>,
        private val options: Options = Options(),
    ) {
        private val lines = current.lines
        private val isWorthIt = lines.size >= MIN_LINES_TO_JUDGE
        private val vocabulary = RecapVocabulary()
        private val earlier =
            if (isWorthIt) earlierEpisodes.filter { it.lines.isNotEmpty() }.map { RecapWordStream(it, vocabulary) } else emptyList()
        private val stream = RecapWordStream(current, vocabulary)

        val opening: RecapSegment? = if (isWorthIt && options.findOpeningRecap) {
            OpeningFinder(lines, stream, vocabulary, earlier).find()?.let { opening(lines, it) }
        } else null

        fun finish(): Result {
            val finder = if (isWorthIt && options.findPreviews) PreviewFinder(lines, stream, vocabulary) else null
            val previews = finder?.find().orEmpty().map { preview(lines, it) }
            // A recap can show a line that is said again in this episode; that part is covered already.
            val segments = listOfNotNull(opening) + previews.filter { opening == null || it.startMs >= opening.endMs }
            return Result(segments, lines, finder)
        }
    }

    private fun opening(lines: List<Line>, found: OpeningFinder.Found): RecapSegment {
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

    private fun preview(lines: List<Line>, found: PreviewFinder.Found): RecapSegment {
        val talk = talkAround(lines, found.first, found.last)
        // The scene before it ends with a moment without talk, and so does the preview begin.
        val pauseMs = talk.firstWordMs - talk.beforeEndMs
        val startMs = max(talk.beforeEndMs + min(SCENE_TAIL_MS, pauseMs * 7 / 10), talk.firstWordMs - PREVIEW_LEAD_MS)
        return RecapSegment(
            startMs = min(startMs, talk.firstWordMs),
            endMs = end(talk, PREVIEW_TAIL_MS),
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
    private const val SNAP_TO_START_MS = 12_000L

    /** Measured on the pictures of an episode: how long they go on after the last word. */
    private const val PREVIEW_TAIL_MS = 6_000L
    private const val OPENING_TAIL_MS = 5_000L

    private const val PREVIEW_LEAD_MS = 4_000L
    private const val SCENE_TAIL_MS = 1_500L
    private const val LEAD_IN_MS = 1_000L
}
