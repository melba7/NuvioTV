package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import android.util.Log
import androidx.media3.extractor.ExtractorsFactory
import com.nuvio.tv.core.recap.MatroskaSubtitleTextReader
import com.nuvio.tv.core.recap.OkHttpByteRangeSource
import com.nuvio.tv.core.recap.PlaybackFirst
import com.nuvio.tv.core.recap.RecapSegment
import com.nuvio.tv.core.recap.RecapSegmentKind
import com.nuvio.tv.core.recap.RecapShowFormat
import com.nuvio.tv.core.recap.RecapSkipEngine
import com.nuvio.tv.core.recap.RecapSkipPreferences
import com.nuvio.tv.core.recap.VideoPictureLog
import com.nuvio.tv.core.recap.VideoPictureReport
import com.nuvio.tv.data.repository.SkipInterval
import com.nuvio.tv.data.repository.segmentCategory
import com.nuvio.tv.ui.screens.player.autosync.EmbeddedSubtitleTimelineLoader
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Marks skip intervals that were found from subtitle text rather than a database or chapters. */
internal const val RECAP_SKIP_PROVIDER = "subtitles"

internal const val SKIP_TYPE_PREVIEW = "preview"
internal const val SKIP_TYPE_REPLAY = "replay"

internal val SkipInterval.isFoundFromSubtitles: Boolean
    get() = provider == RECAP_SKIP_PROVIDER

internal val PlayerRuntimeController.recapSkipEnabled: Boolean
    get() = RecapSkipPreferences.isEnabled(context)

/**
 * Starts looking for recaps and previews in the episode being played, when it belongs to a reality
 * show. Safe to call often: it only does work when the episode or the stream has changed.
 */
internal fun PlayerRuntimeController.startRecapSkipDetection() {
    val showId = recapSkipShowId()
    val season = currentSeason
    val episode = currentEpisode
    val url = currentStreamUrl
    if (!recapSkipEnabled || showId == null || season == null || episode == null || url.isBlank() ||
        contentType.equals("movie", ignoreCase = true) || !isShowWithRecapsAndPreviews(showId)
    ) {
        stopRecapSkipDetection()
        return
    }
    val key = "$showId:$season:$episode|$url"
    if (key == recapSkipKey) return
    stopRecapSkipDetection()
    recapSkipKey = key

    val headers = currentHeaders.toMap()
    val readable = isReadableInPieces(url)
    var keyPictures = emptyList<MatroskaSubtitleTextReader.KeyPicture>()
    var parts = emptyList<RecapSegment>()
    val request = RecapSkipEngine.Request(
        showId = showId,
        season = season,
        episode = episode,
        video = if (readable) OkHttpByteRangeSource(PlayerPlaybackNetworking.playbackHttpClient, url, headers) else null,
        otherTrackTimelines = {
            if (!readable) {
                emptyList()
            } else {
                EmbeddedSubtitleTimelineLoader.load(url, headers)?.tracks
                    ?.filter { it.cues.size >= MIN_TIMELINE_LINES }
                    ?.map { track -> LongArray(track.cues.size) { track.cues[it].startTimeMs } }
                    .orEmpty()
            }
        },
        durationMs = { _playbackTimeline.value.duration },
        positionMs = { pendingResumeProgress?.position?.takeIf { it > 0L } ?: _playbackTimeline.value.currentPosition },
        shownTrackNumber = { shownSubtitleTrackNumber() },
        playbackFirst = PlaybackFirst { hasVideoInStore() },
        onKeyPictures = { keyPictures = it },
        note = { Log.d(RECAP_SKIP_TAG, it) },
    )
    recapSkipJob = scope.launch {
        var foundText = false
        launch { reportPictures(season, episode, { keyPictures }, { parts }) }
        try {
            recapSkipRepository.detect(request) { update ->
                withContext(Dispatchers.Main.immediate) {
                    if (recapSkipKey != key) return@withContext
                    foundText = true
                    Log.d(
                        RECAP_SKIP_TAG,
                        "segments=${update.segments.size} source=${update.source} " +
                            "complete=${update.complete} earlier=${update.earlierEpisodes} " +
                            update.segments.joinToString(" ") { it.forLog() }
                    )
                    parts = update.segments
                    subtitleSkipIntervals = update.segments.map { it.toSkipInterval() }
                    recomputeMergedSkipIntervals()
                }
            }
            if (!foundText) Log.d(RECAP_SKIP_TAG, "S${season}E$episode has no subtitles to go by")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            // Never let this feature disturb playback, not even when memory runs short.
            Log.w(RECAP_SKIP_TAG, "Detection stopped: ${error.javaClass.simpleName}")
        }
    }
}

/** Keeps a file with the picture sizes around the parts found, to check their edges by. */
private suspend fun PlayerRuntimeController.reportPictures(
    season: Int,
    episode: Int,
    keyPictures: () -> List<MatroskaSubtitleTextReader.KeyPicture>,
    parts: () -> List<RecapSegment>,
) {
    var written = 0
    while (true) {
        delay(PICTURE_REPORT_EVERY_MS)
        val log = videoPictureLog
        val found = parts()
        if (found.isEmpty() || log.size == written) continue
        written = log.size
        withContext(Dispatchers.IO) {
            recapSkipRepository.writePictureReport(season, episode, VideoPictureReport.write(log, keyPictures(), found))
        }
    }
}

internal fun PlayerRuntimeController.stopRecapSkipDetection() {
    recapSkipJob?.cancel()
    recapSkipJob = null
    recapSkipKey = null
    if (subtitleSkipIntervals.isNotEmpty()) {
        subtitleSkipIntervals = emptyList()
        recomputeMergedSkipIntervals()
    }
}

/**
 * Adds the intervals found from subtitles to the ones from the skip database and chapters. Where
 * the database already marks the recap, its hand-made timing is used.
 */
internal fun combineWithSubtitleSkipIntervals(
    known: List<SkipInterval>,
    fromSubtitles: List<SkipInterval>,
): List<SkipInterval> {
    if (fromSubtitles.isEmpty()) return known
    val remaining = known.toMutableList()
    val added = fromSubtitles.map { found ->
        if (found.type != "recap") return@map found
        val same = remaining.firstOrNull {
            segmentCategory(it.type) == "recap" && it.startTime < found.endTime && found.startTime < it.endTime
        } ?: return@map found
        remaining.remove(same)
        found.copy(startTime = same.startTime, endTime = same.endTime)
    }
    return remaining + added
}

/**
 * Only reality shows are searched: scripted shows repeat lines on purpose, and skipping those
 * would cut real scenes. Until the catalog has said what the show is, nothing is searched, unless
 * the show was seen as a reality show before.
 */
private fun PlayerRuntimeController.isShowWithRecapsAndPreviews(showId: String): Boolean {
    val genres = metaGenres
    val applies = RecapShowFormat.appliesTo(genres, RecapSkipPreferences.isKnownRealityShow(context, showId))
    if (applies && genres.isNotEmpty()) RecapSkipPreferences.rememberRealityShow(context, showId)
    return applies
}

private fun PlayerRuntimeController.recapSkipShowId(): String? {
    val candidates = listOf(currentVideoId, contentId)
    for (candidate in candidates) {
        val id = candidate?.substringBefore(':')?.trim().orEmpty()
        if (id.startsWith("tt") && id.length > 2) return id
    }
    return null
}

private fun PlayerRuntimeController.isReadableInPieces(url: String): Boolean {
    if (isTorrentStream || isServerStream) return false
    if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) return false
    val path = url.substringBefore('?').lowercase()
    if (path.endsWith(".m3u8") || path.endsWith(".mpd")) return false
    // A stream served from this device (for example a torrent being downloaded) would be pulled
    // out of order by reading pieces of it.
    val host = try {
        URI(url).host?.lowercase()
    } catch (_: Exception) {
        null
    } ?: return false
    return host != "localhost" && host != "127.0.0.1" && host != "::1" && host != "[::1]" && host != "0.0.0.0"
}

/** Skips a part found from subtitles when playback has reached one. Returns true if it did. */
internal fun PlayerRuntimeController.skipPartFoundFromSubtitles(positionMs: Long): Boolean {
    val state = _uiState.value
    // Until the episode is where the viewer left it, the position is not theirs yet.
    val settled = hasRenderedFirstFrame && pendingResumeProgress == null &&
        state.pendingSeekPosition == null && pendingPreviewSeekPosition == null
    val part = subtitleSkipGate.partToSkip(
        intervals = skipIntervals,
        positionMs = positionMs,
        nowMs = SystemClock.elapsedRealtime(),
        isPlaying = state.isPlaying && settled && recapSkipEnabled && !isPartyControlLocked,
        playbackSpeed = state.playbackSpeed,
    ) ?: return false
    Log.d(
        RECAP_SKIP_TAG,
        "skipping ${part.type} at $positionMs to ${(part.endTime * 1000).toLong()} ms, " +
            "loaded until ${_playbackTimeline.value.bufferedPosition} ms, " +
            "subtitles ${shownSubtitle()}, delay ${state.subtitleDelayMs} ms"
    )
    recapSkipAskedAtMs = SystemClock.elapsedRealtime()
    return skipInterval(part)
}

/** Logs how long an automatic skip takes until the video goes on. */
internal fun PlayerRuntimeController.noteAutomaticSkip(what: String) {
    val askedAtMs = recapSkipAskedAtMs
    if (askedAtMs == 0L) return
    val tookMs = SystemClock.elapsedRealtime() - askedAtMs
    if (tookMs > SKIP_LOG_LIMIT_MS) recapSkipAskedAtMs = 0L
    else Log.d(RECAP_SKIP_TAG, "skip: $what after $tookMs ms")
}

/** Wraps the player's [delegate] so the sizes of the pictures it loads are noted. */
internal fun PlayerRuntimeController.videoPictureExtractorsFactory(delegate: ExtractorsFactory): ExtractorsFactory {
    val log = VideoPictureLog()
    videoPictureLog = log
    if (!recapSkipEnabled || currentSeason == null || currentEpisode == null) return delegate
    return VideoPictureExtractorsFactory(delegate, log)
}

/** True when the player has loaded enough of what comes next to share the connection. */
private fun PlayerRuntimeController.hasVideoInStore(): Boolean {
    if (!hasRenderedFirstFrame) return false
    val timeline = _playbackTimeline.value
    return timeline.bufferedPosition - timeline.currentPosition >= VIDEO_IN_STORE_MS ||
        (timeline.duration > 0L && timeline.bufferedPosition >= timeline.duration - 1_000L)
}

/** The Matroska number of the subtitle track inside the video that is on screen. */
private fun PlayerRuntimeController.shownSubtitleTrackNumber(): Long? {
    val state = _uiState.value
    // libmpv counts tracks in its own way.
    if (isUsingMpvEngine() || state.selectedAddonSubtitle != null) return null
    return state.subtitleTracks.getOrNull(state.selectedSubtitleTrackIndex)?.trackId?.substringAfterLast(':')?.toLongOrNull()
}

private fun PlayerRuntimeController.shownSubtitle(): String = when {
    _uiState.value.selectedAddonSubtitle != null -> "from an add-on"
    else -> shownSubtitleTrackNumber()?.let { "track $it" } ?: "off or unknown"
}

private fun RecapSegment.forLog(): String = "$kind ${clock(startMs)}-${clock(endMs)}"

private fun clock(ms: Long): String = "${ms / 60_000}:${(ms / 1_000 % 60).toString().padStart(2, '0')}"

private fun RecapSegment.toSkipInterval(): SkipInterval = SkipInterval(
    startTime = startMs / 1000.0,
    endTime = endMs / 1000.0,
    type = when (kind) {
        RecapSegmentKind.RECAP -> "recap"
        RecapSegmentKind.PREVIEW -> SKIP_TYPE_PREVIEW
        RecapSegmentKind.REPLAY -> SKIP_TYPE_REPLAY
    },
    provider = RECAP_SKIP_PROVIDER,
)

private const val RECAP_SKIP_TAG = "RecapSkip"
private const val MIN_TIMELINE_LINES = 40
private const val VIDEO_IN_STORE_MS = 10_000L
private const val SKIP_LOG_LIMIT_MS = 15_000L
private const val PICTURE_REPORT_EVERY_MS = 15_000L
