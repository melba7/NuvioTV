package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.recap.SkipDiary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Gives the memory of the video that is loaded ahead back once the app is off the screen. That is some 200 MB, and a TV
 * that runs short of memory closes the largest apps first, so that the viewer would not find the episode as they left it.
 * What the player itself holds is enough to go on at once when they come back, while the rest is loaded again. For the case
 * that the app is closed all the same, the place is stored before that.
 */
internal fun PlayerRuntimeController.letGoOfLoadedVideo() {
    currentPlaybackPositionMs()?.let { SkipDiary.note("the app is off the screen, at $it ms") }
    keepPlace()
    scope.launch {
        repeat(LOOKS) {
            delay(LOOK_EVERY_MS)
            if (!isInBackground) return@launch
            // As long as the player fills up its own memory, it would ask for all of it again.
            if (_exoPlayer?.isLoading == true) return@repeat
            val bytes = withContext(Dispatchers.Default) { ParallelRangeDataSource.letGoOfLoadedChunks() }
            if (bytes > 0L) SkipDiary.note("let go of ${bytes / 1024 / 1024} MB that were loaded ahead")
        }
    }
}

/** Tells the diary that the viewer is back, as the system can close the app while they are away. */
internal fun PlayerRuntimeController.noteReturn() {
    if (isInBackground) currentPlaybackPositionMs()?.let { SkipDiary.note("the app is on the screen again, at $it ms") }
}

/** The system can stop the app from running a few seconds after it has left the screen. */
private const val LOOK_EVERY_MS = 3_000L
private const val LOOKS = 20
