package com.nuvio.tv.ui.screens.player

import android.util.Log
import com.nuvio.tv.core.debrid.DirectDebridPlayableResult
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.FilenameEpisodeMatcher
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.core.recap.OkHttpByteRangeSource
import com.nuvio.tv.core.recap.PlaybackFirst
import com.nuvio.tv.core.recap.RecapSkipEngine
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.model.scraperIdFromPluginBingeGroup
import kotlinx.coroutines.delay

/**
 * Reads the words of the next episode while this one is playing. The recap it opens with is then
 * known before its first picture, and is never seen.
 */
internal suspend fun PlayerRuntimeController.readNextEpisodeAhead(showId: String) {
    delay(READ_AHEAD_AFTER_MS)
    val next = nextEpisodeVideo ?: return
    val season = next.season ?: return
    val episode = next.episode ?: return
    if (_uiState.value.nextEpisode?.hasAired != true || recapSkipRepository.hasRead(showId, season, episode)) return
    val stream = sameReleaseOf(next)
    val url = stream?.getStreamUrl()
    if (url == null || !isReadableInPieces(url)) {
        Log.d(RECAP_SKIP_TAG, "next episode: not to be had from the same release")
        return
    }
    val headers = PlayerMediaSourceFactory.sanitizeHeaders(stream.behaviorHints?.proxyHeaders?.request)
    recapSkipRepository.detect(
        RecapSkipEngine.Request(
            showId = showId,
            season = season,
            episode = episode,
            video = OkHttpByteRangeSource(PlayerPlaybackNetworking.playbackHttpClient, url, headers),
            fileName = stream.behaviorHints?.filename,
            isPlaying = false,
            playbackFirst = PlaybackFirst(READ_AHEAD_PATIENCE_MS) { hasVideoInStore() },
            note = { Log.d(RECAP_SKIP_TAG, "next episode: $it") },
        )
    ) {}
}

/** The [next] episode as the same release from the same source, ready to be played, or null. */
private suspend fun PlayerRuntimeController.sameReleaseOf(next: Video): Stream? {
    val type = contentType ?: return null
    val bingeGroup = currentStreamBingeGroup?.takeIf { it.isNotBlank() }
    val fileName = FilenameEpisodeMatcher.buildNextFilename(
        filename = currentFilename.orEmpty(),
        currentSeason = currentSeason,
        currentEpisode = currentEpisode ?: return null,
        nextSeason = next.season,
        nextEpisode = next.episode ?: return null,
    )
    if (bingeGroup == null && fileName == null) return null

    // The same search as the one made when the next episode is played, which then uses its results.
    val continuingPlugin = scraperIdFromPluginBingeGroup(bingeGroup) != null
    var results = emptyList<AddonStreams>()
    streamRepository.getStreamsFromAllAddons(
        type = type,
        videoId = next.id,
        season = next.season,
        episode = next.episode,
        priorityBingeGroup = currentStreamBingeGroup,
        preferredPluginOnly = continuingPlugin,
        continuePluginOnly = continuingPlugin,
        contentId = contentId,
    ).collect { if (it is NetworkResult.Success) results = it.data }

    val streams = results.flatMap { it.streams }.filter { !it.isExternal() && !it.isUsenet() }
    val sameGroup = if (bingeGroup != null) streams.filter { it.behaviorHints?.bingeGroup == bingeGroup } else emptyList()
    fun List<Stream>.withFileName() = firstOrNull { FilenameEpisodeMatcher.matches(it.behaviorHints?.filename, fileName) }
    val same = sameGroup.withFileName()
        ?: bingeGroup?.let { StreamAutoPlaySelector.selectBingeGroupMatch(streams, it) }
        ?: streams.withFileName()
        ?: return null
    return (directDebridResolver.resolveToPlayableStream(same, next.season, next.episode) as? DirectDebridPlayableResult.Success)
        ?.stream
}

private const val READ_AHEAD_AFTER_MS = 60_000L
private const val READ_AHEAD_PATIENCE_MS = 60_000L
