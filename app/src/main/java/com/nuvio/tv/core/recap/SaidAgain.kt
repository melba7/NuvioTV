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
    /**
     * In how many other places it is said: the one further on, the next one in which the line there is said again,
     * and so on, and those before it. One of the latter does not count, as the opening can show the same as a preview.
     */
    var otherPlaces = 0
        private set

    companion object {
        /** One for every line, null for those without words. */
        fun find(lines: List<Line>, stream: RecapWordStream, vocabulary: RecapVocabulary): List<SaidAgain?> {
            val out = ArrayList<SaidAgain?>(lines.size)
            val stories = Stories(lines, stream)
            val copies = IntArray(lines.size) { -1 }
            var spokenBefore = -1
            var copyOfThat = -1
            var farEnough = 0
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
                while (farEnough < lines.size && lines[farEnough].startMs - line.startMs < MIN_DISTANCE_MS) farEnough++
                val from = if (farEnough < lines.size) stream.firstWordOfLine[farEnough] else stream.words.size
                val match = RecapMatcher.find(words, stream, vocabulary, from)
                val copy = if (match != null) stream.lineOfWord[match.position] else -1
                val isFound = match != null && match.score >= FOUND_SCORE
                if (isFound) copies[i] = copy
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
            val after = IntArray(lines.size)
            val before = IntArray(lines.size)
            for (i in lines.indices.reversed()) if (copies[i] >= 0) after[i] = after[copies[i]] + 1
            for (i in lines.indices) if (copies[i] >= 0) before[copies[i]] = max(before[copies[i]], before[i] + 1)
            for (i in lines.indices) out[i]?.otherPlaces = after[i] + max(0, before[i] - 1)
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
        /** How telling each word is: high when it comes up in few places, 0 when it says too little. */
        private val weights = FloatArray(stream.wordCount)

        // Which words the last comparison saw at either place. Counting on saves clearing them.
        private val seenHere = IntArray(stream.wordCount)
        private val seenThere = IntArray(stream.wordCount)
        private var comparison = 0

        init {
            // The lines come in the order they are said, so a word's last place tells a new one.
            val lastPlace = LongArray(stream.wordCount) { -1L }
            val places = IntArray(stream.wordCount)
            for (i in lines.indices) {
                val place = lines[i].startMs / PLACE_MS
                for (word in stream.lineWords[i]) if (lastPlace[word] != place) {
                    lastPlace[word] = place
                    places[word]++
                }
            }
            val count = ((lines.lastOrNull()?.endMs ?: 0L) / PLACE_MS + 1).toFloat()
            for (word in weights.indices) if (places[word] > 0) {
                weights[word] = ln(count / places[word]).let { it * it }.takeIf { it > MIN_WEIGHT } ?: 0f
            }
        }

        /** Compares the talk right before line [i] with the talk around [copy], leaving out the copy itself. */
        fun likeness(i: Int, copy: Int): Float {
            comparison++
            var here = 0f
            for (k in i - 1 downTo 0) {
                val beforeMs = lines[i].startMs - lines[k].startMs
                if (beforeMs > BEFORE_MS) break
                if (beforeMs > 0L) for (word in stream.lineWords[k]) if (weights[word] > 0f && seenHere[word] != comparison) {
                    seenHere[word] = comparison
                    here += weights[word]
                }
            }
            var there = 0f
            var shared = 0f
            fun compare(k: Int): Boolean {
                val apartMs = abs(lines[k].startMs - lines[copy].startMs)
                if (apartMs >= COPY_MS && apartMs <= AROUND_MS) {
                    for (word in stream.lineWords[k]) if (weights[word] > 0f && seenThere[word] != comparison) {
                        seenThere[word] = comparison
                        there += weights[word]
                        if (seenHere[word] == comparison) shared += weights[word]
                    }
                }
                return apartMs <= AROUND_MS
            }
            for (k in copy - 1 downTo 0) if (!compare(k)) break
            for (k in copy + 1 until lines.size) if (!compare(k)) break
            return shared / sqrt(max(1f, here) * max(1f, there))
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
