package com.nuvio.tv.core.recap

import java.util.TreeMap
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Downloads a subtitle file for an episode from the subtitle add-ons. */
fun interface RecapSubtitleDownloads {
    suspend fun fetch(showId: String, season: Int, episode: Int): List<RecapCue>?
}

/**
 * Works out which parts of the episode being played are recap or preview.
 *
 * An episode that was opened before is known already, and so are its parts: they are there before
 * the first picture when it is the same video, and nothing has to be read from it. Otherwise the
 * words come from one of three places, best first:
 *  1. a downloaded subtitle file whose lines were moved onto the timing of the subtitle track
 *     inside the video (cheap, and exactly in step with the picture);
 *  2. the subtitle track inside the video, read line by line (in step, but many small reads);
 *  3. a downloaded subtitle file as it is, when the video has no subtitle track to check against.
 *
 * Earlier episodes come from what was saved when they were played, topped up with downloads.
 */
class RecapSkipEngine(
    private val store: RecapSubtitleStore,
    /** How long the video's own subtitles wait for the download before going ahead without it. */
    private val downloadPatienceMs: Long = DOWNLOAD_PATIENCE_MS,
    /** How long the video's index may take, once the video is on screen. */
    private val openPatienceMs: Long = OPEN_PATIENCE_MS,
    private val downloads: RecapSubtitleDownloads,
) {
    class Request internal constructor(
        val showId: String,
        val season: Int,
        val episode: Int,
        /** The video file, when it can be read in pieces; null for streams that cannot. */
        val video: ByteRangeSource?,
        /** Name of the video file, if there is one. */
        val fileName: String? = null,
        val showName: String? = null,
        val episodeTitle: String? = null,
        /** Line start times of the video's subtitle tracks when [video] is not a Matroska file. */
        val otherTrackTimelines: suspend () -> List<LongArray> = { emptyList() },
        /** Length of the video, or 0 when not known yet. */
        val durationMs: () -> Long = { 0L },
        /** Where the viewer is, so what comes next is read first. */
        val positionMs: () -> Long = { 0L },
        /** True once the video is on screen, which is not to take longer because of this search. */
        val isOnScreen: () -> Boolean = { true },
        /** Number of the subtitle track in the video that the viewer has on, if any. */
        val shownTrackNumber: () -> Long? = { null },
        /** Holds back reading the video file while the player needs the connection. */
        val playbackFirst: PlaybackFirst = PlaybackFirst { true },
        /** False when the episode is only going to be played later, so that none of it is urgent. */
        val isPlaying: Boolean = true,
        /** True when the viewer gets to see the episode only once it is known whether it opens with a recap, see [canOpenWithRecap]. */
        val isAwaited: Boolean = true,
        val options: RecapDetector.Options = RecapDetector.Options(),
        /** Given the video's key pictures once the file's index has been read. */
        val onKeyPictures: (List<MatroskaSubtitleTextReader.KeyPicture>) -> Unit = {},
        /** Told once the index of the [video] is read, with null when it has none that can be. */
        val onIndex: (MatroskaSubtitleTextReader?) -> Unit = {},
        /** Told when the words of the beginning are being read, so that a recap there is about to be known. */
        val onReadingBeginning: () -> Unit = {},
        /** Told where the recap most likely ends, while nothing is known yet but when somebody talks. Only where the [video] is slow to answer. */
        val onLikelyEnd: (positionMs: Long) -> Unit = {},
        /**
         * Told at once what was found when the episode was played from a file with another name, and
         * how long that video is. It counts for this one as well if it turns out to be as long.
         */
        val onKnownForLength: (lengthMs: Long, known: Update) -> Unit = { _, _ -> },
        /** Those of the show. The one of this episode is learned when its pictures are read. */
        internal val cards: TitleCards = TitleCards(),
        /** Tells what key pictures look like, given as they are stored and by their time. Null when nothing can. */
        internal val looksOf: (suspend (MatroskaSubtitleTextReader.VideoFormat, Map<Long, ByteArray>) -> List<PictureLook>)? = null,
        /** Tells what all pictures from one key picture to the next look like, given as they are stored, until it is told that this is enough. */
        internal val lookThrough: (suspend (MatroskaSubtitleTextReader.VideoFormat, List<MatroskaSubtitleTextReader.StoredPicture>, (PictureLook) -> Boolean) -> Unit)? = null,
        /** Told where the words come from, or why there are none. For the log. */
        val note: (String) -> Unit = {},
    ) {
        internal val isSlowToAnswer: Boolean get() = video?.isSlowToAnswer() == true

        /** Whether the episode only has a recap when its words say so. */
        internal val needsAnnouncement: Boolean = SeasonOpening.isIn(season, episode) || Reunion.isNamedIn(episodeTitle)
    }

    enum class TextSource { SAVED, DOWNLOAD_ON_VIDEO_TIMING, VIDEO_TRACK, DOWNLOAD, NONE }

    class Update internal constructor(
        val segments: List<RecapSegment>,
        val source: TextSource,
        /** False while the video's own subtitles are still being read. */
        val complete: Boolean,
        val earlierEpisodes: Int,
        val text: RecapEpisodeText,
        /** What the pictures of this video showed when it was played before. */
        internal val seenBefore: SeenEdges? = null,
        /** True when there can be a recap although none was found, see [RecapDetector.Search.canMissRecap]. */
        internal val canMissRecap: Boolean = false,
        /** True while the title card is being looked for, which can still tell of a recap, or that it ends somewhere else. */
        internal val isCardAwaited: Boolean = false,
        /**
         * True while more pictures than usual are looked at for that card, which takes some seconds. The words show a
         * recap, so it is worth waiting for only where the card is not at the end that they give.
         */
        internal val isLookingCloser: Boolean = false,
        /** Where the title card behind the recap stands, once it was seen. Its last picture, and so the end, can still be looked for. */
        internal val cardSeenMs: Long? = null,
        /** The preview that ends where the screen goes black at a given time, if there is one. */
        val previewEndingAt: (blackMs: Long) -> RecapSegment? = { null },
    ) {
        /** The same parts once the card has been looked for. */
        internal fun with(seen: SeenEdges?, isLookingCloser: Boolean): Update =
            Update(segments, source, complete, earlierEpisodes, text, seen, canMissRecap, isCardAwaited = false, isLookingCloser, cardSeenMs, previewEndingAt)

        /** The same parts once the card has been seen. */
        internal fun with(cardSeenMs: Long?): Update =
            if (cardSeenMs == this.cardSeenMs) this
            else Update(segments, source, complete, earlierEpisodes, text, seenBefore, canMissRecap, isCardAwaited, isLookingCloser, cardSeenMs, previewEndingAt)
    }

    /**
     * True when everything is there to open an episode behind its recap: its words, the parts in them,
     * and the first picture after the recap. Parts that were found by an older search are renewed.
     */
    suspend fun isReady(showId: String, season: Int, episode: Int, showName: String? = null): Boolean = withContext(Dispatchers.IO) {
        val text = store.load(showId, season, episode, isPlayed = false)?.takeIf { it.isCurrentFormat }
            ?: return@withContext false
        val name = nameOf(showId, showName)
        val found = store.loadFound(showId, season, episode, text, OpeningHabits.of(name)) ?: search(showId, season, episode, name, text)
        val recap = found.segments.opening?.talk ?: return@withContext true
        store.loadSeen(showId, season, episode, text.video ?: return@withContext true)?.isEndSureOf(recap) == true
    }

    /** The parts of an episode that has yet to be opened, as it will begin with them. Null when nothing is known of it. */
    internal suspend fun known(showId: String, season: Int, episode: Int, showName: String?): Update? = withContext(Dispatchers.IO) {
        val text = store.load(showId, season, episode, isPlayed = false)?.takeIf { it.isCurrentFormat }
            ?: return@withContext cardOf(showId, season, episode)?.let { (_, seen) -> withoutWords(seen, canMissRecap = true) }
        val found = store.loadFound(showId, season, episode, text, OpeningHabits.of(nameOf(showId, showName))) ?: return@withContext null
        savedBefore(found, text, seen = text.video?.let { store.loadSeen(showId, season, episode, it) })
    }

    /**
     * False for the first episode of a season, see [SeasonOpening], and when none of the episodes of the show that were opened
     * last had a recap, as far as that could be told. Then this one does not have to wait for what its words or its pictures
     * say. When it has a recap after all, that is jumped over a few seconds later, and the next one waits again.
     */
    suspend fun canOpenWithRecap(showId: String, season: Int, episode: Int, showName: String?): Boolean = withContext(Dispatchers.IO) {
        val habits = OpeningHabits.of(nameOf(showId, showName))
        !SeasonOpening.isIn(season, episode) && (habits.isInEveryEpisode || store.hadRecaps(showId) != false)
    }

    /** The parts in the saved words of an episode, with what the viewer has told by now. Null when there are no words. */
    internal suspend fun findAgain(showId: String, season: Int, episode: Int, showName: String?): RecapFoundParts? =
        withContext(Dispatchers.IO) {
            val text = store.load(showId, season, episode, isPlayed = false)?.takeIf { it.isCurrentFormat }
            if (text == null) null else search(showId, season, episode, nameOf(showId, showName), text)
        }

    private suspend fun search(showId: String, season: Int, episode: Int, showName: String?, text: RecapEpisodeText): RecapFoundParts {
        val earlier = store.loadEarlier(showId, season, episode, MAX_EARLIER_EPISODES).map { it.before(season, episode) }
        val habits = OpeningHabits.of(showName)
        val lengths = lengthsInSeason(showId, season, episode, habits)
        val wentOn = store.loadWord(showId, season, episode)?.wentOn
        val hints = OpeningHints(showName, lengths, wentOn, habits, needsAnnouncement = SeasonOpening.isIn(season, episode))
        val found = withContext(Dispatchers.Default) { RecapDetector.search(text, earlier, hints = hints) }
        return RecapFoundParts(found, earlier.size, text.lineCount, habits.version).also { store.saveFound(showId, season, episode, it) }
    }

    /** What the recaps of a show are like goes by its name. That is kept for when it is not given. */
    private fun nameOf(showId: String, given: String?): String? = given?.also { store.saveName(showId, it) } ?: store.loadName(showId)

    /**
     * Finds the parts in the episodes used last again, where only an older search has done so. The
     * viewer may have stopped inside one of them, and is then to go on behind it from the start.
     */
    suspend fun renewParts() {
        for ((showId, season, episode) in withContext(Dispatchers.IO) { store.lastUsed(RENEWED_EPISODES) }) {
            val name = withContext(Dispatchers.IO) { store.loadName(showId) } ?: continue
            isReady(showId, season, episode, name)
        }
    }

    /** The title card that was found in an episode before. The first one of a season has no recap that only the card tells of. */
    private fun cardOf(showId: String, season: Int, episode: Int): Pair<RecapVideoMark, SeenEdges>? =
        if (episode > 1) store.loadCard(showId, season, episode) else null

    /** What there is to tell when the title card is all that is known of an episode. */
    private fun withoutWords(seen: SeenEdges?, canMissRecap: Boolean, isCardAwaited: Boolean = false): Update =
        Update(emptyList(), TextSource.NONE, complete = false, 0, RecapEpisodeText.from(emptyList()), seen, canMissRecap, isCardAwaited)

    /** What was found in the words of an episode before, and [seen] in its pictures. */
    private fun savedBefore(found: RecapFoundParts, text: RecapEpisodeText, seen: SeenEdges?): Update =
        Update(found.segments, TextSource.SAVED, complete = false, found.earlierEpisodes, text, seen, found.canMissRecap)

    private val List<RecapSegment>.opening: RecapSegment? get() = firstOrNull { it.kind == RecapSegmentKind.RECAP }

    private fun RecapSubtitleStore.Stored.before(season: Int, episode: Int): EarlierEpisode =
        EarlierEpisode(text, if (this.season == season) episode - this.episode else EarlierEpisode.OF_EARLIER_SEASON)

    /** How long the recaps in the other episodes of the season are, which is about how long this one is. */
    private fun lengthsInSeason(showId: String, season: Int, episode: Int, habits: OpeningHabits): List<RecapLength.Known> =
        store.loadFoundInSeason(showId, season, habits).filterKeys { it != episode }.values.mapNotNull { found ->
            val recap = found.segments.firstOrNull { it.kind == RecapSegmentKind.RECAP }
            val talk = recap?.talk ?: return@mapNotNull null
            RecapLength.Known(
                lengthMs = talk.lastWordMs - talk.firstWordMs,
                isSure = recap.matchedLines >= MIN_PROVING_LINES && recap.matchedLines * 10 >= recap.judgedLines * 6,
            )
        }

    /** Returns false when the words could not be read to the end, so it is worth trying again. */
    suspend fun run(request: Request, emit: suspend (Update) -> Unit): Boolean = coroutineScope {
        val earlier = TreeMap<Long, EarlierEpisode>()
        val lock = Mutex()
        val tellLock = Mutex()
        var current: RecapEpisodeText? = null
        var source = TextSource.DOWNLOAD
        var complete = false
        // While the video's own subtitles are being read: the part in which previews are certain.
        var certainFromMs = 0L
        var certainUntilMs = 0L
        var previewsAhead: List<RecapSegment>? = null
        // What the pictures showed before, once it is clear that they were those of this video.
        var seenOfThis: SeenEdges? = null
        var told: Update? = null
        var cardSeenMs: Long? = null
        // Done once an episode is known that the recap is likely to be made of, or when none can be had.
        val telling = CompletableDeferred<Unit>()
        // Set once it is clear that the words have to be read from the video, beginning with the recap.
        var quick: QuickOpening? = null
        val showName = withContext(Dispatchers.IO) { nameOf(request.showId, request.showName) }
        val habits = OpeningHabits.of(showName)
        var lengths = emptyList<RecapLength.Known>()

        /** The viewer can tell more while the words are still being read. */
        suspend fun hints(): OpeningHints {
            val word = withContext(Dispatchers.IO) { store.loadWord(request.showId, request.season, request.episode) }
            return OpeningHints(showName, lengths, word?.wentOn, habits, request.needsAnnouncement)
        }

        /** Has a lock of its own: what a picture has shown is told while words are still being compared. */
        suspend fun tell(update: () -> Update?) = tellLock.withLock {
            val news = update()?.with(cardSeenMs)
            if (news != null) {
                told = news
                emit(news)
            }
        }

        /** What was told is of another video. Nothing is known of this one. */
        suspend fun takeBack() {
            tell { withoutWords(seen = null, canMissRecap = !request.needsAnnouncement) }
            told = null
        }

        val reader = request.video?.let { MatroskaSubtitleTextReader(it) }

        /** A server in trouble can send the player and this search to different videos. */
        suspend fun isOfAnotherVideo(): Boolean {
            val lengthMs = reader?.lengthMs ?: 0L
            if (lengthMs <= 0L || !request.isPlaying) return false
            // The player finds out how long its video is before it shows anything of it.
            waitUntil(PLAYER_PATIENCE_MS) { request.durationMs() > 0L || request.isOnScreen() }
            return request.durationMs() > 0L && abs(lengthMs - request.durationMs()) > OTHER_LENGTH_MS
        }

        // Looks for the title card, next to everything that is done to get the words.
        var cardSearch: Job? = null
        var isCardAwaited = false
        var isCardSearchOver = true
        var isLookingCloser = false

        /** A closer look takes a while. When the words show a [recap], they mostly have its end as well, so it is not awaited then. */
        fun isCardAwaitedWith(recap: RecapSegment?): Boolean = isCardAwaited && !(isLookingCloser && recap != null)

        val startedAt = System.nanoTime()
        fun sinceStartMs(): Long = (System.nanoTime() - startedAt) / 1_000_000

        /**
         * With nothing to compare it with, one recap in sixty would end somewhere in the new scenes. But once the
         * words [show] that there is one, the title card tells where it ends.
         */
        suspend fun awaitEarlier(show: () -> Boolean) =
            waitUntil(EARLIER_PATIENCE_MS) { telling.isCompleted || seenOfThis?.behindCardMs != null && show() }

        // Detection happens under one lock, so that its results always arrive in order.
        suspend fun publish() {
            if (!request.isPlaying || isOfAnotherVideo()) return
            if (request.positionMs() < OpeningFinder.SEARCH_MS) awaitEarlier { told?.segments?.opening != null }
            lock.withLock {
                val text = current ?: return
                val others = earlier.values.toList()
                // Comparing takes a TV a moment, so it waits until there is something to find.
                val nothingCertain = previewsAhead == null && certainUntilMs <= certainFromMs
                val openingRead = text.lines.firstOrNull()?.let { it.startMs < OPENING_READ_MS } == true
                if (!complete && nothingCertain && !openingRead) return
                val hints = hints()
                val search = withContext(Dispatchers.Default) { RecapDetector.Search(text, others, request.options, hints) }
                if (search.opening == null && !search.canMissRecap) {
                    // Then a card is no sign of one either.
                    cardSearch?.cancel()
                    isCardAwaited = false
                }
                // The viewer may be looking at the recap already.
                if (told == null && search.opening != null) {
                    tell {
                        Update(
                            listOf(search.opening), source, complete = false, others.size, text, seenOfThis,
                            isCardAwaited = isCardAwaitedWith(search.opening), isLookingCloser = isLookingCloser,
                        )
                    }
                }
                val result = withContext(Dispatchers.Default) { search.finish() }
                val found = result.segments
                // A preview shows scenes from further on. Until those have been read, some of its
                // lines look new, and a skip would stop in the middle of it.
                val segments = if (complete) {
                    found
                } else {
                    // Once everything ahead has been read, the start of the episode adds nothing to it.
                    val previews = previewsAhead ?: found.filter {
                        it.kind == RecapSegmentKind.PREVIEW && it.startMs >= certainFromMs && it.endMs <= certainUntilMs
                    }
                    if (certainUntilMs == Long.MAX_VALUE) previewsAhead = previews
                    found.filter { it.kind == RecapSegmentKind.RECAP } + previews
                }
                val known = if (complete) 0L..Long.MAX_VALUE else certainFromMs..certainUntilMs
                tell {
                    Update(
                        segments, source, complete, others.size, text, seenOfThis,
                        result.canMissRecap, isCardAwaitedWith(search.opening), isLookingCloser,
                    ) { if (it in known) result.previewEndingAt(it) else null }
                }
                if (complete) keep(request, text, result, others, habits)
            }
        }

        /** Tells of the recap as soon as the lines read so far make clear where it ends. */
        suspend fun publishOpening(reading: QuickOpening) {
            if (told != null || reading.opening == null || isOfAnotherVideo()) return
            awaitEarlier { true }
            lock.withLock {
                val opening = reading.opening
                if (told != null || opening == null) return
                val text = reading.text
                request.note("the recap is clear after ${text.lineCount} lines, after ${sinceStartMs()} ms")
                tell {
                    Update(
                        listOf(opening), TextSource.VIDEO_TRACK, complete = false, earlier.size, text, seenOfThis,
                        isCardAwaited = isCardAwaitedWith(opening), isLookingCloser = isLookingCloser,
                    )
                }
            }
        }

        /** Tells that there is no recap as soon as the first lines have shown it, so that nobody waits for one. */
        suspend fun publishNoOpening(reading: QuickOpening) {
            if (isOfAnotherVideo()) return
            lock.withLock {
                if (told != null) return
                val text = reading.text
                request.note("no recap after ${text.lineCount} lines, after ${sinceStartMs()} ms")
                tell { Update(emptyList(), TextSource.VIDEO_TRACK, complete = false, earlier.size, text, seenOfThis) }
            }
        }

        // The words of an episode that was opened before, and the parts that were found in them.
        val saved = withContext(Dispatchers.IO) { store.load(request.showId, request.season, request.episode) }
            ?.takeIf { it.isCurrentFormat }
        val foundBefore = if (saved == null || !request.isPlaying) null else {
            withContext(Dispatchers.IO) { store.loadFound(request.showId, request.season, request.episode, saved, habits) }
        }
        val seenBefore = if (saved?.video == null || !request.isPlaying) null else {
            withContext(Dispatchers.IO) { store.loadSeen(request.showId, request.season, request.episode, saved.video) }
        }
        val knownBefore = if (saved == null || foundBefore == null) null else savedBefore(foundBefore, saved, seenBefore)
        val hasSameName = saved?.video?.hasName(request.fileName) == true
        if (knownBefore != null && hasSameName) {
            request.note("parts known from before, after ${sinceStartMs()} ms")
            tell { knownBefore }
        } else if (knownBefore != null && saved?.video != null) {
            request.note("parts known of a video of ${saved.video.lengthMs} ms, after ${sinceStartMs()} ms")
            request.onKnownForLength(saved.video.lengthMs, knownBefore)
        }
        // The words of the next episode take minutes to read, so it can be opened before all of them are there. Where its
        // first new scene is has been looked for before that.
        val cardBefore = if (saved != null || !request.isPlaying || request.needsAnnouncement) null else {
            withContext(Dispatchers.IO) { cardOf(request.showId, request.season, request.episode) }
                ?.takeIf { (video, _) -> video.hasName(request.fileName) }
        }
        if (cardBefore != null) {
            request.note("the end of the recap is known from before, after ${sinceStartMs()} ms")
            tell { withoutWords(cardBefore.second, canMissRecap = true) }
        }

        val opened = async(start = CoroutineStart.LAZY) {
            // Reading at the same time as the player makes the video start later. That is worth it
            // only for a recap at the beginning, which the viewer sees until its words are known.
            if (!request.isPlaying) request.playbackFirst.await()
            else if (request.positionMs() >= MIN_RESUME_MS) waitUntil(PLAYER_PATIENCE_MS, request.isOnScreen)
            reader != null && open(reader, request)
        }
        // Another file than last time needs its index as well, to see whether the saved words fit it.
        if (!hasSameName) opened.start()

        withContext(Dispatchers.IO) {
            lengths = lengthsInSeason(request.showId, request.season, request.episode, habits)
            store.loadEarlier(request.showId, request.season, request.episode, MAX_EARLIER_EPISODES)
        }.forEach { earlier[episodeKey(it.season, it.episode)] = it.before(request.season, request.episode) }

        val storedEarlier = earlier.values.toList()
        if (storedEarlier.any { it.episodesBack <= TELLING_EPISODES_BACK }) telling.complete(Unit)
        val foundInSaved = if (saved?.video != null && request.isPlaying) {
            async(Dispatchers.Default) { RecapDetector.search(saved, storedEarlier, request.options, hints()) }
        } else null

        // Top up missing earlier episodes of this season from downloads, nearest first.
        val topUp = launch {
            var episode = request.episode - 1
            var fetched = 0
            while (episode >= 1 && fetched < MAX_EARLIER_DOWNLOADS && request.episode - episode <= MAX_EARLIER_EPISODES) {
                val key = episodeKey(request.season, episode)
                if (!lock.withLock { earlier.containsKey(key) }) {
                    val cues = quietly { downloads.fetch(request.showId, request.season, episode) }
                    if (cues != null && cues.size >= MIN_FILE_LINES) {
                        val text = RecapEpisodeText.from(cues)
                        withContext(Dispatchers.IO) { store.save(request.showId, request.season, episode, text) }
                        val known = EarlierEpisode(text, request.episode - episode)
                        val reading = lock.withLock {
                            earlier[key] = known
                            quick
                        }
                        reading?.compareWith(known)
                        if (known.episodesBack <= TELLING_EPISODES_BACK) telling.complete(Unit)
                        fetched++
                        if (reading != null) publishOpening(reading)
                        publish()
                    }
                }
                episode--
                if (request.episode - episode > TELLING_EPISODES_BACK) telling.complete(Unit)
            }
        }
        topUp.invokeOnCompletion { telling.complete(Unit) }

        /** For an episode that is played later: the parts are compared now, and known when it is opened. */
        suspend fun prepare(text: RecapEpisodeText) {
            val others = lock.withLock { earlier.values.toList() }
            val hints = hints()
            val found = withContext(Dispatchers.Default) { RecapDetector.search(text, others, request.options, hints) }
            keep(request, text, found, others, habits)
            request.note("${found.segments.size} parts found")
            if (reader != null) seeEndOfRecap(request, reader, text, found.segments, hints.length)
        }

        /**
         * The same for its opening alone. All of its words take minutes to read, and the viewer can go on to the next episode
         * before that.
         */
        suspend fun prepareOpening(text: RecapEpisodeText) {
            topUp.join()
            val others = lock.withLock { earlier.values.toList() }
            val hints = hints()
            val segments = withContext(Dispatchers.Default) { RecapDetector.search(text, others, request.options, hints) }.segments
            if (reader != null) seeEndOfRecap(request, reader, text, segments, hints.length)
        }

        /** The words saved when this episode was opened before are those of the video as well. */
        suspend fun useSaved(text: RecapEpisodeText): Boolean {
            request.note("own subtitles: saved earlier, ${text.lineCount} lines, after ${sinceStartMs()} ms")
            if (!request.isPlaying) {
                topUp.join()
                prepare(text)
                return true
            }
            // Nothing has to be read from the video.
            opened.cancel()
            val found = foundInSaved?.await()
            lock.withLock {
                current = text
                source = TextSource.SAVED
                complete = true
                if (found != null) {
                    tell { Update(found.segments, source, complete, storedEarlier.size, text, seenOfThis, found.canMissRecap, previewEndingAt = found::previewEndingAt) }
                    keep(request, text, found, storedEarlier, habits)
                }
            }
            topUp.join()
            return true
        }

        // 0. The words saved when this episode was opened before.
        val savedOf = saved?.video?.takeIf { it.lengthMs > 0L }
        if (saved != null && savedOf != null && request.isPlaying) {
            // The player tells how long the video is as soon as it has opened it.
            waitUntil(PLAYER_PATIENCE_MS) { savedOf.hasLength(request.durationMs()) || request.isOnScreen() }
            waitUntil(LENGTH_SLACK_MS) { request.durationMs() > 0L }
            if (savedOf.hasLength(request.durationMs())) {
                if (!hasSameName) {
                    if (knownBefore != null) tell { knownBefore }
                    // From now on this file is known by its name, before the player has its length.
                    val named = savedOf.copy(nameHash = RecapVideoMark.hashOf(request.fileName))
                    if (named.nameHash != 0) withContext(Dispatchers.IO) {
                        store.save(request.showId, request.season, request.episode, saved.of(named))
                    }
                }
                seenOfThis = seenBefore
                return@coroutineScope useSaved(saved)
            }
            request.note("the saved words are of another video")
            if (hasSameName && foundBefore != null) takeBack()
        }

        val download = async { quietly { downloads.fetch(request.showId, request.season, request.episode) } }
        if (reader != null && request.isPlaying && request.positionMs() < MIN_RESUME_MS) {
            val reading = QuickOpening(hints())
            val known = lock.withLock {
                quick = reading
                earlier.values.toList()
            }
            // Getting them ready takes a TV a moment, and the index has to be read first anyway.
            launch(Dispatchers.Default) { known.forEach(reading::compareWith) }
        }
        val matroska = opened.await()
        request.onIndex(reader?.takeIf { matroska })
        if (matroska && reader != null) {
            request.note("index read after ${sinceStartMs()} ms, ${reader.keyPictures.size} key pictures")
            request.onKeyPictures(reader.keyPictures)
        }
        val track = if (matroska && reader != null) {
            MatroskaSubtitleTextReader.chooseTrack(reader.tracks, shownTrackNumber = request.shownTrackNumber())
        } else null
        val trackReadable = reader != null && track != null && reader.canRead(track)
        val timelines: List<LongArray> = when {
            matroska && reader != null ->
                reader.tracks.filter { it.lineCount >= MIN_FILE_LINES }.map { it.startsMs() }
            else -> quietly { request.otherTrackTimelines() }.orEmpty()
        }
        val videoMark = RecapVideoMark(
            lengthMs = reader?.lengthMs?.takeIf { it > 0L } ?: request.durationMs(),
            nameHash = RecapVideoMark.hashOf(request.fileName),
        )

        /** A video that is not read in pieces has its length only from the player, once that has opened it. */
        suspend fun videoLengthMs(): Long = videoMark.lengthMs.takeIf { it > 0L } ?: knownDurationMs(request)

        // The saved words also fit another video when its subtitle track has the same times. Those that were only downloaded to
        // compare another episode with them are no better than a download is now: neither the recap nor its end is known yet.
        if (saved?.video != null && timelines.any { hasSameTiming(saved, it) } && !isOfAnotherVideo()) {
            download.cancel()
            val text = saved.of(videoMark)
            withContext(Dispatchers.IO) {
                // The recap ends with the same words in both, and so with the same picture.
                val seenOfOther = store.loadSeen(request.showId, request.season, request.episode, saved.video)
                seenOfThis = store.loadSeen(request.showId, request.season, request.episode, videoMark) ?: SeenEdges(
                    emptyList(), emptyMap(), emptySet(), seenOfOther?.ends.orEmpty(), behindCardMs = seenOfOther?.behindCardMs,
                )
                store.save(request.showId, request.season, request.episode, text)
            }
            return@coroutineScope useSaved(text)
        }
        foundInSaved?.cancel()
        // The pictures can have been looked at before without the words, or the viewer left before those had been read.
        seenOfThis = cardBefore?.takeIf { (video, _) -> video.hasLength(videoLengthMs()) }?.second
            ?: withContext(Dispatchers.IO) { store.loadSeen(request.showId, request.season, request.episode, videoMark) }
        if (cardBefore != null && seenOfThis == null) {
            request.note("that was in another video")
            takeBack()
        }

        // It can take a while to download the words, or to find out that there are none.
        var isWithoutWords = !trackReadable
        var areWordsAwaited = true

        /** True when only the card can tell where to begin, and there has to be one. The start is worth waiting for the whole search then. */
        fun isNothingElseToGoBy(): Boolean = !isCardSearchOver && (habits.isInEveryEpisode || request.cards.isOneExpected)

        var isCardToldAlone = false

        /** Tells of the title card alone while the words are still being read. What those have to tell is news all the same. */
        suspend fun tellOfCardAlone() = tellLock.withLock {
            if (told != null) return@withLock
            isCardToldAlone = true
            emit(withoutWords(seenOfThis, canMissRecap = true, isCardAwaited).with(cardSeenMs))
        }

        /** Tells the same parts again with what the title card has shown, or that nobody has to wait for it any longer. */
        suspend fun tellOfCard() = tell {
            val before = told
            when {
                before != null -> before.with(seenOfThis, isLookingCloser).takeIf {
                    before.isCardAwaited || before.isLookingCloser != isLookingCloser || before.seenBefore !== seenOfThis
                }
                // Without words, that is when the card has been found, or when there is nothing left to wait for.
                isWithoutWords && (seenOfThis?.behindCardMs != null || !areWordsAwaited && !isCardAwaited && !isNothingElseToGoBy()) ->
                    withoutWords(seenOfThis, canMissRecap = !request.needsAnnouncement)
                else -> null
            }
        }

        /** What the words have told about a recap. Null as long as they have told nothing, or when they never do. */
        fun hasRecapByWords(): Boolean? = told?.takeIf { it.source != TextSource.NONE }?.let { it.segments.opening != null || it.canMissRecap }

        /** True when the card is there because of a recap. It can also stand behind a first scene or a trailer, and then the words tell that there is none. */
        suspend fun isCardOfRecap(): Boolean {
            waitUntil(PLAYER_PATIENCE_MS) { isWithoutWords || hasRecapByWords() != null || quick?.isAnnounced == true || quick?.canBeUnannounced != null }
            hasRecapByWords()?.let { return it }
            if (quick?.isAnnounced == true) return true
            if (request.needsAnnouncement || quick?.canBeUnannounced == false) return false
            if (isWithoutWords) return true
            // The words can tell nothing without the episode before, and that one may still be on its way.
            awaitEarlier { false }
            return request.canMissRecap(lock.withLock { earlier.values.toList() })
        }

        /** The card was seen at [cardMs], so the player can go there while the first picture behind it is still being looked for. */
        suspend fun tellOfCardSeen(cardMs: Long) {
            if (isOfAnotherVideo()) return
            cardSeenMs = cardMs
            if (told != null) tell { told } else if (isCardOfRecap()) tellOfCardAlone()
        }

        /**
         * The title card tells where the recap ends whatever the words say, and that there is one. The start waits
         * for it, but not as long as it takes to look at all of the opening, and less where nobody knows of a card.
         */
        suspend fun findCard(reader: MatroskaSubtitleTextReader) = coroutineScope {
            // On a quick server the first picture behind it is known a moment later.
            val onCard = { cardMs: Long -> if (request.isSlowToAnswer) launch { tellOfCardSeen(cardMs) } }
            val opening = OpeningPictures(request, reader, hints().length, seenOfThis, onCard) {
                val recap = told?.segments?.opening?.talk ?: quick?.opening?.talk
                OpeningTalk(current?.spokenTimes ?: quick?.spokenTimes.orEmpty(), recap?.lastWordMs)
            }
            val isExpected = request.cards.isOneExpected
            // Unless there is something better to do then, a slow server is asked for the next ones before these have been looked at.
            val first = if (request.isSlowToAnswer && isExpected && !opening.canMissCard()) OpeningPictures.LIKELY else OpeningPictures.LIKELIEST
            var endMs = opening.findEnd(first)
            if (endMs == null && isExpected && opening.canMissCard()) {
                isLookingCloser = true
                if (told?.segments?.opening != null) {
                    // The words mostly have its end right. This is for when they do not, so the card can be at any likely place.
                    tellOfCard()
                    endMs = opening.findEnd() ?: opening.lookCloser(OpeningPictures.LIKELY_PLACES)
                } else {
                    endMs = opening.lookCloser(places = 1, isUrgent = true)
                }
                isLookingCloser = false
            }
            if (endMs == null && isExpected) endMs = opening.findEnd()
            if (endMs == null) {
                isCardAwaited = false
                tellOfCard()
                endMs = opening.findEnd(everywhere = isExpected || isWithoutWords)
                    ?: opening.lookCloser(if (isExpected) OpeningPictures.LIKELY_PLACES else 1)
            }
            if (endMs != null && !isOfAnotherVideo()) seenOfThis = opening.seen else endMs = null
            isCardAwaited = false
            isCardSearchOver = true
            if (isCardToldAlone) tellOfCardAlone()
            tellOfCard()
            if (endMs != null) {
                // It is not kept for the next time where there is no recap.
                waitUntil(PLAYER_PATIENCE_MS) { isWithoutWords || hasRecapByWords() != null }
                if (hasRecapByWords() ?: !request.needsAnnouncement) withContext(Dispatchers.IO) {
                    store.saveSeen(request.showId, request.season, request.episode, videoMark, opening.seen)
                }
            }
            if (endMs == null && opening.isWithoutCard) request.cards.isNoneInVideoOfMs = reader.lengthMs
            // Nobody waits for this one, but the next episodes are easier when their card is known.
            if (endMs == null && !isExpected) told?.segments?.opening?.let { opening.learnCardBehind(it) }
        }

        isCardAwaited = matroska && request.isPlaying && request.episode > 1 && request.positionMs() < BehindTitleCard.EARLIEST_MS &&
            request.cards.isAnyKnown && request.cards.isNoneInVideoOfMs != reader?.lengthMs && seenOfThis?.behindCardMs == null &&
            // The card alone would tell nothing there.
            !(isWithoutWords && request.needsAnnouncement)
        if (seenOfThis?.behindCardMs != null) tellOfCard()

        // A recap at the very beginning plays before anything else is known, so its words are read
        // at once, next to everything below.
        val resumeAt = track?.let { resumePosition(request.positionMs(), it) } ?: 0L
        val beginning = if (reader != null && track != null && trackReadable && resumeAt == 0L && request.isPlaying) {
            val reading = lock.withLock { quick }
            reading?.begin(reader.timesOfLines(track, 0L, FIRST_STRETCH_MS))
            if (reading != null && habits.isInEveryEpisode && request.episode > 1 && !request.needsAnnouncement && request.isSlowToAnswer) {
                OpeningTalk(reading.spokenTimes).placesOfCard(hints().length).firstOrNull()?.let { request.onLikelyEnd(it.first) }
            }
            async {
                request.onReadingBeginning()
                val order = if (reading == null) null else object : MatroskaSubtitleTextReader.Order by reading {
                    private var clear: RecapSegment? = null
                    private var isClearlyNone = false

                    override fun onRead(index: Int, line: RecapCue?) {
                        if (told != null) return
                        reading.onRead(index, line)
                        val opening = reading.opening
                        if (opening != null && opening != clear) launch { publishOpening(reading) }
                        clear = opening
                        if (!isClearlyNone && reading.isWithoutRecap) {
                            isClearlyNone = true
                            launch { publishNoOpening(reading) }
                        }
                    }
                }
                val atOnce = when {
                    !request.isSlowToAnswer -> PARALLEL_READS_OF_BEGINNING
                    isCardAwaited -> PARALLEL_READS_NEXT_TO_PICTURES
                    else -> MOST_PARALLEL_READS
                }
                val lines = quietly {
                    reader.readLines(track, 0L, FIRST_STRETCH_MS, atOnce, order) {
                        if (!request.isAwaited) request.playbackFirst.await()
                    }
                }.orEmpty()
                request.note("read the first ${lines.size} lines after ${sinceStartMs()} ms")
                val isNews = lines.isNotEmpty() && lock.withLock {
                    (current == null).also { if (it) current = RecapEpisodeText.from(lines) }
                }
                if (isNews) {
                    source = TextSource.VIDEO_TRACK
                    publish()
                }
                lines
            }
        } else null

        // Nothing of another video fits the one that plays, and the next try can lead to that one.
        fun giveUp(): Boolean {
            request.note("the link led to another video than the one that plays")
            coroutineContext.cancelChildren()
            return false
        }
        if (isOfAnotherVideo()) return@coroutineScope giveUp()

        if (isCardAwaited && reader != null) {
            if (request.cards.isOneExpected) request.onReadingBeginning()
            isCardSearchOver = false
            cardSearch = launch { findCard(reader) }
        }

        // When the video's own subtitles can be read, a slow download does not hold them up.
        val file = (if (trackReadable) withTimeoutOrNull(downloadPatienceMs) { download.await() } else download.await())
            ?.takeIf { it.size >= MIN_FILE_LINES }
        val ownSubtitles = when {
            track != null && reader != null ->
                "track ${track.number} of ${reader.tracks.map { "${it.number}:${it.language ?: "und"}" }}, " +
                "shown ${request.shownTrackNumber() ?: "none"}, ${track.codecId} ${track.lineCount} lines" +
                if (trackReadable) "" else " (not readable)"
            matroska && reader != null ->
                "none usable among ${reader.tracks.size} (${reader.tracks.map { it.codecId }.distinct().joinToString()})"
            else -> "none, not an mkv file that can be read in pieces"
        }
        request.note("own subtitles: $ownSubtitles, downloaded lines: ${file?.size ?: 0}")

        suspend fun finish(text: RecapEpisodeText) {
            // What is still on its way is no longer needed.
            download.cancel()
            beginning?.cancel()
            withContext(Dispatchers.IO) { store.save(request.showId, request.season, request.episode, text.of(videoMark)) }
            topUp.join()
            if (!request.isPlaying) prepare(text.of(videoMark))
        }

        /**
         * Uses a downloaded file. With a subtitle track in the video to check against, the file is
         * taken only if its lines can be moved onto that track's timing: a file that does not fit
         * was made for another cut of the episode, and its times would skip the wrong parts.
         */
        suspend fun adoptDownload(cues: List<RecapCue>): Boolean {
            val text: RecapEpisodeText
            val from: TextSource
            if (timelines.isNotEmpty()) {
                val fitted = withContext(Dispatchers.Default) {
                    timelines.mapNotNull { SubtitleTimingTransfer.retime(cues, it) }.maxByOrNull { it.matchedShare }
                } ?: return false
                text = RecapEpisodeText.from(fitted.cues)
                from = TextSource.DOWNLOAD_ON_VIDEO_TIMING
            } else {
                if (!fitsVideoLength(cues, videoLengthMs())) return false
                text = RecapEpisodeText.from(cues)
                from = TextSource.DOWNLOAD
            }
            lock.withLock {
                current = text
                source = from
                complete = true
                isWithoutWords = false
            }
            publish()
            finish(text)
            return true
        }

        // 1. The downloaded file, moved onto the timing of the video's own subtitle track.
        if (file != null && timelines.isNotEmpty() && adoptDownload(file)) return@coroutineScope true

        // 2. The video's own subtitle track, read in stretches: from where the viewer is to the
        //    end, then the part before that.
        if (reader != null && track != null && trackReadable) {
            val lines = ArrayList<RecapCue>()
            val lastStart = track.startsMs().lastOrNull() ?: 0L
            certainFromMs = resumeAt
            val stretches = stretches(resumeAt, lastStart + 1) + stretches(0L, resumeAt)
            var failed = false
            for ((index, stretch) in stretches.withIndex()) {
                val expected = track.startsMs().count { it in stretch }
                val part = if (index == 0 && beginning != null) beginning.await() else quietly {
                    val parallel = if (request.isPlaying) PARALLEL_READS else PARALLEL_READS_AHEAD
                    reader.readLines(track, stretch.first, stretch.last + 1, parallel) {
                        // The words around the viewer are wanted at once, the rest can wait its turn.
                        if (index > 0 || !request.isPlaying) request.playbackFirst.await()
                    }
                }.orEmpty()
                request.note("read ${part.size} lines from ${stretch.first / 1000}s on, after ${sinceStartMs()} ms")
                if (isOfAnotherVideo()) return@coroutineScope giveUp()
                if (expected >= 8 && part.size * 2 < expected) {
                    request.note("own subtitles stopped at ${stretch.first / 1000}s: ${part.size} of $expected lines")
                    failed = true
                    break
                }
                lines.addAll(part)
                val text = RecapEpisodeText.from(lines)
                lock.withLock {
                    current = text
                    source = TextSource.VIDEO_TRACK
                    complete = index == stretches.lastIndex
                    if (stretch.last >= lastStart) certainUntilMs = Long.MAX_VALUE
                    else if (certainUntilMs != Long.MAX_VALUE) certainUntilMs = stretch.last - PREVIEW_REACH_MS
                }
                publish()
                if (index == 0 && !request.isPlaying) prepareOpening(text.of(videoMark))
            }
            request.note(
                "own subtitles: read ${lines.size} lines from ${resumeAt / 1000}s on in ${sinceStartMs() / 1000} s"
            )
            if (!failed && lines.size >= MIN_FILE_LINES) {
                finish(RecapEpisodeText.from(lines))
                return@coroutineScope true
            }
        }

        // 3. The downloaded file when the video's own subtitles gave nothing usable: as it is when
        //    the video has no subtitle track to check it against, or once a slow download arrives.
        val late = file ?: download.await()?.takeIf { it.size >= MIN_FILE_LINES }
        val untried = file == null || timelines.isEmpty()
        val haveText = lock.withLock { (current?.lineCount ?: 0) >= MIN_FILE_LINES }
        if (late != null && untried && !haveText && adoptDownload(late)) return@coroutineScope true
        if (!haveText) {
            // The title card is all there is to go by then.
            isWithoutWords = true
            areWordsAwaited = false
            tellOfCard()
            cardSearch?.join()
            // Of a video that cannot be read there is nothing to say, as that can be the server's fault.
            val isSearched = if (matroska) !request.cards.isAnyKnown || request.cards.isNoneInVideoOfMs == reader?.lengthMs else reader == null
            val isWithoutRecap = isSearched && request.isPlaying && request.episode > 1 && seenOfThis?.behindCardMs == null
            if (isWithoutRecap && videoLengthMs() >= SHORTEST_EPISODE_MS && !isOfAnotherVideo()) {
                withContext(Dispatchers.IO) { store.saveOpening(request.showId, request.season, request.episode, hasRecap = false) }
            }
        }
        topUp.join()
        false
    }

    private suspend fun keep(
        request: Request,
        text: RecapEpisodeText,
        found: RecapDetector.Result,
        earlier: Collection<EarlierEpisode>,
        habits: OpeningHabits,
    ) {
        val hasRecap = found.segments.opening != null
        withContext(Dispatchers.IO) {
            val parts = RecapFoundParts(found, earlier.size, text.lineCount, habits.version)
            store.saveFound(request.showId, request.season, request.episode, parts)
            if (request.episode > 1 && (hasRecap || !request.canMissRecap(earlier))) {
                store.saveOpening(request.showId, request.season, request.episode, hasRecap)
            }
        }
    }

    /** Nearly all of a recap is found in the episode right before it, so without that one there can be a recap that nothing tells of. */
    private fun Request.canMissRecap(earlier: Collection<EarlierEpisode>): Boolean = episode > 1 && earlier.none { it.episodesBack == 1 }

    /** Looks at the pictures behind the recap, so that the episode can open with the first new one. */
    private suspend fun seeEndOfRecap(
        request: Request,
        reader: MatroskaSubtitleTextReader,
        text: RecapEpisodeText,
        segments: List<RecapSegment>,
        length: RecapLength,
    ) {
        val video = text.video ?: return
        val recap = segments.opening ?: return
        val talk = recap.talk ?: return
        val seenBefore = withContext(Dispatchers.IO) { store.loadSeen(request.showId, request.season, request.episode, video) }
        if (seenBefore?.isEndSureOf(talk) == true) return
        val opening = OpeningPictures(request, reader, length, seenBefore) { OpeningTalk(text.spokenTimes, talk.lastWordMs) }
        opening.seeEndOf(recap) ?: return
        withContext(Dispatchers.IO) { store.saveSeen(request.showId, request.season, request.episode, video, opening.seen) }
    }

    /**
     * Reads the video's index. A server can take a while before it answers a new link. The player
     * waits for it as well then, so the time counts from the first picture on. Nobody waits for an
     * episode that is only going to be played later.
     */
    private suspend fun open(reader: MatroskaSubtitleTextReader, request: Request): Boolean = coroutineScope {
        val opening = async { quietly { reader.open() } }
        val limit = launch {
            if (request.isPlaying) waitUntil(PLAYER_PATIENCE_MS, request.isOnScreen)
            delay(if (request.isPlaying) openPatienceMs else OPEN_PATIENCE_AHEAD_MS)
            opening.cancel()
        }
        opening.join()
        limit.cancel()
        !opening.isCancelled && opening.await() == true
    }

    private suspend fun waitUntil(atMostMs: Long, isSo: () -> Boolean) {
        withTimeoutOrNull(atMostMs) { while (!isSo()) delay(LOOK_EVERY_MS) }
    }

    /** Where in the episode reading starts: a little before the viewer, or 0 for the beginning. */
    private fun resumePosition(positionMs: Long, track: MatroskaSubtitleTextReader.Track): Long {
        val lastStart = track.startsMs().lastOrNull() ?: return 0L
        return (positionMs - READ_BEFORE_POSITION_MS).takeIf { it in MIN_RESUME_MS..lastStart } ?: 0L
    }

    /** The length of the video, once the player has found out. */
    private suspend fun knownDurationMs(request: Request): Long {
        waitUntil(PLAYER_PATIENCE_MS) { request.durationMs() > 0L || request.isOnScreen() }
        waitUntil(LENGTH_SLACK_MS) { request.durationMs() > 0L }
        return request.durationMs()
    }

    private fun stretches(fromMs: Long, untilMs: Long): List<LongRange> {
        val out = ArrayList<LongRange>()
        var from = fromMs
        while (from < untilMs) {
            val until = minOf(untilMs, from + if (from == 0L) FIRST_STRETCH_MS else STRETCH_MS)
            out.add(from until until)
            from = until
        }
        return out
    }

    /** True when nearly every saved line starts together with a line of the video's own track. */
    private fun hasSameTiming(saved: RecapEpisodeText, trackStartsMs: LongArray): Boolean {
        if (saved.lineCount < MIN_FILE_LINES || saved.lineCount < trackStartsMs.size * 85 / 100) return false
        val startsMs = trackStartsMs.sortedArray()
        val same = saved.lines.count { line ->
            val at = startsMs.binarySearch(line.startMs).let { if (it >= 0) it else -it - 1 }
            (at < startsMs.size && startsMs[at] - line.startMs <= SAME_START_MS) ||
                (at > 0 && line.startMs - startsMs[at - 1] <= SAME_START_MS)
        }
        return same * 10 >= saved.lineCount * 9
    }

    private fun fitsVideoLength(file: List<RecapCue>, durationMs: Long): Boolean {
        if (durationMs <= 0L) return true
        val lastLine = file.last().endMs
        return lastLine <= durationMs + FILE_LENGTH_SLACK_MS && lastLine >= durationMs * 6 / 10
    }

    private suspend fun <T> quietly(block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun episodeKey(season: Int, episode: Int): Long = season.toLong() * 100_000L + episode

    private companion object {
        const val MAX_EARLIER_EPISODES = 6
        const val RENEWED_EPISODES = 8
        const val MAX_EARLIER_DOWNLOADS = 4

        /** Recaps are mostly made of the two episodes before them. */
        const val TELLING_EPISODES_BACK = 2
        const val MIN_FILE_LINES = 40

        /** So many of a recap's lines have to be found again to be sure of it whatever follows. */
        const val MIN_PROVING_LINES = 5
        const val OPEN_PATIENCE_MS = 8_000L
        const val OPEN_PATIENCE_AHEAD_MS = 60_000L
        const val DOWNLOAD_PATIENCE_MS = 6_000L
        const val EARLIER_PATIENCE_MS = 3_000L

        /** How long the player may need to open the video: an add-on can take most of a minute. */
        const val PLAYER_PATIENCE_MS = 120_000L
        const val LENGTH_SLACK_MS = 1_000L
        const val LOOK_EVERY_MS = 25L

        /** Enough to tell where a recap ends: reading on changed that in 1 of 173 episodes. */
        const val FIRST_STRETCH_MS = 4 * 60_000L
        const val STRETCH_MS = 8 * 60_000L

        /** Most previews show scenes from the next 20 minutes. */
        const val PREVIEW_REACH_MS = 20 * 60_000L
        const val READ_BEFORE_POSITION_MS = 60_000L
        const val MIN_RESUME_MS = 3 * 60_000L
        const val PARALLEL_READS = 8

        /** The viewer looks at the recap, or at the loading screen, until its end is known. */
        const val PARALLEL_READS_OF_BEGINNING = 10

        /** On a slow server the first answers are to tell it already. 8 lines and 8 pictures do so in nearly 9 of 10 episodes. */
        const val PARALLEL_READS_NEXT_TO_PICTURES = 8
        const val MOST_PARALLEL_READS = 12
        const val PARALLEL_READS_AHEAD = 4
        const val FILE_LENGTH_SLACK_MS = 45_000L
        const val SAME_START_MS = 60L
        const val OTHER_LENGTH_MS = 2_000L

        /** What is shorter only says why there is no video. */
        const val SHORTEST_EPISODE_MS = 10 * 60_000L
        const val OPENING_READ_MS = 150_000L
    }
}
