package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.debrid.DirectDebridPlayableResult
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.FilenameEpisodeMatcher
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.core.recap.OkHttpByteRangeSource
import com.nuvio.tv.core.recap.OpeningHabits
import com.nuvio.tv.core.recap.PlaybackFirst
import com.nuvio.tv.core.recap.RecapSkipEngine
import com.nuvio.tv.core.recap.RecapSkipPreferences
import com.nuvio.tv.core.recap.SkipDiary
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
    val streams = streamsOf(next)
    for (stream in if (streams.same != null) listOf(streams.same) else streams.others) {
        val link = linkOf(stream, next) ?: continue
        val cards = TitleCards(RecapSkipPreferences.cardsOf(context, showId), season, episode, OpeningHabits.of(contentName).cards)
        val done = recapSkipRepository.detect(
            RecapSkipEngine.Request(
                showId = showId,
                season = season,
                episode = episode,
                video = OkHttpByteRangeSource(PlayerPlaybackNetworking.playbackHttpClient, link.url, link.headers),
                fileName = link.fileName,
                showName = contentName,
                isPlaying = false,
                playbackFirst = PlaybackFirst(READ_AHEAD_PATIENCE_MS) { hasVideoInStore() },
                cards = cards,
                looksOf = { video, pictures -> looksOfKeyPictures(video, pictures) },
                lookThrough = { video, pictures, onLook -> lookThrough(video, pictures, onLook = onLook) },
                note = { SkipDiary.note("next episode: $it") },
            )
        ) {}
        cards.ofThisEpisode?.let { RecapSkipPreferences.rememberCard(context, showId, it) }
        if (done) return
    }
}

/**
 * Gets the beginning of the next episode when this one is about to end. An add-on can need most of a minute to find a
 * video, and the next episode then opens without waiting for that.
 */
internal suspend fun PlayerRuntimeController.keepNextEpisodeReady() {
    while (true) {
        delay(LOOK_FOR_END_EVERY_MS)
        val timeline = _playbackTimeline.value
        val next = nextEpisodeVideo
        if (next == null || _uiState.value.nextEpisode?.hasAired != true || !_uiState.value.isPlaying) continue
        if (timeline.duration <= 0L || timeline.duration - timeline.currentPosition > READY_BEFORE_END_MS) continue
        val link = streamsOf(next).same?.let { linkOf(it, next) }
        val head = link?.let { LinkHead.read(PlayerPlaybackNetworking.playbackHttpClient, it.url, it.headers) }
        head?.keepFor(link.url)
        SkipDiary.note(if (head == null) "next episode: not ready to open" else "next episode: ready to open")
        delay(READY_FOR_MS)
    }
}

/** What the player is given to open a stream. */
private class PlayableLink(val url: String, val headers: Map<String, String>, val fileName: String?)

private suspend fun PlayerRuntimeController.linkOf(stream: Stream, next: Video): PlayableLink? {
    val ready = (directDebridResolver.resolveToPlayableStream(stream, next.season, next.episode) as? DirectDebridPlayableResult.Success)?.stream
    val request = ready?.getStreamUrl()?.let {
        PlayerMediaSourceFactory.normalizePlaybackRequest(it, ready.behaviorHints?.proxyHeaders?.request)
    }
    if (request == null || !isReadableInPieces(request.url)) {
        SkipDiary.note("next episode: a link that cannot be read ahead")
        return null
    }
    return PlayableLink(request.url, request.headers, ready.behaviorHints?.filename ?: streamFilenameFromUrl(request.url))
}

/** Where the next episode can be read. */
private class NextStreams(
    /** The same release from the same source, which is what plays next. */
    val same: Stream? = null,
    /**
     * The first ones in the list, best first. Their words are also those of another release whose subtitles have the
     * same times, and that shows as soon as it is opened.
     */
    val others: List<Stream> = emptyList(),
)

private suspend fun PlayerRuntimeController.streamsOf(next: Video): NextStreams {
    val type = contentType ?: return NextStreams()
    val nextEpisode = next.episode ?: return NextStreams()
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
    // Opening one that the source would first have to fetch makes it do so. A mark that all of them have says something else.
    val unmarked = streams.filterNot { NOT_READY.containsMatchIn("${it.name} ${it.title} ${it.description}") }
    val ready = unmarked.ifEmpty { streams }
    val sameGroup = if (bingeGroup != null) ready.filter { it.behaviorHints?.bingeGroup == bingeGroup } else emptyList()
    fun List<Stream>.withFileName() = firstOrNull { FilenameEpisodeMatcher.matches(it.behaviorHints?.filename, fileName) }
    val same = sameGroup.withFileName()
        ?: bingeGroup?.let { StreamAutoPlaySelector.selectBingeGroupMatch(ready, it) }
        ?: ready.withFileName()
    val others = unmarked.filter { it.getStreamUrl() != null || it.isDirectDebrid() }.take(MAX_OTHER_RELEASES)
    SkipDiary.note(
        "next episode: ${results.size} sources, ${unmarked.size} of ${streams.size} streams ready, ${sameGroup.size} of the same group, " +
            if (same != null) "the same release is there" else "trying ${others.size} other releases"
    )
    return NextStreams(same, others)
}

/** How add-ons mark a stream that would first have to be fetched for the viewer. */
private val NOT_READY = Regex("uncached|download|\u23F3|\u2B07", RegexOption.IGNORE_CASE)
private const val MAX_OTHER_RELEASES = 2
private const val READ_AHEAD_AFTER_MS = 60_000L
private const val READ_AHEAD_PATIENCE_MS = 60_000L

/** The player uses what [LinkHead] has kept for it for five minutes at most. */
private const val READY_FOR_MS = 270_000L
private const val READY_BEFORE_END_MS = 270_000L
private const val LOOK_FOR_END_EVERY_MS = 5_000L
