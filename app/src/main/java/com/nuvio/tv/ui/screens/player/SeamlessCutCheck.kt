package com.nuvio.tv.ui.screens.player

/**
 * Checks after every cut that picture and sound really go on. Video decoders differ from one device
 * to the next: where one hangs, playback is set going again, and parts are jumped over from then on.
 */
internal class SeamlessCutCheck {
    private var checked: SeamlessCut? = null
    private var startedAtMs = NOT_CHECKING
    private var startPositionMs = 0L
    private var startPictures = 0

    /** How long the picture has stood still at the most since shortly before the cut. */
    private var longestStillMs = 0L
    private var picturesBefore = 0
    private var newPictureAtMs = NOT_CHECKING

    /** False once playback has hung at a cut. */
    var worksHere = true
        private set

    /** How playback went in the first moment after a cut. */
    class Verdict(val goesOn: Boolean, val pictures: Int, val progressMs: Long, val longestStillMs: Long)

    /** True around a cut, when it takes frequent looks to see how smoothly playback goes past it. */
    fun wantsFrequentLooks(made: SeamlessCut?, positionMs: Long): Boolean =
        made != null && (startedAtMs != NOT_CHECKING || (made != checked && positionMs >= made.startUs / 1_000 - WATCH_BEFORE_MS))

    /**
     * Called often while playing, with the cut made last and the number of pictures shown so far.
     * Returns its verdict once for every cut, a moment after playback has gone past it.
     */
    fun look(made: SeamlessCut?, positionMs: Long, picturesShown: Int, nowMs: Long, isPlaying: Boolean): Verdict? {
        if (made == null) {
            // The viewer has jumped, which sets everything going again anyway.
            checked = null
            startedAtMs = NOT_CHECKING
            newPictureAtMs = NOT_CHECKING
            return null
        }
        if (made != checked) {
            if (wantsFrequentLooks(made, positionMs)) watch(picturesShown, nowMs, isPlaying) else newPictureAtMs = NOT_CHECKING
            if (positionMs < made.endUs / 1_000 - POSITION_SLACK_MS) return null
            checked = made
            begin(positionMs, picturesShown, nowMs)
            return null
        }
        if (startedAtMs == NOT_CHECKING) return null
        watch(picturesShown, nowMs, isPlaying)
        if (!isPlaying) {
            // Paused or loading: judged from where it goes on.
            begin(positionMs, picturesShown, nowMs)
            return null
        }
        if (nowMs - startedAtMs < JUDGE_AFTER_MS) return null
        startedAtMs = NOT_CHECKING
        val pictures = picturesShown - startPictures
        val progressMs = positionMs - startPositionMs
        val goesOn = pictures >= MIN_PICTURES && progressMs >= MIN_PROGRESS_MS
        if (!goesOn) worksHere = false
        newPictureAtMs = NOT_CHECKING
        return Verdict(goesOn, pictures, progressMs, longestStillMs)
    }

    private fun watch(picturesShown: Int, nowMs: Long, isPlaying: Boolean) {
        if (newPictureAtMs == NOT_CHECKING) longestStillMs = 0L
        if (newPictureAtMs == NOT_CHECKING || !isPlaying || picturesShown != picturesBefore) newPictureAtMs = nowMs
        else longestStillMs = maxOf(longestStillMs, nowMs - newPictureAtMs)
        picturesBefore = picturesShown
    }

    /** Playback did not even get past the cut. */
    fun giveUp() {
        worksHere = false
    }

    private fun begin(positionMs: Long, picturesShown: Int, nowMs: Long) {
        startedAtMs = nowMs
        startPositionMs = positionMs
        startPictures = picturesShown
    }

    private companion object {
        const val NOT_CHECKING = -1L
        const val POSITION_SLACK_MS = 300L
        const val WATCH_BEFORE_MS = 500L
        const val JUDGE_AFTER_MS = 1_200L

        /** Even slow film shows 20 pictures in that time. */
        const val MIN_PICTURES = 5
        const val MIN_PROGRESS_MS = 300L
    }
}
