package com.nuvio.tv.ui.screens.player

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.media3.common.Player
import androidx.media3.extractor.ExtractorsFactory
import com.nuvio.tv.core.recap.ByteRangeSource
import com.nuvio.tv.core.recap.SkipDiary
import com.nuvio.tv.core.recap.VideoPictureLog
import com.nuvio.tv.core.seek.ExtractorKeyPictures
import com.nuvio.tv.core.seek.KeyPictureSource
import com.nuvio.tv.core.seek.LoadedKeyPictures
import com.nuvio.tv.core.seek.MatroskaKeyPictures
import com.nuvio.tv.core.seek.NativePictures
import com.nuvio.tv.core.seek.PictureNeed
import com.nuvio.tv.core.seek.SeekPictureMaker
import com.nuvio.tv.core.seek.SeekPictureOrder
import com.nuvio.tv.core.seek.SeekPicturePreferences
import com.nuvio.tv.core.seek.SeekPictureShelf
import com.nuvio.tv.core.seek.SeekPictureStore
import com.nuvio.tv.core.seek.SmallPictures
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The little picture that stands above the seek bar while the viewer looks for a place. Only used on the main thread. */
internal class SeekPictureView {
    var isShown by mutableStateOf(false)
    var soughtMs by mutableLongStateOf(0L)

    /** Null while there is none of that place. */
    var bitmap by mutableStateOf<Bitmap?>(null)

    /** Where the seek bar is on the screen. */
    var bar by mutableStateOf<Rect?>(null)

    /** When the one that is shown is from. */
    var pictureMs: Long? = null
    var job: Job? = null

    /** When [soughtMs] was changed last, and how many milliseconds of the video go by in one while a key is held. */
    var movedAtMs = 0L
    var pace = 0f

    fun moveTo(positionMs: Long, isHeld: Boolean) {
        val nowMs = SystemClock.elapsedRealtime()
        val tookMs = nowMs - movedAtMs
        pace = if (isHeld && tookMs in 1..LONGEST_STEP_MS) (positionMs - soughtMs).toFloat() / tookMs else 0f
        movedAtMs = nowMs
        soughtMs = positionMs
    }

    /** What the viewer looks at, and what may come next. While a key is held, it is where that will be once a picture is made. */
    fun placesMs(): List<Long> = when {
        !isShown -> emptyList()
        pace == 0f -> listOf(soughtMs, soughtMs + SeekPictureOrder.STEP_MS, soughtMs - SeekPictureOrder.STEP_MS)
        else -> List(3) { (soughtMs + pace * (MAKING_MS + it * EVERY_MS)).toLong() }
    }
}

/** The little pictures of the video at [url], and what is under way to get more of them. Only used on the main thread. */
internal class SeekPictures(val url: String) {
    var store: SeekPictureStore? = null
    var maker: SeekPictureMaker? = null
    val shrinker = SmallPictures()

    /** For a video of which nothing else can be read than what the player loads. */
    var loaded: LoadedKeyPictures? = null
    var job: Job? = null

    /** Those that were shown last. */
    val bitmaps = LruCache<Long, Bitmap>(12)
    var restsUntilMs = 0L
    var stops = 0
    var jumpedAtMs = 0L

    /** False once it is clear that no more pictures of this video are to be had. */
    var canCome = false
    var isShortOfMemory = false
    var isOutOfMemory = false
    var droppedMeanwhile = 0
    var made = 0
}

/**
 * Begins to collect little pictures of the video that is opened, so that they are on the device before the viewer looks for
 * a place. That is done with what playback leaves over, see [isTimeFor].
 */
internal fun PlayerRuntimeController.startSeekPictures(url: String) {
    if (seekPictures?.url == url) return
    stopSeekPictures()
    if (url.isBlank() || !SeekPicturePreferences.isEnabled(context)) return
    val headers = currentHeaders.toMap()
    // The same link leads to the same video only for a while, but the same release has the same name.
    val name = currentStreamCacheKey ?: currentFilename?.takeIf { it.isNotBlank() }
    val isReadable = isReadableInPieces(url)
    val pictures = SeekPictures(url)
    if (!isReadable) pictures.loaded = LoadedKeyPictures()
    pictures.canCome = isReadable
    seekPictures = pictures
    SkipDiary.open(context)
    pictures.job = scope.launch {
        try {
            coroutineScope {
                launch { quietly { watchPlayback(pictures) } }
                quietly { if (isReadable) readPictures(pictures, headers, name) else takeLoadedPictures(pictures) }
                pictures.canCome = false
                pictures.loaded?.isWanted = false
            }
        } finally {
            pictures.loaded?.isWanted = false
            pictures.shrinker.close()
            withContext(NonCancellable + Dispatchers.IO) { pictures.store?.close() }
        }
    }
}

internal fun PlayerRuntimeController.stopSeekPictures() {
    hideSeekPicture()
    val pictures = seekPictures ?: return
    seekPictures = null
    pictures.job?.cancel()
    noteMade(pictures)
}

private fun noteMade(pictures: SeekPictures) {
    val store = pictures.store ?: return
    val maker = pictures.maker
    val made = maker?.made ?: pictures.made
    SkipDiary.note(
        "seek pictures: ${store.size} of ${store.bytes / 1024} KB, $made of them new" +
            (if (maker == null || made == 0) "" else ", ${maker.readBytes / 1024} KB read, ${maker.madeInMs / made} ms for each") +
            ", ${pictures.droppedMeanwhile} pictures of the video dropped meanwhile"
    )
}

/** A failure ends the collecting of these, and nothing else. */
private suspend fun quietly(block: suspend () -> Unit) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        SkipDiary.note("seek pictures: stopped, ${error.javaClass.simpleName} ${error.message}")
    }
}

private suspend fun PlayerRuntimeController.readPictures(pictures: SeekPictures, headers: Map<String, String>, name: String?) {
    val shelf = SeekPictureShelf(File(context.cacheDir, FOLDER))
    // What is there from another time can be shown at once.
    var mark = withContext(Dispatchers.IO) { name?.let(shelf::markOf) }
    if (mark != null) pictures.store = withContext(Dispatchers.IO) { shelf.open(mark!!) }
    // The video itself comes first. But then the viewer may skip at any moment.
    while (!hasRenderedFirstFrame) delay(LOOK_SOON_MS)
    val sinceMs = SystemClock.elapsedRealtime()
    if (!withContext(Dispatchers.IO) { NativePictures.isLoaded }) {
        SkipDiary.note("seek pictures: there is no decoder for them")
        return
    }
    for (attempt in 1..MOST_ATTEMPTS) {
        while (!isTimeFor(PictureNeed.NEAR, pictures)) delay(LOOK_SOON_MS)
        val source = openKeyPictures(pictures.url, headers)
        if (source == null) {
            SkipDiary.note("seek pictures: none can be read of this video")
            return
        }
        if (pictures.store == null || mark != source.mark) {
            val wrong = pictures.store
            pictures.store = null
            pictures.bitmaps.evictAll()
            pictures.store = withContext(Dispatchers.IO) {
                wrong?.close()
                shelf.open(source.mark)
            }
            mark = source.mark
        }
        val store = pictures.store ?: return
        if (name != null) withContext(Dispatchers.IO) { shelf.rememberName(name, source.mark) }
        val step = source.timesMs.last() / source.timesMs.size
        SkipDiary.note(
            "seek pictures: ${store.size} there, ${source.timesMs.size} key pictures, $step ms apart, ${source.coding.decoder}, " +
                "known ${SystemClock.elapsedRealtime() - sinceMs} ms after the first picture"
        )
        pictures.maker?.let { noteMade(pictures) }
        val maker = SeekPictureMaker(
            source = source,
            store = store,
            shrinker = pictures.shrinker,
            positionMs = { currentPlaybackPositionMs() ?: 0L },
            soughtMs = seekPictureView::placesMs,
            isTimeFor = { isTimeFor(it, pictures) },
            nowMs = SystemClock::elapsedRealtime,
        )
        pictures.maker = maker
        coroutineScope {
            val first = launch { noteFirst(maker, sinceMs) }
            maker.run()
            first.cancel()
        }
        SkipDiary.note("seek pictures: too many could not be read or made")
        pictures.shrinker.rest()
        delay(AGAIN_AFTER_MS)
    }
}

/** Tells the diary how long the viewer would have had to wait for them. */
private suspend fun noteFirst(maker: SeekPictureMaker, sinceMs: Long) {
    for (count in intArrayOf(1, 12, 40)) {
        while (maker.made < count) delay(LOOK_AGAIN_MS)
        SkipDiary.note("seek pictures: $count made ${SystemClock.elapsedRealtime() - sinceMs} ms after the first picture, ${maker.madeInMs / maker.made} ms for each")
    }
}

/** The key pictures of the video at [url]. What the player has loaded of them is not asked of the server again. */
private suspend fun PlayerRuntimeController.openKeyPictures(url: String, headers: Map<String, String>): KeyPictureSource? {
    val server = videoToSearch(url, headers)
    val uri = Uri.parse(url)
    val file = object : ByteRangeSource {
        override fun isSlowToAnswer(): Boolean = server.isSlowToAnswer()
        override suspend fun read(start: Long, length: Int): ByteArray? =
            withContext(Dispatchers.IO) { ParallelRangeDataSource.holdLoaded(uri)?.use { it.read(start, length) } }
                ?: server.read(start, length)
    }
    // The search for recaps reads the same index, and most of the time it has done so before the video plays.
    if (recapSkipJob?.isActive == true) withTimeoutOrNull(INDEX_PATIENCE_MS) {
        while (indexOfVideo?.first != url) delay(LOOK_SOON_MS)
    }
    val known = indexOfVideo?.takeIf { it.first == url }?.second
    return withContext(Dispatchers.Default) {
        (if (known != null) MatroskaKeyPictures.of(known.readingFrom(file)) else MatroskaKeyPictures.open(file)) ?: ExtractorKeyPictures.open(file)
    }
}

private suspend fun PlayerRuntimeController.takeLoadedPictures(pictures: SeekPictures) {
    val loaded = pictures.loaded ?: return
    while (!hasRenderedFirstFrame) delay(LOOK_EVERY_MS)
    if (!withContext(Dispatchers.IO) { NativePictures.isLoaded }) return
    val store = withContext(Dispatchers.IO) {
        val file = File(File(context.cacheDir, FOLDER), "loaded.pictures")
        file.delete()
        SeekPictureStore.open(file)
    } ?: return
    pictures.store = store
    loaded.isThere = { store.nearest(it, LoadedKeyPictures.STEP_MS / 2) != null }
    var failures = 0
    while (failures < MOST_FAILURES) {
        val taken = loaded.next()
        while (!isTimeFor(PictureNeed.GAP, pictures)) delay(LOOK_EVERY_MS)
        val jpeg = pictures.shrinker.shrink(taken.coding, taken.stored, PictureNeed.GAP)
        if (jpeg == null) {
            failures++
        } else {
            failures = 0
            store.add(taken.timeMs, jpeg)
            pictures.made++
        }
        delay(REST_MS)
    }
}

/** Has the player's pictures copied as well, where nothing else can be read of a video. */
internal fun PlayerRuntimeController.withLoadedKeyPictures(factory: ExtractorsFactory): ExtractorsFactory {
    val loaded = seekPictures?.loaded ?: return factory
    return VideoPictureExtractorsFactory(factory, VideoPictureLog(), loaded)
}

/** True when playback has more than it needs right now, of the connection, the processor and the memory. */
private fun PlayerRuntimeController.isTimeFor(need: PictureNeed, pictures: SeekPictures): Boolean {
    if (!hasRenderedFirstFrame || isInBackground || isReleasingPlayer || isStartHeld || isAutomaticSkipUnderWay) return false
    if (if (need.isUrgent) pictures.isOutOfMemory else pictures.isShortOfMemory) return false
    // Where the viewer looks for a place, a missing picture is worse than one more that is made after the video had to rest.
    if (need != PictureNeed.SOUGHT && SystemClock.elapsedRealtime() < pictures.restsUntilMs) return false
    // Whether the episode opens with a recap is found out by looking at pictures, too, and that decides where it goes on.
    if (need == PictureNeed.NEAR && recapParts?.run { isCardAwaited || isLookingCloser } == true) return false
    if (_playbackTimeline.value.isLive) return false
    val positionMs = currentPlaybackPositionMs() ?: return false
    val aheadMs = loadedAheadMs()
    val leftMs = currentPlaybackDurationMs() - positionMs
    if (leftMs > 0L && aheadMs >= leftMs - 1_000L) return true
    return aheadMs >= when (need) {
        // It is one, and as much as the player loads in some milliseconds.
        PictureNeed.SOUGHT -> 0L
        PictureNeed.NEAR -> LEAST_FOR_NEAR_MS
        // While the player fills up its memory, it has the connection to itself until there is plenty.
        else -> if (!isUsingMpvEngine() && _exoPlayer?.isLoading == true) PLENTY_MS else ENOUGH_MS
    }
}

private fun PlayerRuntimeController.loadedAheadMs(): Long =
    if (isUsingMpvEngine()) ((mpvView?.demuxerCacheDurationSec() ?: 0.0) * 1_000).toLong()
    else _exoPlayer?.run { bufferedPosition - currentPosition } ?: 0L

/** Has it all rest when the video suffers, whatever the reason. */
private suspend fun PlayerRuntimeController.watchPlayback(pictures: SeekPictures) {
    fun rest(ms: Long, why: String) {
        pictures.maker?.stopReading()
        pictures.restsUntilMs = SystemClock.elapsedRealtime() + ms
        SkipDiary.note("seek pictures: resting for ${ms / 1_000} s, as $why")
    }
    val waits = PlaybackWaits { tookMs ->
        // Whether it was these pictures or not.
        pictures.stops++
        rest(REST_AFTER_STOP_MS * pictures.stops * pictures.stops, "the video had to stop for $tookMs ms")
    }
    var heard: Player? = null
    var dropped = 0
    var restAfterDropsMs = REST_AFTER_DROPS_MS
    var isShortageNoted = false
    val memory = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    try {
        while (true) {
            val player = _exoPlayer.takeIf { hasRenderedFirstFrame }
            if (player != null && player !== heard) {
                heard?.removeListener(waits)
                player.addListener(waits)
                heard = player
                dropped = player.videoDecoderCounters?.droppedBufferCount ?: 0
            }
            val made = pictures.maker?.made ?: pictures.made
            delay(WATCH_EVERY_MS)
            if (memory != null) {
                val now = ActivityManager.MemoryInfo().also(memory::getMemoryInfo)
                val isShort = now.lowMemory || now.availMem < now.threshold + SPARE_BYTES
                if (isShort && !pictures.isShortOfMemory && !isShortageNoted) {
                    SkipDiary.note("seek pictures: waiting, as only ${now.availMem / 1024 / 1024} MB of memory are left")
                    isShortageNoted = true
                }
                pictures.isShortOfMemory = isShort
                pictures.isOutOfMemory = now.availMem < LEAST_BYTES
            }
            val droppedNow = player?.videoDecoderCounters?.droppedBufferCount ?: 0
            val more = droppedNow - dropped
            dropped = droppedNow
            // A jump drops some by itself.
            if (more <= 0 || SystemClock.elapsedRealtime() - pictures.jumpedAtMs < AFTER_JUMP_MS) continue
            if ((pictures.maker?.made ?: pictures.made) == made) continue
            pictures.droppedMeanwhile += more
            if (more >= MANY_DROPPED) {
                rest(restAfterDropsMs, "$more pictures of the video were dropped")
                restAfterDropsMs *= 2
            }
        }
    } finally {
        heard?.removeListener(waits)
    }
}

/** What the video needs to go on at another place comes before any little picture. */
internal fun PlayerRuntimeController.letJumpGoFirst() {
    val pictures = seekPictures ?: return
    pictures.jumpedAtMs = SystemClock.elapsedRealtime()
    pictures.maker?.stopReading()
}

/** Moves the seek bar and the little picture, but not the video yet. */
internal fun PlayerRuntimeController.previewSeekTo(positionMs: Long) {
    val target = positionMs.coerceIn(0L, currentPlaybackDurationMs().takeIf { it >= 0L } ?: Long.MAX_VALUE)
    pendingPreviewSeekPosition = target
    updatePlaybackTimeline(currentPosition = target)
    showSeekPicture(target, isHeld = heldSeekFromMs != null)
    if (_uiState.value.showControls) showControlsTemporarily() else showSeekOverlayTemporarily()
}

/**
 * Shows what is at [soughtMs], for as long as the seek bar stays. One that is missing there is made next, unless the video
 * [isThereSoon] itself.
 */
internal fun PlayerRuntimeController.showSeekPicture(soughtMs: Long, isHeld: Boolean = false, isThereSoon: Boolean = false) {
    val pictures = seekPictures ?: return
    val view = seekPictureView
    view.moveTo(soughtMs, isHeld)
    showClosest(pictures)
    // Where none can come any more, there is nothing to wait for.
    fun isWorthShowing() = pictures.canCome && !isThereSoon || view.bitmap != null || seekPictureJob?.isActive == true
    view.isShown = isWorthShowing()
    pictures.maker?.hurry()
    view.job?.cancel()
    view.job = scope.launch {
        val untilMs = SystemClock.elapsedRealtime() + SHOWN_MS
        while (SystemClock.elapsedRealtime() < untilMs) {
            delay(LOOK_AGAIN_MS)
            // A key that is held tells every 50 ms that it still is.
            if (SystemClock.elapsedRealtime() - view.movedAtMs > LONGEST_STEP_MS) view.pace = 0f
            // A closer one can come in while the viewer waits.
            showClosest(pictures)
            view.isShown = isWorthShowing()
        }
        view.isShown = false
    }
}

/** The one that is not at hand is there a moment later. Until then the last one stays. */
private fun PlayerRuntimeController.showClosest(pictures: SeekPictures) {
    val view = seekPictureView
    val timeMs = pictures.store?.nearest(view.soughtMs, if (view.pace != 0f) FARTHEST_WHILE_HELD_MS else FARTHEST_MS)
    val store = pictures.store
    if (timeMs == null || store == null) {
        view.pictureMs = null
        view.bitmap = null
        return
    }
    if (timeMs == view.pictureMs) return
    val bitmap = pictures.bitmaps.get(timeMs)
    if (bitmap != null) {
        view.pictureMs = timeMs
        view.bitmap = bitmap
        return
    }
    // One at a time; the next one is then that of the place the viewer has got to by then.
    if (seekPictureJob?.isActive == true) return
    seekPictureJob = scope.launch {
        val decoded = withContext(Dispatchers.Default) { store.read(timeMs)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } } ?: return@launch
        pictures.bitmaps.put(timeMs, decoded)
        if (seekPictures !== pictures || pictures.store !== store) return@launch
        view.pictureMs = timeMs
        view.bitmap = decoded
        seekPictureJob = null
        showClosest(pictures)
    }
}

private fun PlayerRuntimeController.hideSeekPicture() {
    seekPictureJob?.cancel()
    seekPictureJob = null
    seekPictureView.run {
        job?.cancel()
        isShown = false
        bitmap = null
        pictureMs = null
    }
}

/** Where to go when the viewer lets go of a held key at [soughtMs]: to the picture that they have seen, if it is close. */
internal fun PlayerRuntimeController.placeOfSeekPicture(soughtMs: Long): Long {
    if (!seekPictureView.isShown) return soughtMs
    return seekPictures?.store?.nearest(soughtMs, CLOSE_MS) ?: soughtMs
}

private const val FOLDER = "seek-pictures"
private const val LOOK_EVERY_MS = 500L
private const val LOOK_SOON_MS = 50L
private const val LOOK_AGAIN_MS = 80L

/** How long the search for recaps may take to read the index before it is read here. */
private const val INDEX_PATIENCE_MS = 1_500L
private const val AGAIN_AFTER_MS = 300_000L
private const val MOST_ATTEMPTS = 3
private const val MOST_FAILURES = 6
private const val REST_MS = 500L

/** How much of the video is loaded ahead before anything else is read. The few that are needed soon take a second of it. */
private const val LEAST_FOR_NEAR_MS = 3_000L
private const val ENOUGH_MS = 10_000L
private const val PLENTY_MS = 20_000L

private const val WATCH_EVERY_MS = 5_000L
private const val REST_AFTER_STOP_MS = 180_000L
private const val REST_AFTER_DROPS_MS = 30_000L
private const val MANY_DROPPED = 5
private const val AFTER_JUMP_MS = 10_000L

/** What it takes to decode a picture of 3840 times 2160 points, and some more. */
private const val SPARE_BYTES = 64L * 1024 * 1024

/** With less than this left on the device, not even those are made that the viewer looks for. */
private const val LEAST_BYTES = 96L * 1024 * 1024

/** What it takes to read and make one, more or less, how often one gets done, and the longest time between two steps of a held key. */
private const val MAKING_MS = 300f
private const val EVERY_MS = 150f
private const val LONGEST_STEP_MS = 250L

/** As long as the seek bar stays. */
private const val SHOWN_MS = 1_500L

/** At first they are up to two minutes apart. One that is farther away than this does not tell of the place any more. */
private const val FARTHEST_MS = 30_000L

/** Unless the viewer rushes past. */
private const val FARTHEST_WHILE_HELD_MS = 60_000L
private const val CLOSE_MS = 6_000L
