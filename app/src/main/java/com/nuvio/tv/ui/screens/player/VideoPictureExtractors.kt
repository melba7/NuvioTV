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

/** Notes the size of every video picture in [log] while the player loads it, and changes nothing. */
internal class VideoPictureExtractorsFactory(
    private var delegate: ExtractorsFactory,
    private val log: VideoPictureLog,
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
        Array(extractors.size) { index -> VideoPictureExtractor(extractors[index], log) }
}

private class VideoPictureExtractor(
    private val delegate: Extractor,
    private val log: VideoPictureLog,
) : RewrappableExtractor {
    override val wrappedExtractor: Extractor get() = delegate
    override fun rewrap(inner: Extractor): Extractor = VideoPictureExtractor(inner, log)
    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)
    override fun getSniffFailureDetails(): List<SniffFailure> = delegate.sniffFailureDetails
    override fun init(output: ExtractorOutput) {
        // Happens once for every stream that is opened, and not again when the viewer jumps.
        log.clear()
        delegate.init(VideoPictureExtractorOutput(output, log))
    }
    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = delegate.read(input, seekPosition)
    override fun seek(position: Long, timeUs: Long) = delegate.seek(position, timeUs)
    override fun release() = delegate.release()
    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
}

private class VideoPictureExtractorOutput(
    private val delegate: ExtractorOutput,
    private val log: VideoPictureLog,
) : ExtractorOutput {
    private var videoId: Int? = null
    private var video: TrackOutput? = null

    override fun track(id: Int, type: Int): TrackOutput {
        val output = delegate.track(id, type)
        if (type != C.TRACK_TYPE_VIDEO) return output
        // Only the first video track is the film; a second one can be a cover picture.
        if (videoId == null) videoId = id
        if (videoId != id) return output
        return video ?: VideoPictureTrackOutput(output, log).also { video = it }
    }

    override fun endTracks() = delegate.endTracks()
    override fun seekMap(seekMap: SeekMap) = delegate.seekMap(seekMap)
}

private class VideoPictureTrackOutput(
    private val delegate: TrackOutput,
    private val log: VideoPictureLog,
) : TrackOutput {
    override fun durationUs(durationUs: Long) = delegate.durationUs(durationUs)
    override fun format(format: Format) = delegate.format(format)

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
        delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) =
        delegate.sampleData(data, length, sampleDataPart)

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        if (timeUs != C.TIME_UNSET) log.add(timeUs / 1_000L, size, flags and C.BUFFER_FLAG_KEY_FRAME != 0)
        delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
    }
}
