package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import com.nuvio.tv.core.debrid.DirectDebridPlayableResult
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.FilenameEpisodeMatcher
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.core.recap.ByteRangeSource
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Reads the words of the next episode while this one is playing. The recap it opens with is then
 * known before its first picture, and is never seen. A server can refuse that for some minutes, so it is tried again.
 */
internal suspend fun PlayerRuntimeController.readNextEpisodeAhead(showId: String) {
    delay(READ_AHEAD_AFTER_MS)
    var timesLooked = 0
    for (attempt in 1..READ_AHEAD_ATTEMPTS) {
        val known = readNextEpisode(showId)
        // The pictures behind a recap do not always tell where it ends, however often they are looked at.
        if (known == Known.ALL || known == Known.WORDS && ++timesLooked == ENOUGH_LOOKS) return
        delay(READ_AGAIN_AFTER_MS shl (attempt - 1))
    }
}

/** What is known of an episode that is yet to be opened: with [ALL] also which picture is the first one behind its recap. */
private enum class Known { NOTHING, WORDS, ALL }

private suspend fun PlayerRuntimeController.readNextEpisode(showId: String): Known {
    val next = nextEpisodeVideo?.takeIf { _uiState.value.nextEpisode?.hasAired == true } ?: return Known.NOTHING
    val season = next.season ?: return Known.NOTHING
    val episode = next.episode ?: return Known.NOTHING
    suspend fun isReady() = recapSkipRepository.isReady(showId, season, episode, contentName)
    val wasReady = isReady()
    if (wasReady && isStartOnDevice(showId, season, episode)) return Known.ALL
    val streams = streamsOf(next)
    for (stream in if (streams.same != null) listOf(streams.same) else streams.others) {
        val link = linkOf(stream, next) ?: continue
        // An add-on can take longer to find a video than the small reads would wait for it.
        val head = LinkHead.read(PlayerPlaybackNetworking.playbackHttpClient, link.url, link.headers)
        if (head == null) {
            SkipDiary.note("next episode: its link leads to no video for now")
            continue
        }
        val cards = TitleCards(RecapSkipPreferences.cardsOf(context, showId), season, episode, OpeningHabits.of(contentName).cards)
        val isRead = wasReady || recapSkipRepository.detect(
            RecapSkipEngine.Request(
                showId = showId,
                season = season,
                episode = episode,
                video = videoBehind(link, head),
                fileName = link.fileName,
                showName = contentName,
                episodeTitle = next.title,
                isPlaying = false,
                playbackFirst = PlaybackFirst(READ_AHEAD_PATIENCE_MS) { hasVideoInStore() },
                cards = cards,
                looksOf = { video, pictures -> looksOfKeyPictures(video, pictures) },
                lookThrough = { video, pictures, onLook -> lookThrough(video, pictures, onLook = onLook) },
                note = { SkipDiary.note("next episode: $it") },
            )
        ) {}
        cards.ofThisEpisode?.let { RecapSkipPreferences.rememberCard(context, showId, it) }
        if (!isRead) continue
        if (!isStartOnDevice(showId, season, episode)) storeStart(showId, season, episode, link, head)
        return if (isReady()) Known.ALL else Known.WORDS
    }
    SkipDiary.note("next episode: its words could not be read")
    return Known.NOTHING
}

/**
 * Gets the beginning of the next episode when this one is about to end. An add-on can need most of a minute to find a
 * video, and the next episode then opens without waiting for that.
 */
internal suspend fun PlayerRuntimeController.keepNextEpisodeReady(showId: String) {
    var isStartKept = false
    while (true) {
        delay(LOOK_FOR_END_EVERY_MS)
        val timeline = _playbackTimeline.value
        val next = nextEpisodeVideo
        if (next == null || _uiState.value.nextEpisode?.hasAired != true || !_uiState.value.isPlaying) continue
        if (timeline.duration <= 0L || timeline.duration - timeline.currentPosition > READY_BEFORE_END_MS) continue
        val link = streamsOf(next).same?.let { linkOf(it, next) }
        val head = link?.let { LinkHead.read(PlayerPlaybackNetworking.playbackHttpClient, it.url, it.headers) }
        val sinceMs = SystemClock.uptimeMillis()
        head?.keepFor(link.url)
        SkipDiary.note(if (head == null) "next episode: not ready to open" else "next episode: ready to open")
        if (head != null) withContext(Dispatchers.Default) {
            isStartKept = isStartKept && KeptWindows.renew(link.url, head.bytes) || keepStart(showId, next, link, head)
        }
        delay(READY_FOR_MS - (SystemClock.uptimeMillis() - sinceMs))
    }
}

/**
 * Gets what the player reads before it can show the first picture of the next episode, as a server can take seconds to
 * answer each of its requests. Returns false when some of it is missing.
 */
private suspend fun PlayerRuntimeController.keepStart(showId: String, next: Video, link: PlayableLink, head: LinkHead): Boolean {
    val season = next.season ?: return false
    val episode = next.episode ?: return false
    val startMs = playedFirstOf(showId, season, episode).first().first
    val onDevice = withContext(Dispatchers.IO) { KeptStarts(context).load(KeptStarts.nameOf(showId, season, episode), link.fileName) }
    if (onDevice != null && onDevice.startMs == startMs && onDevice.isOf(head)) {
        KeptWindows.keep(link.url, onDevice.windows)
        SkipDiary.note("next episode: taken from the device to begin at $startMs ms")
        return true
    }
    val read = ArrayList<KeptWindow>()
    try {
        return storeStart(showId, season, episode, link, head) { read.add(it) }
    } finally {
        // The next episode can be played before all of it is there.
        KeptWindows.keep(link.url, read)
    }
}

private suspend fun PlayerRuntimeController.isStartOnDevice(showId: String, season: Int, episode: Int): Boolean {
    val startMs = playedFirstOf(showId, season, episode).first().first
    return withContext(Dispatchers.IO) { KeptStarts(context).has(KeptStarts.nameOf(showId, season, episode), startMs) }
}

/**
 * Stores what the player reads of an episode before it can show the first picture, as the app can be closed until that one
 * is opened. Tells [onRead] of each piece of it. Returns false when some of it is missing.
 */
private suspend fun PlayerRuntimeController.storeStart(
    showId: String,
    season: Int,
    episode: Int,
    link: PlayableLink,
    head: LinkHead,
    onRead: ((KeptWindow) -> Unit)? = null,
): Boolean = withContext(Dispatchers.IO) {
    val played = playedFirstOf(showId, season, episode)
    val playbackFirst = PlaybackFirst(READ_AHEAD_PATIENCE_MS) { hasVideoInStore() }
    val server = videoBehind(link, head)
    val video = ByteRangeSource { start, length ->
        playbackFirst.await()
        server.read(start, length)
    }
    val stored = KeptStarts(context).store(KeptStarts.nameOf(showId, season, episode), link.fileName, head, played, video, onRead)
    SkipDiary.note(
        "next episode: ${stored.bytes / 1024} KB are there to begin at ${played.first().first} ms" +
            if (stored.isOnDevice) ", also on the device" else ""
    )
    stored.isWhole
}

/** What an episode was opened with is of no use any longer once it plays. */
internal suspend fun PlayerRuntimeController.letGoOfStart(link: String) {
    while (!hasRenderedFirstFrame) delay(LOOK_FOR_END_EVERY_MS)
    delay(LET_GO_AFTER_MS)
    KeptWindows.letGo(link)
}

/** Reads the video behind the [link], of which the [head] is there already. */
private fun videoBehind(link: PlayableLink, head: LinkHead): ByteRangeSource {
    val video = OkHttpByteRangeSource(PlayerPlaybackNetworking.playbackHttpClient, link.url, link.headers, knownAddress = { head.servedFrom })
    return ByteRangeSource { start, length ->
        if (start + length <= head.bytes.size) head.bytes.copyOfRange(start.toInt(), start.toInt() + length)
        else video.read(start, length)
    }
}

/** What the player is given to open a [stream]. */
internal class PlayableLink(val url: String, val headers: Map<String, String>, val fileName: String?, val stream: Stream)

/** Null when there is none that can be read in pieces. */
internal suspend fun PlayerRuntimeController.linkOf(stream: Stream, season: Int?, episode: Int?): PlayableLink? {
    val ready = (directDebridResolver.resolveToPlayableStream(stream, season, episode) as? DirectDebridPlayableResult.Success)?.stream
    val request = ready?.getStreamUrl()?.let {
        PlayerMediaSourceFactory.normalizePlaybackRequest(it, ready.behaviorHints?.proxyHeaders?.request)
    }
    if (request == null || !isReadableInPieces(request.url)) return null
    return PlayableLink(request.url, request.headers, ready.behaviorHints?.filename ?: streamFilenameFromUrl(request.url), ready)
}

private suspend fun PlayerRuntimeController.linkOf(stream: Stream, next: Video): PlayableLink? = linkOf(stream, next.season, next.episode)
    .also { if (it == null) SkipDiary.note("next episode: a link that cannot be read ahead") }

/** Where the next episode can be read. */
internal class NextStreams(
    /** The same release from the same source, which is what plays next. */
    val same: Stream? = null,
    /**
     * The first ones in the list, best first. Their words are also those of another release whose subtitles have the
     * same times, and that shows as soon as it is opened.
     */
    val others: List<Stream> = emptyList(),
) {
    companion object {
        /** Of the [streams] in the order in which the player looks for what plays next. */
        fun among(streams: List<Stream>, bingeGroup: String?, fileName: String?): NextStreams {
            // A mark that all of them have says something else.
            val ready = streams.withoutMarkedAsNotReady().ifEmpty { streams }
            fun List<Stream>.withFileName() = firstOrNull { FilenameEpisodeMatcher.matches(it.behaviorHints?.filename, fileName) }
            // This one plays next, also when it only lacks the mark of those that are ready. Then being asked for it has the
            // source fetch it while there is still time.
            val same = ready.filter { bingeGroup != null && it.behaviorHints?.bingeGroup == bingeGroup }.withFileName()
                ?: bingeGroup?.let { StreamAutoPlaySelector.selectBingeGroupMatch(ready, it) }
                ?: ready.withFileName()
            // These are only read, which is not worth having the source fetch one.
            val others = streams.thatLookReady().filter { it.getStreamUrl() != null || it.isDirectDebrid() }.take(MAX_OTHER_RELEASES)
            return NextStreams(same, others)
        }
    }
}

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
    val next = NextStreams.among(streams, bingeGroup, fileName)
    val ready = streams.thatLookReady()
    SkipDiary.note(
        "next episode: ${results.size} sources, ${ready.size} of ${streams.size} streams ready, " +
            "${streams.count { bingeGroup != null && it.behaviorHints?.bingeGroup == bingeGroup }} of the same group, " +
            if (next.same == null) "trying ${next.others.size} other releases"
            else "the same release is there" + if (next.same in ready) "" else ", but not marked as ready"
    )
    return next
}

private const val MAX_OTHER_RELEASES = 2
private const val READ_AHEAD_AFTER_MS = 60_000L

/** All of them are made within half an hour or so, and the time before each one is twice that before the one before it. */
private const val READ_AHEAD_ATTEMPTS = 6
private const val READ_AGAIN_AFTER_MS = 60_000L
private const val ENOUGH_LOOKS = 2
private const val READ_AHEAD_PATIENCE_MS = 60_000L

/** The player uses what [LinkHead] has kept for it for five minutes at most. */
private const val READY_FOR_MS = 270_000L
private const val READY_BEFORE_END_MS = 270_000L
private const val LOOK_FOR_END_EVERY_MS = 5_000L

private const val LET_GO_AFTER_MS = 30_000L
