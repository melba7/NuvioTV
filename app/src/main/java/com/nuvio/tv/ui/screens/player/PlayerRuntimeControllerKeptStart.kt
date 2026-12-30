package com.nuvio.tv.ui.screens.player

import android.net.Uri
import android.os.SystemClock
import com.nuvio.tv.core.recap.SkipDiary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

private val ASK_LINK_AGAIN_AFTER_MS = longArrayOf(1_000L, 3_000L)
