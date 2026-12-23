package com.nuvio.tv.core.recap

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Shared vocabulary for a set of episodes. Each word gets a weight between 0 and 1 that says how
 * much it tells us: a name or an unusual word counts fully, "I", "you" and "the" count for little.
 * A line made only of everyday words can show up anywhere, so it is not used as evidence.
 */
internal class RecapVocabulary {
    private val ids = HashMap<String, Int>()
    private var counts = IntArray(2048)
    private var total = 0
    private var weights: FloatArray? = null

    fun encode(words: List<String>): IntArray {
        val out = IntArray(words.size)
        for (i in words.indices) {
            val id = ids.getOrPut(words[i]) { ids.size }
            if (id >= counts.size) counts = counts.copyOf(counts.size * 2)
            counts[id]++
            total++
            out[i] = id
        }
        weights = null
        return out
    }

    fun weight(id: Int): Float {
        val table = weights ?: buildWeights().also { weights = it }
        return table[id]
    }

    private fun buildWeights(): FloatArray {
        val size = ids.size
        val table = FloatArray(size)
        val scale = ln(max(total, 200).toDouble() / RARE_COUNT)
        for (id in 0 until size) {
            val count = max(counts[id], 1)
            val rarity = ln(max(total, 200).toDouble() / count) / scale
            val clamped = min(1.0, max(0.0, rarity))
            table[id] = max(MIN_WEIGHT, (clamped * clamped).toFloat())
        }
        return table
    }

    private companion object {
        /** A word seen this many times or fewer in the whole set counts fully. */
        const val RARE_COUNT = 3.0
        const val MIN_WEIGHT = 0.04f
    }
}

/** All spoken words of one episode in order, with a lookup from each word to where it occurs. */
internal class RecapWordStream(episode: RecapEpisodeText, vocabulary: RecapVocabulary) {
    val words: IntArray
    val lineOfWord: IntArray
    val firstWordOfLine: IntArray
    val lineWords: Array<IntArray>
    private val positions = HashMap<Int, IntArray>()

    init {
        val lines = episode.lines
        firstWordOfLine = IntArray(lines.size)
        lineWords = Array(lines.size) { EMPTY }
        var count = 0
        for (i in lines.indices) {
            firstWordOfLine[i] = count
            if (lines[i].kind == RecapEpisodeText.LineKind.SPEECH) {
                lineWords[i] = vocabulary.encode(lines[i].words)
                count += lineWords[i].size
            }
        }
        words = IntArray(count)
        lineOfWord = IntArray(count)
        var at = 0
        for (i in lines.indices) {
            for (id in lineWords[i]) {
                words[at] = id
                lineOfWord[at] = i
                at++
            }
        }
        val lists = HashMap<Int, ArrayList<Int>>()
        for (p in words.indices) lists.getOrPut(words[p]) { ArrayList(4) }.add(p)
        for ((id, list) in lists) positions[id] = list.toIntArray()
    }

    fun positionsOf(id: Int): IntArray = positions[id] ?: EMPTY

    private companion object {
        val EMPTY = IntArray(0)
    }
}

internal class RecapMatch(
    /** Share of the line's information found in the other place, 0 to 1. */
    val score: Float,
    /** Word position in the other stream around which the line was found. */
    val position: Int,
)

/**
 * Finds where a subtitle line was spoken in another stream of words. The comparison tolerates the
 * small differences between two transcriptions of the same speech: a dropped or added word, or a
 * line split at a different place.
 */
internal object RecapMatcher {
    /** How much information a line needs before it can count as evidence either way. */
    const val MIN_LINE_INFORMATION = 1.6f
    const val MIN_LINE_WORDS = 3

    private const val BUCKET = 4
    private const val WINDOW_SLACK = 5
    private const val MAX_POSITIONS_PER_WORD = 80
    private const val MAX_CANDIDATES = 3

    fun information(line: IntArray, vocabulary: RecapVocabulary): Float {
        var sum = 0f
        for (id in line) sum += vocabulary.weight(id)
        return sum
    }

    fun isJudged(line: IntArray, vocabulary: RecapVocabulary): Boolean =
        line.size >= MIN_LINE_WORDS && information(line, vocabulary) >= MIN_LINE_INFORMATION

    /**
     * @param allowed says whether a word position of [stream] may be matched; used to keep a line
     * from matching itself or its direct neighbours.
     */
    fun find(
        line: IntArray,
        stream: RecapWordStream,
        vocabulary: RecapVocabulary,
        allowed: ((position: Int) -> Boolean)? = null,
    ): RecapMatch? {
        if (line.isEmpty() || stream.words.isEmpty()) return null
        val total = information(line, vocabulary)
        if (total <= 0f) return null

        // Every shared word votes for the alignment it implies; the true place collects most votes.
        val votes = HashMap<Int, Float>()
        for (k in line.indices) {
            val places = stream.positionsOf(line[k])
            if (places.isEmpty() || places.size > MAX_POSITIONS_PER_WORD) continue
            val weight = vocabulary.weight(line[k])
            for (p in places) {
                if (allowed != null && !allowed(p)) continue
                val bucket = Math.floorDiv(p - k, BUCKET)
                votes[bucket] = (votes[bucket] ?: 0f) + weight
            }
        }
        if (votes.isEmpty()) return null

        // Of places that are as good the first one is taken: what a preview shows comes soon.
        val candidates = votes.entries
            .sortedWith(compareByDescending<Map.Entry<Int, Float>> { it.value + (votes[it.key + 1] ?: 0f) }.thenBy { it.key })
            .take(MAX_CANDIDATES)

        var best: RecapMatch? = null
        for (candidate in candidates) {
            val from = max(0, candidate.key * BUCKET - WINDOW_SLACK)
            val to = min(stream.words.size, candidate.key * BUCKET + BUCKET + line.size + WINDOW_SLACK)
            if (to <= from) continue
            val matched = sharedInformation(line, stream, from, to, vocabulary, allowed)
            val score = matched / total
            if (best == null || score > best.score) {
                best = RecapMatch(score, min(stream.words.size - 1, from + (to - from) / 2))
            }
        }
        return best
    }

    /** Weighted longest common subsequence of the line and a window of the stream. */
    private fun sharedInformation(
        line: IntArray,
        stream: RecapWordStream,
        from: Int,
        to: Int,
        vocabulary: RecapVocabulary,
        allowed: ((Int) -> Boolean)?,
    ): Float {
        val width = to - from
        var previous = FloatArray(width + 1)
        var current = FloatArray(width + 1)
        for (i in 1..line.size) {
            val word = line[i - 1]
            val weight = vocabulary.weight(word)
            current[0] = 0f
            for (j in 1..width) {
                val p = from + j - 1
                val same = stream.words[p] == word && (allowed == null || allowed(p))
                val diagonal = if (same) previous[j - 1] + weight else 0f
                current[j] = max(diagonal, max(previous[j], current[j - 1]))
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[width]
    }
}
