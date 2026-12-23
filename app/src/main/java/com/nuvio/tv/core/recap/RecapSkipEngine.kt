package com.nuvio.tv.core.recap

import java.util.TreeMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
 * Works out which parts of the episode being played are recap, preview or replay.
 *
 * An episode that was opened before is known already: its saved words are used again when their
 * times agree with the subtitle track in the video. Otherwise the words come from one of three
 * places, best first:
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
    private val downloads: RecapSubtitleDownloads,
) {
    class Request(
        val showId: String,
        val season: Int,
        val episode: Int,
        /** The video file, when it can be read in pieces; null for streams that cannot. */
        val video: ByteRangeSource?,
        /** Line start times of the video's subtitle tracks when [video] is not a Matroska file. */
        val otherTrackTimelines: suspend () -> List<LongArray> = { emptyList() },
        /** Length of the video, or 0 when not known yet. */
        val durationMs: () -> Long = { 0L },
        /** Where the viewer is, so what comes next is read first. */
        val positionMs: () -> Long = { 0L },
        /** Number of the subtitle track in the video that the viewer has on, if any. */
        val shownTrackNumber: () -> Long? = { null },
        /** Holds back reading the video file while the player needs the connection. */
        val playbackFirst: PlaybackFirst = PlaybackFirst { true },
        val options: RecapDetector.Options = RecapDetector.Options(),
        /** Given the video's key pictures once the file's index has been read. */
        val onKeyPictures: (List<MatroskaSubtitleTextReader.KeyPicture>) -> Unit = {},
        /** Told where the words come from, or why there are none. For the log. */
        val note: (String) -> Unit = {},
    )

    enum class TextSource { SAVED, DOWNLOAD_ON_VIDEO_TIMING, VIDEO_TRACK, DOWNLOAD }

    class Update(
        val segments: List<RecapSegment>,
        val source: TextSource,
        /** False while the video's own subtitles are still being read. */
        val complete: Boolean,
        val earlierEpisodes: Int,
        val text: RecapEpisodeText,
    )

    suspend fun run(request: Request, emit: suspend (Update) -> Unit) = coroutineScope {
        val earlier = TreeMap<Long, RecapEpisodeText>()
        val lock = Mutex()
        var current: RecapEpisodeText? = null
        var source = TextSource.DOWNLOAD
        var complete = false
        // While the video's own subtitles are being read: the part in which previews are certain.
        var certainFromMs = 0L
        var certainUntilMs = 0L
        var previewsAhead: List<RecapSegment>? = null

        // Detection and delivery happen under one lock so results always arrive in order.
        suspend fun publish() {
            lock.withLock {
                val text = current ?: return
                val others = earlier.values.toList()
                // Comparing takes a TV a moment, so it waits until there is something to find.
                val nothingCertain = previewsAhead == null && certainUntilMs <= certainFromMs
                val openingRead = text.lines.firstOrNull()?.let { it.startMs < OPENING_READ_MS } == true
                if (!complete && nothingCertain && (others.isEmpty() || !openingRead)) return
                val options = if (complete) request.options else request.options.copy(findReplays = false)
                val found = withContext(Dispatchers.Default) {
                    RecapDetector.detect(text, others, options)
                }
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
                emit(Update(segments, source, complete, others.size, text))
            }
        }

        withContext(Dispatchers.IO) {
            store.loadEarlier(request.showId, request.season, request.episode, MAX_EARLIER_EPISODES)
        }.forEach { earlier[episodeKey(it.season, it.episode)] = it.text }

        // Top up missing earlier episodes of this season from downloads, nearest first.
        val topUp = launch {
            var episode = request.episode - 1
            var fetched = 0
            while (episode >= 1 && fetched < MAX_EARLIER_DOWNLOADS && request.episode - episode <= MAX_EARLIER_EPISODES) {
                val key = episodeKey(request.season, episode)
                val known = lock.withLock { earlier.containsKey(key) }
                if (!known) {
                    val cues = quietly { downloads.fetch(request.showId, request.season, episode) }
                    if (cues != null && cues.size >= MIN_FILE_LINES) {
                        val text = RecapEpisodeText.from(cues)
                        withContext(Dispatchers.IO) { store.save(request.showId, request.season, episode, text) }
                        lock.withLock { earlier[key] = text }
                        fetched++
                        publish()
                    }
                }
                episode--
            }
        }

        val download = async { quietly { downloads.fetch(request.showId, request.season, request.episode) } }
        val reader = request.video?.let { MatroskaSubtitleTextReader(it) }
        val startedAt = System.nanoTime()
        fun sinceStartMs(): Long = (System.nanoTime() - startedAt) / 1_000_000
        val opened = async {
            reader != null && (quietly { withTimeoutOrNull(OPEN_TIMEOUT_MS) { reader.open() } } ?: false)
        }

        val matroska = opened.await()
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

        // 0. The words saved when this episode was opened before.
        val saved = withContext(Dispatchers.IO) { store.load(request.showId, request.season, request.episode) }
        if (saved != null && timelines.any { hasSameTiming(saved, it) }) {
            request.note("own subtitles: saved earlier, ${saved.lineCount} lines")
            download.cancel()
            lock.withLock {
                current = saved
                source = TextSource.SAVED
                complete = true
            }
            publish()
            topUp.join()
            return@coroutineScope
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
            // A download still on its way is no longer needed.
            download.cancel()
            withContext(Dispatchers.IO) { store.save(request.showId, request.season, request.episode, text) }
            topUp.join()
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
                if (!fitsVideoLength(cues, request.durationMs())) return false
                text = RecapEpisodeText.from(cues)
                from = TextSource.DOWNLOAD
            }
            lock.withLock {
                current = text
                source = from
                complete = true
            }
            publish()
            finish(text)
            return true
        }

        // 1. The downloaded file, moved onto the timing of the video's own subtitle track.
        if (file != null && timelines.isNotEmpty() && adoptDownload(file)) return@coroutineScope

        // 2. The video's own subtitle track, read in stretches: from where the viewer is to the
        //    end, then the part before that.
        if (reader != null && track != null && trackReadable) {
            val lines = ArrayList<RecapCue>()
            val lastStart = track.startsMs().lastOrNull() ?: 0L
            val resumeAt = (request.positionMs() - READ_BEFORE_POSITION_MS)
                .takeIf { it in MIN_RESUME_MS..lastStart } ?: 0L
            certainFromMs = resumeAt
            val stretches = stretches(resumeAt, lastStart + 1) + stretches(0L, resumeAt)
            var failed = false
            for ((index, stretch) in stretches.withIndex()) {
                val expected = track.startsMs().count { it in stretch }
                val part = quietly {
                    reader.readLines(track, stretch.first, stretch.last + 1, PARALLEL_READS) {
                        // The words around the viewer are wanted at once, the rest can wait its turn.
                        if (index > 0) request.playbackFirst.await()
                    }
                }.orEmpty()
                request.note("read ${part.size} lines from ${stretch.first / 1000}s on, after ${sinceStartMs()} ms")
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
            }
            request.note(
                "own subtitles: read ${lines.size} lines from ${resumeAt / 1000}s on in ${sinceStartMs() / 1000} s"
            )
            if (!failed && lines.size >= MIN_FILE_LINES) {
                finish(RecapEpisodeText.from(lines))
                return@coroutineScope
            }
        }

        // 3. The downloaded file when the video's own subtitles gave nothing usable: as it is when
        //    the video has no subtitle track to check it against, or once a slow download arrives.
        val late = file ?: download.await()?.takeIf { it.size >= MIN_FILE_LINES }
        val untried = file == null || timelines.isEmpty()
        val haveText = lock.withLock { (current?.lineCount ?: 0) >= MIN_FILE_LINES }
        if (late != null && untried && !haveText && adoptDownload(late)) return@coroutineScope
        topUp.join()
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
        return lastLine <= durationMs + LENGTH_SLACK_MS && lastLine >= durationMs * 6 / 10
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
        const val MAX_EARLIER_DOWNLOADS = 4
        const val MIN_FILE_LINES = 40
        const val OPEN_TIMEOUT_MS = 8_000L
        const val DOWNLOAD_PATIENCE_MS = 6_000L
        const val FIRST_STRETCH_MS = 5 * 60_000L
        const val STRETCH_MS = 8 * 60_000L

        /** Most previews show scenes from the next 20 minutes. */
        const val PREVIEW_REACH_MS = 20 * 60_000L
        const val READ_BEFORE_POSITION_MS = 60_000L
        const val MIN_RESUME_MS = 3 * 60_000L
        const val PARALLEL_READS = 8
        const val LENGTH_SLACK_MS = 45_000L
        const val SAME_START_MS = 60L
        const val OPENING_READ_MS = 150_000L
    }
}
