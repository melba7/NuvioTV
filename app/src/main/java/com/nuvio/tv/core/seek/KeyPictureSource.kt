package com.nuvio.tv.core.seek

import com.nuvio.tv.core.recap.ByteRangeSource
import com.nuvio.tv.core.recap.MatroskaSubtitleTextReader

/** What a decoder has to know of a video besides its pictures. */
internal class PictureCoding(
    /** As FFmpeg calls it. */
    val decoder: String,
    val setUp: ByteArray,
    val width: Int = 0,
    val height: Int = 0,
) {
    fun isSameAs(other: PictureCoding): Boolean =
        this === other || decoder == other.decoder && width == other.width && height == other.height && setUp.contentEquals(other.setUp)
}

/** The key pictures of a video that can be read one by one out of its file. */
internal interface KeyPictureSource {
    val coding: PictureCoding

    /** When they are shown, in their order. */
    val timesMs: LongArray

    /** The same for every copy of this file, wherever it comes from. */
    val mark: Long

    /** True when more than one can be read at the same time. */
    val canReadMany: Boolean

    /** The one that is shown at [timeMs], as it is stored. Null when it cannot be read. */
    suspend fun read(timeMs: Long): ByteArray?
}

/** Reads them by the index of a Matroska file, which says where each of them is stored. */
internal class MatroskaKeyPictures private constructor(
    private val reader: MatroskaSubtitleTextReader,
    override val coding: PictureCoding,
    override val timesMs: LongArray,
    override val mark: Long,
) : KeyPictureSource {
    override val canReadMany: Boolean get() = true

    override suspend fun read(timeMs: Long): ByteArray? = reader.readKeyPictures(listOf(timeMs))[timeMs]

    companion object {
        /** Null when the video in this file cannot be read that way. */
        suspend fun open(file: ByteRangeSource): MatroskaKeyPictures? =
            MatroskaSubtitleTextReader(file).takeIf { it.open() }?.let { of(it) }

        /** The same with a [reader] that has read the index already. */
        suspend fun of(reader: MatroskaSubtitleTextReader): MatroskaKeyPictures? {
            val video = reader.videoFormat ?: return null
            val coding = PictureCoding(DECODERS[video.codecId] ?: return null, video.setUp)
            // How much the last one takes is not known.
            val timesMs = reader.timesOfKeyPictures(0L..Long.MAX_VALUE).distinct().dropLast(1).toLongArray()
            if (timesMs.size < FEWEST) return null
            val mark = VideoMark()
            for (picture in reader.keyPictures) mark.add(picture.timeMs, picture.position)
            return MatroskaKeyPictures(reader, coding, timesMs, mark.value)
        }

        /** With fewer than this, there is no index worth its name. */
        private const val FEWEST = 5
        private val DECODERS = mapOf(
            "V_MPEG4/ISO/AVC" to "h264",
            "V_MPEGH/ISO/HEVC" to "hevc",
            "V_AV1" to "libdav1d",
            "V_VP9" to "vp9",
            "V_VP8" to "vp8",
            "V_MPEG2" to "mpeg2video",
            "V_MPEG4/ISO/ASP" to "mpeg4",
        )
    }
}

/** Tells one video from another by where its key pictures are stored. No two files have the same, however alike they are. */
internal class VideoMark {
    var value = -0x340d631b7bdddcdbL
        private set

    fun add(vararg numbers: Long) {
        for (number in numbers) {
            for (shift in 0 until 64 step 8) value = (value xor (number ushr shift and 0xFF)) * 0x100000001b3L
        }
    }
}
