package com.nuvio.tv.ui.screens.player

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.media3.common.Player
import com.nuvio.tv.core.recap.MatroskaSubtitleTextReader
import com.nuvio.tv.core.recap.SkipDiary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the screen shows above the seek bar while the viewer looks for a place. Only used on the main thread. */
internal class SeekPictureView {
    class Shown(val bitmap: Bitmap, val soughtMs: Long)

    var shown by mutableStateOf<Shown?>(null)

    /** Where the seek bar is on the screen. */
    var bar by mutableStateOf<Rect?>(null)

    var job: Job? = null
}

/** The little pictures of the video at [url], and what is under way to get more of them. */
internal class SeekPictures(val url: String) {
    val store = SeekPictureStore()
    val taker = SeekPictureTaker(store)
    val small = SmallPictures()
    var job: Job? = null

    /** A picture that is being read out of the file right now. */
    var reading: Job? = null

    /** True once the video had to stop by itself, as the connection has nothing to spare then. */
    var isConnectionBusy = false
    var fromFile = 0
    var fromPlayer = 0
}

/**
 * Begins to collect little pictures of the video that is opened. It never gets in the way of playback: the ones close by
 * come out of what the player loads anyway, and others are only read, one at a time, while enough of the video is loaded.
 */
internal fun PlayerRuntimeController.startSeekPictures(url: String) {
    if (seekPictures?.url == url) return
    stopSeekPictures()
    val headers = currentHeaders.toMap()
    val pictures = SeekPictures(url)
    seekPictures = pictures
    pictures.job = scope.launch {
        try {
            coroutineScope {
                launch { quietly(pictures) { makeSmaller(pictures) } }
                launch { quietly(pictures) { watchConnection(pictures) } }
                if (isReadableInPieces(url)) launch { quietly(pictures) { readFromFile(pictures, headers) } }
            }
        } finally {
            withContext(NonCancellable + SmallPictures.thread) { pictures.small.release() }
        }
    }
}

internal fun PlayerRuntimeController.stopSeekPictures() {
    hideSeekPicture()
    val pictures = seekPictures ?: return
    seekPictures = null
    pictures.job?.cancel()
    if (pictures.store.size > 0) {
        SkipDiary.note(
            "seek pictures: ${pictures.fromPlayer} from what was loaded, ${pictures.fromFile} read, ${pictures.store.bytes / 1024} KB"
        )
    }
}

/** A failure ends the collecting of these, and nothing else. */
private suspend fun quietly(pictures: SeekPictures, block: suspend () -> Unit) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        pictures.taker.isWanted = false
        SkipDiary.note("seek pictures: stopped, ${error.javaClass.simpleName} ${error.message}")
    }
}

private suspend fun PlayerRuntimeController.makeSmaller(pictures: SeekPictures) {
    var failures = 0
    while (true) {
        val taken = withTimeoutOrNull(KEEP_DECODER_MS) { pictures.taker.waiting.receive() } ?: run {
            withContext(SmallPictures.thread) { pictures.small.release() }
            pictures.taker.waiting.receive()
        }
        // The start of the video comes first.
        while (!hasRenderedFirstFrame || isInBackground || isShortOfMemory()) delay(LOOK_EVERY_MS)
        try {
            val jpeg = withContext(SmallPictures.thread) {
                pictures.small.make(taken.format, taken.setUp, PictureGroup.Picture(taken.timeMs, taken.bytes))
            }
            if (jpeg != null) {
                pictures.store.add(taken.timeMs, jpeg)
                pictures.fromPlayer++
            }
            failures = 0
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            withContext(SmallPictures.thread) { pictures.small.release() }
            // The TV can have been busy with something else.
            if (++failures >= MOST_FAILURES) throw error
        }
        delay(SHORT_REST_MS)
    }
}

private suspend fun PlayerRuntimeController.watchConnection(pictures: SeekPictures) {
    val waits = PlaybackWaits {
        if (!pictures.isConnectionBusy) SkipDiary.note("seek pictures: no more are read, as the video had to stop")
        pictures.isConnectionBusy = true
    }
    var heard: Player? = null
    try {
        while (true) {
            // What it takes to begin is no stop.
            val player = _exoPlayer.takeIf { hasRenderedFirstFrame }
            if (player != null && player !== heard) {
                heard?.removeListener(waits)
                player.addListener(waits)
                heard = player
            }
            delay(LOOK_EVERY_MS)
        }
    } finally {
        heard?.removeListener(waits)
    }
}

private suspend fun PlayerRuntimeController.readFromFile(pictures: SeekPictures, headers: Map<String, String>) {
    fun mayRead() = hasVideoInStore() && !isInBackground && !pictures.isConnectionBusy && !_playbackTimeline.value.isLive

    // By then the video has begun, and what the skipping needs of it has been read.
    while (!hasRenderedFirstFrame) delay(LOOK_EVERY_MS)
    delay(BEGIN_AFTER_MS)
    while (!mayRead()) delay(LOOK_EVERY_MS)
    val reader = MatroskaSubtitleTextReader(videoToSearch(pictures.url, headers))
    if (!reader.open()) return
    val keysMs = reader.timesOfKeyPictures(0L..Long.MAX_VALUE)
    val video = reader.videoFormat?.forDecoder() ?: return
    val tried = HashSet<Long>()
    var failures = 0
    while (pictures.taker.isWanted && failures < MOST_FAILURES) {
        if (!mayRead() || pictures.store.isFull || isShortOfMemory()) {
            delay(LOOK_EVERY_MS)
            continue
        }
        val keyMs = SeekPictureOrder.next(
            keysMs, _playbackTimeline.value.currentPosition, pendingPreviewSeekPosition, pictures.store, tried::contains
        )
        if (keyMs == null) {
            delay(LOOK_EVERY_MS)
            continue
        }
        val startedMs = SystemClock.elapsedRealtime()
        var isRead = false
        coroutineScope {
            pictures.reading = launch {
                val stored = reader.readKeyPictures(listOf(keyMs))[keyMs]
                tried += keyMs
                if (stored == null) return@launch
                val jpeg = try {
                    withContext(SmallPictures.thread) { pictures.small.make(video.format, video.setUp, video.picture(keyMs, stored)) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    withContext(SmallPictures.thread) { pictures.small.release() }
                    null
                } ?: return@launch
                pictures.store.add(keyMs, jpeg)
                pictures.fromFile++
                isRead = true
            }
        }
        val isStopped = pictures.reading?.isCancelled == true
        pictures.reading = null
        if (isRead) failures = 0 else if (!isStopped) failures++
        delay((SystemClock.elapsedRealtime() - startedMs).coerceIn(SHORT_REST_MS, LONGEST_REST_MS))
    }
    if (failures > 0) SkipDiary.note("seek pictures: no more are read, as that failed")
}

/** What the video needs to go on at another place comes before any little picture. */
internal fun PlayerRuntimeController.letJumpGoFirst() {
    seekPictures?.reading?.cancel()
}

private fun PlayerRuntimeController.isShortOfMemory(): Boolean {
    val memory = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
    return ActivityManager.MemoryInfo().also(memory::getMemoryInfo).lowMemory
}

/** Shows what is at [soughtMs], for as long as the viewer looks for a place and a moment longer. */
internal fun PlayerRuntimeController.showSeekPicture(soughtMs: Long) {
    val store = seekPictures?.store ?: return
    val view = seekPictureView
    view.job?.cancel()
    view.job = scope.launch {
        val untilMs = SystemClock.elapsedRealtime() + SHOWN_MS
        var shownMs = -1L
        while (SystemClock.elapsedRealtime() < untilMs) {
            // A closer one can come in while the viewer waits.
            val kept = store.nearest(soughtMs, FARTHEST_MS)
            if (kept == null) {
                view.shown = null
            } else if (kept.timeMs != shownMs) {
                shownMs = kept.timeMs
                val bitmap = withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(kept.jpeg, 0, kept.jpeg.size) }
                view.shown = bitmap?.let { SeekPictureView.Shown(it, soughtMs) }
            }
            delay(LOOK_AGAIN_MS)
        }
        view.shown = null
    }
}

private fun PlayerRuntimeController.hideSeekPicture() {
    seekPictureView.job?.cancel()
    seekPictureView.shown = null
}

private const val LOOK_EVERY_MS = 1_000L
private const val LOOK_AGAIN_MS = 200L
private const val BEGIN_AFTER_MS = 15_000L
private const val KEEP_DECODER_MS = 5_000L
private const val SHORT_REST_MS = 1_000L
private const val LONGEST_REST_MS = 3_000L
private const val MOST_FAILURES = 4

/** As long as the seek bar stays. */
private const val SHOWN_MS = 1_500L

/** Two minutes apart is how they come in at first. What is farther away than this does not tell of the place any more. */
private const val FARTHEST_MS = 30_000L
