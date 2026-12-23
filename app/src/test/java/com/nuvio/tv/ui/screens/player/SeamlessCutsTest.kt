@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeamlessCutsTest {

    @Test
    fun `leaves the part out of picture and sound alike`() {
        val player = Player(SeamlessCut(startUs = 4_000_000, endUs = 8_000_000))
        player.loadUntil(14_000_000)

        val pictures = player.readPictures()
        val sound = player.readSound()

        assertEquals(listOf(3_960_000L, 8_000_000L), pictures.around(4_000_000))
        // The piece of sound that is heard at the landing starts just before it.
        assertEquals(listOf(3_968_000L, 8_000_000L), sound.around(4_000_000))
        assertTrue(pictures.none { it in 4_000_000L until 8_000_000L })
        assertEquals(listOf(SeamlessCut(4_000_000, 8_000_000)), player.cuts.made)
    }

    @Test
    fun `starts with the sound that is heard at the landing`() {
        val player = Player(SeamlessCut(startUs = 4_000_000, endUs = 6_000_000))
        player.loadUntil(14_000_000)

        // 6 s is not a multiple of the 32 ms that a piece of sound lasts.
        assertEquals(listOf(3_968_000L, 5_984_000L), player.readSound().around(4_000_000))
        assertEquals(listOf(3_960_000L, 6_000_000L), player.readPictures().around(4_000_000))
    }

    @Test
    fun `does nothing when what comes after the part has not been loaded`() {
        val player = Player(SeamlessCut(startUs = 4_000_000, endUs = 8_000_000))
        player.loadUntil(9_000_000)

        assertEquals(listOf(3_960_000L, 4_000_000L), player.readPictures().around(4_000_000))
        // Both streams have to go the same way, also when more has been loaded in the meantime.
        player.loadUntil(14_000_000)
        assertEquals(listOf(3_968_000L, 4_000_000L), player.readSound().around(4_000_000))
        assertTrue(player.cuts.made.isEmpty())
        assertTrue(player.notes.single().contains("not possible"))
    }

    @Test
    fun `sound follows a cut that the pictures have made`() {
        val player = Player(SeamlessCut(startUs = 4_000_000, endUs = 8_000_000))
        player.loadUntil(14_000_000)

        player.readPictures(untilUs = 9_000_000)
        // The plan changes after the cut has begun: too late for this one.
        player.cuts.planned = listOf(SeamlessCut(4_200_000, 9_000_000))
        assertEquals(listOf(3_968_000L, 8_000_000L), player.readSound().around(4_000_000))
    }

    @Test
    fun `a part that is planned too late is played`() {
        val player = Player()
        player.loadUntil(14_000_000)

        player.readSound(untilUs = 4_500_000)
        player.cuts.planned = listOf(SeamlessCut(4_000_000, 8_000_000))

        assertEquals(listOf(3_960_000L, 4_000_000L), player.readPictures().around(4_000_000))
        assertTrue(player.cuts.made.isEmpty())
    }

    @Test
    fun `a viewer who goes into the part sees it`() {
        val player = Player(SeamlessCut(startUs = 4_000_000, endUs = 8_000_000))
        player.loadUntil(14_000_000)
        player.jumpTo(5_000_000)

        assertEquals(5_000_000L, player.readPictures().first())
        assertEquals(5_024_000L, player.readSound().first())
        assertTrue(player.cuts.made.isEmpty())
    }

    @Test
    fun `leaves the part out again after stepping back`() {
        val player = Player(SeamlessCut(startUs = 4_000_000, endUs = 8_000_000))
        player.loadUntil(14_000_000)
        player.readPictures()
        player.readSound()

        player.jumpTo(3_000_000)
        assertTrue(player.cuts.made.isEmpty())
        assertEquals(listOf(3_960_000L, 8_000_000L), player.readPictures().around(4_000_000))
        assertEquals(listOf(3_968_000L, 8_000_000L), player.readSound().around(4_000_000))
        assertEquals(1, player.cuts.made.size)
    }

    @Test
    fun `leaves out several parts one after the other`() {
        val player = Player(SeamlessCut(2_000_000, 4_000_000), SeamlessCut(6_000_000, 10_000_000))
        player.loadUntil(14_000_000)

        val pictures = player.readPictures()
        assertEquals(listOf(1_960_000L, 4_000_000L), pictures.around(2_000_000))
        assertEquals(listOf(5_960_000L, 10_000_000L), pictures.around(6_000_000))
        player.readSound()
        assertEquals(2, player.cuts.made.size)
    }

    @Test
    fun `decodes the pictures that the first one after the part needs, without showing them`() {
        // The last key picture before 7.52 s is the one at 6 s.
        val player = Player(SeamlessCut(startUs = 4_000_000, endUs = 7_520_000))
        player.loadUntil(14_000_000)

        assertEquals(listOf(3_960_000L, 7_520_000L), player.readPictures().around(4_000_000))
        assertEquals((6_000_000L until 7_520_000L step 40_000L).toList(), player.onlyDecoded)
        assertEquals(listOf(3_968_000L, 7_520_000L), player.readSound().around(4_000_000))
    }

    @Test
    fun `has only those of them decoded that others need`() {
        val player = Player(SeamlessCut(startUs = 4_000_000, endUs = 7_520_000))
        player.loadUntil(14_000_000)
        player.readPictures()
        assertEquals(player.onlyDecoded.filterIndexed { index, _ -> index % 2 == 1 }, player.notNeeded)

        // The same goes for a jump, from the key picture before it on.
        player.jumpTo(9_000_000)
        assertEquals(9_000_000L, player.readPictures().first { it >= 9_000_000 })
        assertEquals((8_040_000L until 9_000_000L step 80_000L).toList(), player.notNeeded)
    }

    @Test
    fun `decodes them after a jump too`() {
        val player = Player(SeamlessCut(startUs = 8_000_000, endUs = 11_000_000))
        player.loadUntil(20_000_000)
        player.jumpTo(6_000_000)

        assertEquals(listOf(7_960_000L, 11_000_000L), player.readPictures().around(8_000_000))
        assertEquals((10_000_000L until 11_000_000L step 40_000L).toList(), player.onlyDecoded)
    }

    @Test
    fun `goes on at the next key picture when there is none inside the part`() {
        val player = Player(SeamlessCut(startUs = 4_040_000, endUs = 5_520_000))
        player.loadUntil(14_000_000)

        assertEquals(listOf(4_000_000L, 6_000_000L), player.readPictures().around(4_040_000))
        assertTrue(player.onlyDecoded.isEmpty())
    }

    @Test
    fun `leaves out pictures of the part that are stored behind the landing`() {
        val player = Player(SeamlessCut(startUs = 4_000_000, endUs = 8_000_000), picturesOutOfOrder = true)
        player.loadUntil(14_000_000)

        val pictures = player.readPictures()
        assertTrue(pictures.none { it in 4_000_000L until 8_000_000L })
        assertEquals(8_000_000L, pictures.first { it >= 4_000_000L })
        assertEquals(8_040_000L, pictures[pictures.indexOf(8_000_000L) + 1])
    }

    @Test
    fun `passes on a change of format inside the video`() {
        val player = Player(SeamlessCut(startUs = 4_000_000, endUs = 8_000_000))
        player.loadUntil(7_000_000)
        player.changePictureFormat()
        player.loadUntil(14_000_000)

        assertEquals(listOf(3_960_000L, 8_000_000L), player.readPictures().around(4_000_000))
        assertEquals(2, player.formatsRead)
    }

    @Test
    fun `without sound nothing is left out`() {
        val player = Player(SeamlessCut(startUs = 4_000_000, endUs = 8_000_000), withSound = false)
        player.loadUntil(14_000_000)

        assertEquals(listOf(3_960_000L, 4_000_000L), player.readPictures().around(4_000_000))
    }

    @Test
    fun `tells the decoder of a joint where HEVC pictures lean on both sides of a key picture`() {
        val player = Player(SeamlessCut(startUs = 4_000_000, endUs = 9_000_000), kind = Kind.HEVC_OPEN)
        player.loadUntil(14_000_000)

        assertEquals(listOf(3_960_000L, 9_000_000L), player.readPictures().around(4_000_000))
        assertEquals(1, player.cuts.made.size)
        val heads = listOf(0L, 2_000_000L, 8_000_000L, 10_000_000L, 12_000_000L).map { player.headOf[it] }
        assertEquals(listOf(0x2A, 0x2A, 0x20, 0x2A, 0x2A), heads)
    }

    @Test
    fun `marks every piece of a key picture and nothing else`() {
        fun picture(vararg bytes: Int) = ByteBuffer.allocateDirect(64).apply { bytes.forEach { put(it.toByte()) } }
        val headers = intArrayOf(0, 0, 0, 1, 0x40, 0x01, 0, 0, 1, 0x42, 0x01, 0x2A, 1, 0x2A, 0, 0, 2, 0x2A)
        val picture = picture(*headers, 0, 0, 0, 1, 0x2A, 0x01, 0xAF, 0, 0, 1, 0x2A, 0x01, 0, 0, 1)
        CleanStart.mark(MimeTypes.VIDEO_H265, picture)
        val marked = picture(*headers, 0, 0, 0, 1, 0x20, 0x01, 0xAF, 0, 0, 1, 0x20, 0x01, 0, 0, 1)
        assertEquals(marked.flip(), picture.flip())

        val other = picture(0, 0, 0, 1, 0x2A, 0x01)
        CleanStart.mark(MimeTypes.VIDEO_H264, other)
        assertEquals(picture(0, 0, 0, 1, 0x2A, 0x01).flip(), other.flip())
    }

    @Test
    fun `does nothing in a video whose key pictures lean on others`() {
        val player = Player(SeamlessCut(startUs = 4_000_000, endUs = 8_000_000), kind = Kind.AVC_OPEN)
        player.loadUntil(14_000_000)

        assertEquals(listOf(3_960_000L, 4_000_000L), player.readPictures().around(4_000_000))
        assertTrue(player.notes.single().contains("not possible"))
    }

    @Test
    fun `tells clean starts from other key pictures`() {
        fun picture(vararg bytes: Int) = ByteBuffer.allocate(64).apply { bytes.forEach { put(it.toByte()) } }
        val h264Headers = intArrayOf(0, 0, 0, 1, 0x09, 0xF0, 0, 0, 0, 1, 0x67, 0x64, 0, 0, 0, 1, 0x68, 0xEB, 0, 0, 0, 1, 0x06, 0x05)
        assertTrue(CleanStart.isPossible(MimeTypes.VIDEO_H264, picture(*h264Headers, 0, 0, 0, 1, 0x65, 0x88)))
        assertFalse(CleanStart.isPossible(MimeTypes.VIDEO_H264, picture(*h264Headers, 0, 0, 1, 0x41, 0x9A)))
        val h265Headers = intArrayOf(0, 0, 0, 1, 0x40, 0x01, 0, 0, 0, 1, 0x42, 0x01, 0, 0, 0, 1, 0x44, 0x01)
        assertTrue(CleanStart.isPossible(MimeTypes.VIDEO_H265, picture(*h265Headers, 0, 0, 0, 1, 0x26, 0x01, 0xAF)))
        assertTrue(CleanStart.isPossible(MimeTypes.VIDEO_H265, picture(*h265Headers, 0, 0, 0, 1, 0x2A, 0x01, 0xAF)))
        assertFalse(CleanStart.isPossible(MimeTypes.VIDEO_H265, picture(*h265Headers, 0, 0, 0, 1, 0x02, 0x01, 0xAF)))
        assertFalse(CleanStart.isPossible(MimeTypes.VIDEO_DOLBY_VISION, picture(*h265Headers, 0, 0, 0, 1, 0x2A, 0x01, 0xAF)))
        assertTrue(CleanStart.isPossible(MimeTypes.VIDEO_VP9, picture(0x82, 0x49, 0x83)))
    }

    @Test
    fun `reads to the end of the video`() {
        val player = Player(SeamlessCut(startUs = 4_000_000, endUs = 6_000_000))
        player.loadUntil(8_000_000)
        player.source.finished = true

        val pictures = player.readPictures()
        assertEquals(listOf(3_960_000L, 6_000_000L), pictures.around(4_000_000))
        assertEquals(7_960_000L, pictures.last())
        assertTrue(player.sawEnd)
    }

    private fun List<Long>.around(timeUs: Long): List<Long> {
        val at = indexOfLast { it < timeUs }
        return subList(at, at + 2)
    }

    /** The first bytes of a video's pictures: of key ones, of others, and of those that no other one needs. */
    private enum class Kind(val mimeType: String, val key: Int, val needed: Int, val notNeeded: Int) {
        AVC(MimeTypes.VIDEO_H264, 0x65, 0x41, 0x01),

        /** Pictures shown before a key picture can need ones from after it, and the other way round. */
        AVC_OPEN(MimeTypes.VIDEO_H264, 0x41, 0x41, 0x01),
        HEVC_OPEN(MimeTypes.VIDEO_H265, 0x2A, 0x02, 0x00),
    }

    /** Reads the way the player's renderers do. */
    private class Player(
        vararg planned: SeamlessCut,
        withSound: Boolean = true,
        picturesOutOfOrder: Boolean = false,
        kind: Kind = Kind.AVC,
    ) {
        val notes = mutableListOf<String>()
        val cuts = SeamlessCuts { notes += it }
        val source = LoadedVideo(picturesOutOfOrder, kind)
        val period = CuttingMediaPeriod(source, cuts)
        var formatsRead = 0
        var sawEnd = false

        /** Where playback last started. The player does not show what comes before that. */
        var startedAtUs = 0L
            private set
        val onlyDecoded = mutableListOf<Long>()

        /** The ones among those that it does not even decode. */
        val notNeeded = mutableListOf<Long>()
        val headOf = mutableMapOf<Long, Int>()
        private val streams = arrayOfNulls<SampleStream>(2)

        init {
            cuts.planned = planned.toList()
            period.prepare(object : MediaPeriod.Callback {
                override fun onPrepared(mediaPeriod: MediaPeriod) = Unit
                override fun onContinueLoadingRequested(source: MediaPeriod) = Unit
            }, 0L)
            val selections = arrayOf<ExoTrackSelection?>(
                FixedTrackSelection(TrackGroup(PICTURES.buildUpon().setSampleMimeType(kind.mimeType).build()), 0),
                if (withSound) FixedTrackSelection(TrackGroup(SOUND), 0) else null,
            )
            period.selectTracks(selections, BooleanArray(2), streams, BooleanArray(2), 0L)
        }

        fun loadUntil(timeUs: Long) = source.loadUntil(timeUs)

        fun jumpTo(timeUs: Long) {
            period.seekToUs(timeUs)
            startedAtUs = timeUs
            onlyDecoded.clear()
            notNeeded.clear()
        }

        fun changePictureFormat() = source.changePictureFormat()
        fun readPictures(untilUs: Long = Long.MAX_VALUE): List<Long> = read(streams[0]!!, untilUs)
        fun readSound(untilUs: Long = Long.MAX_VALUE): List<Long> = read(streams[1]!!, untilUs)

        private fun read(stream: SampleStream, untilUs: Long): List<Long> {
            val times = mutableListOf<Long>()
            val formatHolder = FormatHolder()
            val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
            while (true) {
                buffer.clear()
                when (stream.readData(formatHolder, buffer, 0)) {
                    C.RESULT_FORMAT_READ -> formatsRead++
                    C.RESULT_NOTHING_READ -> return times
                    else -> {
                        if (buffer.isEndOfStream) {
                            sawEnd = true
                            return times
                        }
                        // What has been read is the sample itself and not one of those left out.
                        val storedUs = buffer.data!!.getInt(0) * 1_000L
                        if (stream === streams[0]) headOf[storedUs] = buffer.data!!.get(8).toInt()
                        if (stream === streams[0] && buffer.timeUs < startedAtUs) {
                            onlyDecoded += storedUs
                            if (buffer.notDependedOn()) notNeeded += storedUs
                            continue
                        }
                        assertFalse("shown, so decoded", buffer.notDependedOn())
                        assertEquals(storedUs, buffer.timeUs)
                        times += buffer.timeUs
                        if (buffer.timeUs >= untilUs) return times
                    }
                }
            }
        }
    }

    private class Sample(val timeUs: Long, val isKey: Boolean, val head: Int, val format: Format)

    /** The samples of one track, read as media3's own SampleQueue has them read. */
    private class LoadedTrack(
        private var format: Format,
        private val stepUs: Long,
        private val keyEveryUs: Long,
        /** Puts the two pictures before a key picture behind it, as some videos do. */
        private val outOfOrder: Boolean = false,
        private val kind: Kind = Kind.AVC,
    ) {
        private val samples = mutableListOf<Sample>()
        private var next = 0
        private var formatHandedOn: Format? = null
        private var loadedUs = 0L
        val lastUs: Long get() = samples.maxOf { it.timeUs }

        fun loadUntil(timeUs: Long) {
            while (loadedUs < timeUs) {
                val isKey = loadedUs % keyEveryUs == 0L
                val head = if (isKey) kind.key else if (loadedUs / stepUs % 2 == 0L) kind.needed else kind.notNeeded
                val sample = Sample(loadedUs, isKey, head, format)
                val at = if (outOfOrder && sample.isKey) maxOf(samples.size - 2, 0) else samples.size
                samples.add(at, sample)
                loadedUs += stepUs
            }
        }

        fun change(to: Format) {
            format = to
        }

        fun read(formatHolder: FormatHolder, buffer: DecoderInputBuffer, flags: Int, finished: Boolean): Int {
            val sample = samples.getOrNull(next) ?: run {
                if (!finished) return C.RESULT_NOTHING_READ
                buffer.setFlags(C.BUFFER_FLAG_END_OF_STREAM)
                return C.RESULT_BUFFER_READ
            }
            if (flags and SampleStream.FLAG_REQUIRE_FORMAT != 0 || sample.format != formatHandedOn) {
                formatHolder.format = sample.format
                formatHandedOn = sample.format
                return C.RESULT_FORMAT_READ
            }
            buffer.setFlags(if (sample.isKey) C.BUFFER_FLAG_KEY_FRAME else 0)
            buffer.timeUs = sample.timeUs
            if (flags and SampleStream.FLAG_OMIT_SAMPLE_DATA == 0) {
                buffer.ensureSpaceForWrite(12)
                buffer.data!!.putInt((sample.timeUs / 1_000).toInt()).putInt(1).put(sample.head.toByte()).put(1)
            }
            if (flags and SampleStream.FLAG_PEEK == 0) next++
            return C.RESULT_BUFFER_READ
        }

        fun skipTo(timeUs: Long): Int {
            val ahead = samples.subList(next, samples.size)
            val at = ahead.takeWhile { it.timeUs <= timeUs }.indexOfLast { it.isKey }
            return maxOf(at, 0).also { next += it }
        }

        fun seekTo(timeUs: Long) {
            next = if (keyEveryUs == stepUs) samples.indexOfFirst { it.timeUs >= timeUs }
            else samples.indexOfLast { it.isKey && it.timeUs <= timeUs }
        }
    }

    /** 25 pictures a second with a key picture every 2 s, and pieces of sound of 32 ms. */
    private class LoadedVideo(picturesOutOfOrder: Boolean, kind: Kind) : MediaPeriod {
        private val pictures = LoadedTrack(PICTURES, stepUs = 40_000L, keyEveryUs = 2_000_000L, picturesOutOfOrder, kind)
        private val sound = LoadedTrack(SOUND, stepUs = 32_000L, keyEveryUs = 32_000L)
        var finished = false

        fun loadUntil(timeUs: Long) {
            pictures.loadUntil(timeUs)
            sound.loadUntil(timeUs)
        }

        fun changePictureFormat() = pictures.change(PICTURES.buildUpon().setWidth(1280).build())

        private fun stream(track: LoadedTrack) = object : SampleStream {
            override fun isReady(): Boolean = true
            override fun maybeThrowError() = Unit
            override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int =
                track.read(formatHolder, buffer, readFlags, finished)
            override fun skipData(positionUs: Long): Int = track.skipTo(positionUs)
        }

        override fun selectTracks(
            selections: Array<ExoTrackSelection?>,
            mayRetainStreamFlags: BooleanArray,
            streams: Array<SampleStream?>,
            streamResetFlags: BooleanArray,
            positionUs: Long,
        ): Long {
            for (i in selections.indices) if (selections[i] != null && streams[i] == null) {
                streams[i] = stream(if (i == 0) pictures else sound)
                streamResetFlags[i] = true
            }
            return positionUs
        }

        override fun seekToUs(positionUs: Long): Long {
            pictures.seekTo(positionUs)
            sound.seekTo(positionUs)
            return positionUs
        }

        override fun getBufferedPositionUs(): Long =
            if (finished) C.TIME_END_OF_SOURCE else minOf(pictures.lastUs, sound.lastUs)

        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) = callback.onPrepared(this)
        override fun maybeThrowPrepareError() = Unit
        override fun getTrackGroups() = TrackGroupArray(TrackGroup(PICTURES), TrackGroup(SOUND))
        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) = Unit
        override fun readDiscontinuity(): Long = C.TIME_UNSET
        override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long = positionUs
        override fun getNextLoadPositionUs(): Long = bufferedPositionUs
        override fun continueLoading(loadingInfo: LoadingInfo): Boolean = false
        override fun isLoading(): Boolean = false
        override fun reevaluateBuffer(positionUs: Long) = Unit
    }

    private companion object {
        val PICTURES: Format = Format.Builder().setId("1").setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(1920).build()
        val SOUND: Format = Format.Builder().setId("2").setSampleMimeType(MimeTypes.AUDIO_E_AC3).build()
    }
}
