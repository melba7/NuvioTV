@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import com.nuvio.tv.core.recap.VideoPictureLog
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class VideoPictureExtractorsTest {
    private val inner = InnerExtractor()
    private val player = PlayerOutput()
    private val log = VideoPictureLog()
    private val taker = Taker()
    private val extractor = VideoPictureExtractorsFactory(ExtractorsFactory { arrayOf(inner) }, log, taker).createExtractors().single()

    @Test
    fun `pictures are copied whole and the player gets what it would have got`() {
        extractor.init(player)
        val video = inner.track(C.TRACK_TYPE_VIDEO)
        video.format(Format.Builder().setSampleMimeType("video/avc").build())

        video.write(picture(1, 5_000), timeMs = 0, isKey = true)
        video.write(picture(2, 900), timeMs = 83, isKey = false)
        video.write(picture(3, 70), timeMs = 42, isKey = false)

        assertEquals(listOf(0L, 83L, 42L), taker.taken.map { it.timeMs })
        assertEquals(listOf(true, false, false), taker.taken.map { it.isKey })
        assertArrayEquals(started(1, 5_000), taker.taken[0].bytes)
        assertArrayEquals(started(2, 900), taker.taken[1].bytes)
        assertArrayEquals(started(3, 70), taker.taken[2].bytes)
        assertArrayEquals(started(1, 5_000) + started(2, 900) + started(3, 70), player.tracks.getValue(0).bytes.toByteArray())
        assertEquals(3, log.size)
    }

    @Test
    fun `a picture is told apart from what of the next one is already there`() {
        extractor.init(player)
        val video = inner.track(C.TRACK_TYPE_VIDEO)
        video.format(Format.Builder().setSampleMimeType("video/avc").build())

        video.sampleData(ParsableByteArray(picture(1, 100) + picture(2, 60)), 160)
        video.sampleMetadata(0L, C.BUFFER_FLAG_KEY_FRAME, 100, 60, null)
        video.sampleData(ParsableByteArray(picture(2, 40)), 40)
        video.sampleMetadata(42_000L, 0, 100, 0, null)

        assertArrayEquals(picture(1, 100), taker.taken[0].bytes)
        assertArrayEquals(picture(2, 60) + picture(2, 40), taker.taken[1].bytes)
    }

    @Test
    fun `half a picture is forgotten when the viewer jumps`() {
        extractor.init(player)
        val video = inner.track(C.TRACK_TYPE_VIDEO)
        video.format(Format.Builder().setSampleMimeType("video/avc").build())

        video.sampleData(ParsableByteArray(picture(1, 100)), 100)
        extractor.seek(12_345L, 600_000_000L)
        video.write(picture(2, 300), timeMs = 600_000, isKey = true)

        assertEquals(1, taker.jumps)
        assertEquals(listOf(600_000L), taker.taken.map { it.timeMs })
        assertArrayEquals(started(2, 300), taker.taken[0].bytes)
    }

    @Test
    fun `nothing is copied while nobody wants it and other tracks are left alone`() {
        extractor.init(player)
        val video = inner.track(C.TRACK_TYPE_VIDEO)
        val sound = inner.track(C.TRACK_TYPE_AUDIO)
        video.format(Format.Builder().setSampleMimeType("video/avc").build())
        taker.isTaking = false
        video.write(picture(1, 100), timeMs = 0, isKey = true)
        taker.isTaking = true
        // The one that is being read when it starts.
        video.write(picture(2, 100), timeMs = 42, isKey = false)
        sound.write(picture(9, 50), timeMs = 0, isKey = true)
        video.write(picture(3, 100), timeMs = 83, isKey = false)

        assertEquals(listOf(83L), taker.taken.map { it.timeMs })
        assertEquals(3, log.size)
    }

    private fun picture(seed: Int, length: Int) = ByteArray(length) { (it * 31 + seed * 7).toByte() }

    private fun started(seed: Int, length: Int) = START_CODE + picture(seed, length)

    /** The way pictures arrive from a Matroska file: a start code, then the bytes in pieces. */
    private fun TrackOutput.write(picture: ByteArray, timeMs: Long, isKey: Boolean) {
        sampleData(ParsableByteArray(START_CODE), START_CODE.size)
        var at = 0
        val input = DataReader { buffer, offset, length ->
            val count = minOf(length, 777, picture.size - at)
            picture.copyInto(buffer, offset, at, at + count)
            at += count
            count
        }
        while (at < picture.size) sampleData(input, picture.size - at, false)
        sampleMetadata(timeMs * 1_000L, if (isKey) C.BUFFER_FLAG_KEY_FRAME else 0, START_CODE.size + picture.size, 0, null)
    }

    private class Taken(val timeMs: Long, val isKey: Boolean, val bytes: ByteArray)

    private class Taker : PictureTaker {
        val taken = ArrayList<Taken>()
        var jumps = 0
        override var isTaking = true
        override fun onNewVideo() = taken.clear()
        override fun onFormat(format: Format) = Unit
        override fun onJump() {
            jumps++
        }

        override fun onPicture(timeMs: Long, isKey: Boolean, data: ByteArray, offset: Int, length: Int) {
            taken += Taken(timeMs, isKey, data.copyOfRange(offset, offset + length))
        }
    }

    private class InnerExtractor : Extractor {
        private lateinit var output: ExtractorOutput
        private var tracks = 0
        fun track(type: Int): TrackOutput = output.track(tracks++, type)
        override fun sniff(input: ExtractorInput) = true
        override fun init(output: ExtractorOutput) {
            this.output = output
        }

        override fun read(input: ExtractorInput, seekPosition: PositionHolder) = Extractor.RESULT_END_OF_INPUT
        override fun seek(position: Long, timeUs: Long) = Unit
        override fun release() = Unit
    }

    private class PlayerTrack : TrackOutput {
        val bytes = ByteArrayOutputStream()
        override fun format(format: Format) = Unit
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val buffer = ByteArray(length)
            return input.read(buffer, 0, length).also { bytes.write(buffer, 0, it) }
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            val buffer = ByteArray(length)
            data.readBytes(buffer, 0, length)
            bytes.write(buffer)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) = Unit
    }

    private class PlayerOutput : ExtractorOutput {
        val tracks = HashMap<Int, PlayerTrack>()
        override fun track(id: Int, type: Int): TrackOutput = tracks.getOrPut(id) { PlayerTrack() }
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) = Unit
    }

    private companion object {
        val START_CODE = byteArrayOf(0, 0, 0, 1)
    }
}
