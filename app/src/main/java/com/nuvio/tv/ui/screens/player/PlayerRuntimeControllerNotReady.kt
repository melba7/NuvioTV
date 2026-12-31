package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import androidx.media3.common.Player
import com.nuvio.tv.core.debrid.DebridProviders
import com.nuvio.tv.core.debrid.PremiumizeDownloads
import com.nuvio.tv.core.debrid.PremiumizeDownloads.Stage
import com.nuvio.tv.core.debrid.PremiumizeFile
import com.nuvio.tv.core.player.FrameRateUtils
import com.nuvio.tv.core.recap.SkipDiary
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.ui.screens.player.autosync.EmbeddedSubtitleTimelineLoader
import kotlinx.coroutines.async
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
 * the file any more. Therefore the service itself is asked how far it is, where that is possible, and after a while other
 * copies of the video are asked for as well. The first one that is ready is played.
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
            _uiState.update { state ->
                state.copy(notReady = NotReady.GAVE_UP, notReadyDownload = state.notReadyDownload?.takeIf { it.isStuck || it.isFailed })
            }
        } else {
            SkipDiary.note("${if (video.copy.stream != null) "another copy of it is ready" else if (video.copy.link == link) "its link leads to the video" else "it is ready"} after $tookMs ms")
            open(video)
        }
    }
}

/** To be called when a video is opened. */
internal fun PlayerRuntimeController.stopWaitingForVideo() {
    notReadyJob?.cancel()
    notReadyJob = null
    if (_uiState.value.notReady != null) _uiState.update { it.copy(notReady = null, notReadyDownload = null) }
}

/** Not a channel, an extra of a disc or a file of the viewer's own, all of which can be short. */
private fun PlayerRuntimeController.isPlayingWhatWasChosen(): Boolean =
    _exoPlayer?.isCurrentMediaItemLive != true && !LivePlaybackUiPolicy.isLiveContentType(contentType) &&
        !contentType.equals("cloud", ignoreCase = true) && !isPlayingDiscExtra()

/** Where a copy of the video is, or will be. */
private class Copy(
    val link: String,
    val headers: Map<String, String>,
    /** Null when it is the one that the viewer chose. */
    val stream: Stream? = null,
) {
    /** Null when the link does not tell. */
    val file: PremiumizeFile? = PremiumizeFile.behind(link)
}

private class FoundVideo(val copy: Copy, val head: LinkHead)

/** What the searches for a video know of each other. */
private class Wait {
    private class Download(val state: PremiumizeDownloads.State, val movedAtMs: Long)

    private val sinceMs = SystemClock.elapsedRealtime()
    private val downloads = LinkedHashMap<String, Download>()

    fun note(copy: Copy, state: PremiumizeDownloads.State) {
        val before = downloads[copy.link]
        val hasMoved = before == null || state.percent > before.state.percent
        downloads[copy.link] = Download(state, if (hasMoved) SystemClock.elapsedRealtime() else before!!.movedAtMs)
    }

    fun hasFailed(copy: Copy): Boolean = downloads[copy.link]?.state?.stage == Stage.FAILED

    fun isComing(copy: Copy): Boolean = downloads[copy.link].let {
        it != null && (it.state.stage == Stage.READY || it.state.percent > 0 && !hasFailed(copy) && SystemClock.elapsedRealtime() - it.movedAtMs < STUCK_AFTER_MS)
    }

    /** Not as long as something is coming in, within reason. */
    fun isOver(): Boolean {
        val nowMs = SystemClock.elapsedRealtime()
        return nowMs - (downloads.values.maxOfOrNull { it.movedAtMs } ?: sinceMs) > PATIENCE_MS || nowMs - sinceMs > MOST_PATIENCE_MS
    }

    /** The download that is the furthest, as that is what will play. That one failed is only of interest when nothing else is coming. */
    fun shown(): NotReadyDownload? {
        val shown = downloads.values.filter { it.state.stage == Stage.DOWNLOADING }.maxByOrNull { it.state.percent }
            ?: downloads.values.firstOrNull { it.state.stage == Stage.FAILED } ?: return null
        return NotReadyDownload(
            service = DebridProviders.Premiumize.displayName,
            percent = shown.state.percent,
            isStuck = SystemClock.elapsedRealtime() - shown.movedAtMs > STUCK_AFTER_MS,
            isFailed = shown.state.stage == Stage.FAILED,
            reason = shown.state.message.take(MOST_OF_MESSAGE),
        )
    }
}

/** Null when there is none after all that patience. */
private suspend fun PlayerRuntimeController.findVideo(link: String, headers: Map<String, String>): FoundVideo? {
    val wait = Wait()
    val chosen = Copy(link, headers)
    return firstOf(
        { askUntilReady(chosen, wait) },
        { followDownload(chosen, wait) },
        {
            withTimeoutOrNull(ASK_OTHERS_AFTER_MS) { while (!wait.hasFailed(chosen)) delay(LOOK_EVERY_MS) }
            findOtherCopy(chosen, wait)
        },
    )
}

/** What the first of the [searches] finds that finds something. The others are given up then. */
private suspend fun firstOf(vararg searches: suspend () -> FoundVideo?): FoundVideo? = coroutineScope {
    val going = searches.map { async { it() } }.toMutableList()
    var found: FoundVideo? = null
    while (found == null && going.isNotEmpty()) {
        val done = select { going.forEach { search -> search.onAwait { search } } }
        going.remove(done)
        found = done.await()
    }
    going.forEach { it.cancel() }
    found
}

private suspend fun PlayerRuntimeController.askUntilReady(chosen: Copy, wait: Wait): FoundVideo? {
    var waitMs = ASK_AGAIN_AFTER_MS
    var before: String? = null
    while (!wait.isOver() && !wait.hasFailed(chosen)) {
        delay(waitMs)
        waitMs = (waitMs * 2).coerceAtMost(ASK_AT_LEAST_EVERY_MS)
        if (isInBackground) continue
        val sinceMs = SystemClock.elapsedRealtime()
        val head = mediaSourceFactory.askLink(chosen.link, chosen.headers) {
            if (it != before) SkipDiary.note("its link: $it, after ${SystemClock.elapsedRealtime() - sinceMs} ms")
            before = it
        }
        if (head != null) return FoundVideo(chosen, head)
    }
    return null
}

/**
 * An add-on does not tell whether anything is on its way. So this asks Premiumize itself, and has it download the video when it
 * does not do so yet. Null when that fails, or cannot be asked.
 */
private suspend fun PlayerRuntimeController.followDownload(copy: Copy, wait: Wait): FoundVideo? {
    val name = if (copy.stream == null) "it" else "another copy"
    val file = copy.file
    if (file == null || !premiumizeDownloads.isConnected()) {
        SkipDiary.note("cannot be told whether $name is downloaded: " + if (file == null) "its link does not say which file it is" else "Premiumize is not connected")
        return null
    }
    val download = premiumizeDownloads.download(file)
    var noted: PremiumizeDownloads.State? = null
    while (!wait.isOver()) {
        if (!isInBackground) {
            val state = download.look()
            if (state.stage != noted?.stage || state.percent / 10 != noted.percent / 10) {
                SkipDiary.note("Premiumize on $name: ${state.stage}, ${state.percent} %, ${state.message.take(MOST_OF_MESSAGE)}")
                noted = state
            }
            wait.note(copy, state)
            _uiState.update { it.copy(notReadyDownload = wait.shown()) }
            if (state.stage == Stage.FAILED) return null
            if (state.stage == Stage.READY) openable(copy, file)?.let { return it }
        }
        delay(LOOK_AT_DOWNLOAD_EVERY_MS)
    }
    return null
}

/** For a [file] that Premiumize has. It is played from there when the add-on's link still leads to the clip. */
private suspend fun PlayerRuntimeController.openable(copy: Copy, file: PremiumizeFile): FoundVideo? {
    withTimeoutOrNull(OTHER_PATIENCE_MS) { mediaSourceFactory.askLink(copy.link, copy.headers) }?.let { return FoundVideo(copy, it) }
    val direct = premiumizeDownloads.linkTo(file, currentSeason, currentEpisode)
    val head = direct?.let { mediaSourceFactory.askLink(it, emptyMap()) }
    SkipDiary.note("Premiumize has it, but the add-on's link does not lead to it" + if (head == null) ", nor does one of its own" else ", so its own is used")
    return head?.let { FoundVideo(Copy(direct, emptyMap(), copy.stream?.copy(url = direct)), it) }
}

private suspend fun PlayerRuntimeController.findOtherCopy(chosen: Copy, wait: Wait): FoundVideo? {
    val known = _uiState.value.let {
        OtherCopies.Chosen(
            url = chosen.link,
            infoHash = it.currentStreamInfoHash ?: navigationArgs.infoHash ?: chosen.file?.infoHash,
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
    val copies = OtherCopies.of(known, streams)
    val files = copies.associateWith { stream -> stream.getStreamUrl()?.let(PremiumizeFile::behind) }
    val ready = files.values.mapNotNull { it?.infoHash }.distinct().takeIf { it.isNotEmpty() }?.let { premiumizeDownloads.readyOnes(it) }
    SkipDiary.note(
        "${copies.size} of ${streams.size} streams are another copy of it (${OtherCopies.whyNot(known, streams)}), " +
            "from ${streams.groupingBy { it.addonName }.eachCount().entries.joinToString { "${it.key} ${it.value}" }}, " +
            "Premiumize has ${ready?.size ?: "an unknown number"} of these"
    )
    /** Null when that is not known. */
    fun isReady(stream: Stream): Boolean? = files[stream]?.let { file -> ready?.contains(file.infoHash) }
    val asked = copies.filter { isReady(it) != false }.sortedByDescending { isReady(it) == true }.take(MOST_ASKED)
    val downloaded = copies.filter { isReady(it) == false }.take(MOST_DOWNLOADS)
    return firstOf(
        { askInTurn(asked, wait) },
        *downloaded.map<Stream, suspend () -> FoundVideo?> { stream ->
            {
                // It is only fetched as well when nothing comes of the one that the viewer chose.
                while (wait.isComing(chosen)) delay(LOOK_AT_DOWNLOAD_EVERY_MS)
                copyOf(stream)?.let { followDownload(it, wait) }
            }
        }.toTypedArray(),
    )
}

private suspend fun PlayerRuntimeController.copyOf(stream: Stream): Copy? =
    linkOf(stream, currentSeason, currentEpisode)?.let { Copy(it.url, it.headers, it.stream) }

/** Being asked for a video that is not ready has an add-on get it, so that it can be there the next time. */
private suspend fun PlayerRuntimeController.askInTurn(streams: List<Stream>, wait: Wait): FoundVideo? {
    while (streams.isNotEmpty() && !wait.isOver()) {
        for (stream in streams) {
            val copy = copyOf(stream) ?: continue
            val isReady = copy.file != null && premiumizeDownloads.readyOnes(listOf(copy.file.infoHash))?.isNotEmpty() == true
            val found = if (isReady) {
                openable(copy, copy.file!!)
            } else {
                withTimeoutOrNull(OTHER_PATIENCE_MS) { mediaSourceFactory.askLink(copy.link, copy.headers) }?.let { FoundVideo(copy, it) }
            }
            if (found != null) return found
        }
        delay(ASK_OTHERS_EVERY_MS)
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
        it.copy(notReady = null, notReadyDownload = null, subtitleTracks = emptyList(), selectedSubtitleTrackIndex = -1, selectedAddonSubtitle = null)
    }
    val copy = video.copy
    if (copy.stream == null) releasePlayer(flushPlaybackState = false)
    forget(clip)
    video.head.keepFor(copy.link)
    linkWaitedFor = copy.link
    if (copy.stream != null) {
        switchToSourceStream(copy.stream)
        return
    }
    _uiState.update { it.clearFrameRateDetection() }
    resetLoadingOverlayForNewStream()
    preparePlaybackBeforeStart(copy.link, copy.headers, loadSavedProgress = !isFromBeginning)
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

/** Counts from when something last came in. */
private const val PATIENCE_MS = 10 * 60_000L
private const val MOST_PATIENCE_MS = 60 * 60_000L
private const val STUCK_AFTER_MS = 60_000L
private const val LOOK_AT_DOWNLOAD_EVERY_MS = 5_000L

/** Asking for one of them has the debrid service look for it, too. */
private const val MOST_ASKED = 6
private const val MOST_DOWNLOADS = 2
private const val MOST_OF_MESSAGE = 120

/** An add-on can take half a minute to answer, as it waits for the debrid service itself. What was chosen goes first. */
private const val ASK_OTHERS_AFTER_MS = 35_000L
private const val SEARCH_PATIENCE_MS = 20_000L
private const val OTHER_PATIENCE_MS = 25_000L
private const val ASK_OTHERS_EVERY_MS = 60_000L
private const val LOOK_EVERY_MS = 200L
