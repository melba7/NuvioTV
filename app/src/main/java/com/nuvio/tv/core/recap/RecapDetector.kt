package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.RecapEpisodeText.Line
import com.nuvio.tv.core.recap.RecapEpisodeText.LineKind
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Finds the parts of an episode that only repeat other material, using nothing but subtitle text:
 *
 *  - the opening recap, whose lines were all spoken in earlier episodes;
 *  - previews inside the episode, whose lines are spoken again later in the same episode;
 *  - replays inside the episode, whose lines were already spoken earlier in the same episode.
 *
 * A preview or replay is a tight cluster of repeated lines, while the real scene has the same lines
 * spread among lines that are said only once. That difference tells the copy from the original.
 */
object RecapDetector {

    data class Options(
        val findOpeningRecap: Boolean = true,
        val findPreviews: Boolean = true,
        val findReplays: Boolean = true,
    )

    fun detect(
        current: RecapEpisodeText,
        earlierEpisodes: List<RecapEpisodeText>,
        options: Options = Options(),
    ): List<RecapSegment> {
        if (current.lines.size < MIN_LINES_TO_JUDGE) return emptyList()
        val vocabulary = RecapVocabulary()
        val earlierStreams = earlierEpisodes
            .filter { it.lines.isNotEmpty() }
            .map { RecapWordStream(it, vocabulary) }
        val stream = RecapWordStream(current, vocabulary)
        val judged = BooleanArray(current.lines.size) { RecapMatcher.isJudged(stream.lineWords[it], vocabulary) }

        val found = ArrayList<RecapSegment>()
        var opening: RecapSegment? = null
        if (options.findOpeningRecap) {
            opening = findOpening(current, stream, judged, earlierStreams, vocabulary)
            if (opening != null) found.add(opening)
        }
        if (options.findPreviews || options.findReplays) {
            for (segment in findRepeats(current, stream, judged, vocabulary)) {
                if (segment.kind == RecapSegmentKind.PREVIEW && !options.findPreviews) continue
                if (segment.kind == RecapSegmentKind.REPLAY && !options.findReplays) continue
                // The recap already covers anything that starts inside it.
                if (opening != null && segment.startMs < opening.endMs) {
                    if (segment.endMs <= opening.endMs + MIN_SEGMENT_MS) continue
                    found.add(segment.copy(startMs = opening.endMs))
                } else {
                    found.add(segment)
                }
            }
        }
        return joinNeighbours(found.sortedBy { it.startMs })
    }

    /** Two previews a few seconds apart are one montage with a pause in it. */
    private fun joinNeighbours(sorted: List<RecapSegment>): List<RecapSegment> {
        val out = ArrayList<RecapSegment>(sorted.size)
        for (segment in sorted) {
            val previous = out.lastOrNull()
            if (previous != null && previous.kind == segment.kind &&
                previous.kind != RecapSegmentKind.RECAP &&
                segment.startMs - previous.endMs <= JOIN_GAP_MS
            ) {
                out[out.size - 1] = previous.copy(
                    endMs = max(previous.endMs, segment.endMs),
                    matchedLines = previous.matchedLines + segment.matchedLines,
                    judgedLines = previous.judgedLines + segment.judgedLines,
                )
            } else {
                out.add(segment)
            }
        }
        return out
    }

    // ---------------------------------------------------------------------------------------------
    // Opening recap
    // ---------------------------------------------------------------------------------------------

    private val OPENING_MARKERS = listOf(
        "previously on",
        "previously in",
        "last time on",
        "last week on",
        "last season on",
    )

    private fun isOpeningMarker(line: Line): Boolean {
        if (line.kind != LineKind.SPEECH) return false
        val words = line.words
        if (words.isEmpty()) return false
        if (words[0] == "previously" || (words.size > 1 && words[1] == "previously")) return true
        val text = RecapText.join(words)
        return OPENING_MARKERS.any { text.contains(it) }
    }

    private fun findOpening(
        episode: RecapEpisodeText,
        stream: RecapWordStream,
        judged: BooleanArray,
        earlier: List<RecapWordStream>,
        vocabulary: RecapVocabulary,
    ): RecapSegment? {
        val lines = episode.lines
        var marker = -1
        for (i in lines.indices) {
            if (lines[i].startMs > OPENING_SEARCH_MS) break
            if (isOpeningMarker(lines[i])) {
                marker = i
                break
            }
        }
        if (earlier.isEmpty()) return null

        // Score each early line by how much of it was said in an earlier episode. Lines too plain
        // to judge still get a score; it only matters for the weak tail further down.
        val limitMs = OPENING_SEARCH_MS + MAX_OPENING_MS
        val score = FloatArray(lines.size) { Float.NaN }
        val rawScore = FloatArray(lines.size) { Float.NaN }
        val hitAt = FloatArray(lines.size) { OPENING_HIT }
        for (i in lines.indices) {
            if (lines[i].startMs > limitMs) break
            val words = stream.lineWords[i]
            if (words.isEmpty()) continue
            var best = 0f
            for (other in earlier) {
                val match = RecapMatcher.find(words, other, vocabulary) ?: continue
                if (match.score > best) best = match.score
            }
            rawScore[i] = best
            if (!judged[i]) continue
            score[i] = best
            // A line with little information has to match almost word for word to count.
            if (RecapMatcher.information(words, vocabulary) < RICH_LINE_INFORMATION) hitAt[i] = OPENING_HIT_PLAIN
        }
        fun hit(i: Int) = !score[i].isNaN() && score[i] >= hitAt[i]
        fun miss(i: Int) = !score[i].isNaN() && score[i] < OPENING_MISS

        // The recap starts at the first matched line that is followed by more matched lines.
        var first = -1
        for (i in lines.indices) {
            if (lines[i].startMs > OPENING_SEARCH_MS) break
            if (!hit(i) || i <= marker) continue
            var seen = 0
            var hits = 0
            var j = i + 1
            while (j < lines.size && seen < 6) {
                if (!score[j].isNaN()) {
                    seen++
                    if (hit(j)) hits++
                }
                j++
            }
            if (hits >= 2) {
                first = i
                break
            }
        }
        if (first < 0) return null
        val firstLine = if (marker >= 0) marker else first
        val startMs = if (lines[firstLine].startMs < OPENING_SNAP_TO_START_MS) 0L else lines[firstLine].startMs

        // Walk forward: matched lines raise the running score, new lines lower it. The recap ends
        // at the last line where the score was at its best, so a stray repeated line in the new
        // episode cannot pull the end forward.
        var last = first
        var running = HIT_GAIN
        var best = HIT_GAIN
        var j = first + 1
        while (j < lines.size) {
            if (lines[j].startMs - startMs > MAX_OPENING_MS) break
            if (!score[j].isNaN()) {
                if (hit(j)) {
                    running += HIT_GAIN
                    if (running > best && lines[j].startMs - lines[last].endMs <= MAX_OPENING_GAP_MS) {
                        best = running
                        last = j
                    }
                } else if (miss(j)) {
                    running -= MISS_LOSS
                }
                if (best - running >= GIVE_UP_DROP) break
            }
            j++
        }

        var judgedLines = 0
        var matchedLines = 0
        for (k in first..last) {
            if (score[k].isNaN()) continue
            judgedLines++
            if (hit(k)) matchedLines++
        }
        if (matchedLines < MIN_OPENING_HITS) return null
        if (matchedLines.toFloat() / judgedLines < MIN_OPENING_DENSITY) return null
        last = extendOverWeakTail(lines, rawScore, last)
        val endMs = extendToNextSpeech(lines, last, MAX_OPENING_END_EXTENSION_MS)
        if (endMs - startMs < MIN_OPENING_MS) return null
        return RecapSegment(startMs, endMs, RecapSegmentKind.RECAP, matchedLines, judgedLines)
    }

    /**
     * The last clips of a recap are sometimes worded differently from the original scene, so they
     * match only loosely. If such lines run straight into a clear break (the caption credit shown
     * over the title card, or a long silence) they still belong to the recap.
     */
    private fun extendOverWeakTail(lines: List<Line>, rawScore: FloatArray, last: Int): Int {
        var doubts = 0
        var candidate = last
        var previousSpokenEndMs = lines[last].endMs
        for (k in last + 1 until lines.size) {
            val line = lines[k]
            if (line.startMs - lines[last].endMs > MAX_WEAK_TAIL_MS) return last
            if (line.kind == LineKind.CREDIT) return candidate
            if (line.kind == LineKind.UNHEARD_SPEECH) return last
            if (!line.isSpoken) continue
            if (line.startMs - previousSpokenEndMs >= BREAK_SILENCE_MS) return candidate
            val score = rawScore[k]
            if (score.isNaN() || score < WEAK_TAIL_SCORE) {
                doubts++
                if (doubts > MAX_WEAK_TAIL_DOUBTS) return last
            }
            candidate = k
            previousSpokenEndMs = line.endMs
        }
        return last
    }

    // ---------------------------------------------------------------------------------------------
    // Previews and replays inside the episode
    // ---------------------------------------------------------------------------------------------

    private fun findRepeats(
        episode: RecapEpisodeText,
        stream: RecapWordStream,
        judged: BooleanArray,
        vocabulary: RecapVocabulary,
    ): List<RecapSegment> {
        val lines = episode.lines
        val n = lines.size

        // partner[i] is the line where line i is spoken again (or was spoken before), or -1. A
        // line of a preview can also be in the teaser at the very start, so later places go first.
        val partner = IntArray(n) { -1 }
        val again = arrayOfNulls<RecapMatch>(n)
        val before = arrayOfNulls<RecapMatch>(n)
        for (i in 0 until n) {
            if (!judged[i]) continue
            val at = lines[i].startMs
            again[i] = RecapMatcher.find(stream.lineWords[i], stream, vocabulary) { p ->
                lines[stream.lineOfWord[p]].startMs - at >= MIN_REPEAT_DISTANCE_MS
            }
            before[i] = RecapMatcher.find(stream.lineWords[i], stream, vocabulary) { p ->
                at - lines[stream.lineOfWord[p]].startMs >= MIN_REPEAT_DISTANCE_MS
            }
            val match = again[i]?.takeIf { it.score >= REPEAT_HIT } ?: before[i]?.takeIf { it.score >= REPEAT_HIT }
            if (match != null) partner[i] = stream.lineOfWord[match.position]
        }
        // A copy is often a trimmed version of the original line, so the match can be clear from
        // one side only. Record it on both.
        for (i in 0 until n) {
            val j = partner[i]
            if (j >= 0 && partner[j] < 0 && judged[j]) partner[j] = i
        }

        // Runs of repeated lines that sit close together.
        val runs = ArrayList<Run>()
        var i = 0
        while (i < n) {
            if (partner[i] < 0) {
                i++
                continue
            }
            var last = i
            var strays = 0
            var k = i + 1
            while (k < n && lines[k].startMs - lines[last].endMs <= MAX_SEGMENT_GAP_MS) {
                // A line said before within this very run: the real scene starts right after its
                // own preview.
                if (partner[k] in i..last) break
                if (partner[k] >= 0) {
                    last = k
                    strays = 0
                } else if (judged[k]) {
                    strays++
                    if (strays > MAX_STRAY_LINES) break
                }
                k++
            }
            runs.add(Run(i, last))
            i = last + 1
        }

        // Previews first: runs whose lines are spoken again later.
        val verdicts = arrayOfNulls<RecapSegmentKind>(runs.size)
        val previewLine = BooleanArray(n)
        for ((index, run) in runs.withIndex()) {
            val shape = describe(run, lines, judged, partner) ?: continue
            if (shape.later < shape.earlier || shape.later < MIN_SEGMENT_COPIES) continue
            val isExcerpt = shape.partnerRegions >= 2 || shape.comparison != Comparison.FULLER_THAN_PARTNER
            if (!isExcerpt) continue
            verdicts[index] = RecapSegmentKind.PREVIEW
            for (q in run.first..run.last) if (partner[q] >= 0) previewLine[q] = true
        }
        // Then replays: runs whose lines were spoken before. The real scene behind a preview also
        // looks like this, so a run only counts when it is clearly the shorter, purer version.
        for ((index, run) in runs.withIndex()) {
            if (verdicts[index] != null) continue
            val shape = describe(run, lines, judged, partner) ?: continue
            if (shape.later >= shape.earlier) continue
            var explained = 0
            for (q in run.first..run.last) {
                val j = partner[q]
                if (j >= 0 && previewLine[j]) explained++
            }
            if (explained * 3 >= shape.earlier) continue
            // Skipping a real scene is the worst mistake this can make, so a replay must copy one
            // single earlier scene that is clearly longer and has more lines of its own.
            if (shape.partnerRegions == 1 && shape.partnerClearlyFuller) verdicts[index] = RecapSegmentKind.REPLAY
        }

        val edges = RunEdges(lines, stream, judged, partner, vocabulary)
        val out = ArrayList<RecapSegment>()
        for ((index, core) in runs.withIndex()) {
            val kind = verdicts[index] ?: continue
            val run = edges.widen(core)
            var copies = 0
            var judgedLines = 0
            for (q in run.first..run.last) {
                if (judged[q]) judgedLines++
                if (partner[q] >= 0) copies++
            }
            out.add(
                RecapSegment(
                    startMs = pullBackToPreviousSpeech(lines, run.first),
                    endMs = extendToNextSpeech(lines, run.last),
                    kind = kind,
                    matchedLines = copies,
                    judgedLines = judgedLines,
                )
            )
        }
        val previews = out.filter { it.kind == RecapSegmentKind.PREVIEW }
        return out + findShortPreviews(lines, stream, judged, vocabulary, again, before, out, previews)
    }

    /**
     * Previews with only a line or two, because the rest of the talk in them has no captions. A
     * pause sets them apart, and everything said in them is said again later.
     */
    private fun findShortPreviews(
        lines: List<Line>,
        stream: RecapWordStream,
        judged: BooleanArray,
        vocabulary: RecapVocabulary,
        again: Array<RecapMatch?>,
        before: Array<RecapMatch?>,
        found: List<RecapSegment>,
        previews: List<RecapSegment>,
    ): List<RecapSegment> {
        val spoken = lines.indices.filter { lines[it].isSpoken }
        val out = ArrayList<RecapSegment>()
        var from = 0
        while (from < spoken.size) {
            var to = from
            while (to + 1 < spoken.size && lines[spoken[to + 1]].startMs - lines[spoken[to]].endMs < BLOCK_PAUSE_MS) to++
            val block = spoken.subList(from, to + 1)
            val pauseBeforeMs = if (from > 0) lines[block.first()].startMs - lines[spoken[from - 1]].endMs else 0L
            val pauseAfterMs = if (to + 1 < spoken.size) lines[spoken[to + 1]].startMs - lines[block.last()].endMs else 0L
            from = to + 1

            val startMs = lines[block.first()].startMs
            val endMs = lines[block.last()].endMs
            if (startMs < OPENING_SEARCH_MS || endMs - startMs > MAX_BLOCK_MS || pauseAfterMs < BLOCK_PAUSE_AFTER_MS) continue
            if (found.any { it.startMs < endMs && startMs < it.endMs }) continue
            val telling = block.filter { judged[it] }
            // Lines said before are the scene itself, coming after its own preview.
            if (telling.any { q -> (before[q]?.score ?: 0f) >= REPEAT_HIT && lines[stream.lineOfWord[before[q]!!.position]].startMs > OPENING_SEARCH_MS }) continue
            val repeated = telling.count { (again[it]?.score ?: 0f) >= BLOCK_HIT }
            val loose = telling.count { (again[it]?.score ?: 0f) in BLOCK_HIT_LOOSE..BLOCK_HIT }
            val nextToPreview = previews.any {
                startMs - it.endMs in 0..NEXT_TO_PREVIEW_MS || it.startMs - endMs in 0..NEXT_TO_PREVIEW_MS
            }
            val exact = telling.any {
                (again[it]?.score ?: 0f) >= BLOCK_HIT_EXACT &&
                    RecapMatcher.information(stream.lineWords[it], vocabulary) >= BLOCK_INFORMATION
            }
            val accepted = when {
                repeated >= 2 -> repeated + minOf(loose, 1) == telling.size
                repeated == 1 && telling.size == 1 && exact ->
                    nextToPreview || (pauseBeforeMs >= SINGLE_PAUSE_BEFORE_MS && pauseAfterMs >= SINGLE_PAUSE_AFTER_MS)
                else -> false
            }
            if (!accepted) continue
            out.add(
                RecapSegment(
                    startMs = pullBackToPreviousSpeech(lines, block.first()),
                    endMs = extendToNextSpeech(lines, block.last()),
                    kind = RecapSegmentKind.PREVIEW,
                    matchedLines = repeated,
                    judgedLines = telling.size,
                )
            )
        }
        return out
    }

    private class Run(val first: Int, val last: Int)

    /**
     * Finds the clips at either end of a run that a word for word comparison misses: a line that
     * was cut or captioned a little differently, one too plain to count as evidence by itself, and
     * speech the captions give no words for. They belong to the run when the scenes it was cut from
     * have them too.
     */
    private class RunEdges(
        private val lines: List<Line>,
        private val stream: RecapWordStream,
        private val judged: BooleanArray,
        private val partner: IntArray,
        private val vocabulary: RecapVocabulary,
    ) {
        fun widen(run: Run): Run {
            val partners = (run.first..run.last).mapNotNull { q -> partner[q].takeIf { it >= 0 } }
            val sources = partners.map { lines[it].startMs }
            return Run(walk(run, run.first, -1, sources), overShortTail(run, walk(run, run.last, 1, sources)))
        }

        /**
         * A preview ends with a pause. A few words that follow its last line at once and are
         * followed by a long pause themselves are the end of the same clip, not a new scene.
         */
        private fun overShortTail(run: Run, edge: Int): Int {
            var last = edge
            var added = 0
            for (k in edge + 1 until lines.size) {
                val line = lines[k]
                if (line.kind == LineKind.CREDIT) return last
                if (!line.isSpoken) continue
                val pauseMs = line.startMs - lines[last].endMs
                if (pauseMs >= TAIL_LONG_PAUSE_MS) return last
                added++
                if (pauseMs > TAIL_SHORT_PAUSE_MS || added > MAX_TAIL_LINES || partner[k] in run.first..run.last ||
                    line.endMs - lines[edge].endMs > MAX_TAIL_MS
                ) return edge
                last = k
            }
            return edge
        }

        private fun walk(run: Run, edge: Int, step: Int, sources: List<Long>): Int {
            var last = edge
            // How far the scene this clip was cut from is away, while the clip goes on.
            var offsetMs: Long? = partner[edge].takeIf { it >= 0 }?.let { lines[it].startMs - lines[edge].startMs }
            var strays = 0
            var k = edge + step
            while (k in lines.indices) {
                val pauseMs = if (step > 0) lines[k].startMs - lines[last].endMs else lines[last].startMs - lines[k].endMs
                if (pauseMs > MAX_EDGE_PAUSE_MS) break
                val line = lines[k]
                val source = when {
                    line.kind == LineKind.CREDIT -> break
                    line.kind == LineKind.SOUND -> { k += step; continue }
                    else -> continuation(k, offsetMs) ?: if (line.kind == LineKind.SPEECH) looseMatch(k, sources) else null
                }
                if (source != null && source in run.first..run.last) break
                if (source != null) {
                    last = k
                    strays = 0
                    offsetMs = lines[source].startMs - line.startMs
                } else if (line.kind == LineKind.SPEECH) {
                    strays++
                    if (strays > MAX_EDGE_STRAYS) break
                }
                k += step
            }
            return last
        }

        /** The line at the same distance as the clip so far, when it says the same. */
        private fun continuation(k: Int, offsetMs: Long?): Int? {
            if (offsetMs == null) return null
            val target = lines[k].startMs + offsetMs
            var best = -1
            for (m in lines.indices) {
                val apart = abs(lines[m].startMs - target)
                if (apart > SAME_CLIP_SLACK_MS || lines[m].kind != lines[k].kind) continue
                if (best < 0 || apart < abs(lines[best].startMs - target)) best = m
            }
            if (best < 0) return null
            if (lines[k].kind == LineKind.UNHEARD_SPEECH) return best
            val here = lines[k].words
            val there = lines[best].words
            val shared = here.count { it in there }
            return best.takeIf { shared * 2 >= here.size }
        }

        private fun looseMatch(k: Int, sources: List<Long>): Int? {
            val words = stream.lineWords[k]
            val information = RecapMatcher.information(words, vocabulary)
            if (words.size < 2 || information < PLAIN_EDGE_INFORMATION) return null
            val at = lines[k].startMs
            val nearby = RecapMatcher.find(words, stream, vocabulary) { p ->
                val there = lines[stream.lineOfWord[p]].startMs
                abs(there - at) >= MIN_REPEAT_DISTANCE_MS && sources.any { abs(it - there) <= SAME_SCENE_MS }
            }
            val needed = if (judged[k]) EDGE_HIT else EDGE_HIT_PLAIN
            if (nearby != null && nearby.score >= needed) return stream.lineOfWord[nearby.position]
            if (information < RICH_EDGE_INFORMATION) return null
            val forward = sources.isNotEmpty() && sources.count { it > at } * 2 >= sources.size
            val anywhere = RecapMatcher.find(words, stream, vocabulary) { p ->
                val apart = lines[stream.lineOfWord[p]].startMs - at
                if (forward) apart >= MIN_REPEAT_DISTANCE_MS else apart <= -MIN_REPEAT_DISTANCE_MS
            }
            return anywhere?.takeIf { it.score >= EDGE_HIT_ANYWHERE }?.let { stream.lineOfWord[it.position] }
        }
    }

    private enum class Comparison { EXCERPT_OF_PARTNER, SAME_AS_PARTNER, FULLER_THAN_PARTNER }

    private class RunShape(
        val later: Int,
        val earlier: Int,
        val partnerRegions: Int,
        val comparison: Comparison,
        /** The other place is both longer and has more unrepeated lines mixed in. */
        val partnerClearlyFuller: Boolean,
    )

    /**
     * Compares a run with the places its lines are repeated. An excerpt packs the shared lines
     * tightly; the full scene has pauses and other lines in between. Returns null for a run that
     * is too small or too mixed with unrepeated lines to act on.
     */
    private fun describe(run: Run, lines: List<Line>, judged: BooleanArray, partner: IntArray): RunShape? {
        var copies = 0
        var judgedInside = 0
        var later = 0
        var earlier = 0
        for (q in run.first..run.last) {
            if (judged[q]) judgedInside++
            val j = partner[q]
            if (j < 0) continue
            copies++
            if (lines[j].startMs > lines[q].startMs) later++ else earlier++
        }
        val spanMs = lines[run.last].endMs - lines[run.first].startMs
        if (copies < MIN_SEGMENT_COPIES || spanMs < MIN_SEGMENT_MS) return null
        if (copies < MIN_SEGMENT_PURITY * max(judgedInside, copies)) return null
        val straysHere = max(0, judgedInside - copies)

        // Partner lines on the side most of the run points to, grouped into scenes.
        val forward = later >= earlier
        val partners = ArrayList<Int>()
        for (q in run.first..run.last) {
            val j = partner[q]
            if (j < 0) continue
            if ((lines[j].startMs > lines[q].startMs) == forward) partners.add(j)
        }
        partners.sort()
        var regions = 0
        var partnerSpanMs = 0L
        var partnerStrays = 0
        var regionStart = 0
        for (index in partners.indices) {
            val isLast = index == partners.size - 1
            val split = !isLast &&
                lines[partners[index + 1]].startMs - lines[partners[index]].endMs > REGION_SPLIT_MS
            if (!isLast && !split) continue
            val from = partners[regionStart]
            val to = partners[index]
            regions++
            partnerSpanMs += lines[to].endMs - lines[from].startMs
            var judgedThere = 0
            for (q in from..to) if (judged[q]) judgedThere++
            partnerStrays += max(0, judgedThere - partners.subList(regionStart, index + 1).distinct().size)
            regionStart = index + 1
        }

        val partnerLonger = partnerSpanMs >= spanMs * SPAN_RATIO || partnerStrays >= straysHere + STRAY_MARGIN
        val runLonger = spanMs >= partnerSpanMs * SPAN_RATIO || straysHere >= partnerStrays + STRAY_MARGIN
        val comparison = when {
            partnerLonger && !runLonger -> Comparison.EXCERPT_OF_PARTNER
            runLonger && !partnerLonger -> Comparison.FULLER_THAN_PARTNER
            else -> Comparison.SAME_AS_PARTNER
        }
        val clearlyFuller = partnerSpanMs >= spanMs * SPAN_RATIO && partnerStrays >= straysHere + STRAY_MARGIN
        return RunShape(later, earlier, regions, comparison, clearlyFuller)
    }

    // ---------------------------------------------------------------------------------------------
    // Edges
    // ---------------------------------------------------------------------------------------------

    /**
     * A segment's last subtitle ends before its pictures do, and a title card or break bumper often
     * follows. Skip on to just before the next spoken line, but never far, so a scene without
     * subtitles is not lost.
     */
    private fun extendToNextSpeech(
        lines: List<Line>,
        last: Int,
        maxExtensionMs: Long = MAX_END_EXTENSION_MS,
    ): Long {
        val end = lines[last].endMs
        for (k in last + 1 until lines.size) {
            if (!lines[k].isSpoken) continue
            val target = lines[k].startMs - LEAD_IN_MS
            return max(end, min(target, end + maxExtensionMs))
        }
        return end
    }

    /** Start slightly before the first repeated line, without cutting into the line before it. */
    private fun pullBackToPreviousSpeech(lines: List<Line>, first: Int): Long {
        val start = lines[first].startMs
        var floor = 0L
        for (k in first - 1 downTo 0) {
            if (!lines[k].isSpoken) continue
            floor = lines[k].endMs
            break
        }
        return min(start, max(floor, start - LEAD_OUT_MS))
    }

    private const val MIN_LINES_TO_JUDGE = 20

    private const val OPENING_SEARCH_MS = 150_000L
    private const val MAX_OPENING_MS = 480_000L
    private const val MIN_OPENING_MS = 15_000L
    private const val OPENING_SNAP_TO_START_MS = 12_000L
    private const val MAX_OPENING_GAP_MS = 45_000L
    private const val OPENING_HIT = 0.68f
    private const val OPENING_HIT_PLAIN = 0.85f
    private const val RICH_LINE_INFORMATION = 2.5f
    private const val OPENING_MISS = 0.45f
    private const val HIT_GAIN = 1.5f
    private const val MISS_LOSS = 1.0f
    private const val GIVE_UP_DROP = 5.0f
    private const val MIN_OPENING_HITS = 4
    private const val MIN_OPENING_DENSITY = 0.5f
    private const val MAX_OPENING_END_EXTENSION_MS = 20_000L
    private const val MAX_WEAK_TAIL_MS = 75_000L
    private const val MAX_WEAK_TAIL_DOUBTS = 1
    private const val WEAK_TAIL_SCORE = 0.5f
    private const val BREAK_SILENCE_MS = 14_000L

    private const val MIN_REPEAT_DISTANCE_MS = 45_000L
    private const val REPEAT_HIT = 0.8f
    private const val MIN_SEGMENT_PURITY = 0.6f
    private const val REGION_SPLIT_MS = 45_000L
    private const val SPAN_RATIO = 1.3f
    private const val STRAY_MARGIN = 2
    private const val MAX_SEGMENT_GAP_MS = 10_000L
    private const val MAX_STRAY_LINES = 2
    private const val MIN_SEGMENT_COPIES = 3
    private const val MIN_SEGMENT_MS = 8_000L

    private const val JOIN_GAP_MS = 6_000L

    private const val BLOCK_PAUSE_MS = 4_000L
    private const val BLOCK_PAUSE_AFTER_MS = 8_000L
    private const val MAX_BLOCK_MS = 20_000L
    private const val BLOCK_HIT = 0.72f
    private const val BLOCK_HIT_LOOSE = 0.55f
    private const val BLOCK_HIT_EXACT = 0.95f
    private const val BLOCK_INFORMATION = 2.5f
    private const val NEXT_TO_PREVIEW_MS = 20_000L
    private const val SINGLE_PAUSE_BEFORE_MS = 8_000L
    private const val SINGLE_PAUSE_AFTER_MS = 20_000L

    private const val TAIL_SHORT_PAUSE_MS = 1_500L
    private const val TAIL_LONG_PAUSE_MS = 5_000L
    private const val MAX_TAIL_LINES = 3
    private const val MAX_TAIL_MS = 8_000L
    private const val MAX_EDGE_PAUSE_MS = 8_000L
    private const val MAX_EDGE_STRAYS = 1
    private const val SAME_CLIP_SLACK_MS = 1_200L
    private const val SAME_SCENE_MS = 90_000L
    private const val PLAIN_EDGE_INFORMATION = 0.9f
    private const val RICH_EDGE_INFORMATION = 3.0f
    private const val EDGE_HIT = 0.6f
    private const val EDGE_HIT_PLAIN = 0.9f
    private const val EDGE_HIT_ANYWHERE = 0.7f

    private const val LEAD_IN_MS = 1_000L
    private const val LEAD_OUT_MS = 1_500L
    private const val MAX_END_EXTENSION_MS = 12_000L
}
