@file:androidx.annotation.OptIn(UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.AvcConfig
import androidx.media3.extractor.HevcConfig
import com.nuvio.tv.core.recap.MatroskaSubtitleTextReader.VideoFormat
import com.nuvio.tv.core.recap.PictureLook
import com.nuvio.tv.core.recap.withStartCodes
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Decodes a few pictures on the processor. */
internal class PictureDecoder(val format: Format) {
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()

    init {
        val mimeType = checkNotNull(format.sampleMimeType)
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { it.isSoftwareDecoder(mimeType) }?.name
            ?: throw IllegalStateException("no decoder for $mimeType")
        codec = MediaCodec.createByCodecName(name)
        try {
            val setUp = MediaFormat.createVideoFormat(mimeType, format.width, format.height)
            setUp.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setUp.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_PICTURE_BYTES)
            // Not in a hurry.
            setUp.setInteger(MediaFormat.KEY_PRIORITY, 1)
            codec.configure(setUp, null, null, 0)
            codec.start()
        } catch (error: Exception) {
            codec.release()
            throw error
        }
    }

    private fun MediaCodecInfo.isSoftwareDecoder(mimeType: String): Boolean {
        val isSoftware = if (Build.VERSION.SDK_INT >= 29) isSoftwareOnly && !isAlias else {
            name.startsWith("OMX.google.") || name.startsWith("c2.android.")
        }
        return !isEncoder && isSoftware && supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
    }

    /** Hands on what the [pictures] look like. The first of them can be decoded without others. */
    fun decode(setUp: ByteArray, pictures: List<PictureGroup.Picture>, onLook: (PictureLook) -> Unit) {
        val untilMs = SystemClock.elapsedRealtime() + PATIENCE_MS + pictures.size * PATIENCE_PER_PICTURE_MS
        var given = 0
        while (true) {
            check(SystemClock.elapsedRealtime() < untilMs) { "too slow" }
            while (given < pictures.size) {
                val index = codec.dequeueInputBuffer(0)
                if (index < 0) break
                val picture = pictures[given]
                val buffer = checkNotNull(codec.getInputBuffer(index))
                buffer.clear()
                if (given == 0) buffer.put(setUp)
                buffer.put(picture.bytes)
                given++
                val flags = if (given == pictures.size) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                codec.queueInputBuffer(index, 0, buffer.position(), picture.timeMs * 1_000L, flags)
            }
            val index = codec.dequeueOutputBuffer(info, WAIT_US)
            if (index < 0) continue
            if (info.size > 0) {
                val look = lookAt(info.presentationTimeUs / 1_000L, checkNotNull(codec.getOutputImage(index)) { "no image" })
                // One that is shown before the first may need pictures that are not here.
                if (look.timeMs >= pictures[0].timeMs) onLook(look)
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        // Ready for others, which do not have to follow these.
        codec.flush()
    }

    private fun lookAt(timeMs: Long, image: Image): PictureLook {
        // Anything else has more than one byte for every point.
        check(image.format == ImageFormat.YUV_420_888) { "format ${image.format}" }
        val planes = image.planes.map { PictureLook.Companion.Plane(it.buffer, it.rowStride, it.pixelStride) }
        val shown = image.cropRect
        return PictureLook.of(timeMs, shown.width(), shown.height(), planes[0], planes[1], planes[2])
    }

    fun release() {
        try {
            codec.stop()
        } catch (_: Exception) {
            // It is let go of in any case.
        }
        codec.release()
    }

    companion object {
        fun canDecode(format: Format): Boolean =
            (format.sampleMimeType == MimeTypes.VIDEO_H264 || format.sampleMimeType == MimeTypes.VIDEO_H265) &&
                format.width in 1..MAX_WIDTH && format.height in 1..MAX_HEIGHT && format.initializationData.isNotEmpty()

        private const val MAX_WIDTH = 1920
        private const val MAX_HEIGHT = 1088
        private const val MAX_PICTURE_BYTES = 3 * 1024 * 1024
        private const val WAIT_US = 10_000L
        private const val PATIENCE_MS = 4_000L
        private const val PATIENCE_PER_PICTURE_MS = 250L
    }
}

/**
 * What key pictures look like that were read straight out of the file. They are given as they are stored there, by
 * their time. While a video [isPlaying], that takes longer.
 */
internal suspend fun looksOfKeyPictures(
    video: VideoFormat,
    pictures: Map<Long, ByteArray>,
    isPlaying: () -> Boolean = { true },
): List<PictureLook> {
    if (pictures.isEmpty()) return emptyList()
    val setUp = ParsableByteArray(video.setUp)
    val format = Format.Builder()
    val lengthBytes: Int
    when (video.codecId) {
        "V_MPEG4/ISO/AVC" -> AvcConfig.parse(setUp).let {
            format.setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(it.width).setHeight(it.height).setInitializationData(it.initializationData)
            lengthBytes = it.nalUnitLengthFieldLength
        }
        "V_MPEGH/ISO/HEVC" -> HevcConfig.parse(setUp).let {
            format.setSampleMimeType(MimeTypes.VIDEO_H265).setWidth(it.width).setHeight(it.height).setInitializationData(it.initializationData)
            lengthBytes = it.nalUnitLengthFieldLength
        }
        else -> return emptyList()
    }
    val groups = pictures.map { (timeMs, bytes) -> PictureGroup.Picture(timeMs, withStartCodes(bytes, lengthBytes)) }
    return looksOf(format.build(), groups, isPlaying)
}

private suspend fun looksOf(
    format: Format,
    pictures: List<PictureGroup.Picture>,
    isPlaying: () -> Boolean,
): List<PictureLook> = withContext(Dispatchers.IO) {
    if (!PictureDecoder.canDecode(format)) return@withContext emptyList()
    val setUp = ByteArrayOutputStream().also { out -> format.initializationData.forEach { out.write(it) } }.toByteArray()
    val looks = ArrayList<PictureLook>(pictures.size)
    val decoder = PictureDecoder(format)
    try {
        // Each by itself, as they are not from one place in the video.
        for (picture in pictures) {
            decoder.decode(setUp, listOf(picture)) { looks.add(it) }
            // Leaves most of the processor to the video.
            if (isPlaying()) delay(REST_MS)
        }
    } finally {
        decoder.release()
    }
    looks
}

private const val REST_MS = 50L
