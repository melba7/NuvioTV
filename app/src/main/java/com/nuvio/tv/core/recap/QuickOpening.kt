package com.nuvio.tv.core.recap

import com.nuvio.tv.core.recap.RecapEpisodeText.Line
import com.nuvio.tv.core.recap.RecapEpisodeText.LineKind
import kotlin.math.abs

/**
 * Tells where the recap ends while the lines of the episode are still being read, as soon as that is clear.
 *
 * A slow server takes a second and more for every line, and all the while the viewer looks at the recap.
 * But the index of the video tells when each line is shown, and so where the pauses are. What has to be
 * read is the announcement, the lines around the likeliest pauses, and, where two of them are about as
 * likely, a few lines in between. So this says which lines to read first.
 *
 * Tried out on 268 episodes: compared with two earlier episodes, it gives the same answer as all of the
 * lines in all but two of them, after 21 lines on average where a recap is announced and 64 where nothing
 * announces one.
 */
internal class QuickOpening(private val hints: OpeningHints = OpeningHints()) : MatroskaSubtitleTextReader.Order {
    private val vocabulary = RecapVocabulary()
    private val earlier = ArrayList<Pair<RecapWordStream, Int>>()
    private var foundAgain = FoundAgain(emptyList(), vocabulary, hints.habits.isCareful)
    private var lines: MutableList<Line> = ArrayList()
    private var words = emptyArray<IntArray>()
    private var isRead = BooleanArray(0)

    /** How well a line is found in an earlier episode; NaN when it tells nothing. */
    private var score = FloatArray(0)

    /** The numbers of the lines that can be the caption credit by their times, see [creditsIn]. */
    private var maybeCredits: List<IntRange> = emptyList()

    /** The numbers of the lines that have to be read for a clear answer, the most telling ones first. */
    private var wanted: List<Int> = emptyList()
    private var found: OpeningFinder.Found? = null

    /** To be called before the first line is read, with the [times] at which the lines are shown, in their order. */
    @Synchronized
    fun begin(times: List<LongRange>) {
        // As long as nothing but its time is known, a line is taken for somebody talking.
        lines = times.map { Line(it.first, it.last, emptyList(), LineKind.UNHEARD_SPEECH) }.toMutableList()
        words = Array(times.size) { IntArray(0) }
        isRead = BooleanArray(times.size)
        score = FloatArray(times.size) { Float.NaN }
        maybeCredits = if (hints.habits.isCreditAtEnd) creditsIn(times) else emptyList()
        look()
    }

    /** The recap, once it is clear where it ends. */
    val opening: RecapSegment?
        @Synchronized get() = found?.let { RecapDetector.opening(lines, it) }

    /** When somebody talks, as far as that is known by now. */
    val spokenTimes: List<LongRange>
        @Synchronized get() {
            val left = lines.filterIndexed { index, _ -> isRead[index] || maybeCredits.none { index in it } }
            return RecapEpisodeText(left).spokenTimes
        }

    /** Whether the first lines announce a recap. Null as long as they have not been read, or when they never are. */
    var isAnnounced: Boolean? = null
        @Synchronized get
        private set

    /** The same for whether there can be one that they do not announce. In a [Reunion] there is none, but it can take a few lines to say so. */
    var canBeUnannounced: Boolean? = null
        @Synchronized get
        private set

    /** Whether the first lines have shown that there is no recap at all. */
    val isWithoutRecap: Boolean
        @Synchronized get() = isAnnounced == false && canBeUnannounced == false

    /** What has been read so far. */
    val text: RecapEpisodeText
        @Synchronized get() = RecapEpisodeText(lines.filterIndexed { index, _ -> isRead[index] })

    /** From now on the lines are looked for in this earlier episode as well, which takes a TV a moment to prepare. */
    @Synchronized
    fun compareWith(episode: EarlierEpisode) {
        if (episode.text.lines.isEmpty()) return
        earlier.add(RecapWordStream(episode.text, vocabulary) to episode.episodesBack)
        foundAgain = FoundAgain(earlier.toList(), vocabulary, hints.habits.isCareful)
        for (index in lines.indices) if (isRead[index]) judge(index)
        look()
    }

    @Synchronized
    override fun next(isLeft: (Int) -> Boolean): Int? = wanted.firstOrNull(isLeft)

    @Synchronized
    override fun onRead(index: Int, line: RecapCue?) {
        isRead[index] = true
        line?.let { RecapEpisodeText.from(listOf(it)).lines.firstOrNull() }?.let {
            lines[index] = it
            words[index] = vocabulary.encodeUncounted(it.words)
            judge(index)
        }
        look()
    }

    private fun judge(index: Int) {
        score[index] = foundAgain.scoreOf(words[index])
    }

    private fun look() {
        wanted = emptyList()
        found = null
        val spoken = lines.indices.filter { lines[it].isSpoken }
        val scores = FloatArray(spoken.size) { score[spoken[it]] }
        val telling = LinkedHashSet<Int>()
        val firstLines = lines.indices.take(ANNOUNCED_WITHIN_LINES)
        val announced = OpeningFinder.announcement(lines, spoken.filter { it in firstLines }, hints)
        val mayBeAnnounced = announced != null || firstLines.any { !isRead[it] }
        isAnnounced = if (announced != null) true else if (mayBeAnnounced) null else false
        val beginning = lines.indices.take(REUNION_WITHIN_LINES)
        val isReunion = OpeningFinder.isOfReunion(lines, spoken.filter { it in beginning })
        canBeUnannounced = when {
            mayBeAnnounced -> null
            isReunion || hints.unannounced == null -> false
            else -> if (beginning.all { isRead[it] }) true else null
        }
        val hints = (if (mayBeAnnounced) hints else hints.unannounced?.takeUnless { isReunion }) ?: return
        if (!mayBeAnnounced) telling.addAll(beginning)
        val repeatedUntil = if (mayBeAnnounced) null else OpeningFinder.repeatedUntil(lines, spoken, scores, hints)
        val first = announced ?: when {
            // Until the announcement has been read, it is taken to be there.
            mayBeAnnounced -> 0.also { telling.addAll(firstLines) }
            // Some recaps are not announced, but their first lines have been said before.
            earlier.isEmpty() -> return
            else -> OpeningFinder.firstRepeated(lines, spoken, scores, foundAgain) ?: repeatedUntil?.let { 0 } ?: run {
                wanted = lines.indices.take(LINES_WITHOUT_ANNOUNCEMENT).filter { !isRead[it] }
                return
            }
        }
        if (first !in spoken.indices) return
        val ends = OpeningEnds(lines, spoken, first, scores, hints, mayBeAnnounced, repeatedUntil, { isRead[it] }) { hits, sampled ->
            foundAgain.evidence(hits, sampled, hints.habits)
        }
        val likeliest = ends.likeliest ?: return
        val best = ends.best ?: likeliest
        // One of them settles it, whatever else there is to say for another end.
        telling.addAll(maybeCredits.map { it.first }.filter { it <= spoken[best.at] })
        // When it goes by the pauses alone, more lines change little.
        fun isRival(end: OpeningEnds.End) =
            end.mostTotal > likeliest.total - if (end.at < best.at && earlier.isNotEmpty()) CLEARLY_BEFORE else CLEARLY
        val rivals = ends.all.filter { it !== best && isRival(it) }.sortedByDescending { it.mostTotal }
        for (end in listOf(best) + rivals) telling.addAll(around(end, spoken))
        if (earlier.isNotEmpty() && rivals.isNotEmpty()) {
            for (rival in rivals) telling.addAll(between(minOf(rival.at, best.at) + 1, maxOf(rival.at, best.at), spoken))
            // What a line in between says goes by how many of the first ones are found.
            telling.addAll(spread(first, ends.sampleUntil, LINES_AT_FIRST, spoken))
        }
        wanted = telling.filter { !isRead[it] }
        // The other lines would change nothing any more.
        if (wanted.isEmpty() && best === ends.best) found = OpeningFinder.Found(spoken[first], spoken[best.at], best.matched, best.judged)
    }

    /** The last words before the pause, the first ones after it, and what is in between. */
    private fun around(end: OpeningEnds.End, spoken: List<Int>): List<Int> {
        val last = spoken[end.at]
        val next = spoken.getOrNull(end.at + 1) ?: last
        if (end.isSure) return (last..next).toList()
        val maybeSounds = if (end.mostTotal > end.total) 2 else 0
        val neighbours = if (earlier.isEmpty()) emptyList() else listOf(last - 1, next + 1)
        return ((last..next + maybeSounds) + neighbours).filter { it in lines.indices }
    }

    /** A few lines spread over numbers [from] to [to] of those spoken, and more once these have been read. */
    private fun between(from: Int, to: Int, spoken: List<Int>): List<Int> {
        var parts = LINES_BETWEEN
        while (true) {
            val spread = spread(from, to, parts, spoken)
            if (parts > to - from || spread.any { !isRead[it] }) return spread
            parts *= 2
        }
    }

    /** One line out of each of so many equal [parts] of numbers [from] to [to] of those spoken. */
    private fun spread(from: Int, to: Int, parts: Int, spoken: List<Int>): List<Int> {
        val count = to - from + 1
        val stretches = minOf(parts, count)
        return (0 until stretches).map { part ->
            // The longer a line is shown, the more is said in it.
            (from + count * part / stretches until from + count * (part + 1) / stretches)
                .map { spoken[it] }.maxBy { lines[it].endMs - lines[it].startMs }
        }
    }

    companion object {
        const val ANNOUNCED_WITHIN_LINES = 3
        const val REUNION_WITHIN_LINES = 6
        const val LINES_WITHOUT_ANNOUNCEMENT = 10
        const val LINES_BETWEEN = 4
        const val LINES_AT_FIRST = 6

        /** An end that is less likely by this much, as a natural logarithm, is not looked into. */
        const val CLEARLY = 2f

        /** One that comes before the best one has to be less likely by more, as the viewer would miss what is in between. */
        const val CLEARLY_BEFORE = 5f

        /**
         * The caption credit mostly is of two lines that follow on each other and take three seconds each, while nobody
         * talks. Of 67 of them 54 look like that by their times, and only 21 other pairs of lines in 337 openings.
         */
        const val CREDIT_MS = 6_000L
        const val CREDIT_SLACK_MS = 200L
        const val CREDIT_PAUSE_MS = 11_000L

        /** The numbers of the lines at these [times] that look like it. */
        fun creditsIn(times: List<LongRange>): List<IntRange> = (1 until times.size - 2).filter { i ->
            val (first, second) = times[i] to times[i + 1]
            abs(second.last - first.first - CREDIT_MS) <= CREDIT_SLACK_MS && second.first - first.last in 0..CREDIT_SLACK_MS &&
                abs((first.last - first.first) - (second.last - second.first)) <= 2 * CREDIT_SLACK_MS &&
                times[i + 2].first - times[i - 1].last >= CREDIT_PAUSE_MS
        }.map { it..it + 1 }
    }
}
