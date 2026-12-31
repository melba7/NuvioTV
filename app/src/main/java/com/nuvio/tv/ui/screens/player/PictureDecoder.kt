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
import com.nuvio.tv.core.recap.MatroskaSubtitleTextReader.StoredPicture
import com.nuvio.tv.core.recap.MatroskaSubtitleTextReader.VideoFormat
import com.nuvio.tv.core.recap.PictureLook
import com.nuvio.tv.core.recap.PictureUse
import com.nuvio.tv.core.recap.withStartCodes
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** A picture as it comes out of a decoder: how bright it is, and the two parts of its colour in half the size. */
internal class DecodedPicture(
    val timeMs: Long,
    val width: Int,
    val height: Int,
    val brightness: PictureLook.Companion.Plane,
    val blue: PictureLook.Companion.Plane,
    val red: PictureLook.Companion.Plane,
)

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

    /**
     * Hands on what the [pictures] look like, in the order in which they are shown, until that [isEnough]. The first
     * of them can be decoded without others.
     */
    fun decode(setUp: ByteArray, pictures: List<PictureGroup.Picture>, isEnough: () -> Boolean = { false }, onLook: (PictureLook) -> Unit) =
        decodeAll(setUp, pictures, isEnough) { onLook(PictureLook.of(it.timeMs, it.width, it.height, it.brightness, it.blue, it.red)) }

    /** The same with the pictures themselves. Each is gone once [onPicture] returns. */
    fun decodeAll(setUp: ByteArray, pictures: List<PictureGroup.Picture>, isEnough: () -> Boolean, onPicture: (DecodedPicture) -> Unit) {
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
                val decoded = readable(info.presentationTimeUs / 1_000L, checkNotNull(codec.getOutputImage(index)) { "no image" })
                // One that is shown before the first may need pictures that are not here.
                if (decoded.timeMs >= pictures[0].timeMs) onPicture(decoded)
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || isEnough()) break
        }
        // Ready for others, which do not have to follow these.
        codec.flush()
    }

    private fun readable(timeMs: Long, image: Image): DecodedPicture {
        // Anything else has more than one byte for every point.
        check(image.format == ImageFormat.YUV_420_888) { "format ${image.format}" }
        val planes = image.planes.map { PictureLook.Companion.Plane(it.buffer, it.rowStride, it.pixelStride) }
        val shown = image.cropRect
        return DecodedPicture(timeMs, shown.width(), shown.height(), planes[0], planes[1], planes[2])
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

/** What a decoder has to know about a video that is read straight out of its file. */
internal class FileVideo(
    val format: Format,
    /** In the file each piece of a picture stands behind its length, and this is how many bytes that has. */
    private val lengthBytes: Int,
) {
    val setUp: ByteArray = ByteArrayOutputStream().also { out -> format.initializationData.forEach { out.write(it) } }.toByteArray()

    fun picture(timeMs: Long, stored: ByteArray) = PictureGroup.Picture(timeMs, withStartCodes(stored, lengthBytes))
}

/** Null when its pictures cannot be decoded here. */
internal fun VideoFormat.forDecoder(): FileVideo? {
    val setUp = ParsableByteArray(setUp)
    val format = Format.Builder()
    val lengthBytes: Int
    when (codecId) {
        "V_MPEG4/ISO/AVC" -> AvcConfig.parse(setUp).let {
            format.setSampleMimeType(MimeTypes.VIDEO_H264).setWidth(it.width).setHeight(it.height).setInitializationData(it.initializationData)
            lengthBytes = it.nalUnitLengthFieldLength
        }
        "V_MPEGH/ISO/HEVC" -> HevcConfig.parse(setUp).let {
            format.setSampleMimeType(MimeTypes.VIDEO_H265).setWidth(it.width).setHeight(it.height).setInitializationData(it.initializationData)
            lengthBytes = it.nalUnitLengthFieldLength
        }
        else -> return null
    }
    return FileVideo(format.build(), lengthBytes).takeIf { PictureDecoder.canDecode(it.format) }
}

/**
 * What key pictures look like that were read straight out of the file. They are given as they are stored there, by
 * their time. While a video [isPlaying], that takes longer.
 */
internal suspend fun looksOfKeyPictures(
    video: VideoFormat,
    pictures: Map<Long, ByteArray>,
    isPlaying: () -> Boolean = { true },
): List<PictureLook> = withContext(Dispatchers.IO) {
    if (pictures.isEmpty()) return@withContext emptyList()
    val file = video.forDecoder() ?: return@withContext emptyList()
    val looks = ArrayList<PictureLook>(pictures.size)
    val decoder = PictureDecoder(file.format)
    try {
        // Each by itself, as they are not from one place in the video.
        for ((timeMs, stored) in pictures) {
            decoder.decode(file.setUp, listOf(file.picture(timeMs, stored))) { looks.add(it) }
            // Leaves most of the processor to the video.
            if (isPlaying()) delay(REST_MS)
        }
    } finally {
        decoder.release()
    }
    looks
}

/**
 * Tells what the [pictures] look like that are stored from one key picture to the next, for as long as [onLook] wants
 * to know. Those that no other one needs are left out. While a video [isPlaying], that takes longer.
 */
internal suspend fun lookThrough(
    video: VideoFormat,
    pictures: List<StoredPicture>,
    isPlaying: () -> Boolean = { true },
    onLook: (PictureLook) -> Boolean,
) = withContext(Dispatchers.IO) {
    val file = video.forDecoder() ?: return@withContext
    val use = PictureUse(isHevc = file.format.sampleMimeType == MimeTypes.VIDEO_H265)
    val needed = pictures.map { file.picture(it.timeMs, it.bytes) }.filter { use.isNeededByOthers(it.bytes, 0, it.bytes.size) }
    val decoder = PictureDecoder(file.format)
    try {
        var isEnough = false
        decoder.decode(file.setUp, needed, { isEnough || !isActive }) {
            isEnough = isEnough || !onLook(it)
            if (isPlaying()) Thread.sleep(SHORT_REST_MS)
        }
    } finally {
        decoder.release()
    }
}

private const val REST_MS = 50L
private const val SHORT_REST_MS = 10L
