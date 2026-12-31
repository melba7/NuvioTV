@file:androidx.annotation.OptIn(UnstableApi::class)

package com.nuvio.tv.core.seek

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import com.nuvio.tv.core.recap.ByteRangeSource
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What decodes a video of this kind, or null when nothing here does. */
internal fun Format.pictureCoding(): PictureCoding? {
    val codec = codecs.orEmpty()
    val decoder = when (sampleMimeType) {
        MimeTypes.VIDEO_H264 -> "h264"
        MimeTypes.VIDEO_H265 -> "hevc"
        MimeTypes.VIDEO_AV1 -> "libdav1d"
        MimeTypes.VIDEO_VP9 -> "vp9"
        MimeTypes.VIDEO_VP8 -> "vp8"
        MimeTypes.VIDEO_MPEG2 -> "mpeg2video"
        MimeTypes.VIDEO_MP4V -> "mpeg4"
        MimeTypes.VIDEO_DOLBY_VISION -> when {
            codec.startsWith("dva1") || codec.startsWith("dvav") -> "h264"
            codec.startsWith("dav1") -> "libdav1d"
            else -> "hevc"
        }
        else -> return null
    }
    val setUp = ByteArrayOutputStream()
    // What AV1 has there is for the player alone. Its key pictures bring what they need.
    if (decoder != "libdav1d") initializationData.forEach { setUp.write(it) }
    return PictureCoding(decoder, setUp.toByteArray(), maxOf(width, 0), maxOf(height, 0))
}

/**
 * Reads key pictures the way the player itself would, for files whose index [MatroskaKeyPictures] does not read, above all
 * MP4. It goes from one picture to the next, one at a time.
 */
internal class ExtractorKeyPictures private constructor(
    private val file: BlockwiseFile,
    private val extractor: Extractor,
    private val pictures: PictureOutput,
    override val coding: PictureCoding,
    private val seekMap: SeekMap,
    override val timesMs: LongArray,
    /** The same times as the file has them. */
    private val timesUs: LongArray,
    override val mark: Long,
) : KeyPictureSource {
    private val lock = Mutex()
    override val canReadMany: Boolean get() = false

    override suspend fun read(timeMs: Long): ByteArray? = lock.withLock {
        val timeUs = timesUs[timesMs.binarySearch(timeMs).also { if (it < 0) return null }]
        blocking {
            val point = seekMap.getSeekPoints(timeUs).first
            extractor.seek(point.position, point.timeUs)
            pictures.expect()
            file.goTo(point.position)
            readUntil { pictures.stored != null || pictures.isBroken }
            pictures.stored
        }
    }

    private fun readUntil(isEnough: () -> Boolean) = readUntil(extractor, file, isEnough)

    companion object {
        /** Null when the pictures of this file cannot be read one by one. */
        suspend fun open(file: ByteRangeSource): ExtractorKeyPictures? {
            val blocks = BlockwiseFile(file)
            return blocking {
                val extractor = extractors().firstOrNull {
                    blocks.goTo(0L)
                    it.sniff(blocks.input())
                } ?: return@blocking null
                val pictures = PictureOutput()
                extractor.init(pictures)
                blocks.goTo(0L)
                readUntil(extractor, blocks) { pictures.seekMap != null && pictures.format != null }
                val seekMap = pictures.seekMap?.takeIf { it.isSeekable } ?: return@blocking null
                val coding = pictures.format?.pictureCoding() ?: return@blocking null
                val timesUs = timesOf(seekMap)
                if (timesUs.size < FEWEST) return@blocking null
                val mark = VideoMark()
                for (timeUs in timesUs) mark.add(timeUs, seekMap.getSeekPoints(timeUs).first.position)
                ExtractorKeyPictures(blocks, extractor, pictures, coding, seekMap, LongArray(timesUs.size) { timesUs[it] / 1_000L }, timesUs, mark.value)
            }
        }

        private fun extractors(): List<Extractor> = listOf(
            Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED),
            FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED),
            MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED),
        )

        private fun timesOf(seekMap: SeekMap): LongArray {
            val times = ArrayList<Long>()
            var timeUs = seekMap.getSeekPoints(0L).first.timeUs
            while (times.size < MOST) {
                times.add(timeUs)
                val next = seekMap.getSeekPoints(timeUs + 1).second.timeUs
                // Two of them in the same moment would be one here.
                if (next < timeUs + 1_000L) break
                timeUs = next
            }
            return times.toLongArray()
        }

        private fun readUntil(extractor: Extractor, file: BlockwiseFile, isEnough: () -> Boolean) {
            val seek = PositionHolder()
            var input = file.input()
            while (!isEnough()) {
                when (extractor.read(input, seek)) {
                    Extractor.RESULT_END_OF_INPUT -> return
                    Extractor.RESULT_SEEK -> {
                        file.goTo(seek.position)
                        input = file.input()
                    }
                }
                check(file.readSinceJump < MOST_READ_BYTES) { "no picture found" }
            }
        }

        /** What an extractor reads makes it wait, so this is not for the main thread. */
        private suspend fun <T> blocking(block: () -> T?): T? = withContext(Dispatchers.IO) {
            val job = coroutineContext[Job]
            BlockwiseFile.waitsFor.set(job)
            try {
                block()
            } catch (_: IOException) {
                coroutineContext.ensureActive()
                null
            } catch (_: RuntimeException) {
                // A file that is not as it should be.
                coroutineContext.ensureActive()
                null
            } finally {
                BlockwiseFile.waitsFor.remove()
            }
        }

        private const val FEWEST = 5
        private const val MOST = 40_000
        private const val MOST_READ_BYTES = 48L * 1024 * 1024
    }
}

/** Gives an extractor what it reads out of a file, of which larger pieces are read at once. */
private class BlockwiseFile(private val file: ByteRangeSource) : DataReader {
    private var position = 0L
    private var block = ByteArray(0)
    private var blockAt = 0L
    private var isFirstBlock = true

    /** To see when a file has nothing of what is looked for in it. */
    var readSinceJump = 0L
        private set

    fun goTo(position: Long) {
        this.position = position
        readSinceJump = 0L
        isFirstBlock = true
    }

    fun input() = DefaultExtractorInput(this, position, C.LENGTH_UNSET.toLong())

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position !in blockAt until blockAt + block.size) {
            // Most pictures are in the first one, and what takes more than that takes a lot more.
            val wanted = if (isFirstBlock) FIRST_BLOCK_BYTES else NEXT_BLOCK_BYTES
            isFirstBlock = false
            block = try {
                runBlocking(waitsFor.get() ?: Job()) { file.read(position, wanted) } ?: throw IOException("cannot be read")
            } catch (cancelled: java.util.concurrent.CancellationException) {
                throw IOException(cancelled)
            }
            blockAt = position
            if (block.isEmpty()) return C.RESULT_END_OF_INPUT
        }
        val from = (position - blockAt).toInt()
        val count = minOf(length, block.size - from)
        block.copyInto(buffer, offset, from, from + count)
        position += count
        readSinceJump += count
        return count
    }

    companion object {
        /** What is read ends together with the one who reads. */
        val waitsFor = ThreadLocal<Job?>()
        private const val FIRST_BLOCK_BYTES = 256 * 1024
        private const val NEXT_BLOCK_BYTES = 1024 * 1024
    }
}

/** Takes the first video picture out of what an extractor finds. */
private class PictureOutput : ExtractorOutput {
    var seekMap: SeekMap? = null
        private set
    var format: Format? = null
        private set

    /** The picture, once it is there. */
    var stored: ByteArray? = null
        private set

    /** True when another one came where a key picture should be. */
    var isBroken = false
        private set
    private var videoId: Int? = null
    private var video: TrackOutput? = null
    private var data = ByteArray(0)
    private var length = 0

    fun expect() {
        stored = null
        isBroken = false
        length = 0
    }

    override fun track(id: Int, type: Int): TrackOutput {
        if (type != C.TRACK_TYPE_VIDEO || videoId != null && videoId != id) return Ignored()
        videoId = id
        return video ?: Video().also { video = it }
    }

    override fun endTracks() = Unit

    override fun seekMap(seekMap: SeekMap) {
        this.seekMap = seekMap
    }

    private fun makeRoom(count: Int) {
        if (length + count > MOST_PICTURE_BYTES) throw IOException("too large")
        if (length + count > data.size) data = data.copyOf(maxOf(length + count, data.size * 2, FIRST_PICTURE_BYTES))
    }

    private inner class Video : TrackOutput {
        override fun format(format: Format) {
            this@PictureOutput.format = format
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            makeRoom(length)
            val read = input.read(data, this@PictureOutput.length, length)
            if (read == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return read
                throw EOFException()
            }
            this@PictureOutput.length += read
            return read
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            makeRoom(length)
            data.readBytes(this@PictureOutput.data, this@PictureOutput.length, length)
            this@PictureOutput.length += length
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val end = length - offset
            if (stored == null && !isBroken) {
                if (flags and C.BUFFER_FLAG_KEY_FRAME != 0 && cryptoData == null && end >= size) stored = data.copyOfRange(end - size, end)
                else isBroken = true
            }
            data.copyInto(data, 0, end, length)
            length = offset
        }
    }

    /** Sound and subtitles. */
    private class Ignored : TrackOutput {
        private val anything = ByteArray(8 * 1024)
        override fun format(format: Format) = Unit
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val read = input.read(anything, 0, minOf(length, anything.size))
            if (read == C.RESULT_END_OF_INPUT && !allowEndOfInput) throw EOFException()
            return read
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) = data.skipBytes(length)
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) = Unit
    }

    private companion object {
        const val FIRST_PICTURE_BYTES = 512 * 1024
        const val MOST_PICTURE_BYTES = 12 * 1024 * 1024
    }
}
