package com.nuvio.tv.ui.screens.player

import android.net.Uri
import android.os.SystemClock
import com.nuvio.tv.core.recap.ByteRangeSource
import com.nuvio.tv.core.recap.MatroskaSubtitleTextReader
import com.nuvio.tv.core.recap.OkHttpByteRangeSource
import com.nuvio.tv.core.recap.SkipDiary
import com.nuvio.tv.domain.model.WatchProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Opens the video with the start of it that is on the device, if there is one. The link is asked in the meantime, and all
 * that is behind that start is read from where it leads.
 */
internal suspend fun PlayerRuntimeController.openWithKeptStart(url: String, headers: Map<String, String>) {
    if (openedLink?.first == url) return
    stopAskingLink()
    val showId = recapSkipShowId() ?: return
    val season = currentSeason ?: return
    val episode = currentEpisode ?: return
    if (!recapSkipEnabled || !isReadableInPieces(url) || linkWithoutKeptStart == url) return
    // The next episode was made ready while this one was played.
    if (PrefetchWindowStore.peekHead(Uri.parse(url)) != null) return
    val starts = KeptStarts(context)
    val name = KeptStarts.nameOf(showId, season, episode)
    val fileName = currentFilename
    val start = withContext(Dispatchers.IO) { starts.load(name, fileName) } ?: return
    if (url != currentStreamUrl) return

    SkipDiary.note("${start.windows.sumOf { it.bytes.size } / 1024} KB of it are on the device, to begin at ${start.startMs} ms")
    AwaitedAddress.ask(url)
    KeptWindows.keep(url, start.windows)
    PrefetchWindowStore.putHead(
        ParallelRangeDataSource.BootstrapCacheEntry(
            requestUri = Uri.parse(url),
            startPosition = 0L,
            resolvedUri = null,
            openLength = start.totalBytes,
            totalFileLength = start.totalBytes,
            bootstrapData = start.windows.first().bytes,
            bootstrapSize = start.windows.first().bytes.size,
            createdAtUptimeMs = SystemClock.uptimeMillis(),
        )
    )
    linkCheckJob = scope.launch {
        val askedAtMs = SystemClock.elapsedRealtime()
        var head = mediaSourceFactory.askLink(url, headers)
        for (waitMs in ASK_LINK_AGAIN_AFTER_MS) {
            if (head != null) break
            // A server that is busy can refuse to answer for a moment.
            delay(waitMs)
            head = mediaSourceFactory.askLink(url, headers)
        }
        val tookMs = SystemClock.elapsedRealtime() - askedAtMs
        if (head != null && start.isOf(head)) {
            SkipDiary.note("its link leads to that video, as it told after $tookMs ms")
            openedLink = url to head.servedFrom
            AwaitedAddress.answer(url, head.servedFrom)
        } else {
            SkipDiary.note("its link leads to ${if (head == null) "no video" else "another video"}, as it told after $tookMs ms")
            if (head != null) withContext(Dispatchers.IO) { starts.delete(name) }
            openWithoutKeptStart(url)
        }
    }
}

/** Opens the video behind the link as if there was nothing of it on the device, at the place that it has reached. */
private fun PlayerRuntimeController.openWithoutKeptStart(url: String) {
    linkWithoutKeptStart = url
    PrefetchWindowStore.removeHead(Uri.parse(url))
    KeptWindows.letGo(url)
    val positionMs = currentPlaybackPositionMs() ?: 0L
    val isPaused = userPausedManually
    val isPlayerThere = _exoPlayer != null
    if (isPlayerThere) {
        showRecoveryOverlay()
        // The player is not to see that nothing more comes from there.
        releasePlayer(flushPlaybackState = false)
    }
    AwaitedAddress.forget()
    ParallelRangeDataSource.releaseRetainedSession()
    if (!isPlayerThere) return
    if (positionMs > 0L) _uiState.update { it.copy(pendingSeekPosition = positionMs) }
    reinitializeCurrentStream(startPaused = isPaused)
}

/** To be called when the video is no longer wanted, or before it is opened anew. */
internal fun PlayerRuntimeController.stopAskingLink() {
    linkCheckJob?.cancel()
    linkCheckJob = null
    AwaitedAddress.forget()
}

/**
 * Stores what there is of an [episode] from the place on where the viewer leaves it, so that it goes on at once when they
 * come back, even if the app was closed in the meantime. What the player has loaded is used for that. The beginning of
 * the file and its [index] are there from early on, as a TV that is switched off lets no app read anything.
 */
internal class PlaceKeeper(
    val link: String,
    private val episode: String,
    private val fileName: String?,
    private val head: LinkHead,
    private val index: List<KeptWindow>,
    /** Whom to ask for what the player has not loaded. */
    private val server: () -> ByteRangeSource,
) {
    /** Stores what is going to be [played] first when they come back, see [KeptStarts.playedFrom]. */
    fun keep(starts: KeptStarts, played: List<LongRange>, loaded: ParallelRangeDataSource.LoadedVideo) {
        val placeMs = played.first().first
        scope.launch {
            loaded.use {
                if (starts.has(episode, placeMs)) return@launch
                val server = server()
                val video = ByteRangeSource { start, length ->
                    readIndex(start, length) ?: loaded.read(start, length) ?: withTimeoutOrNull(SERVER_PATIENCE_MS) { server.read(start, length) }
                }
                val stored = starts.store(episode, fileName, head, played, video)
                SkipDiary.note("the place at $placeMs ms is " + if (stored.isOnDevice) "on the device, with ${stored.bytes / 1024} KB" else "not on the device")
            }
        }
    }

    /** What is asked for can go on behind the end of the file, as nobody knows how long the index is before it is read. */
    private fun readIndex(start: Long, length: Int): ByteArray? {
        val end = minOf(start + length, head.totalBytes)
        val window = index.firstOrNull { start >= it.startPosition && end <= it.endPosition } ?: return null
        return window.bytes.copyOfRange((start - window.startPosition).toInt(), (end - window.startPosition).toInt())
    }

    private companion object {
        /** The player is closed while this goes on. */
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        const val SERVER_PATIENCE_MS = 15_000L
    }
}

/** Gets what a [PlaceKeeper] needs of the video behind the [link], once that plays. */
internal suspend fun PlayerRuntimeController.getReadyToKeepPlace(episode: String, fileName: String?, link: String, headers: Map<String, String>) {
    for (attempt in 1..GET_READY_ATTEMPTS) {
        do delay(GET_READY_AFTER_MS * attempt) while (openedLink?.first != link || !hasVideoInStore())
        val client = PlayerPlaybackNetworking.playbackHttpClient
        val head = LinkHead.read(client, openedLink?.second ?: continue, headers) ?: continue
        val server = { OkHttpByteRangeSource(client, link, headers, knownAddress = { head.servedFrom }) }
        val index = ArrayList<KeptWindow>()
        val isIndexThere = withContext(Dispatchers.IO) {
            val video = server()
            val reader = MatroskaSubtitleTextReader { start, length ->
                if (start + length <= head.bytes.size) head.bytes.copyOfRange(start.toInt(), start.toInt() + length)
                else video.read(start, length)?.also { index.add(KeptWindow(start, it)) }
            }
            reader.open() && reader.bytesToPlay(0L, 0L) != null
        }
        if (!isIndexThere) continue
        placeKeeper = PlaceKeeper(link, episode, fileName, head, index, server)
        return
    }
}

/** Has the place stored that the viewer is at, for when they leave the episode or the app. Not when it is as good as over. */
internal fun PlayerRuntimeController.keepPlace() {
    val keeper = placeKeeper?.takeIf { it.link == currentStreamUrl && !isUsingMpvEngine() } ?: return
    val positionMs = currentPlaybackPositionMs() ?: return
    if (!hasRenderedFirstFrame || positionMs >= currentPlaybackDurationMs() * WatchProgress.COMPLETED_THRESHOLD) return
    keeper.keep(KeptStarts(context), playedOnReturnTo(positionMs), ParallelRangeDataSource.holdLoaded(Uri.parse(keeper.link)) ?: return)
}

private val ASK_LINK_AGAIN_AFTER_MS = longArrayOf(1_000L, 3_000L)
private const val GET_READY_ATTEMPTS = 3
private const val GET_READY_AFTER_MS = 5_000L
