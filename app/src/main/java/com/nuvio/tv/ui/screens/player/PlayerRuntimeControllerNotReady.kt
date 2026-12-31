package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import androidx.media3.common.Player
import com.nuvio.tv.core.player.FrameRateUtils
import com.nuvio.tv.core.recap.SkipDiary
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.ui.screens.player.autosync.EmbeddedSubtitleTimelineLoader
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * To be told how long the video is that the player has opened. A debrid service may first have to download a video, and
 * the add-on's link leads to a short clip in the meantime, which asks to wait. Playing that is all that happened: nobody
 * asked the link again. So this does, until it leads to the video. That can take a minute, or for ever when nobody shares
 * the file any more. Therefore other copies of the video are asked for after a while as well, and the first one that is
 * ready is played.
 */
internal fun PlayerRuntimeController.waitIfNotReady(lengthMs: Long) {
    if (lengthMs <= 0L || notReadyJob?.isActive == true) return
    if (!isShortPlaceholderDuration(lengthMs)) {
        linkWaitedFor = null
        return
    }
    val link = currentStreamUrl
    if (link == linkWaitedFor || !isReadableInPieces(link) || !isPlayingWhatWasChosen()) return
    val headers = currentHeaders.toMap()
    SkipDiary.note("a clip of $lengthMs ms came instead of the video, so its link is asked again")
    // It is not to be searched for recaps, and playing it is not held up by that.
    forgetPictures()
    _uiState.update { it.copy(notReady = NotReady.WAITING) }
    notReadyJob = scope.launch {
        val sinceMs = SystemClock.elapsedRealtime()
        launch { keepWaitingOnScreen() }
        val video = findVideo(link, headers)
        // The viewer may just be choosing one, or be away.
        while (_uiState.value.showSourcesPanel || _uiState.value.showEpisodesPanel || isInBackground) delay(LOOK_EVERY_MS)
        if (currentStreamUrl != link || _uiState.value.error != null) {
            stopWaitingForVideo()
            return@launch
        }
        val tookMs = SystemClock.elapsedRealtime() - sinceMs
        if (video == null) {
            SkipDiary.note("no video came for $tookMs ms, nor another copy of it")
            _uiState.update { it.copy(notReady = NotReady.GAVE_UP) }
        } else {
            SkipDiary.note("${if (video.stream == null) "its link leads to the video" else "another copy of it is ready"} after $tookMs ms")
            open(video)
        }
    }
}

/** To be called when a video is opened. */
internal fun PlayerRuntimeController.stopWaitingForVideo() {
    notReadyJob?.cancel()
    notReadyJob = null
    if (_uiState.value.notReady != null) _uiState.update { it.copy(notReady = null) }
}

/** Not a channel, an extra of a disc or a file of the viewer's own, all of which can be short. */
private fun PlayerRuntimeController.isPlayingWhatWasChosen(): Boolean =
    _exoPlayer?.isCurrentMediaItemLive != true && !LivePlaybackUiPolicy.isLiveContentType(contentType) &&
        !contentType.equals("cloud", ignoreCase = true) && !isPlayingDiscExtra()

private class FoundVideo(
    val link: String,
    val headers: Map<String, String>,
    val head: LinkHead,
    /** Null when it is the one that the viewer chose. */
    val stream: Stream? = null,
)

/** Null when there is none after all that patience. */
private suspend fun PlayerRuntimeController.findVideo(link: String, headers: Map<String, String>): FoundVideo? = coroutineScope {
    val chosen = async { askUntilReady(link, headers) }
    val other = async {
        delay(ASK_OTHERS_AFTER_MS)
        findOtherCopy(link)
    }
    val first = select {
        chosen.onAwait { it }
        other.onAwait { it }
    }
    val found = first ?: chosen.await() ?: other.await()
    coroutineContext.cancelChildren()
    found
}

private suspend fun PlayerRuntimeController.askUntilReady(link: String, headers: Map<String, String>): FoundVideo? {
    val untilMs = SystemClock.elapsedRealtime() + PATIENCE_MS
    var waitMs = ASK_AGAIN_AFTER_MS
    while (SystemClock.elapsedRealtime() < untilMs) {
        delay(waitMs)
        waitMs = (waitMs * 2).coerceAtMost(ASK_AT_LEAST_EVERY_MS)
        if (!isInBackground) mediaSourceFactory.askLink(link, headers)?.let { return FoundVideo(link, headers, it) }
    }
    return null
}

private suspend fun PlayerRuntimeController.findOtherCopy(link: String): FoundVideo? {
    val chosen = _uiState.value.let {
        OtherCopies.Chosen(
            url = link,
            infoHash = it.currentStreamInfoHash ?: navigationArgs.infoHash,
            name = it.currentStreamName,
            description = it.currentStreamDescription,
            fileName = currentFilename,
        )
    }
    // What the list of sources that the viewer chose from has found is there at once.
    loadSourceStreams(forceRefresh = false)
    withTimeoutOrNull(SEARCH_PATIENCE_MS) {
        do delay(LOOK_EVERY_MS) while (_uiState.value.isLoadingSourceStreams)
    }
    val streams = _uiState.value.sourceAllStreams
    val others = OtherCopies.of(chosen, streams)
    SkipDiary.note("${others.size} of ${streams.size} streams are asked for another copy of it")
    for (stream in others) {
        val other = linkOf(stream, currentSeason, currentEpisode) ?: continue
        val head = withTimeoutOrNull(OTHER_PATIENCE_MS) { mediaSourceFactory.askLink(other.url, other.headers) } ?: continue
        return FoundVideo(other.url, other.headers, head, other.stream)
    }
    return null
}

/** The clip is over long before the video may be there. Its last picture would look as if nothing was going to happen any more. */
private suspend fun PlayerRuntimeController.keepWaitingOnScreen() {
    while (true) {
        delay(LOOK_EVERY_MS)
        if (_exoPlayer?.playbackState != Player.STATE_ENDED) continue
        _uiState.update {
            if (it.showSourcesPanel || it.showEpisodesPanel || it.error != null) return@update it
            it.copy(
                showLoadingOverlay = it.loadingOverlayEnabled,
                // Keeps the TV from going to sleep, too.
                isBuffering = it.notReady == NotReady.WAITING,
                showControls = false,
                loadingMessage = null,
                loadingProgress = null,
            )
        }
    }
}

private fun PlayerRuntimeController.open(video: FoundVideo) {
    val clip = currentStreamUrl
    val isFromBeginning = navigationArgs.startFromBeginning && currentVideoId == navigationArgs.videoId
    forgetPictures()
    // The subtitles that were chosen for the clip would be taken for the viewer's choice.
    _uiState.update {
        it.copy(notReady = null, subtitleTracks = emptyList(), selectedSubtitleTrackIndex = -1, selectedAddonSubtitle = null)
    }
    if (video.stream == null) releasePlayer(flushPlaybackState = false)
    forget(clip)
    video.head.keepFor(video.link)
    linkWaitedFor = video.link
    if (video.stream != null) {
        switchToSourceStream(video.stream)
        return
    }
    _uiState.update { it.clearFrameRateDetection() }
    resetLoadingOverlayForNewStream()
    preparePlaybackBeforeStart(video.link, video.headers, loadSavedProgress = !isFromBeginning)
}

/** What was seen of the clip tells nothing of the video, not even that the viewer has seen the beginning of the episode. */
private fun PlayerRuntimeController.forgetPictures() {
    stopRecapSkipDetection()
    stopSeekPictures()
    recapEpisodeShown = null
    picturesOf = null
    indexOfVideo = null
}

/** The same link leads to the video now, so nothing that was read of the clip may be taken for a part of that. */
private fun PlayerRuntimeController.forget(clip: String) {
    openedLink = null
    KeptWindows.letGo(clip)
    ParallelRangeDataSource.releaseRetainedSession()
    PlayerMediaSourceFactory.forgetCached(currentStreamCacheKey ?: clip)
    FrameRateUtils.forgetFrameRate(clip, currentHeaders, currentFilename)
    EmbeddedSubtitleTimelineLoader.forget(clip)
    if ((currentVideoSize ?: Long.MAX_VALUE) < LinkHead.MIN_VIDEO_BYTES) {
        currentVideoSize = null
        currentVideoHash = null
    }
}

private const val ASK_AGAIN_AFTER_MS = 3_000L
private const val ASK_AT_LEAST_EVERY_MS = 20_000L
private const val PATIENCE_MS = 10 * 60_000L

/** An add-on can take half a minute to answer, as it waits for the debrid service itself. What was chosen goes first. */
private const val ASK_OTHERS_AFTER_MS = 35_000L
private const val SEARCH_PATIENCE_MS = 20_000L
private const val OTHER_PATIENCE_MS = 25_000L
private const val LOOK_EVERY_MS = 200L
