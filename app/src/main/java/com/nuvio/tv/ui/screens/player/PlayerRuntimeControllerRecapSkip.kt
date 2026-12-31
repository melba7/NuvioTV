package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import android.util.Base64
import androidx.media3.common.Player
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.extractor.ExtractorsFactory
import com.nuvio.tv.core.recap.ByteRangeSource
import com.nuvio.tv.core.recap.HardCuts
import com.nuvio.tv.core.recap.MatroskaSubtitleTextReader
import com.nuvio.tv.core.recap.OkHttpByteRangeSource
import com.nuvio.tv.core.recap.OpeningHabits
import com.nuvio.tv.core.recap.PartPlanner
import com.nuvio.tv.core.recap.PlannedPart
import com.nuvio.tv.core.recap.PlaybackFirst
import com.nuvio.tv.core.recap.PreviewSigns
import com.nuvio.tv.core.recap.RecapSegment
import com.nuvio.tv.core.recap.RecapSegmentKind
import com.nuvio.tv.core.recap.RecapShowFormat
import com.nuvio.tv.core.recap.RecapSkipEngine
import com.nuvio.tv.core.recap.RecapSkipPreferences
import com.nuvio.tv.core.recap.RecapVideoMark
import com.nuvio.tv.core.recap.Reunion
import com.nuvio.tv.core.recap.SeasonOpening
import com.nuvio.tv.core.recap.SeenEdges
import com.nuvio.tv.core.recap.SkipDiary
import com.nuvio.tv.core.recap.TitleCards
import com.nuvio.tv.core.recap.VideoPictureLog
import com.nuvio.tv.core.recap.VideoPictureReport
import com.nuvio.tv.core.recap.ViewerMoves
import com.nuvio.tv.core.recap.ViewerWord
import com.nuvio.tv.core.recap.overlaps
import com.nuvio.tv.data.repository.SkipInterval
import com.nuvio.tv.data.repository.segmentCategory
import com.nuvio.tv.ui.screens.player.autosync.EmbeddedSubtitleTimelineLoader
import com.nuvio.tv.ui.screens.settings.MemoryBudget
import java.net.URI
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Marks skip intervals that were found from subtitle text rather than a database or chapters. */
internal const val RECAP_SKIP_PROVIDER = "subtitles"

internal const val SKIP_TYPE_PREVIEW = "preview"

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
        contentType.equals("movie", ignoreCase = true) || !isShowWithRecapsAndPreviews(showId) ||
        // What plays is only a clip that asks to wait for the episode.
        _uiState.value.notReady != null
    ) {
        stopRecapSkipDetection()
        return
    }
    val episodeKey = "$showId:$season:$episode"
    val key = "$episodeKey|$url"
    if (key == recapSkipKey) return
    stopRecapSkipDetection()
    recapSkipKey = key
    if (picturesOf != url) {
        // Until this video is opened, the pictures are those of the one that was played before it.
        videoPictureLog = VideoPictureLog()
        pictureWatch.forget()
    }

    val headers = currentHeaders.toMap()
    val readable = isReadableInPieces(url)
    val episodeName = "S${season}E$episode"
    val parts = RecapParts(showId, episodeKey)
    recapParts = parts
    SkipDiary.open(context)
    val fileName = currentFilename
    val showName = contentName
    val episodeTitle = currentEpisodeTitle
    SkipDiary.note(
        "$showId $episodeName is opened" + (if (Reunion.isNamedIn(episodeTitle)) ", a reunion" else "") +
            if (readable) "" else ", cannot be read in pieces"
    )
    // What the search looks at tells of the card as well as what the player loads.
    val habits = OpeningHabits.of(showName)
    val cards = TitleCards(RecapSkipPreferences.cardsOf(context, showId), season, episode, habits.cards)
    recapSkipJob = scope.launch {
        launch { withoutDisturbing { watchPictures(key) } }
        launch { withoutDisturbing { reportPictures(season, episode, parts) } }
        launch { withoutDisturbing { noteSlowOpening() } }
        launch { withoutDisturbing { notePlayback("$showId $episodeName") } }
        launch { withoutDisturbing { planParts(showId, season, episode, fileName, parts, cards, habits.isCareful) } }
        launch { withoutDisturbing { followParts(parts) } }
        launch { withoutDisturbing { followViewer(season, episode, showName, parts) } }
        launch { withoutDisturbing { keepNextEpisodeReady(showId) } }
        launch { withoutDisturbing { letGoOfStart(url) } }
        if (readable) launch { withoutDisturbing { getReadyToKeepPlace(KeptStarts.nameOf(showId, season, episode), fileName, url, headers) } }
        withoutDisturbing {
            parts.trust = RecapSkipPreferences.trustIn(context, showId)
            parts.word = recapSkipRepository.wordAbout(showId, season, episode)
            parts.canHaveRecap = recapSkipRepository.canOpenWithRecap(showId, season, episode, showName)
            if (!parts.canHaveRecap) SkipDiary.note("no recap is expected here, so the start does not wait for one")
            for (attempt in 1..MAX_ATTEMPTS) {
                val request = RecapSkipEngine.Request(
                    showId = showId,
                    season = season,
                    episode = episode,
                    video = if (readable) videoToSearch(url, headers) else null,
                    fileName = fileName,
                    showName = showName,
                    episodeTitle = episodeTitle,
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
                    isOnScreen = { hasRenderedFirstFrame },
                    shownTrackNumber = { shownSubtitleTrackNumber() },
                    playbackFirst = PlaybackFirst { hasVideoInStore() },
                    isAwaited = parts.canHaveRecap,
                    onKeyPictures = { parts.keyPictures = it },
                    onIndex = { indexOfVideo = url to it },
                    onReadingBeginning = { parts.isBeginningRead = true },
                    onLikelyEnd = { parts.likelyEndMs = it },
                    onKnownForLength = { lengthMs, known -> parts.knownForLength = lengthMs to known },
                    cards = cards,
                    looksOf = { video, pictures -> looksOfKeyPictures(video, pictures) { hasRenderedFirstFrame && !isStartHeld } },
                    lookThrough = { video, pictures, onLook -> lookThrough(video, pictures, { hasRenderedFirstFrame && !isStartHeld }, onLook) },
                    note = SkipDiary::note,
                )
                val done = recapSkipRepository.detect(request) { update ->
                    withContext(Dispatchers.Main.immediate) {
                        if (recapSkipKey != key) return@withContext
                        SkipDiary.note(
                            "segments=${update.segments.size} source=${update.source} " +
                                "complete=${update.complete} earlier=${update.earlierEpisodes} " +
                                update.segments.joinToString(" ") { it.forLog() }
                        )
                        parts.found = update.segments
                        parts.lineCount = if (update.complete) update.text.lineCount else 0
                        parts.canMissRecap = update.canMissRecap
                        parts.isCardAwaited = update.isCardAwaited
                        parts.cardSeenMs = update.cardSeenMs
                        parts.isLookingCloser = update.isLookingCloser
                        seamlessCuts.isLooking = true
                        parts.seenBefore = update.seenBefore
                        parts.previewEndingAt = update.previewEndingAt
                        parts.isWithoutWords = update.source == RecapSkipEngine.TextSource.NONE
                        parts.changed.trySend(Unit)
                    }
                }
                if (done) break
                // The first words can have told already how the episode opens.
                if (parts.previewEndingAt == null) parts.canMissRecap = !request.needsAnnouncement
                parts.isWithoutWords = true
                parts.isCardAwaited = false
                parts.isLookingCloser = false
                parts.changed.trySend(Unit)
                SkipDiary.note("$episodeName has no subtitles to go by, attempt $attempt")
                // A link can need a moment before it plays the episode and not a clip saying so. If
                // it did not even play that yet, it is worth another try as soon as it does.
                val wasOnScreen = hasRenderedFirstFrame
                withTimeoutOrNull(RETRY_AFTER_MS * attempt) {
                    while (wasOnScreen || !hasRenderedFirstFrame) delay(LOOK_EVERY_MS)
                }
            }
            readNextEpisodeAhead(showId)
        }
    }
}

/** The video that the player opens by this link. What the player has got of it already is not asked of the server again. */
internal fun PlayerRuntimeController.videoToSearch(url: String, headers: Map<String, String>): ByteRangeSource {
    val server = OkHttpByteRangeSource(
        PlayerPlaybackNetworking.playbackHttpClient, url, headers,
        knownAddress = { openedLink?.takeIf { it.first == url }?.second },
        isBeingOpened = { isWaitingForLink(url) },
        isServerSlow = { AnswerTimes.averageMs(url) >= SLOW_ANSWER_MS },
    )
    return object : ByteRangeSource {
        override fun isSlowToAnswer(): Boolean = server.isSlowToAnswer()

        override suspend fun read(start: Long, length: Int): ByteArray? = KeptWindows.read(url, start, length) ?: run {
            awaitLink(url)
            KeptWindows.read(url, start, length) ?: server.read(start, length)
        }
    }
}

/** Tells the diary every few minutes how playback goes, and in the end where the viewer left the [episode]. */
private suspend fun PlayerRuntimeController.notePlayback(episode: String) {
    var last = "before its first picture"
    var playedMs = 0L
    val waits = PlaybackWaits { tookMs -> SkipDiary.note("the video stopped by itself for $tookMs ms, at ${currentPlaybackPositionMs()} ms") }
    var heard: Player? = null
    try {
        while (true) {
            delay(ASK_PLAYBACK_EVERY_MS)
            if (!hasRenderedFirstFrame) continue
            val player = _exoPlayer
            if (player !== heard) {
                heard?.removeListener(waits)
                player?.addListener(waits)
                heard = player
            }
            last = describePlayback(waits) ?: continue
            if (_uiState.value.isPlaying) playedMs += ASK_PLAYBACK_EVERY_MS
            if (playedMs < NOTE_PLAYBACK_EVERY_MS) continue
            playedMs = 0L
            SkipDiary.note("playing $last")
        }
    } finally {
        heard?.removeListener(waits)
        SkipDiary.note("$episode was left $last")
    }
}

/** Null when the player is gone already. */
private fun PlayerRuntimeController.describePlayback(waits: PlaybackWaits): String? {
    val positionMs = currentPlaybackPositionMs() ?: return null
    val memory = Runtime.getRuntime()
    val usedMb = (memory.totalMemory() - memory.freeMemory()) / 1024 / 1024
    return "at $positionMs of ${currentPlaybackDurationMs()} ms, " +
        "$usedMb of ${memory.maxMemory() / 1024 / 1024} MB in use, " +
        "${_exoPlayer?.videoDecoderCounters?.droppedBufferCount ?: 0} pictures dropped, $waits"
}

/** Tells the diary when the viewer gets to see the episode, and what kind of video it is. */
private fun PlayerRuntimeController.noteFirstPicture(parts: RecapParts) {
    if (parts.isShown) return
    parts.isShown = true
    recapEpisodeShown = parts.episodeKey
    val video = _exoPlayer?.videoFormat
    SkipDiary.note(
        "the first picture is shown after ${SystemClock.elapsedRealtime() - parts.openedAtMs} ms, at ${currentPlaybackPositionMs()} ms, " +
            "${video?.width}x${video?.height} ${video?.sampleMimeType}, ${video?.frameRate} pictures a second"
    )
}

/** Tells the diary when a part plays all the same, for an evening on which something was not skipped. */
private fun PlayerRuntimeController.notePlayedPart(parts: RecapParts, positionMs: Long) {
    val part = parts.planned.at(positionMs)
    if (part == null) parts.isPlayedPartNoted = false
    if (part == null || !_uiState.value.isPlaying) {
        parts.inPartSinceMs = null
        return
    }
    val nowMs = SystemClock.elapsedRealtime()
    val sinceMs = parts.inPartSinceMs ?: nowMs.also { parts.inPartSinceMs = it }
    if (parts.isPlayedPartNoted || nowMs - sinceMs < PART_PLAYS_AFTER_MS) return
    parts.isPlayedPartNoted = true
    SkipDiary.note(
        "the ${part.kind} ${part.startMs}-${part.endMs} ms is played, at $positionMs ms" +
            if (subtitleSkipGate.isWanted) ", as the viewer went back into it" else ""
    )
}

/** Tells the diary what was waited for when a video takes long to open, without any addresses. */
private suspend fun PlayerRuntimeController.noteSlowOpening() {
    val startedAtMs = SystemClock.elapsedRealtime()
    while (!hasRenderedFirstFrame) delay(LOOK_EVERY_MS)
    val tookMs = SystemClock.elapsedRealtime() - startedAtMs
    if (tookMs < SLOW_OPENING_MS) return
    SkipDiary.note("opening the video took $tookMs ms")
    for (event in PlaybackConnectionEvents.recentEvents()) {
        val requestMs = Regex(" total=(\\d+)ms").find(event)?.run { groupValues[1].toLong() }
        if (requestMs != null && requestMs < SLOW_REQUEST_MS && " outcome=ok " in event) continue
        SkipDiary.note(event.replace(Regex("host=\\S*|err=.*"), "").trim())
    }
}

/** Has the pictures looked at for as long as parts are searched for in this episode. */
private suspend fun PlayerRuntimeController.watchPictures(key: String) {
    pictureWatch.mayDecode = { hasRenderedFirstFrame && (!isStartHeld || recapParts?.awaitsEnd == true) }
    // Until the words are known, a preview can be anywhere.
    pictureWatch.closely = emptyList()
    pictureWatch.atSigns = emptyList()
    pictureWatch.forSigns = listOf(0L..Long.MAX_VALUE)
    pictureWatch.searched = emptyList()
    pictureWatch.isWanted = true
    try {
        awaitCancellation()
    } finally {
        if (recapSkipKey == null || recapSkipKey == key) pictureWatch.isWanted = false
    }
}

/** Runs a piece of this feature so that it can never stop playback, not even when memory runs short. */
private suspend fun withoutDisturbing(block: suspend () -> Unit) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        SkipDiary.note("Stopped: ${error.javaClass.simpleName}")
    }
}

/** What is known about the parts to skip in the episode being played. Only used on the main thread. */
internal class RecapParts(
    val showId: String,
    val episodeKey: String,
) {
    val openedAtMs = SystemClock.elapsedRealtime()

    /** True once the loading screen has gone away. */
    var isShown = false

    /** Since when one of the parts has been playing. */
    var inPartSinceMs: Long? = null

    /** True once the diary has that. */
    var isPlayedPartNoted = false

    /** As the words have it. */
    var found: List<RecapSegment> = emptyList()

    /** The number of lines in those words, once all of them have been read. */
    var lineCount = 0

    /** What the viewer has told with the remote about this episode, today or before. */
    var word = ViewerWord()

    /** How well the words tell the previews of the show, see [RecapSkipPreferences.trustIn]. */
    var trust = 0

    /** What the viewer has come back for, so that it is not to be skipped the next time. */
    var insistedOn: PlannedPart? = null

    /** False when no recap is to be expected in this episode, so that nobody has to wait for one. */
    var canHaveRecap = true

    /** True when there can be a recap although none was found, see [RecapSkipEngine.Update]. */
    var canMissRecap = false

    /** True while the title card is looked for, see [RecapSkipEngine.Update]. */
    var isCardAwaited = false

    /** Where that has been seen, before it is known where it ends. */
    var cardSeenMs: Long? = null

    /** True while that takes longer, as no key picture may show it. */
    var isLookingCloser = false

    /** True as long as the parts are [planned] without what that will tell. */
    var isPlannedWithoutCard = false

    /** What the pictures showed when this video was played before. */
    var seenBefore: SeenEdges? = null

    /** What was found in another file of the episode, and how long that one is. */
    @Volatile
    var knownForLength: Pair<Long, RecapSkipEngine.Update>? = null

    /** Where the viewer had stopped the last time, if this is not the first time. */
    var stoppedAtMs = 0L

    /** Set while the episode is opened behind a part that is only known from that other file. */
    var guessedStart: GuessedStart? = null

    /** Where to go once the video plays, after a wrong guess. */
    var goBackToMs: Long? = null

    /** Until when the loading screen may stay in front of a running video, see [isPictureToHide]. */
    var coveredUntilMs = 0L

    /** True when there are no words to go by, or none so far, and the pictures alone tell what they can. */
    var isWithoutWords = false

    /** True once the words have told whether the episode opens with a recap, or when there are none to tell. */
    var isOpeningKnown = false

    /** True once the words are being read that tell it. */
    @Volatile
    var isBeginningRead = false

    /** Where the recap most likely ends, before the words have told anything. */
    @Volatile
    var likelyEndMs: Long? = null

    /** True while playback waits for that, see [startOnceOpeningIsKnown]. */
    var holdsStart = false

    /** True while it waits for the pictures to show where the recap ends, see [goBehindRecap]. */
    var awaitsEnd = false

    /** True as long as the picture on screen is one of before a jump that was made in the meantime. */
    var isPictureOld = false

    /** Looks for a preview before a black screen that none of the ones [found] ends in. */
    var previewEndingAt: ((blackMs: Long) -> RecapSegment?)? = null

    /** All parts, with the edges the pictures show where those have been loaded. */
    var known: List<PlannedPart> = emptyList()

    /** Those that are skipped. */
    var planned: List<PlannedPart> = emptyList()

    /** True when a picture has shown where the recap ends, which nothing else knows better. */
    var isEndOfRecapSeen = false

    /** True when the pictures have told all they can about that. */
    var isEndOfRecapSettled = false
    var keyPictures: List<MatroskaSubtitleTextReader.KeyPicture> = emptyList()

    /** Told when the words have more to say, so that it is acted on at once. */
    val changed = Channel<Unit>(Channel.CONFLATED)

    /** The parts [found], those that the viewer has made sure of as certain ones. */
    fun confirmed(): List<RecapSegment> = word.confirm(found, all = trust >= TRUSTED)

    /** Where the recap ends, as well as that is known by now. */
    val endOfRecapMs: Long? get() = planned.firstOrNull { it.kind == RecapSegmentKind.RECAP }?.endMs

    /** The recap to skip, when the episode is at a place in it or right behind it. */
    fun recapAt(positionMs: Long): PlannedPart? =
        planned.firstOrNull { it.kind == RecapSegmentKind.RECAP && positionMs in it.startMs..it.endMs + WORTH_SKIPPING_MS }

    /** Leaves out what the viewer wants to see, and what the words alone have, when those were wrong before. */
    fun toSkip(parts: List<PlannedPart>): List<PlannedPart> = parts.filter { part ->
        !word.isWanted(part) && insistedOn?.overlaps(part) != true &&
            (part.kind == RecapSegmentKind.RECAP || part.isSeen || trust > -TRUSTED)
    }

    private companion object {
        /** The viewer has to agree or disagree twice, as they can have another reason once. */
        const val TRUSTED = 2
    }
}

/**
 * Works out the edges of the parts as their pictures are loaded, and has the player leave the parts
 * out that it can.
 */
private suspend fun PlayerRuntimeController.planParts(
    showId: String,
    season: Int,
    episode: Int,
    fileName: String?,
    parts: RecapParts,
    cards: TitleCards,
    isCareful: Boolean,
) {
    val previewsEndInBlack = RecapSkipPreferences.previewsEndInBlack(context, showId)
    val signs = PreviewSigns(RecapSkipPreferences.signsOf(context, showId), SkipDiary::note)
    var keptSigns = signs.learned
    var keptCard = cards.ofThisEpisode
    fun plannerWith(seenBefore: SeenEdges?) =
        PartPlanner(previewsEndInBlack, seenBefore, signs, cards, isCareful, SeasonOpening.OVER_MS, SkipDiary::note)
    var planner = plannerWith(seenBefore = null)
    var seenBefore: SeenEdges? = null
    var keptCount = 0
    var plannedWith: List<Any?> = emptyList()
    while (true) {
        withTimeoutOrNull(if (parts.holdsStart) PLAN_SOON_MS else PLAN_EVERY_MS) { parts.changed.receive() }
        // Without any words, the pictures still tell of a title card, and of the previews that begin with a sign.
        val search = parts.previewEndingAt ?: if (parts.isWithoutWords) NO_WORDS else continue
        seamlessCuts.isLooking = true
        if (parts.seenBefore !== seenBefore) {
            seenBefore = parts.seenBefore
            planner = plannerWith(seenBefore)
            keptCount = planner.seenCount
        }
        val found = parts.confirmed()
        val log = videoPictureLog
        pictureWatch.lookFor(planner, found)
        val looks = pictureWatch.looks.takeIf { pictureWatch.isLooking }
        val canMissRecap = parts.canMissRecap
        val isCardAwaited = parts.isCardAwaited
        val cardSeenMs = parts.cardSeenMs
        val basis = listOf(planner, found, search, log, log.size, looks, looks?.count, canMissRecap, cardSeenMs, parts.word, parts.trust, parts.insistedOn)
        if (basis != plannedWith) {
            plannedWith = basis
            val positionMs = currentPlaybackPositionMs() ?: 0L
            parts.known = withContext(Dispatchers.Default) { planner.plan(found, search, log, positionMs, looks, canMissRecap, cardSeenMs) }
            // A sign that has just been found has to be looked at closely before the player gets there.
            pictureWatch.lookFor(planner, found)
            parts.isEndOfRecapSeen = planner.seen.behindCardMs != null
            parts.isEndOfRecapSettled = planner.isEndSettled(found, looks, parts.keyPictures)
            showPlan(parts, parts.toSkip(parts.known))
            RecapSkipPreferences.noteEndsInBlack(context, showId, planner.seenToEndInBlack)
            if (signs.learned != keptSigns) {
                keptSigns = signs.learned
                RecapSkipPreferences.rememberSigns(context, showId, keptSigns)
            }
            val video = RecapVideoMark(_playbackTimeline.value.duration, RecapVideoMark.hashOf(fileName))
            if (planner.seenCount > keptCount && video.lengthMs > 0L) {
                keptCount = planner.seenCount
                recapSkipRepository.saveSeen(showId, season, episode, video, planner.seen)
            }
        }
        // The search for it can learn it as well.
        val card = cards.ofThisEpisode
        if (card != null && card !== keptCard) RecapSkipPreferences.rememberCard(context, showId, card)
        keptCard = card
        parts.isPlannedWithoutCard = isCardAwaited
        // The card can still tell of a recap that the words do not show.
        if (!isCardAwaited || parts.planned.any { it.kind == RecapSegmentKind.RECAP }) parts.isOpeningKnown = true
        seamlessCuts.expected = parts.planned.map { SeamlessCut(it.startMs * 1_000L, it.endMs * 1_000L) }
        val cuts = if (canLeavePartsOut) parts.planned.mapNotNull { it.toCut() } else emptyList()
        if (cuts != seamlessCuts.planned) seamlessCuts.planned = cuts
    }
}

/** Has the pictures looked at that the [planner] still has to see for the [parts], and to find other previews. */
private fun PictureWatch.lookFor(planner: PartPlanner, parts: List<RecapSegment>) {
    val stretches = planner.stretchesToSee(parts)
    if (stretches != closely) closely = stretches
    atSigns = planner.stretchesAtSigns
    val signs = planner.stretchesForSigns(parts)
    if (signs != forSigns) forSigns = signs
    searched = planner.stretchesToSearch
}

private fun PlayerRuntimeController.showPlan(parts: RecapParts, planned: List<PlannedPart>) {
    if (planned == parts.planned) return
    for (part in planned) if (part !in parts.planned) {
        SkipDiary.note(
            "part: ${part.kind} ${clock(part.startMs)}-${clock(part.endMs)}, ${part.startMs}-${part.endMs} ms, " +
                (if (part.endsInBlack) "black behind it" else "by its words") + if (part.canBeLeftOut) ", can be left out" else ""
        )
    }
    parts.planned = planned
    subtitleSkipIntervals = planned.map { it.toSkipInterval() }
    recomputeMergedSkipIntervals()
}

private fun PlannedPart.toCut(): SeamlessCut? =
    if (canBeLeftOut && startMs > 0L) SeamlessCut(startMs * 1_000L, endMs * 1_000L) else null

/** Follows playback closely, and jumps over the parts that are not left out. */
private suspend fun PlayerRuntimeController.followParts(parts: RecapParts) {
    while (true) {
        var nextLookMs = LOOK_EVERY_MS
        goBack(parts)
        // Before the first picture the position can still be that of the video played before.
        if (parts.planned.isNotEmpty() && playerSettingsInitialized && hasRenderedFirstFrame) {
            val positionMs = currentPlaybackPositionMs() ?: 0L
            skipPartFoundFromSubtitles(positionMs)
            checkLastCut(positionMs)
            notePlayedPart(parts, positionMs)
            val untilPartMs = parts.planned.minOfOrNull { part ->
                (part.startMs - SubtitleSkipGate.EARLY_MS - positionMs).let { if (it > 0L) it else Long.MAX_VALUE }
            } ?: Long.MAX_VALUE
            // To be there when the next part starts, and not up to a quarter of a second later.
            val speed = _uiState.value.playbackSpeed.coerceAtLeast(0.25f)
            nextLookMs = if (seamlessCutCheck.wantsFrequentLooks(seamlessCuts.made.lastOrNull(), positionMs)) {
                SHORTEST_LOOK_MS
            } else {
                (untilPartMs / speed).toLong().coerceIn(SHORTEST_LOOK_MS, LOOK_EVERY_MS)
            }
        }
        val isCovered = SystemClock.elapsedRealtime() < parts.coveredUntilMs
        delay(if (isCovered) SHORTEST_LOOK_MS else if (hasRenderedFirstFrame) nextLookMs else LOOK_WHILE_LOADING_MS)
    }
}

/** Learns from where the viewer goes with the remote. They go back for what they miss, and past what they have seen before. */
private suspend fun PlayerRuntimeController.followViewer(season: Int, episode: Int, showName: String?, parts: RecapParts) {
    var moves = ViewerMoves()
    while (true) {
        delay(LOOK_EVERY_MS)
        if (!hasRenderedFirstFrame || isStartHeld || isAboutToMove || isPartySynced || !recapSkipEnabled) {
            moves = ViewerMoves()
            continue
        }
        // While they look for a place, the video is still at the one before.
        if (pendingPreviewSeekPosition != null) continue
        val positionMs = currentPlaybackPositionMs() ?: continue
        val move = moves.look(positionMs, SystemClock.elapsedRealtime(), parts.known, _uiState.value.playbackSpeed)
        if (moves.insistedOn != parts.insistedOn) {
            parts.insistedOn = moves.insistedOn
            parts.changed.trySend(Unit)
        }
        if (move != null) learnFrom(move, season, episode, showName, parts)
    }
}

private suspend fun PlayerRuntimeController.learnFrom(
    move: ViewerMoves.Move,
    season: Int,
    episode: Int,
    showName: String?,
    parts: RecapParts,
) {
    // A button that skips something else has led there.
    if (skipIntervals.any { !it.isFoundFromSubtitles && abs(it.endTime * 1000 - move.toMs) < BUTTON_SLACK_MS }) return
    val before = parts.word
    val word = before.with(move, parts.found, hasRecap = parts.known.any { it.kind == RecapSegmentKind.RECAP }, parts.stoppedAtMs)
    SkipDiary.note(
        "the viewer went from ${move.fromMs} to ${move.toMs} ms" +
            (move.skipped?.let { ", right after the ${it.kind} that ends at ${it.endMs} ms" } ?: "") +
            if (word == null) "" else ", which tells: ${word.encode().trim().replace('\n', ' ')}"
    )
    val isAboutRecap = word?.wentOn != before.wentOn
    if (word == null || (isAboutRecap && parts.isEndOfRecapSeen)) return
    parts.word = word
    val trust = when {
        word.passed != before.passed -> 1
        word.wanted != before.wanted && move.skipped?.isSeen == false && move.skipped.kind == RecapSegmentKind.PREVIEW -> -1
        else -> 0
    }
    if (trust != 0) {
        RecapSkipPreferences.changeTrust(context, parts.showId, by = trust)
        parts.trust = RecapSkipPreferences.trustIn(context, parts.showId)
    }
    parts.changed.trySend(Unit)
    recapSkipRepository.saveWord(parts.showId, season, episode, word)
    if (!isAboutRecap) return
    val foundAgain = recapSkipRepository.findAgain(parts.showId, season, episode, showName) ?: return
    // As long as the words are being read, the search in them is still to come.
    if (foundAgain.lineCount != parts.lineCount) return
    SkipDiary.note("with that in mind: ${foundAgain.segments.joinToString(" ") { it.forLog() }}")
    // They have found the place they want to go on at.
    subtitleSkipGate.stayInPart()
    parts.found = foundAgain.segments
    parts.changed.trySend(Unit)
}

/**
 * True when parts can be left out of what the player has loaded. In tunneled playback the picture
 * follows the sound inside the TV, out of the player's hands, and a party has to be told of a jump.
 */
private val PlayerRuntimeController.canLeavePartsOut: Boolean
    get() = recapSkipEnabled && !isUsingMpvEngine() && !isPartySynced &&
        seamlessCutCheck.worksHere && RecapSkipPreferences.canLeavePartsOut(context) &&
        trackSelector?.parameters?.tunnelingEnabled != true

/**
 * Where to open an episode that is to start at [positionMs]: behind the part there, when that is
 * known from before. At the beginning that is the recap, and the viewer can have stopped inside a
 * preview, or so soon after the recap that they get to see the first new scene again.
 *
 * Two files of an episode are nearly always the same video, so what was found in another file is
 * taken to be right for this one, until [checkGuessedStart] is told how long it is. Waiting for that
 * would take a jump before the first picture is there, and some TVs never show one after that.
 */
internal fun PlayerRuntimeController.positionPastKnownPart(positionMs: Long): Long {
    val parts = recapParts ?: return positionMs
    pendingResumeProgress?.let {
        parts.stoppedAtMs = positionMs
        SkipDiary.note("the viewer had stopped at $positionMs ms, ${SkipDiary.timeOf(it.lastWatched)}")
    }
    if (!recapSkipEnabled || isPartySynced || (positionMs <= 0L && isAboutToMove)) return positionMs
    val ofOtherFile = parts.knownForLength.takeIf { parts.found.isEmpty() }
    val planned = parts.planned.ifEmpty {
        val known = ofOtherFile?.second
        val before = if (known != null) known.seenBefore else parts.seenBefore
        val canMissRecap = known?.canMissRecap ?: parts.canMissRecap
        parts.toSkip(planBefore(parts.showId, known?.segments ?: parts.found, before, canMissRecap, positionMs))
    }
    val part = planned.at(positionMs) ?: recapJustBefore(positionMs, parts, planned) ?: return positionMs
    parts.guessedStart = ofOtherFile?.let { GuessedStart(insteadOfMs = positionMs, ifLengthIsMs = it.first) }
    SkipDiary.note(
        "opening at ${part.endMs} ms instead of $positionMs ms, " +
            (if (positionMs < part.endMs) "past the ${part.kind} there" else "right behind the ${part.kind} again") +
            if (ofOtherFile != null) ", if this video is ${ofOtherFile.first} ms long" else ""
    )
    return part.endMs
}

/** The parts of an episode before any of its pictures are loaded. Those that were [seenBefore] tell where they begin and end. */
private fun PlayerRuntimeController.planBefore(
    showId: String,
    found: List<RecapSegment>,
    seenBefore: SeenEdges?,
    canMissRecap: Boolean,
    positionMs: Long,
): List<PlannedPart> = PartPlanner(RecapSkipPreferences.previewsEndInBlack(context, showId), seenBefore, previewsFromMs = SeasonOpening.OVER_MS)
    .plan(found, { null }, VideoPictureLog(), positionMs, canMissRecap = canMissRecap)

private fun List<PlannedPart>.at(positionMs: Long): PlannedPart? =
    firstOrNull { positionMs in it.startMs until it.endMs - WORTH_SKIPPING_MS }

/** What is played first of an episode that is played next, see [KeptStarts.playedFrom], as far as that is known by now. */
internal suspend fun PlayerRuntimeController.playedFirstOf(showId: String, season: Int, episode: Int): List<LongRange> {
    val known = recapSkipRepository.known(showId, season, episode, contentName)
    val planned = known?.let { planBefore(showId, it.segments, it.seenBefore, it.canMissRecap, positionMs = 0L) }.orEmpty()
    return KeptStarts.playedFrom(planned.at(0L)?.endMs ?: 0L, planned.map { it.startMs..it.endMs })
}

/**
 * The recap among the [planned] parts that the viewer had only just left behind when they stopped at [positionMs]. The
 * episode then begins at its first new scene again: they have hardly seen anything of it, or nothing at all, as the
 * next episode begins by itself at the end of an evening.
 *
 * That is for opening an episode, and not for when its video is opened anew while they watch, after an error or from
 * another source.
 */
private fun PlayerRuntimeController.recapJustBefore(positionMs: Long, parts: RecapParts, planned: List<PlannedPart>): PlannedPart? {
    if (recapEpisodeShown == parts.episodeKey || _uiState.value.pendingSeekPosition != null) return null
    return planned.recapJustBefore(positionMs)
}

private fun List<PlannedPart>.recapJustBefore(positionMs: Long): PlannedPart? =
    firstOrNull { it.kind == RecapSegmentKind.RECAP && positionMs - it.endMs in -WORTH_SKIPPING_MS..HARDLY_BEGUN_MS }

/** The same for the episode on screen when it is opened again, see [positionPastKnownPart], if the viewer leaves it at [positionMs]. */
internal fun PlayerRuntimeController.playedOnReturnTo(positionMs: Long): List<LongRange> {
    val planned = recapParts?.planned.orEmpty()
    val placeMs = (planned.at(positionMs) ?: planned.recapJustBefore(positionMs))?.endMs ?: positionMs
    return KeptStarts.playedFrom(placeMs, planned.map { it.startMs..it.endMs })
}

/** An episode was opened somewhere else than at [insteadOfMs], which is right if the video is about that long. */
internal class GuessedStart(val insteadOfMs: Long, val ifLengthIsMs: Long)

/** Told how long the video is, once the player has opened it. */
internal fun PlayerRuntimeController.checkGuessedStart(lengthMs: Long) {
    val parts = recapParts ?: return
    val guess = parts.guessedStart ?: return
    parts.guessedStart = null
    if (RecapVideoMark(guess.ifLengthIsMs, nameHash = 0).hasNearlyLength(lengthMs)) return
    SkipDiary.note("this video is $lengthMs ms long, going back to ${guess.insteadOfMs} ms")
    parts.knownForLength = null
    // A clip that says why there is no video is over before that.
    if (guess.insteadOfMs < lengthMs) parts.goBackToMs = guess.insteadOfMs
}

/** Goes to where the viewer left the episode, when it was opened somewhere else for no reason. */
private fun PlayerRuntimeController.goBack(parts: RecapParts) {
    val positionMs = parts.goBackToMs ?: return
    val state = _exoPlayer?.playbackState
    // A short video can be over at once, as it was opened behind its end.
    if (state != Player.STATE_ENDED && (state != Player.STATE_READY || !hasRenderedFirstFrame)) return
    parts.goBackToMs = null
    seekPlaybackTo(positionMs, SeekParameters.EXACT)
    updatePlaybackTimeline(currentPosition = positionMs)
}

/**
 * True when an episode has been opened near its beginning, and the words that tell whether there is a
 * recap are still being read, or the pictures that show where it ends. That takes a second or two for
 * an episode nothing was known about. Until then the player does not load far ahead: that would be the
 * recap, and it would take the connection from what is to be found out. Where the episodes before had
 * no recap, nothing is waited for.
 */
internal fun PlayerRuntimeController.isOpeningAwaited(): Boolean {
    val parts = recapParts ?: return false
    val positionMs = currentPlaybackPositionMs() ?: 0L
    if (!recapSkipEnabled || isPartySynced || isAboutToMove || positionMs >= RECAP_IS_OVER_MS) return false
    if (parts.isOpeningKnown) {
        val isToGoBack = recapJustBefore(positionMs, parts, parts.planned)?.let { positionMs - it.endMs >= ONE_PICTURE_MS } == true
        return isToGoBack || !parts.isEndOfRecapSettled && parts.recapAt(positionMs) != null
    }
    // What is known from another file of the episode has been used to open this one.
    return parts.canHaveRecap && parts.knownForLength == null
}

/** Some decoders give no picture as long as [player] does not play. This one is given a moment to do so. */
internal fun PlayerRuntimeController.playUnlessPictureComes(player: Player) {
    scope.launch {
        delay(PICTURE_COMES_WITHIN_MS)
        if (_exoPlayer !== player || hasRenderedFirstFrame) return@launch
        mediaSourceFactory.unlockStartupPrefetch()
        if (!userPausedManually) player.playWhenReady = true
    }
}

/** True while the first picture is there, but playback has yet to begin. */
internal val PlayerRuntimeController.isStartHeld: Boolean get() = recapParts?.holdsStart == true

/**
 * Calls [start], which begins playback and takes the loading screen away, once it is known whether the
 * episode opens with a recap. The viewer then gets to see its first new scene and nothing before it.
 */
internal fun PlayerRuntimeController.startOnceOpeningIsKnown(start: () -> Unit) {
    val parts = recapParts ?: return start()
    val held = HeldPlace(currentPlaybackPositionMs() ?: 0L, AnswerTimes.averageMs(currentStreamUrl))
    val sinceMs = held.sinceMs
    val longestHoldMs = longestHoldMs(held.answerMs)
    parts.holdsStart = true
    // Has [followParts] look often, so that it jumps as soon as playback begins.
    parts.coveredUntilMs = sinceMs + longestHoldMs
    scope.launch {
        try {
            val isOpeningKnown = {
                // It takes a slow server as long to send the video from there as to send what tells the right place.
                if (!parts.isOpeningKnown) parts.likelyEndMs?.let { loadFrom(it, parts, held) }
                parts.isOpeningKnown
            }
            holdStart(parts, LONGEST_HOLD_MS, isOpeningKnown)
            // A slow server takes a moment longer for the few lines that are needed.
            if (parts.isBeginningRead) holdStart(parts, longestHoldMs - LONGEST_HOLD_MS, isOpeningKnown)
            if (recapParts === parts) goBehindRecap(parts, held)
        } finally {
            parts.holdsStart = false
        }
        SkipDiary.note(
            "held the first picture for ${SystemClock.elapsedRealtime() - sinceMs} ms, " +
                if (parts.isOpeningKnown) "the opening is known" else "the opening is not known yet"
        )
        start()
    }
}

private suspend fun PlayerRuntimeController.holdStart(parts: RecapParts, atMostMs: Long, isOver: () -> Boolean) {
    withTimeoutOrNull(atMostMs) {
        while (recapParts === parts && !isOver()) {
            // Nothing else keeps this up to date while the video stands still, and reading the file goes by it.
            _exoPlayer?.let { updatePlaybackTimeline(bufferedPosition = it.bufferedPosition) }
            delay(SHORTEST_LOOK_MS)
        }
    }
}

/**
 * How long the first picture waits at most until it is known whether there is a recap. The words and pictures that tell it
 * are asked for all at once, or at the second time, and then have to be looked at.
 */
internal fun longestHoldMs(answerMs: Long): Long = (answerMs * 5 / 2).coerceIn(LONGEST_HOLD_ON_SLOW_SERVER_MS, LONGEST_HOLD_AT_ALL_MS)

/** The place that the player has been sent to while the start is held, and since when it loads the video from there. */
private class HeldPlace(val openedAtMs: Long, /** What the server takes for each answer. */ val answerMs: Long) {
    var placeMs = openedAtMs
    var sinceMs = SystemClock.elapsedRealtime()
}

/** Sends the player to a place where it may begin to play, before anything of the episode is shown. */
private fun PlayerRuntimeController.goTo(placeMs: Long, parts: RecapParts, held: HeldPlace) {
    if (isUsingMpvEngine() || isAboutToMove || abs(placeMs - (currentPlaybackPositionMs() ?: return)) < ONE_PICTURE_MS) return
    parts.isPictureOld = true
    seekPlaybackTo(placeMs, SeekParameters.EXACT)
    updatePlaybackTimeline(currentPosition = placeMs)
    held.placeMs = placeMs
    held.sinceMs = SystemClock.elapsedRealtime()
}

/** The same, unless it gets there sooner with what it is loading already. */
private fun PlayerRuntimeController.loadFrom(placeMs: Long, parts: RecapParts, held: HeldPlace) {
    val untilMs = _exoPlayer?.bufferedPosition ?: return
    val waitedMs = SystemClock.elapsedRealtime() - held.sinceMs
    // It only loads what comes behind the place it is at.
    if (placeMs < held.placeMs || isSoonerByJump(placeMs - untilMs, untilMs - held.placeMs, waitedMs, held.answerMs)) goTo(placeMs, parts, held)
}

/**
 * Goes to the end of the recap before anything of the episode is shown. The words have that only roughly, and the title
 * card can be known without the picture behind it. So the start waits for the pictures there to show which one is the
 * first new one. Most of the time the player has loaded and seen that within a second or two.
 */
private suspend fun PlayerRuntimeController.goBehindRecap(parts: RecapParts, held: HeldPlace) {
    val recap = if (!parts.isOpeningKnown) null else parts.recapAt(held.openedAtMs) ?: recapJustBefore(held.openedAtMs, parts, parts.planned)
    if (recap == null) return goTo(held.openedAtMs, parts, held)
    val sinceMs = SystemClock.elapsedRealtime()
    if (parts.isEndOfRecapSettled) {
        goTo(recap.endMs, parts, held)
    } else {
        parts.awaitsEnd = true
        // The end as it was known the last time, and since when the player has got that far.
        var lastEndMs = -1L
        var isThereSinceMs = sinceMs
        try {
            holdStart(parts, LONGEST_WAIT_FOR_VIDEO_MS) {
                val endMs = parts.endOfRecapMs ?: held.placeMs
                loadFrom(endMs, parts, held)
                // The next pictures tell which one is the first behind the card.
                parts.cardSeenMs?.let { pictureWatch.beginsAtMs = it }
                val untilMs = _exoPlayer?.bufferedPosition ?: endMs
                val nowMs = SystemClock.elapsedRealtime()
                val answeredAtMs = held.sinceMs + held.answerMs
                if (untilMs < endMs || endMs != lastEndMs) isThereSinceMs = nowMs
                lastEndMs = endMs
                when {
                    // It comes with what the player loads, and sooner than by a new request.
                    untilMs < endMs -> false
                    parts.isEndOfRecapSettled || nowMs - sinceMs > LONGEST_WAIT_FOR_CARD_MS + held.answerMs -> true
                    !parts.isPlannedWithoutCard && !isWorthWaitingForEnd(untilMs - held.placeMs, nowMs - answeredAtMs) -> true
                    // The words are wrong about it by then, and the right one is about to be found.
                    else -> !parts.isLookingCloser && nowMs - maxOf(isThereSinceMs, answeredAtMs) > LONGEST_WAIT_FOR_END_MS
                }
            }
        } finally {
            parts.awaitsEnd = false
        }
    }
    if (recapParts !== parts) return
    // The rest of the words can have told that it is none.
    val endMs = parts.endOfRecapMs ?: held.openedAtMs
    if (parts.isEndOfRecapSeen) pictureWatch.beginsAtMs = endMs
    goTo(endMs, parts, held)
    // These were no jumps of the viewer.
    subtitleSkipGate.reset()
    SkipDiary.note(
        "looked for the end of the recap for ${SystemClock.elapsedRealtime() - sinceMs} ms: at $endMs ms, ${recap.endMs} ms at first" +
            if (parts.isEndOfRecapSettled) "" else ", not seen yet"
    )
}

/**
 * Whether the player gets to a place sooner by a new request, when that is [missingMs] behind the [loadedMs] of video that
 * have come since its last one, [waitedMs] ago. The server needs [answerMs] again for the answer to a new one.
 */
internal fun isSoonerByJump(missingMs: Long, loadedMs: Long, waitedMs: Long, answerMs: Long): Boolean {
    val loadingMs = waitedMs - answerMs
    val timesAsFast = if (loadedMs > 0L && loadingMs >= SPEED_KNOWN_AFTER_MS) loadedMs.toFloat() / loadingMs else USUALLY_TIMES_AS_FAST
    return missingMs > timesAsFast * minOf(waitedMs, answerMs)
}

/** On a slow link the pictures come too late to wait for them. They are used once they are there. */
internal fun isWorthWaitingForEnd(loadedMs: Long, waitedMs: Long): Boolean =
    waitedMs < FIRST_BYTES_WITHIN_MS || loadedMs * LONGEST_WAIT_FOR_END_MS / waitedMs >= USUAL_WAY_TO_END_MS

/** Told when there is a new picture while the start is held. It is not to be shown before that is over. */
internal fun PlayerRuntimeController.noteHeldPicture() {
    recapParts?.isPictureOld = false
    // This is the place behind the recap then, so what comes next is going to be played.
    if (recapParts?.isOpeningKnown != false) mediaSourceFactory.unlockStartupPrefetch()
}

/**
 * Asked when there is a picture to show after a start or a jump. True when playback leaves that place
 * at once: it has opened in a part to skip, or somewhere else than where the viewer left the episode.
 * The loading screen then stays in front of it until the next picture, but not while playback goes on.
 */
internal fun PlayerRuntimeController.isPictureToHide(isFirst: Boolean, isToPlay: Boolean): Boolean {
    val parts = recapParts ?: return false
    val nowMs = SystemClock.elapsedRealtime()
    if (isFirst) parts.coveredUntilMs = nowMs + LONGEST_COVER_MS else parts.isPictureOld = false
    val positionMs = currentPlaybackPositionMs() ?: 0L
    val leavesAtOnce = isToPlay && nowMs < parts.coveredUntilMs && recapSkipEnabled && !isPartyControlLocked &&
        (isAboutToMove || isInPartToSkip(positionMs) || parts.isPictureOld)
    if (!leavesAtOnce) {
        parts.coveredUntilMs = 0L
        noteFirstPicture(parts)
        return false
    }
    SkipDiary.note("the picture at $positionMs ms stays hidden, playback goes on somewhere else")
    if (isFirst) scope.launch {
        delay(LONGEST_COVER_MS)
        // On a slow link the other place can take longer to load than that.
        while (parts.coveredUntilMs != 0L && _exoPlayer?.playbackState == Player.STATE_BUFFERING) delay(LOOK_EVERY_MS)
        if (parts.coveredUntilMs == 0L || recapParts !== parts || !hasRenderedFirstFrame) return@launch
        parts.coveredUntilMs = 0L
        noteFirstPicture(parts)
        _uiState.update { it.copy(showLoadingOverlay = false, loadingMessage = null) }
    }
    return true
}

private fun PlayerRuntimeController.isInPartToSkip(positionMs: Long): Boolean = subtitleSkipIntervals.any {
    positionMs >= it.startTime * 1000 && positionMs < it.endTime * 1000 - SubtitleSkipGate.WORTH_SKIPPING_MS
}

/** True while the player has yet to go to where the viewer left the episode. */
private val PlayerRuntimeController.isAboutToMove: Boolean
    get() = pendingResumeProgress != null || _uiState.value.pendingSeekPosition != null || recapParts?.goBackToMs != null

/** Sets playback going again in case the video decoder did not take a cut. */
private fun PlayerRuntimeController.checkLastCut(positionMs: Long) {
    val player = _exoPlayer ?: return
    val counters = player.videoDecoderCounters?.also { it.ensureUpdated() }
    val verdict = seamlessCutCheck.look(
        made = seamlessCuts.made.lastOrNull(),
        positionMs = positionMs,
        picturesShown = counters?.renderedOutputBufferCount ?: 0,
        nowMs = SystemClock.elapsedRealtime(),
        isPlaying = player.isPlaying,
    ) ?: return
    RecapSkipPreferences.noteCut(context, wentOn = verdict.goesOn)
    SkipDiary.note(
        "cut: ${if (verdict.goesOn) "playback goes on" else "playback hangs, jumping from now on"}, " +
            "${verdict.pictures} pictures in ${verdict.progressMs} ms, at $positionMs ms, " +
            "never still for more than ${verdict.longestStillMs} ms, ${counters?.droppedBufferCount ?: 0} dropped so far"
    )
    if (verdict.goesOn) return
    seamlessCuts.planned = emptyList()
    seekPlaybackTo(positionMs, SeekParameters.EXACT)
}

/** Keeps a file with the picture sizes around the parts found, to check their edges by. */
private suspend fun PlayerRuntimeController.reportPictures(season: Int, episode: Int, parts: RecapParts) {
    var written = 0
    val writtenLooks = HashSet<Long>()
    while (true) {
        delay(PICTURE_REPORT_EVERY_MS)
        val looks = pictureWatch.looks.between(0L, Long.MAX_VALUE).filter { writtenLooks.add(it.timeMs) }
        if (looks.isNotEmpty()) withContext(Dispatchers.IO) {
            val rows = looks.joinToString("") { "${it.timeMs} ${Base64.encodeToString(it.fields, Base64.NO_WRAP)}\n" }
            recapSkipRepository.addLooks(parts.showId, season, episode, rows)
        }
        val log = videoPictureLog
        val found = parts.found
        val planned = parts.planned
        if ((found.isEmpty() && planned.isEmpty()) || log.size == written) continue
        written = log.size
        withContext(Dispatchers.IO) {
            val report = VideoPictureReport.write(log, parts.keyPictures, found, planned)
            recapSkipRepository.writePictureReport(parts.showId, season, episode, report)
        }
    }
}

internal fun PlayerRuntimeController.stopRecapSkipDetection() {
    recapSkipJob?.cancel()
    recapSkipJob = null
    recapSkipKey = null
    recapParts = null
    seamlessCuts.isLooking = false
    seamlessCuts.expected = emptyList()
    seamlessCuts.planned = emptyList()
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

internal fun PlayerRuntimeController.recapSkipShowId(): String? {
    val candidates = listOf(currentVideoId, contentId)
    for (candidate in candidates) {
        val id = candidate?.substringBefore(':')?.trim().orEmpty()
        if (id.startsWith("tt") && id.length > 2) return id
    }
    return null
}

internal fun PlayerRuntimeController.isReadableInPieces(url: String): Boolean {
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
    val settled = hasRenderedFirstFrame && !isAboutToMove && pendingPreviewSeekPosition == null
    val part = subtitleSkipGate.partToSkip(
        intervals = skipIntervals,
        positionMs = positionMs,
        nowMs = SystemClock.elapsedRealtime(),
        isPlaying = state.isPlaying && settled && recapSkipEnabled && !isPartyControlLocked,
        playbackSpeed = state.playbackSpeed,
        isLeftOut = { part ->
            seamlessCuts.made.any { it.startUs < part.endTime * 1_000_000 && it.endUs > part.startTime * 1_000_000 }
        },
    ) ?: return false
    if (seamlessCuts.made.any { positionMs * 1_000L in it.startUs until it.endUs }) {
        SkipDiary.note("cut: the clock did not go past it, jumping from now on")
        RecapSkipPreferences.noteCut(context, wentOn = false)
        seamlessCutCheck.giveUp()
    }
    SkipDiary.note(
        "skipping ${part.type} at $positionMs to ${(part.endTime * 1000).toLong()} ms, " +
            "loaded until ${_playbackTimeline.value.bufferedPosition} ms, " +
            "subtitles ${shownSubtitle()}, delay ${state.subtitleDelayMs} ms"
    )
    recapSkipAskedAtMs = SystemClock.elapsedRealtime()
    scope.launch {
        // A jump inside what has been loaded is over before a loading circle is of any use.
        delay(SKIP_WITHOUT_CIRCLE_MS)
        if (_exoPlayer?.playbackState == Player.STATE_BUFFERING) _uiState.update { it.copy(isBuffering = true) }
    }
    return skipInterval(part)
}

/** True for the moment in which an automatic skip normally happens. */
internal val PlayerRuntimeController.isAutomaticSkipUnderWay: Boolean
    get() = recapSkipAskedAtMs != 0L && hasRenderedFirstFrame &&
        SystemClock.elapsedRealtime() - recapSkipAskedAtMs < SKIP_WITHOUT_CIRCLE_MS

/** Told when a picture is shown and when the player is ready. Logs how long an automatic skip takes. */
internal fun PlayerRuntimeController.noteAutomaticSkip(what: String, isOver: Boolean) {
    val askedAtMs = recapSkipAskedAtMs
    if (askedAtMs == 0L) return
    SkipDiary.note("skip: $what after ${SystemClock.elapsedRealtime() - askedAtMs} ms")
    if (isOver) recapSkipAskedAtMs = 0L
}

/** Only episodes have recaps and previews; for anything else the player stays as it is. */
private val PlayerRuntimeController.mayHaveRecaps: Boolean
    get() = recapSkipEnabled && currentSeason != null && currentEpisode != null

/**
 * Wraps the player's [delegate] so the sizes of the pictures it loads are noted, and has the player
 * leave out the parts that are found with their help.
 */
internal fun PlayerRuntimeController.videoPictureExtractorsFactory(delegate: ExtractorsFactory): ExtractorsFactory {
    val log = VideoPictureLog()
    videoPictureLog = log
    pictureWatch.hasCutIn = { HardCuts.isAnyIn(log, it) }
    picturesOf = currentStreamUrl
    mediaSourceFactory.seamlessCuts = seamlessCuts.takeIf { mayHaveRecaps }
    return if (mayHaveRecaps) VideoPictureExtractorsFactory(delegate, log, pictureWatch) else delegate
}

/** Has the player load a whole part in time when one comes up, where [control] would stop earlier. */
internal fun PlayerRuntimeController.loadThroughParts(control: LoadControl): LoadControl {
    if (!mayHaveRecaps) return control
    val maxBytes = minOf(MAX_LOADED_MB, MemoryBudget.budgetMb).toLong() * 1024L * 1024L
    return LoadThroughControl(control, maxBytes, seamlessCuts::neededUntilUs)
}

/** True when the player has loaded enough of what comes next to share the connection. */
internal fun PlayerRuntimeController.hasVideoInStore(): Boolean {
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

private fun PlannedPart.toSkipInterval(): SkipInterval = SkipInterval(
    startTime = startMs / 1000.0,
    endTime = endMs / 1000.0,
    type = when (kind) {
        RecapSegmentKind.RECAP -> "recap"
        RecapSegmentKind.PREVIEW -> SKIP_TYPE_PREVIEW
    },
    provider = RECAP_SKIP_PROVIDER,
)

private val NO_WORDS: (blackMs: Long) -> RecapSegment? = { null }

private const val MIN_TIMELINE_LINES = 40
private const val VIDEO_IN_STORE_MS = 10_000L
private const val PICTURE_REPORT_EVERY_MS = 30_000L
private const val MAX_ATTEMPTS = 4
private const val RETRY_AFTER_MS = 20_000L
private const val PLAN_EVERY_MS = 500L
private const val PLAN_SOON_MS = 100L
private const val LOOK_EVERY_MS = 250L
private const val LOOK_WHILE_LOADING_MS = 50L
private const val SHORTEST_LOOK_MS = 15L
private const val WORTH_SKIPPING_MS = 500L
private const val ONE_PICTURE_MS = 40L
private const val BUTTON_SLACK_MS = 1_500L
private const val SLOW_OPENING_MS = 5_000L
private const val SLOW_REQUEST_MS = 1_000L
private const val ASK_PLAYBACK_EVERY_MS = 1_000L
private const val NOTE_PLAYBACK_EVERY_MS = 300_000L
private const val PART_PLAYS_AFTER_MS = 3_000L
private const val SKIP_WITHOUT_CIRCLE_MS = 1_500L
private const val LONGEST_COVER_MS = 4_000L
private const val LONGEST_HOLD_MS = 3_500L
private const val LONGEST_HOLD_ON_SLOW_SERVER_MS = 6_000L
private const val LONGEST_HOLD_AT_ALL_MS = 12_000L

/** From here on it is quicker to ask a server for many things at once than for some of them after the others. */
private const val SLOW_ANSWER_MS = 300L

/** So much faster than it plays, a video of usual size is loaded over a usual connection. */
private const val USUALLY_TIMES_AS_FAST = 8f
private const val SPEED_KNOWN_AFTER_MS = 300L

/** What does not come within this time does not come sooner by waiting less. */
private const val LONGEST_WAIT_FOR_VIDEO_MS = 30_000L

/** Where a recap ends shows once this much behind its last words is loaded, most of the time. */
private const val USUAL_WAY_TO_END_MS = 9_000L
private const val LONGEST_WAIT_FOR_END_MS = 3_500L

/** Looking at what is between two key pictures takes a TV some seconds. */
private const val LONGEST_WAIT_FOR_CARD_MS = 6_000L
private const val FIRST_BYTES_WITHIN_MS = 1_200L
private const val PICTURE_COMES_WITHIN_MS = 1_000L

/** Who stops this soon after a recap gets to see the episode from its first new scene the next time. */
private const val HARDLY_BEGUN_MS = 60_000L

/** No recap has been seen to go on for longer than this. */
private const val RECAP_IS_OVER_MS = 180_000L

/** The stock player keeps up to 137 MB for a video with a high bit rate; no more than that. */
private const val MAX_LOADED_MB = 130
