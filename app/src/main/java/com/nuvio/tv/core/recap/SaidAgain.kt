package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.RecapEpisodeText.Line
import com.nuvio.tv.core.recap.RecapEpisodeText.LineKind
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/** Where a line of an episode is said again later on, as far as it is. */
internal class SaidAgain(
    /** How much the line says: everyday words count for little. */
    val information: Float,
    /** Share of it that is found in the other place, 0 to 1. */
    val score: Float,
    val copyMs: Long,
    /** The line before it is said again right before that place. */
    val goesOn: Boolean,
    /** How much the talk before the line and the talk at that place have in common, 0 to 1. */
    val sameStory: Float,
) {
    companion object {
        /** One for every line, null for those without words. */
        fun find(lines: List<Line>, stream: RecapWordStream, vocabulary: RecapVocabulary): List<SaidAgain?> {
            val out = ArrayList<SaidAgain?>(lines.size)
            val stories = Stories(lines, stream)
            var spokenBefore = -1
            var copyOfThat = -1
            for (i in lines.indices) {
                val line = lines[i]
                if (line.kind != LineKind.SPEECH) {
                    out.add(null)
                    if (!line.isSpoken) continue
                    spokenBefore = i
                    copyOfThat = -1
                    continue
                }
                val words = stream.lineWords[i]
                val match = RecapMatcher.find(words, stream, vocabulary) { p ->
                    lines[stream.lineOfWord[p]].startMs - line.startMs >= MIN_DISTANCE_MS
                }
                val copy = if (match != null) stream.lineOfWord[match.position] else -1
                val isFound = match != null && match.score >= FOUND_SCORE
                val goesOn = copyOfThat >= 0 && line.startMs - lines[spokenBefore].endMs < SAME_CLIP_PAUSE_MS &&
                    goesOn(lines, i, spokenBefore, copyOfThat)
                out.add(
                    SaidAgain(
                        information = RecapMatcher.information(words, vocabulary),
                        score = match?.score ?: 0f,
                        copyMs = if (copy >= 0) lines[copy].startMs else 0L,
                        goesOn = goesOn,
                        sameStory = if (isFound) stories.likeness(i, copy) else 0f,
                    )
                )
                spokenBefore = i
                copyOfThat = if (match != null && match.score >= FOLLOWED_SCORE) copy else -1
            }
            return out
        }

        /** True when line [i] is also said right after [copy], where the line [before] it is said again. */
        private fun goesOn(lines: List<Line>, i: Int, before: Int, copy: Int): Boolean {
            val expected = lines[i].startMs + lines[copy].startMs - lines[before].startMs
            for (m in copy + 1 until lines.size) {
                val other = lines[m]
                if (other.startMs > expected + SAME_CLIP_SLACK_MS) break
                if (other.startMs < expected - SAME_CLIP_SLACK_MS || other.kind != LineKind.SPEECH) continue
                if (lines[i].words.count { it in other.words } * 2 >= lines[i].words.size) return true
            }
            return false
        }

        /** A preview is never closer than this to the scenes it shows. */
        private const val MIN_DISTANCE_MS = 45_000L
        private const val FOLLOWED_SCORE = 0.5f
        private const val FOUND_SCORE = 0.7f
        private const val SAME_CLIP_PAUSE_MS = 1_000L
        private const val SAME_CLIP_SLACK_MS = 1_000L
    }

    /** Tells whether two places are about the same people and things, by the rarer words in them. */
    private class Stories(private val lines: List<Line>, private val stream: RecapWordStream) {
        /** How telling a word is: high when it comes up in few places. */
        private val weights: Map<Int, Float>

        init {
            val places = HashMap<Int, HashSet<Long>>()
            for (i in lines.indices) for (word in stream.lineWords[i]) places.getOrPut(word) { HashSet() }.add(lines[i].startMs / PLACE_MS)
            val count = ((lines.lastOrNull()?.endMs ?: 0L) / PLACE_MS + 1).toFloat()
            weights = places.mapValues { (_, at) -> ln(count / at.size).let { it * it } }.filterValues { it > MIN_WEIGHT }
        }

        /** Compares the talk right before line [i] with the talk around [copy], leaving out the copy itself. */
        fun likeness(i: Int, copy: Int): Float {
            val here = words { lines[it].startMs in lines[i].startMs - BEFORE_MS until lines[i].startMs }
            val there = words { abs(lines[it].startMs - lines[copy].startMs) in COPY_MS..AROUND_MS }
            val shared = here.filter { it in there }.sumOf { weights.getValue(it).toDouble() }
            return (shared / sqrt(max(1f, sumOf(here)) * max(1f, sumOf(there)))).toFloat()
        }

        private fun words(isIn: (line: Int) -> Boolean): Set<Int> {
            val out = HashSet<Int>()
            for (i in lines.indices) if (isIn(i)) for (word in stream.lineWords[i]) if (word in weights) out.add(word)
            return out
        }

        private fun sumOf(words: Set<Int>): Float {
            var sum = 0f
            for (word in words) sum += weights.getValue(word)
            return sum
        }

        private companion object {
            const val PLACE_MS = 30_000L
            const val BEFORE_MS = 90_000L
            const val AROUND_MS = 60_000L
            const val COPY_MS = 6_000L
            const val MIN_WEIGHT = 2f
        }
    }
}
