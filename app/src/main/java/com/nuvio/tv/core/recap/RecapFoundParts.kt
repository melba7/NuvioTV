package com.nuvio.tv.core.recap

import kotlin.math.roundToInt

/**
 * What was found in the words of an episode. It is kept next to the words, so that the next time
 * the episode is played its parts are known before the first picture.
 */
internal class RecapFoundParts(
    val segments: List<RecapSegment>,
    /** How many earlier episodes the opening was compared with. */
    val earlierEpisodes: Int,
    /** Number of lines in the words, which tells whether they are still the same ones. */
    val lineCount: Int,
    /** The [OpeningHabits.version] of those that the end of the recap was found with. */
    val habits: Int,
    /** See [RecapDetector.Search.canMissRecap]. */
    val canMissRecap: Boolean = false,
) {
    constructor(found: RecapDetector.Result, earlierEpisodes: Int, lineCount: Int, habits: Int) :
        this(found.segments, earlierEpisodes, lineCount, habits, found.canMissRecap)

    fun encode(): String {
        val out = StringBuilder()
        out.append(HEADER).append('\t').append(earlierEpisodes).append('\t').append(lineCount).append('\t').append(habits)
            .append('\t').append(if (canMissRecap) 1 else 0).append('\n')
        for (segment in segments) {
            val talk = segment.talk ?: continue
            out.append(segment.kind.name)
            for (time in longArrayOf(
                segment.startMs, segment.endMs, talk.beforeEndMs, talk.firstWordMs, talk.lastWordMs, talk.nextMs,
            )) out.append('\t').append(time)
            out.append('\t').append(segment.matchedLines).append('\t').append(segment.judgedLines)
                .append('\t').append(if (segment.isCertain) 1 else 0).append('\n')
            for (start in segment.starts) {
                out.append(START).append('\t').append(start.beforeEndMs).append('\t').append(start.firstWordMs)
                    .append('\t').append((start.fit * FIT_SCALE).roundToInt()).append('\n')
            }
        }
        return out.toString()
    }

    companion object {
        /** Goes up whenever the search finds other parts in the same words than before, unless only [OpeningHabits] have changed. */
        private const val HEADER = "recap-parts-7"

        /** A row of its own for every place the part before it can start at. */
        private const val START = "start"
        private const val FIT_SCALE = 100f

        fun decode(encoded: String): RecapFoundParts? {
            val rows = encoded.split('\n').filter { it.isNotEmpty() }.map { it.split('\t') }
            val head = rows.firstOrNull() ?: return null
            if (head.size != 5 || head[0] != HEADER) return null
            val segments = ArrayList<RecapSegment>()
            for (row in rows.drop(1)) {
                val numbers = row.drop(1).map { it.toLongOrNull() ?: return null }
                if (row[0] == START) {
                    if (numbers.size != 3 || segments.isEmpty()) return null
                    val start = RecapSegment.Start(numbers[0], numbers[1], numbers[2] / FIT_SCALE)
                    segments[segments.size - 1] = segments.last().let { it.copy(starts = it.starts + start) }
                    continue
                }
                val kind = RecapSegmentKind.entries.firstOrNull { it.name == row[0] } ?: return null
                if (numbers.size != 9) return null
                segments += RecapSegment(
                    startMs = numbers[0],
                    endMs = numbers[1],
                    kind = kind,
                    matchedLines = numbers[6].toInt(),
                    judgedLines = numbers[7].toInt(),
                    isCertain = numbers[8] == 1L,
                    talk = RecapSegment.Talk(numbers[2], numbers[3], numbers[4], numbers[5]),
                )
            }
            return RecapFoundParts(
                segments,
                earlierEpisodes = head[1].toIntOrNull() ?: return null,
                lineCount = head[2].toIntOrNull() ?: return null,
                habits = head[3].toIntOrNull() ?: return null,
                canMissRecap = head[4] == "1",
            )
        }
    }
}
