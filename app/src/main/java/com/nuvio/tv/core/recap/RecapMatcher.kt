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
            if (id >= counts.size) counts = counts.copyOf(max(counts.size * 2, id + 1))
            counts[id]++
            total++
            out[i] = id
        }
        weights = null
        return out
    }

    /** Like [encode] for words that are only looked for: they do not count, so the weights stay as they are. */
    fun encodeUncounted(words: List<String>): IntArray = IntArray(words.size) { i -> ids.getOrPut(words[i]) { ids.size } }

    fun weight(id: Int): Float {
        val table = weights ?: buildWeights().also { weights = it }
        // A word that is in none of the episodes tells the most.
        return if (id < table.size) table[id] else 1f
    }

    private fun buildWeights(): FloatArray {
        val size = ids.size
        val table = FloatArray(size)
        val scale = ln(max(total, 200).toDouble() / RARE_COUNT)
        for (id in 0 until size) {
            val count = max(counts.getOrElse(id) { 0 }, 1)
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

/**
 * All spoken words of one episode in order, with a lookup from each word to where it occurs. To be
 * used by one thread at a time.
 */
internal class RecapWordStream(episode: RecapEpisodeText, vocabulary: RecapVocabulary) {
    val words: IntArray
    val lineOfWord: IntArray
    val firstWordOfLine: IntArray
    val lineWords: Array<IntArray>

    /** Words from this one on do not occur in the episode. */
    val wordCount: Int

    /** All positions, sorted by word: those of a word start at [firstPlace] and end before that of the next one. */
    val places: IntArray
    private val firstPlaces: IntArray

    /** For [RecapMatcher] to count in; all zeros in between. */
    val votes: FloatArray

    init {
        val lines = episode.lines
        firstWordOfLine = IntArray(lines.size)
        lineWords = Array(lines.size) { IntArray(0) }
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
        wordCount = (words.maxOrNull() ?: -1) + 1
        firstPlaces = IntArray(wordCount + 1)
        for (id in words) firstPlaces[id + 1]++
        for (id in 0 until wordCount) firstPlaces[id + 1] += firstPlaces[id]
        val filled = firstPlaces.copyOf()
        places = IntArray(count)
        for (p in words.indices) places[filled[words[p]]++] = p
        votes = FloatArray(count / RecapMatcher.BUCKET + 2)
    }

    fun firstPlace(id: Int): Int = if (id < wordCount) firstPlaces[id] else places.size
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

    const val BUCKET = 4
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

    /** Looks for [line] in the words of [stream] from position [from] on. */
    fun find(line: IntArray, stream: RecapWordStream, vocabulary: RecapVocabulary, from: Int = 0): RecapMatch? {
        if (line.isEmpty() || from >= stream.words.size) return null
        val total = information(line, vocabulary)
        if (total <= 0f) return null

        // Every shared word votes for the alignment it implies; the true place collects most votes.
        // The line can start before the first word, so there is one more place at the front.
        val votes = stream.votes
        var voted = IntArray(line.size * 16)
        var votedCount = 0
        for (k in line.indices) {
            val first = stream.firstPlace(line[k])
            val end = stream.firstPlace(line[k] + 1)
            if (end - first > MAX_POSITIONS_PER_WORD) continue
            val weight = vocabulary.weight(line[k])
            for (i in first until end) {
                val p = stream.places[i]
                if (p < from) continue
                val bucket = if (p < k) 0 else (p - k) / BUCKET + 1
                if (votes[bucket] == 0f) {
                    if (votedCount == voted.size) voted = voted.copyOf(votedCount * 2)
                    voted[votedCount++] = bucket
                }
                votes[bucket] += weight
            }
        }
        if (votedCount == 0) return null

        var best: RecapMatch? = null
        for (bucket in likeliest(votes, voted, votedCount)) {
            if (bucket < 0) break
            val windowFrom = max(0, (bucket - 1) * BUCKET - WINDOW_SLACK)
            val windowTo = min(stream.words.size, bucket * BUCKET + line.size + WINDOW_SLACK)
            val score = sharedInformation(line, stream, max(from, windowFrom), windowTo, vocabulary) / total
            if (best == null || score > best.score) {
                best = RecapMatch(score, min(stream.words.size - 1, windowFrom + (windowTo - windowFrom) / 2))
            }
        }
        for (i in 0 until votedCount) votes[voted[i]] = 0f
        return best
    }

    /**
     * The places with the most votes, best first, and -1 where there are fewer. Of places that are
     * as good the first one is taken: what a preview shows comes soon.
     */
    private fun likeliest(votes: FloatArray, voted: IntArray, votedCount: Int): IntArray {
        val best = IntArray(MAX_CANDIDATES) { -1 }
        val bestVotes = FloatArray(MAX_CANDIDATES)
        for (i in 0 until votedCount) {
            var bucket = voted[i]
            var count = votes[bucket] + if (bucket + 1 < votes.size) votes[bucket + 1] else 0f
            for (rank in best.indices) {
                if (best[rank] >= 0 && (count < bestVotes[rank] || (count == bestVotes[rank] && bucket > best[rank]))) continue
                val lowerBucket = best[rank]
                val lowerCount = bestVotes[rank]
                best[rank] = bucket
                bestVotes[rank] = count
                if (lowerBucket < 0) break
                bucket = lowerBucket
                count = lowerCount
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
    ): Float {
        val width = to - from
        var previous = FloatArray(width + 1)
        var current = FloatArray(width + 1)
        for (i in 1..line.size) {
            val word = line[i - 1]
            val weight = vocabulary.weight(word)
            current[0] = 0f
            for (j in 1..width) {
                val diagonal = if (stream.words[from + j - 1] == word) previous[j - 1] + weight else 0f
                current[j] = max(diagonal, max(previous[j], current[j - 1]))
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[width]
    }
}
