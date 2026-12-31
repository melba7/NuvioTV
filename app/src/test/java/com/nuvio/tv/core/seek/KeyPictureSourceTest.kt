@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.core.seek

import androidx.media3.common.Format
import com.nuvio.tv.core.recap.ByteRangeSource
import com.nuvio.tv.core.recap.RecapTestVideo
import com.nuvio.tv.core.recap.RecapTestVideo.Picture
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyPictureSourceTest {
    private fun pictures(shiftBytes: Int = 0) = (0 until 40).map {
        Picture(timeMs = it * 1_000L, bytes = (if (it % 4 == 0) 40_000 else 2_000) + it + shiftBytes, isKey = it % 4 == 0, inGroup = it % 8 == 0)
    }

    private fun source(file: ByteArray) = ByteRangeSource { start, length ->
        if (start >= file.size) ByteArray(0) else file.copyOfRange(start.toInt(), minOf(file.size, start.toInt() + length))
    }

    private fun open(pictures: List<Picture>) = runBlocking { MatroskaKeyPictures.open(source(RecapTestVideo.build(pictures = pictures))) }

    @Test
    fun `key pictures are read out of a Matroska file as they are stored`() = runBlocking {
        val pictures = pictures()
        val video = checkNotNull(open(pictures))
        assertEquals("h264", video.coding.decoder)
        assertArrayEquals(RecapTestVideo.SET_UP, video.coding.setUp)
        // What is behind the last one is not known.
        assertEquals((0L..32_000L step 4_000).toList(), video.timesMs.toList())
        for (timeMs in video.timesMs) assertArrayEquals("$timeMs", pictures.single { it.timeMs == timeMs }.stored, video.read(timeMs))
        assertNull(video.read(1_000))
    }

    @Test
    fun `the same file has the same mark and another one has not`() {
        val mark = checkNotNull(open(pictures())).mark
        assertEquals(mark, checkNotNull(open(pictures())).mark)
        assertNotEquals(mark, checkNotNull(open(pictures(shiftBytes = 1))).mark)
        assertNotEquals(mark, checkNotNull(open(pictures().dropLast(4))).mark)
    }

    @Test
    fun `a file with next to no index is of no use`() {
        assertNull(open(pictures().take(16)))
        assertNull(runBlocking { MatroskaKeyPictures.open(source(ByteArray(50_000))) })
    }

    private val loaded = LoadedKeyPictures()
    private val format = Format.Builder().setSampleMimeType("video/hevc").setWidth(3840).setHeight(2160)
        .setInitializationData(listOf(byteArrayOf(1, 2), byteArrayOf(3))).build()

    private fun load(timeMs: Long, isKey: Boolean = true, bytes: Int = 100) = loaded.onPicture(timeMs, isKey, ByteArray(bytes + 5) { it.toByte() }, 5, bytes)

    @Test
    fun `of what is loaded a key picture is taken every eight seconds`() = runBlocking {
        val there = HashSet<Long>()
        loaded.isThere = { it in there }
        assertFalse("nothing is known of the video yet", loaded.isTaking)
        loaded.onFormat(format)
        assertTrue(loaded.isTaking)
        for (timeMs in 0L..20_000L step 1_000) load(timeMs, isKey = timeMs % 2_000 == 0L)
        there += 100_000L
        loaded.onJump()
        load(100_000)
        load(102_000)
        // Back again.
        loaded.onJump()
        load(3_000)

        val taken = List(5) { loaded.next() }
        assertEquals(listOf(0L, 8_000L, 16_000L, 102_000L, 3_000L), taken.map { it.timeMs })
        assertArrayEquals(ByteArray(100) { (it + 5).toByte() }, taken[0].stored)
        assertEquals("hevc", taken[0].coding.decoder)
        assertArrayEquals(byteArrayOf(1, 2, 3), taken[0].coding.setUp)
    }

    @Test
    fun `only so many wait`() = runBlocking {
        loaded.isThere = { false }
        loaded.onFormat(format)
        for (number in 0L until 30L) load(number * 10_000, bytes = 3 * 1024 * 1024)
        assertEquals(listOf(0L, 10_000L), List(2) { loaded.next().timeMs })
        load(500_000)
        assertEquals(500_000L, loaded.next().timeMs)
        loaded.isWanted = false
        assertFalse(loaded.isTaking)
    }

    @Test
    fun `other videos have their own decoders or none`() {
        fun decoder(type: String, codecs: String? = null) = Format.Builder().setSampleMimeType(type).setCodecs(codecs).build().pictureCoding()?.decoder
        assertEquals("h264", decoder("video/avc"))
        assertEquals("libdav1d", decoder("video/av01"))
        assertEquals("hevc", decoder("video/dolby-vision", "dvhe.05.06"))
        assertEquals("libdav1d", decoder("video/dolby-vision", "dav1.10.09"))
        assertNull(decoder("video/wvc1"))
    }
}
