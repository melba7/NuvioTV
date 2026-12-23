package com.nuvio.tv.ui.screens.player

import android.util.Log
import com.nuvio.tv.core.debrid.DirectDebridPlayableResult
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.FilenameEpisodeMatcher
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.core.recap.OkHttpByteRangeSource
import com.nuvio.tv.core.recap.PlaybackFirst
import com.nuvio.tv.core.recap.RecapSkipEngine
import com.nuvio.tv.core.recap.RecapSkipPreferences
import com.nuvio.tv.core.recap.TitleCards
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.model.flattenInSearchOrder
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
    if (_uiState.value.nextEpisode?.hasAired != true || recapSkipRepository.isReady(showId, season, episode, contentName)) return
    for (stream in streamsOf(next)) {
        val ready = (directDebridResolver.resolveToPlayableStream(stream, season, episode) as? DirectDebridPlayableResult.Success)?.stream
        val url = ready?.getStreamUrl()
        if (url == null || !isReadableInPieces(url)) {
            Log.d(RECAP_SKIP_TAG, "next episode: a link that cannot be read ahead")
            continue
        }
        val headers = PlayerMediaSourceFactory.sanitizeHeaders(ready.behaviorHints?.proxyHeaders?.request)
        val cards = TitleCards(RecapSkipPreferences.cardsOf(context, showId), season, episode)
        val done = recapSkipRepository.detect(
            RecapSkipEngine.Request(
                showId = showId,
                season = season,
                episode = episode,
                video = OkHttpByteRangeSource(PlayerPlaybackNetworking.playbackHttpClient, url, headers),
                fileName = ready.behaviorHints?.filename ?: streamFilenameFromUrl(url),
                showName = contentName,
                isPlaying = false,
                playbackFirst = PlaybackFirst(READ_AHEAD_PATIENCE_MS) { hasVideoInStore() },
                cards = cards,
                looksOf = ::looksOfKeyPictures,
                note = { Log.d(RECAP_SKIP_TAG, "next episode: $it") },
            )
        ) {}
        cards.ofThisEpisode?.let { RecapSkipPreferences.rememberCard(context, showId, it) }
        if (done) return
    }
}

/**
 * Where to read the [next] episode from, best first. The same release from the same source is what
 * plays next. When there is none, the first ones in the list have to do: their words are also those
 * of another release whose subtitles have the same times, and that shows as soon as it is opened.
 */
private suspend fun PlayerRuntimeController.streamsOf(next: Video): List<Stream> {
    val type = contentType ?: return emptyList()
    val nextEpisode = next.episode ?: return emptyList()
    val bingeGroup = currentStreamBingeGroup?.takeIf { it.isNotBlank() }
    val fileName = currentEpisode?.let {
        FilenameEpisodeMatcher.buildNextFilename(
            filename = currentFilename.orEmpty(),
            currentSeason = currentSeason,
            currentEpisode = it,
            nextSeason = next.season,
            nextEpisode = nextEpisode,
        )
    }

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

    val streams = StreamAutoPlaySelector.orderAddonStreams(results, emptyList(), firstAddonName = currentAddonName)
        .flattenInSearchOrder()
        .filter { !it.isExternal() && !it.isUsenet() }
    val sameGroup = if (bingeGroup != null) streams.filter { it.behaviorHints?.bingeGroup == bingeGroup } else emptyList()
    fun List<Stream>.withFileName() = firstOrNull { FilenameEpisodeMatcher.matches(it.behaviorHints?.filename, fileName) }
    val same = sameGroup.withFileName()
        ?: bingeGroup?.let { StreamAutoPlaySelector.selectBingeGroupMatch(streams, it) }
        ?: streams.withFileName()
    val others = streams.filter { it.getStreamUrl() != null || it.isDirectDebrid() }
        .filterNot { NOT_READY.containsMatchIn("${it.name} ${it.title} ${it.description}") }
        .take(MAX_OTHER_RELEASES)
    Log.d(
        RECAP_SKIP_TAG,
        "next episode: ${results.size} sources, ${streams.size} streams, ${sameGroup.size} of the same group, " +
            if (same != null) "the same release is there" else "trying ${others.size} other releases"
    )
    return if (same != null) listOf(same) else others
}

/** How add-ons mark a stream that would first have to be fetched for the viewer. */
private val NOT_READY = Regex("uncached|download|\u23F3|\u2B07", RegexOption.IGNORE_CASE)
private const val MAX_OTHER_RELEASES = 2
private const val READ_AHEAD_AFTER_MS = 60_000L
private const val READ_AHEAD_PATIENCE_MS = 60_000L
