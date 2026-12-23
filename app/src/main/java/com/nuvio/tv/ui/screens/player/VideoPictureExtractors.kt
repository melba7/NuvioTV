@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import android.net.Uri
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
import androidx.media3.extractor.SniffFailure
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.SubtitleParser
import com.nuvio.tv.core.recap.VideoPictureLog

/** Is given a copy of every video picture while the player loads it. */
internal interface PictureTaker {
    /** False when it has no use for the next picture. */
    val isTaking: Boolean

    /** Another video, or the same one again. */
    fun onNewVideo()

    fun onFormat(format: Format)

    /** The pictures that follow come from another place. */
    fun onJump()

    /** Told of the pictures in the order they are stored in, not in the one they are shown in. */
    fun onPicture(timeMs: Long, isKey: Boolean, data: ByteArray, offset: Int, length: Int)
}

/**
 * Notes the size of every video picture in [log] while the player loads it, and gives a copy of
 * the pictures to [taker]. It changes nothing.
 */
internal class VideoPictureExtractorsFactory(
    private var delegate: ExtractorsFactory,
    private val log: VideoPictureLog,
    private val taker: PictureTaker,
) : ExtractorsFactory {
    // Settings the player makes on its extractors have to reach the ones that are wrapped.
    @Deprecated("Media3 still calls this one", ReplaceWith(""))
    @Suppress("DEPRECATION")
    override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
        delegate = delegate.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
        return this
    }

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
        delegate = delegate.setSubtitleParserFactory(subtitleParserFactory)
        return this
    }

    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParse: Int): ExtractorsFactory {
        delegate = delegate.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParse)
        return this
    }

    override fun createExtractors(): Array<Extractor> = wrap(delegate.createExtractors())

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        wrap(delegate.createExtractors(uri, responseHeaders))

    private fun wrap(extractors: Array<Extractor>): Array<Extractor> =
        Array(extractors.size) { index -> VideoPictureExtractor(extractors[index], log, taker) }
}

private class VideoPictureExtractor(
    private val delegate: Extractor,
    private val log: VideoPictureLog,
    private val taker: PictureTaker,
) : RewrappableExtractor {
    private var output: VideoPictureExtractorOutput? = null
    override val wrappedExtractor: Extractor get() = delegate
    override fun rewrap(inner: Extractor): Extractor = VideoPictureExtractor(inner, log, taker)
    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)
    override fun getSniffFailureDetails(): List<SniffFailure> = delegate.sniffFailureDetails
    override fun init(output: ExtractorOutput) {
        // Happens once for every stream that is opened, and not again when the viewer jumps.
        log.clear()
        taker.onNewVideo()
        delegate.init(VideoPictureExtractorOutput(output, log, taker).also { this.output = it })
    }
    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = delegate.read(input, seekPosition)
    override fun seek(position: Long, timeUs: Long) {
        output?.onJump()
        delegate.seek(position, timeUs)
    }
    override fun release() = delegate.release()
    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
}

private class VideoPictureExtractorOutput(
    private val delegate: ExtractorOutput,
    private val log: VideoPictureLog,
    private val taker: PictureTaker,
) : ExtractorOutput {
    private var videoId: Int? = null
    private var video: VideoPictureTrackOutput? = null

    fun onJump() {
        video?.onJump()
    }

    override fun track(id: Int, type: Int): TrackOutput {
        val output = delegate.track(id, type)
        if (type != C.TRACK_TYPE_VIDEO) return output
        // Only the first video track is the film; a second one can be a cover picture.
        if (videoId == null) videoId = id
        if (videoId != id) return output
        return video ?: VideoPictureTrackOutput(output, log, taker).also { video = it }
    }

    override fun endTracks() = delegate.endTracks()
    override fun seekMap(seekMap: SeekMap) = delegate.seekMap(seekMap)
}

private class VideoPictureTrackOutput(
    private val delegate: TrackOutput,
    private val log: VideoPictureLog,
    private val taker: PictureTaker,
) : TrackOutput {
    /** A copy of what has come in since the last picture was complete. */
    private var data = ByteArray(FIRST_BYTES)
    private var length = 0

    /** False when a piece at the beginning was not copied. */
    private var isWhole = false

    /** Reads for the player and keeps a copy. */
    private val copying = object : DataReader {
        var source: DataReader? = null
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = checkNotNull(source).read(buffer, offset, length)
            if (read > 0) keep(buffer, offset, read)
            return read
        }
    }

    /** What comes next is the beginning of another picture. */
    fun onJump() {
        taker.onJump()
        length = 0
        isWhole = taker.isTaking
    }

    override fun durationUs(durationUs: Long) = delegate.durationUs(durationUs)

    override fun format(format: Format) {
        taker.onFormat(format)
        if (length == 0) isWhole = taker.isTaking
        delegate.format(format)
    }

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        if (!isWhole || sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) {
            return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
        }
        copying.source = input
        return delegate.sampleData(copying, length, allowEndOfInput, sampleDataPart)
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (isWhole && sampleDataPart == TrackOutput.SAMPLE_DATA_PART_MAIN) keep(data.data, data.position, length)
        delegate.sampleData(data, length, sampleDataPart)
    }

    private fun keep(bytes: ByteArray, offset: Int, count: Int) {
        if (length + count > MOST_BYTES) {
            isWhole = false
            return
        }
        if (length + count > data.size) data = data.copyOf(maxOf(data.size * 2, length + count))
        bytes.copyInto(data, length, offset, offset + count)
        length += count
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        val isKey = flags and C.BUFFER_FLAG_KEY_FRAME != 0
        if (timeUs != C.TIME_UNSET) {
            log.add(timeUs / 1_000L, size, isKey)
            if (isWhole && taker.isTaking && cryptoData == null && length >= size + offset) {
                taker.onPicture(timeUs / 1_000L, isKey, data, length - offset - size, size)
            }
        }
        delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        // What belongs to the next picture already stays.
        if (isWhole && length >= offset) {
            if (offset > 0) data.copyInto(data, 0, length - offset, length)
            length = offset
        } else {
            length = 0
        }
        isWhole = taker.isTaking && (isWhole || offset == 0)
    }

    private companion object {
        const val FIRST_BYTES = 512 * 1024
        const val MOST_BYTES = 6 * 1024 * 1024
    }
}
