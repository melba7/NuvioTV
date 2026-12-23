@file:androidx.annotation.OptIn(UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.StreamKey
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import com.nuvio.tv.core.recap.PictureUse
import java.nio.ByteBuffer

/**
 * A part of the video to leave out: whatever is shown from [startUs] up to [endUs]. It has to have a
 * picture that can be decoded without the ones before it (a key picture) not long before [endUs].
 */
internal data class SeamlessCut(val startUs: Long, val endUs: Long)

/**
 * The parts to leave out of the video being played, without a jump.
 *
 * A jump empties the decoders and the sound, and the picture stands still until both have filled
 * up again. A cut takes the part out of what the player has loaded already instead: right after the
 * last picture before the part, the decoders are handed the first one after it. The sound runs on
 * without a gap, and the player's clock moves on with it: the audio sink follows a gap in the times
 * of the sound it is given, at the moment the sound after the gap is heard.
 *
 * The first picture after a part can hardly ever be decoded by itself. The ones it needs, from the
 * key picture before it on, are decoded as well, but never shown. The same goes for a jump, and in
 * both cases those that no other picture needs are left out, as that takes half as long.
 *
 * [planned] is set from the main thread. The rest happens on the playback thread.
 */
internal class SeamlessCuts(private val note: (String) -> Unit = {}) {

    /** The parts to leave out, in order, without overlaps. */
    @Volatile
    var planned: List<SeamlessCut> = emptyList()

    /** The parts left out since playback last started or jumped. */
    @Volatile
    var made: List<SeamlessCut> = emptyList()
        private set

    /** All parts that may be left out later on, as well as their edges are known by now. */
    @Volatile
    var expected: List<SeamlessCut> = emptyList()

    /** True once there are words to look for parts in. Until then, reading those comes first. */
    @Volatile
    var isLooking = false

    /**
     * How far the video has to be loaded at [positionUs]. The end of a part shows in the pictures
     * once they are loaded, and that has to be before the part starts; and to leave it out, what
     * comes after it must be there as well.
     */
    fun neededUntilUs(positionUs: Long): Long {
        if (!isLooking) return 0L
        var neededUs = positionUs + LOAD_AHEAD_US
        for (part in expected) {
            if (part.startUs - positionUs in 0..LOOK_AHEAD_US && part.endUs - part.startUs <= LONGEST_US) {
                neededUs = maxOf(neededUs, part.endUs + LOAD_AFTER_PART_US)
            }
        }
        return neededUs
    }

    internal fun startOver() {
        if (made.isNotEmpty()) made = emptyList()
    }

    internal fun add(cut: SeamlessCut) {
        made = made + cut
        note("cut: leaving out ${cut.startUs / 1_000}-${cut.endUs / 1_000} ms")
    }

    internal fun refuse(cut: SeamlessCut, reason: String) {
        note("cut: ${cut.startUs / 1_000}-${cut.endUs / 1_000} ms not possible, $reason")
    }

    private companion object {
        const val LOAD_AHEAD_US = 75_000_000L
        const val LOOK_AHEAD_US = 60_000_000L
        const val LOAD_AFTER_PART_US = 10_000_000L

        /** More than this does not fit into memory next to what the player keeps anyway. */
        const val LONGEST_US = 90_000_000L
    }
}

/** Plays [mediaSource] without the parts in [cuts]. */
internal class CuttingMediaSource(
    mediaSource: MediaSource,
    private val cuts: SeamlessCuts,
) : WrappingMediaSource(mediaSource) {

    override fun createPeriod(
        id: MediaSource.MediaPeriodId,
        allocator: Allocator,
        startPositionUs: Long,
    ): MediaPeriod = CuttingMediaPeriod(mediaSource.createPeriod(id, allocator, startPositionUs), cuts)

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        mediaSource.releasePeriod((mediaPeriod as CuttingMediaPeriod).mediaPeriod)
    }

    override fun onChildSourceInfoRefreshed(timeline: Timeline) {
        refreshSourceInfo(timeline)
    }
}

internal class CuttingMediaPeriod(
    val mediaPeriod: MediaPeriod,
    private val cuts: SeamlessCuts,
) : MediaPeriod, MediaPeriod.Callback {

    private var callback: MediaPeriod.Callback? = null

    /** Where playback last started: at the beginning, or where the viewer jumped to. */
    private var startedAtUs = 0L

    /** The parts left out since then. Both streams leave out exactly the same. */
    private var made = emptyList<SeamlessCut>()
    private var refused: SeamlessCut? = null
    private var streams = emptyList<CuttingSampleStream>()

    /** False once a key picture has gone by that a decoder cannot be made to go on at, see [CleanStart]. */
    private var hasCleanStarts = true

    override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
        this.callback = callback
        startOver(positionUs)
        mediaPeriod.prepare(this, positionUs)
    }

    override fun maybeThrowPrepareError() {
        mediaPeriod.maybeThrowPrepareError()
    }

    override fun getTrackGroups(): TrackGroupArray = mediaPeriod.getTrackGroups()

    override fun getStreamKeys(trackSelections: List<ExoTrackSelection>): List<StreamKey> =
        mediaPeriod.getStreamKeys(trackSelections)

    override fun selectTracks(
        selections: Array<ExoTrackSelection?>,
        mayRetainStreamFlags: BooleanArray,
        streams: Array<SampleStream?>,
        streamResetFlags: BooleanArray,
        positionUs: Long,
    ): Long {
        val before = streams.copyOf()
        val childStreams = arrayOfNulls<SampleStream>(streams.size)
        for (index in streams.indices) {
            childStreams[index] = (before[index] as? CuttingSampleStream)?.child ?: before[index]
        }
        val selectedPositionUs =
            mediaPeriod.selectTracks(selections, mayRetainStreamFlags, childStreams, streamResetFlags, positionUs)

        // A stream that was being read already and starts over means that all of them do.
        var startsOver = this.streams.isEmpty()
        for (index in streams.indices) {
            val child = childStreams[index]
            val wrapper = before[index] as? CuttingSampleStream
            streams[index] = when {
                child == null -> null
                wrapper?.child === child -> {
                    if (streamResetFlags[index]) startsOver = true
                    wrapper
                }
                else -> {
                    val mimeType = selections[index]?.selectedFormat?.sampleMimeType
                    when (MimeTypes.getTrackType(mimeType)) {
                        C.TRACK_TYPE_VIDEO -> CuttingSampleStream(child, mimeType, isVideo = true)
                        C.TRACK_TYPE_AUDIO -> CuttingSampleStream(child, mimeType, isVideo = false)
                        // Subtitles are shown by the clock, which passes over the part by itself.
                        else -> child
                    }
                }
            }
        }
        this.streams = streams.filterIsInstance<CuttingSampleStream>()
        if (startsOver) startOver(selectedPositionUs)
        return selectedPositionUs
    }

    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
        mediaPeriod.discardBuffer(positionUs, toKeyframe)
    }

    override fun readDiscontinuity(): Long {
        val positionUs = mediaPeriod.readDiscontinuity()
        if (positionUs != C.TIME_UNSET) startOver(positionUs)
        return positionUs
    }

    override fun seekToUs(positionUs: Long): Long {
        val soughtUs = mediaPeriod.seekToUs(positionUs)
        startOver(soughtUs)
        return soughtUs
    }

    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long =
        mediaPeriod.getAdjustedSeekPositionUs(positionUs, seekParameters)

    override fun getBufferedPositionUs(): Long = mediaPeriod.getBufferedPositionUs()

    override fun getNextLoadPositionUs(): Long = mediaPeriod.getNextLoadPositionUs()

    override fun continueLoading(loadingInfo: LoadingInfo): Boolean = mediaPeriod.continueLoading(loadingInfo)

    override fun isLoading(): Boolean = mediaPeriod.isLoading()

    override fun reevaluateBuffer(positionUs: Long) {
        mediaPeriod.reevaluateBuffer(positionUs)
    }

    override fun onPrepared(mediaPeriod: MediaPeriod) {
        callback?.onPrepared(this)
    }

    override fun onContinueLoadingRequested(mediaPeriod: MediaPeriod) {
        callback?.onContinueLoadingRequested(this)
    }

    private fun startOver(positionUs: Long) {
        startedAtUs = positionUs
        made = emptyList()
        refused = null
        streams.forEach { it.startOver() }
        cuts.startOver()
    }

    /** The part to leave out that the sample at [timeUs] belongs to, if there is one. */
    private fun cutAt(timeUs: Long): SeamlessCut? {
        made.forEach { if (timeUs >= it.startUs && timeUs < it.endUs) return it }
        val cut = cuts.planned.firstOrNull { timeUs >= it.startUs && timeUs < it.endUs } ?: return null
        // The viewer went to a place inside the part, or one of the streams has gone into it.
        if (startedAtUs >= cut.startUs || streams.any { it.furthestUs >= cut.startUs }) return null
        val loadedUntilUs = mediaPeriod.getBufferedPositionUs()
        val problem = when {
            // Without sound the clock runs by itself, and would not move on with the pictures.
            streams.none { !it.isVideo } -> "there is no sound"
            !hasCleanStarts -> "its key pictures lean on others"
            loadedUntilUs != C.TIME_END_OF_SOURCE && loadedUntilUs < cut.endUs + LOADED_AFTER_US ->
                "loaded until ${loadedUntilUs / 1_000} ms"
            else -> null
        }
        if (problem != null) {
            if (refused != cut) cuts.refuse(cut, problem)
            refused = cut
            return null
        }
        made = made + cut
        cuts.add(cut)
        return cut
    }

    private inner class CuttingSampleStream(
        val child: SampleStream,
        private val mimeType: String?,
        val isVideo: Boolean,
    ) : SampleStream {

        /** The latest time handed on since playback last started. */
        var furthestUs = Long.MIN_VALUE
            private set
        private var leftOut: SeamlessCut? = null
        private var needsKeyPicture = false

        /** The next picture is the first one that the decoder is given after a cut. */
        private var isJoint = false
        private val pictureUse = when (mimeType) {
            MimeTypes.VIDEO_H264 -> PictureUse(isHevc = false)
            MimeTypes.VIDEO_H265 -> PictureUse(isHevc = true)
            else -> null
        }
        private val head = ByteArray(HEAD_BYTES)
        private var picturesSeen = 0

        fun startOver() {
            furthestUs = Long.MIN_VALUE
            leftOut = null
            needsKeyPicture = false
            isJoint = false
        }

        override fun isReady(): Boolean = child.isReady()

        override fun maybeThrowError() {
            child.maybeThrowError()
        }

        override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
            val formatOnly = readFlags and SampleStream.FLAG_REQUIRE_FORMAT != 0
            if (!formatOnly && (cuts.planned.isNotEmpty() || made.isNotEmpty())) {
                val stopped = leaveOut(formatHolder, buffer)
                if (stopped != null) return stopped
            }
            val result = child.readData(formatHolder, buffer, readFlags)
            if (result == C.RESULT_BUFFER_READ && !buffer.isEndOfStream && readFlags and SampleStream.FLAG_PEEK == 0) {
                furthestUs = maxOf(furthestUs, buffer.timeUs)
                if (isVideo) onPicture(buffer, buffer.data.takeIf { readFlags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0 })
            }
            return result
        }

        /** Has a look at a picture that the player has read into [buffer], before it is decoded. */
        private fun onPicture(buffer: DecoderInputBuffer, picture: ByteBuffer?) {
            val cut = leftOut?.takeIf { buffer.timeUs < it.endUs }
            if (picture != null) {
                if (buffer.isKeyFrame && hasCleanStarts) hasCleanStarts = CleanStart.isPossible(mimeType, picture)
                if (isJoint) CleanStart.mark(mimeType, picture)
                isJoint = false
                val isShown = cut == null && buffer.timeUs >= startedAtUs
                // The player does not decode it when it is not shown either.
                if (!isNeededByOthers(picture) && !isShown) buffer.addFlag(C.BUFFER_FLAG_NOT_DEPENDED_ON)
            }
            if (cut != null) buffer.timeUs = timeNotShown(buffer.timeUs, cut)
        }

        private fun isNeededByOthers(picture: ByteBuffer): Boolean {
            val use = pictureUse ?: return true
            val length = minOf(picture.position(), HEAD_BYTES)
            picture.duplicate().apply { position(0) }.get(head, 0, length)
            picturesSeen++
            return use.isNeededByOthers(head, 0, length) || picturesSeen <= ENOUGH_TO_TELL
        }

        /**
         * Goes past the samples of a part to leave out. Returns null when the next sample is to be
         * read, or else what there was to read in its place.
         */
        private fun leaveOut(formatHolder: FormatHolder, buffer: DecoderInputBuffer): Int? {
            while (true) {
                val next = child.readData(formatHolder, buffer, LOOK_AT_NEXT)
                if (next != C.RESULT_BUFFER_READ) {
                    // Nothing has been read into the buffer, so it must not look as if it had.
                    if (leftOut != null) buffer.setFlags(0)
                    return next
                }
                if (buffer.isEndOfStream) return next
                val cut = cutAt(buffer.timeUs)
                if (cut != null && cut != leftOut) {
                    leftOut = cut
                    needsKeyPicture = isVideo
                    // Goes to the last key picture, or piece of sound, that starts before the end.
                    if (child.skipData(cut.endUs) > 0) continue
                }
                if (!needsKeyPicture) return null
                if (buffer.isKeyFrame) {
                    needsKeyPicture = false
                    isJoint = true
                    return null
                }
                // It needs a picture that has been left out.
                child.readData(formatHolder, buffer, SampleStream.FLAG_OMIT_SAMPLE_DATA)
            }
        }

        /**
         * The time to give a picture of [cut] that is only there to decode others with. The player
         * decodes but does not show what comes before the place it started from.
         */
        private fun timeNotShown(timeUs: Long, cut: SeamlessCut): Long =
            startedAtUs - NOT_SHOWN_US - (cut.endUs - timeUs)

        override fun skipData(positionUs: Long): Int = child.skipData(positionUs)
    }

    private companion object {
        const val NOT_SHOWN_US = 1_000_000L

        /** What a picture is for is told at its beginning, behind the notes and settings that can come first. */
        const val HEAD_BYTES = 4 * 1024

        /** Some videos have pictures in several layers. After this many each of them has shown up. */
        const val ENOUGH_TO_TELL = 16

        /** With less than this loaded after the part, playback would stop there to load more. */
        const val LOADED_AFTER_US = 2_500_000L
        const val LOOK_AT_NEXT = SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA
    }
}
