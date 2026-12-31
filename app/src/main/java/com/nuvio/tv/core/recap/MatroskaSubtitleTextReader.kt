package com.nuvio.tv.core.recap

import java.io.ByteArrayOutputStream
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.zip.Inflater
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Reads a stretch of bytes from the video file; returns fewer bytes at the end of the file. */
fun interface ByteRangeSource {
    suspend fun read(start: Long, length: Int): ByteArray?

    /** True when it takes its time to answer, however little it is asked for. Then it is better asked for more at once than again. */
    fun isSlowToAnswer(): Boolean = false
}

/**
 * Reads the words of a text subtitle track straight out of a Matroska (.mkv) video without
 * downloading the video. The file's index lists where every subtitle line is stored, so each line
 * costs one small read.
 */
class MatroskaSubtitleTextReader(private val source: ByteRangeSource) {

    class Track internal constructor(
        val number: Long,
        val codecId: String,
        val language: String?,
        val name: String?,
        val forced: Boolean,
        val default: Boolean,
        internal val compression: Int,
        internal val strippedHeader: ByteArray?,
    ) {
        internal val entries = ArrayList<Entry>()
        val lineCount: Int get() = entries.size
        val isText: Boolean get() = codecId in TEXT_CODECS
        /** Start times of every line in the track, known from the index alone. */
        fun startsMs(): LongArray = LongArray(entries.size) { entries[it].timeMs }

        internal fun readableIn(fromMs: Long, untilMs: Long): List<Entry> =
            entries.filter { it.timeMs in fromMs until untilMs && it.relativePosition >= 0 }
    }

    /**
     * Says which lines are read first. They are counted from the first one that is to be read. Asked and
     * told one thing at a time.
     */
    interface Order {
        /** The number of the line to read next, one that [isLeft], or null when any will do. */
        fun next(isLeft: (Int) -> Boolean): Int?

        /** Told what line number [index] says, or null when it could not be read. */
        fun onRead(index: Int, line: RecapCue?)
    }

    internal class Entry(val timeMs: Long, val durationMs: Long, val clusterPosition: Long, val relativePosition: Long)

    /** A place where the picture can be started from, and where in the file it is stored. */
    class KeyPicture internal constructor(
        val timeMs: Long,
        val position: Long,
        /** Where the cluster begins that it is stored in, which is where a player begins to read. */
        internal val clusterAt: Long = position,
    )

    /** All that is stored from one key picture up to the next. */
    internal class Group(val fromMs: Long, val untilMs: Long, bytes: Long) {
        val bytesPerSecond: Long = bytes * 1_000L / maxOf(untilMs - fromMs, 1L)
    }

    /** How the video is stored, and what a decoder needs besides its pictures. */
    class VideoFormat internal constructor(val codecId: String, val setUp: ByteArray)

    /** A picture as it is stored. */
    class StoredPicture internal constructor(val timeMs: Long, val isKey: Boolean, val bytes: ByteArray)

    private var segmentDataStart = 0L
    private var timestampScaleNs = 1_000_000L
    private var clusterHeaderGuess = -1
    private var videoTrackNumber = -1L

    /** Where the index of a file without subtitles is, until it is needed for the pictures. */
    private var unreadIndexAt = -1L
    var tracks: List<Track> = emptyList()
        private set

    /** The key pictures of the video, known from the index alone, in time order. */
    var keyPictures: List<KeyPicture> = emptyList()
        private set

    /** Null when the pictures cannot be taken from the file as they are. */
    var videoFormat: VideoFormat? = null
        private set

    /** How long the video is, or 0 when the file does not tell. */
    var lengthMs = 0L
        private set
    var requests = 0
        private set

    /** Reads the file's header and index. Returns false when this is not a usable Matroska file. */
    suspend fun open(): Boolean {
        val probe = fetch(0, PROBE_BYTES) ?: return false
        var p = 0
        val header = Ebml.element(probe, p) ?: return false
        if (header.id != ID_EBML) return false
        p = header.end.toInt()
        val segment = Ebml.element(probe, p) ?: return false
        if (segment.id != ID_SEGMENT) return false
        segmentDataStart = segment.dataStart.toLong()
        p = segment.dataStart

        var infoAt = -1L
        var tracksAt = -1L
        var cuesAt = -1L
        while (p + 12 <= probe.size) {
            val element = Ebml.element(probe, p) ?: break
            when (element.id) {
                ID_SEEK_HEAD -> if (element.end <= probe.size) {
                    Ebml.children(probe, element.dataStart, element.end.toInt()) { seek ->
                        if (seek.id != ID_SEEK) return@children
                        var target = 0L
                        var position = -1L
                        Ebml.children(probe, seek.dataStart, seek.end.toInt()) { field ->
                            when (field.id) {
                                ID_SEEK_ID -> target = Ebml.unsigned(probe, field)
                                ID_SEEK_POSITION -> position = Ebml.unsigned(probe, field)
                            }
                        }
                        if (position >= 0) when (target) {
                            ID_INFO -> if (infoAt < 0) infoAt = segmentDataStart + position
                            ID_TRACKS -> if (tracksAt < 0) tracksAt = segmentDataStart + position
                            ID_CUES -> if (cuesAt < 0) cuesAt = segmentDataStart + position
                        }
                    }
                }
                ID_INFO -> infoAt = p.toLong()
                ID_TRACKS -> tracksAt = p.toLong()
                ID_CUES -> cuesAt = p.toLong()
                ID_CLUSTER -> break
            }
            if (element.size < 0) break
            p = element.end.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        if (tracksAt < 0 || cuesAt < 0) return false

        if (infoAt >= 0) {
            fetchElement(probe, infoAt, MAX_INFO_BYTES)?.let { info ->
                val root = Ebml.element(info, 0) ?: return@let
                var lengthTicks = 0.0
                Ebml.children(info, root.dataStart, root.end.toInt()) { field ->
                    when (field.id) {
                        ID_TIMESTAMP_SCALE -> timestampScaleNs = Ebml.unsigned(info, field).coerceAtLeast(1)
                        ID_DURATION -> lengthTicks = Ebml.float(info, field)
                    }
                }
                lengthMs = ticksToMs(lengthTicks.toLong())
            }
        }
        val tracksBytes = fetchElement(probe, tracksAt, MAX_TRACKS_BYTES) ?: return false
        val found = parseTracks(tracksBytes)
        if (found.isEmpty()) {
            unreadIndexAt = cuesAt
            return true
        }
        val cuesBytes = fetchElement(probe, cuesAt, MAX_CUES_BYTES) ?: return false
        parseCues(cuesBytes, found)
        tracks = found
        return true
    }

    /** Reads the same file from another [source], without having to [open] it again. */
    internal fun readingFrom(source: ByteRangeSource): MatroskaSubtitleTextReader = MatroskaSubtitleTextReader(source).also {
        it.segmentDataStart = segmentDataStart
        it.timestampScaleNs = timestampScaleNs
        it.videoTrackNumber = videoTrackNumber
        it.unreadIndexAt = unreadIndexAt
        it.tracks = tracks
        it.keyPictures = keyPictures
        it.videoFormat = videoFormat
        it.lengthMs = lengthMs
    }

    private fun parseTracks(bytes: ByteArray): List<Track> {
        val out = ArrayList<Track>()
        val root = Ebml.element(bytes, 0) ?: return out
        if (root.id != ID_TRACKS) return out
        Ebml.children(bytes, root.dataStart, minOf(root.end, bytes.size.toLong()).toInt()) { entry ->
            if (entry.id != ID_TRACK_ENTRY) return@children
            var number = -1L
            var type = -1L
            var codec = ""
            var language: String? = null
            var languageIetf: String? = null
            var name: String? = null
            var forced = false
            var default = true
            var compression = COMPRESSION_NONE
            var stripped: ByteArray? = null
            var isEncoded = false
            var setUp: ByteArray? = null
            Ebml.children(bytes, entry.dataStart, entry.end.toInt()) { field ->
                when (field.id) {
                    ID_TRACK_NUMBER -> number = Ebml.unsigned(bytes, field)
                    ID_TRACK_TYPE -> type = Ebml.unsigned(bytes, field)
                    ID_CODEC_ID -> codec = Ebml.text(bytes, field)
                    ID_CODEC_PRIVATE -> setUp = bytes.copyOfRange(field.dataStart, field.end.toInt())
                    ID_LANGUAGE -> language = Ebml.text(bytes, field)
                    ID_LANGUAGE_IETF -> languageIetf = Ebml.text(bytes, field)
                    ID_NAME -> name = Ebml.text(bytes, field)
                    ID_FLAG_FORCED -> forced = Ebml.unsigned(bytes, field) != 0L
                    ID_FLAG_DEFAULT -> default = Ebml.unsigned(bytes, field) != 0L
                    ID_CONTENT_ENCODINGS -> Ebml.children(bytes, field.dataStart, field.end.toInt()) { encoding ->
                        if (encoding.id != ID_CONTENT_ENCODING) return@children
                        isEncoded = true
                        Ebml.children(bytes, encoding.dataStart, encoding.end.toInt()) { part ->
                            if (part.id != ID_CONTENT_COMPRESSION) {
                                // Encryption or anything else we cannot undo.
                                if (part.id == ID_CONTENT_ENCRYPTION) compression = COMPRESSION_UNSUPPORTED
                                return@children
                            }
                            var algorithm = 0L
                            Ebml.children(bytes, part.dataStart, part.end.toInt()) { setting ->
                                when (setting.id) {
                                    ID_CONTENT_COMP_ALGO -> algorithm = Ebml.unsigned(bytes, setting)
                                    ID_CONTENT_COMP_SETTINGS ->
                                        stripped = bytes.copyOfRange(setting.dataStart, setting.end.toInt())
                                }
                            }
                            compression = when (algorithm) {
                                0L -> COMPRESSION_ZLIB
                                3L -> COMPRESSION_HEADER_STRIPPING
                                else -> COMPRESSION_UNSUPPORTED
                            }
                        }
                    }
                }
            }
            if (type == TRACK_TYPE_VIDEO && number >= 0 && videoTrackNumber < 0) {
                videoTrackNumber = number
                // Some kinds of video need nothing besides their pictures.
                videoFormat = (setUp ?: ByteArray(0).takeIf { codec in CODECS_WITHOUT_SET_UP })?.takeIf { !isEncoded }?.let { VideoFormat(codec, it) }
            }
            if (type == TRACK_TYPE_SUBTITLE && number >= 0) {
                out.add(Track(number, codec, languageIetf ?: language, name, forced, default, compression, stripped))
            }
        }
        return out
    }

    private fun parseCues(bytes: ByteArray, tracks: List<Track>) {
        val byNumber = tracks.associateBy { it.number }
        val pictures = ArrayList<KeyPicture>()
        val root = Ebml.element(bytes, 0) ?: return
        if (root.id != ID_CUES) return
        Ebml.children(bytes, root.dataStart, minOf(root.end, bytes.size.toLong()).toInt()) { point ->
            if (point.id != ID_CUE_POINT) return@children
            var time = -1L
            Ebml.children(bytes, point.dataStart, point.end.toInt()) { field ->
                if (field.id == ID_CUE_TIME) time = Ebml.unsigned(bytes, field)
            }
            if (time < 0) return@children
            Ebml.children(bytes, point.dataStart, point.end.toInt()) { field ->
                if (field.id != ID_CUE_TRACK_POSITIONS) return@children
                var trackNumber = -1L
                var cluster = -1L
                var relative = -1L
                var duration = -1L
                Ebml.children(bytes, field.dataStart, field.end.toInt()) { part ->
                    when (part.id) {
                        ID_CUE_TRACK -> trackNumber = Ebml.unsigned(bytes, part)
                        ID_CUE_CLUSTER_POSITION -> cluster = Ebml.unsigned(bytes, part)
                        ID_CUE_RELATIVE_POSITION -> relative = Ebml.unsigned(bytes, part)
                        ID_CUE_DURATION -> duration = Ebml.unsigned(bytes, part)
                    }
                }
                if (cluster < 0) return@children
                if (trackNumber == videoTrackNumber) {
                    val clusterAt = segmentDataStart + cluster
                    pictures.add(KeyPicture(ticksToMs(time), clusterAt + maxOf(relative, 0L), clusterAt))
                }
                val track = byNumber[trackNumber] ?: return@children
                track.entries.add(
                    Entry(
                        timeMs = ticksToMs(time),
                        durationMs = if (duration > 0) ticksToMs(duration) else -1L,
                        clusterPosition = cluster,
                        relativePosition = relative,
                    )
                )
            }
        }
        for (track in tracks) track.entries.sortBy { it.timeMs }
        keyPictures = pictures.sortedBy { it.timeMs }
    }

    /**
     * When the lines are shown that [readLines] would read, known from the index alone. Without their
     * length there, each is taken to be as long as most are.
     */
    fun timesOfLines(track: Track, fromMs: Long, untilMs: Long): List<LongRange> {
        val entries = track.readableIn(fromMs, untilMs)
        return entries.mapIndexed { i, entry ->
            val nextMs = entries.getOrNull(i + 1)?.timeMs ?: Long.MAX_VALUE
            entry.timeMs..if (entry.durationMs > 0) entry.timeMs + entry.durationMs else minOf(entry.timeMs + USUAL_LINE_MS, nextMs)
        }
    }

    /**
     * Reads the words of the track's lines that start inside [fromMs, untilMs). Lines come back
     * in time order; a line that cannot be read is left out. [beforeEach] can hold a read back.
     */
    suspend fun readLines(
        track: Track,
        fromMs: Long,
        untilMs: Long,
        parallel: Int = 3,
        order: Order? = null,
        beforeEach: suspend () -> Unit = {},
    ): List<RecapCue> {
        if (!track.isText || track.compression == COMPRESSION_UNSUPPORTED) return emptyList()
        val wanted = track.readableIn(fromMs, untilMs)
        val cues = arrayOfNulls<RecapCue>(wanted.size)
        val isLeft = BooleanArray(wanted.size) { true }
        val lock = Mutex()
        coroutineScope {
            repeat(minOf(parallel.coerceIn(1, 12), wanted.size)) {
                launch {
                    while (true) {
                        val index = lock.withLock {
                            val next = order?.next { isLeft[it] } ?: isLeft.indexOf(true)
                            if (next >= 0) isLeft[next] = false
                            next
                        }
                        if (index < 0) break
                        beforeEach()
                        val cue = readLine(track, wanted[index])
                        lock.withLock {
                            cues[index] = cue
                            order?.onRead(index, cue)
                        }
                    }
                }
            }
        }
        return cues.filterNotNull()
    }

    /**
     * Notes how much every picture shown from [fromMs] to [untilMs] takes in [log], which means
     * reading all of the video there. Returns false when that is too much or not possible.
     * [onKeyPicture] is given the key pictures as they are stored.
     */
    internal suspend fun readPictureSizes(
        fromMs: Long,
        untilMs: Long,
        log: VideoPictureLog,
        onKeyPicture: ((timeMs: Long, bytes: ByteArray) -> Unit)? = null,
        beforeEach: suspend () -> Unit = {},
    ): Boolean {
        findKeyPictures()
        val first = keyPictures.lastOrNull { it.timeMs <= fromMs } ?: return false
        val last = keyPictures.firstOrNull { it.timeMs > untilMs } ?: return false
        if (last.position - first.position !in 1..MAX_PICTURES_BYTES) return false
        return readPictures(first, last.position, picturesAtOnce, { it && onKeyPicture != null }, beforeEach) { timeMs, picture, bytes ->
            log.add(timeMs, picture.bytes, picture.isKey)
            if (bytes != null) onKeyPicture?.invoke(timeMs, bytes)
            true
        }
    }

    /** When the key pictures in this stretch are shown. */
    internal suspend fun timesOfKeyPictures(within: LongRange): List<Long> {
        findKeyPictures()
        return keyPictures.map { it.timeMs }.filter { it in within }
    }

    /**
     * Where in the file that is stored which a player reads to begin at [positionMs] and to play for [lengthMs]. Null when
     * the index does not tell. The end can be behind that of the file.
     */
    internal suspend fun bytesToPlay(positionMs: Long, lengthMs: Long): LongRange? {
        findKeyPictures()
        val first = keyPictures.lastOrNull { it.timeMs <= positionMs } ?: keyPictures.firstOrNull() ?: return null
        val behind = keyPictures.firstOrNull { it.timeMs >= positionMs + lengthMs && it.clusterAt > first.clusterAt }
        return first.clusterAt until (behind?.clusterAt ?: Long.MAX_VALUE)
    }

    /** The groups that are shown in this stretch, at least in part. How much they take is known from the index alone. */
    internal suspend fun groupsIn(stretch: LongRange): List<Group> {
        findKeyPictures()
        return keyPictures.zipWithNext { key, next -> Group(key.timeMs, next.timeMs, next.position - key.position) }
            .filter { it.untilMs > stretch.first && it.fromMs < stretch.last }
    }

    /** Reads the key pictures at the [timesMs], as they are stored, all of them together. One that cannot be read is left out. */
    internal suspend fun readKeyPictures(timesMs: List<Long>, beforeEach: suspend () -> Unit = {}): Map<Long, ByteArray> = coroutineScope {
        keyPictures.zipWithNext().filter { (key, _) -> key.timeMs in timesMs }.map { (key, next) ->
            async {
                var stored: ByteArray? = null
                val atOnce = if (source.isSlowToAnswer()) (next.position - key.position) / KEY_PICTURE_SHARE else 0L
                readPictures(key, next.position, atOnce.coerceIn(KEY_PICTURE_READ_BYTES, PICTURES_READ_BYTES), { it }, beforeEach) { _, _, bytes ->
                    stored = bytes
                    bytes == null
                }
                stored?.let { key.timeMs to it }
            }
        }.awaitAll().filterNotNull().toMap()
    }

    /**
     * Reads the key picture at [keyMs] and all that are stored behind it up to the next one, in that order, which is
     * the one to decode them in. Null when that is too much or not possible.
     */
    internal suspend fun readGroup(keyMs: Long, beforeEach: suspend () -> Unit = {}): List<StoredPicture>? {
        val (key, next) = keyPictures.zipWithNext().firstOrNull { (key, _) -> key.timeMs == keyMs } ?: return null
        if (next.position - key.position !in 1..MAX_GROUP_BYTES) return null
        val pictures = ArrayList<StoredPicture>()
        val isRead = readPictures(key, next.position, picturesAtOnce, { true }, beforeEach) { timeMs, picture, bytes ->
            pictures.add(StoredPicture(timeMs, picture.isKey, bytes ?: return@readPictures false))
        }
        return pictures.takeIf { isRead && it.isNotEmpty() }
    }

    private val picturesAtOnce: Long get() = if (source.isSlowToAnswer()) PICTURES_READ_BYTES_IF_SLOW else PICTURES_READ_BYTES

    /** Nobody waits for the index of a file without subtitles when it is opened, so that is read only now. */
    private suspend fun findKeyPictures() {
        val indexAt = unreadIndexAt.takeIf { it >= 0 } ?: return
        unreadIndexAt = -1L
        parseCues(fetchElement(ByteArray(0), indexAt, MAX_CUES_BYTES) ?: return, emptyList())
    }

    /**
     * Goes through the pictures from [first] on, in the order they are stored, for as long as [onPicture] wants more.
     * It is given the bytes of those that are [wanted], which is told whether it is a key picture. [atOnce] is how
     * much is read.
     */
    private suspend fun readPictures(
        first: KeyPicture,
        endsAt: Long,
        atOnce: Long,
        wanted: (isKey: Boolean) -> Boolean,
        beforeEach: suspend () -> Unit,
        onPicture: (timeMs: Long, picture: PictureBlock, bytes: ByteArray?) -> Boolean,
    ): Boolean {
        // Where in the file the bytes begin that are at hand, and where in them the next element is.
        var bytesAt = first.position
        var bytes = ByteArray(0)
        var p = -1
        var clusterTicks = Long.MIN_VALUE
        val firstTicks = first.timeMs * 1_000_000L / timestampScaleNs
        while (bytesAt + maxOf(p, 0) < endsAt) {
            val element = if (p < 0) null else Ebml.element(bytes, p)
            // The head of a block is enough, but a group tells only at its end what it needs.
            var needed = if (element == null) p + BLOCK_HEAD_BYTES else element.dataStart + BLOCK_HEAD_BYTES
            if (element != null && needed <= bytes.size) {
                val isWhole = element.id == ID_BLOCK_GROUP ||
                    element.id == ID_SIMPLE_BLOCK && pictureIn(bytes, element)?.let { wanted(it.isKey) } == true
                if (isWhole) needed = element.end.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }
            if (p < 0 || needed > bytes.size) {
                if (needed > MAX_BLOCK_BYTES + maxOf(p, 0)) return false
                beforeEach()
                // Of a small video, all that is wanted can take less.
                val left = (endsAt - bytesAt - bytes.size).coerceAtMost(atOnce).toInt()
                val more = fetch(bytesAt + bytes.size, maxOf(left, needed - bytes.size, LEAST_READ_BYTES)) ?: return false
                val kept = if (p < 0) bytes else bytes.copyOfRange(minOf(p, bytes.size), bytes.size)
                bytesAt += bytes.size - kept.size
                bytes = kept + more
                p = if (p < 0) firstBlockIn(bytes) ?: return false else 0
                continue
            }
            if (element == null) return false
            when (element.id) {
                ID_CLUSTER -> {
                    p = element.dataStart
                    continue
                }
                ID_TIMESTAMP -> clusterTicks = Ebml.unsigned(bytes, element)
                ID_SIMPLE_BLOCK, ID_BLOCK_GROUP -> pictureIn(bytes, element)?.let { picture ->
                    // The first one is known from the index, and tells when its cluster starts.
                    if (clusterTicks == Long.MIN_VALUE) clusterTicks = firstTicks - picture.ticks
                    val stored = if (wanted(picture.isKey)) bytes.copyOfRange(picture.at, picture.at + picture.bytes) else null
                    if (!onPicture(ticksToMs(clusterTicks + picture.ticks), picture, stored)) return true
                }
            }
            if (element.size < 0) return false
            // The rest of a block may not be at hand yet; nothing in it is needed.
            val end = element.end
            if (end > bytes.size) {
                bytesAt += end
                bytes = ByteArray(0)
                p = 0
            } else p = end.toInt()
        }
        return true
    }

    private class PictureBlock(val ticks: Long, /** Where it begins. */ val at: Int, val bytes: Int, val isKey: Boolean)

    /** The picture in a block of the video track, or null when it is a block of another one. */
    private fun pictureIn(bytes: ByteArray, element: Ebml.Element): PictureBlock? {
        var block = element
        var isKey = false
        if (element.id == ID_BLOCK_GROUP) {
            var inner: Ebml.Element? = null
            isKey = true
            Ebml.children(bytes, element.dataStart, element.end.toInt()) { child ->
                if (child.id == ID_BLOCK) inner = child
                if (child.id == ID_REFERENCE_BLOCK) isKey = false
            }
            block = inner ?: return null
        }
        val number = Ebml.vint(bytes, block.dataStart) ?: return null
        if (number.value != videoTrackNumber) return null
        val head = block.dataStart + number.length
        val ticks = ((bytes[head].toInt() shl 8) or (bytes[head + 1].toInt() and 0xFF)).toShort().toLong()
        if (element.id == ID_SIMPLE_BLOCK) isKey = bytes[head + 2].toInt() and 0x80 != 0
        return PictureBlock(ticks, head + 3, (block.end - head - 3).toInt(), isKey)
    }

    /** The index gives a place up to the length of a cluster's header before the block itself. */
    private fun firstBlockIn(bytes: ByteArray): Int? = (0..MAX_CLUSTER_HEADER_BYTES).firstOrNull { offset ->
        val element = Ebml.element(bytes, offset) ?: return@firstOrNull false
        when (element.id) {
            ID_CLUSTER -> true
            ID_SIMPLE_BLOCK -> element.size in 5..MAX_BLOCK_BYTES && Ebml.vint(bytes, element.dataStart)?.value == videoTrackNumber
            ID_BLOCK_GROUP -> {
                val block = Ebml.element(bytes, element.dataStart)
                element.size in 5..MAX_BLOCK_BYTES && block?.id == ID_BLOCK &&
                    Ebml.vint(bytes, block.dataStart)?.value == videoTrackNumber
            }
            else -> false
        }
    }

    /** True when the index says where each line is, which this reader needs. */
    fun canRead(track: Track): Boolean =
        track.isText && track.compression != COMPRESSION_UNSUPPORTED &&
            track.entries.isNotEmpty() && track.entries.count { it.relativePosition >= 0 } * 10 >= track.entries.size * 9

    private suspend fun readLine(track: Track, entry: Entry): RecapCue? {
        // The index gives the line's place counted from the end of its cluster's header, whose
        // length (5 to 12 bytes) is not known without another read. Read from the earliest
        // possible place and look for the line at each of the eight possible offsets.
        val base = segmentDataStart + entry.clusterPosition + CLUSTER_ID_BYTES + 1 + entry.relativePosition
        var bytes = fetch(base, LINE_READ_BYTES) ?: return null
        var block = locateBlock(bytes, track.number)
        if (block == null) return null
        if (block.needed > bytes.size && block.needed <= MAX_LINE_BYTES) {
            bytes = fetch(base, block.needed) ?: return null
            block = locateBlock(bytes, track.number) ?: return null
        }
        if (block.payloadEnd > bytes.size) return null
        clusterHeaderGuess = block.offset
        val raw = bytes.copyOfRange(block.payloadStart, block.payloadEnd)
        val payload = when (track.compression) {
            COMPRESSION_ZLIB -> inflate(raw) ?: return null
            COMPRESSION_HEADER_STRIPPING -> (track.strippedHeader ?: ByteArray(0)) + raw
            else -> raw
        }
        val text = decodeText(track.codecId, payload) ?: return null
        val duration = when {
            entry.durationMs > 0 -> entry.durationMs
            block.durationTicks > 0 -> ticksToMs(block.durationTicks)
            else -> DEFAULT_LINE_MS
        }.coerceIn(1L, MAX_LINE_MS)
        return RecapCue(entry.timeMs, entry.timeMs + duration, text)
    }

    private class LocatedBlock(
        val offset: Int,
        val payloadStart: Int,
        val payloadEnd: Int,
        val durationTicks: Long,
        /** Bytes needed from the start of the read to hold the whole line. */
        val needed: Int,
    )

    private fun locateBlock(bytes: ByteArray, trackNumber: Long): LocatedBlock? {
        val guess = clusterHeaderGuess
        if (guess in 0..7) blockAt(bytes, guess, trackNumber)?.let { return it }
        for (offset in 0..7) {
            if (offset == guess) continue
            blockAt(bytes, offset, trackNumber)?.let { return it }
        }
        return null
    }

    private fun blockAt(bytes: ByteArray, offset: Int, trackNumber: Long): LocatedBlock? {
        val element = Ebml.element(bytes, offset) ?: return null
        if (element.size < 0 || element.size > MAX_LINE_BYTES) return null
        val needed = element.end.toInt()
        return when (element.id) {
            ID_SIMPLE_BLOCK -> {
                val payload = blockPayloadStart(bytes, element.dataStart, trackNumber) ?: return null
                LocatedBlock(offset, payload, needed, -1L, needed)
            }
            ID_BLOCK_GROUP -> {
                var payloadStart = -1
                var payloadEnd = -1
                var duration = -1L
                var broken = false
                val limit = minOf(needed, bytes.size)
                Ebml.children(bytes, element.dataStart, limit) { child ->
                    when (child.id) {
                        ID_BLOCK -> {
                            val start = blockPayloadStart(bytes, child.dataStart, trackNumber)
                            if (start == null) broken = true else {
                                payloadStart = start
                                payloadEnd = child.end.toInt()
                            }
                        }
                        ID_BLOCK_DURATION -> if (child.end <= limit) duration = Ebml.unsigned(bytes, child)
                    }
                }
                if (broken) return null
                if (payloadStart < 0) {
                    // The group may simply be longer than what was read; only believe that if it
                    // at least starts with a block for our track.
                    val first = Ebml.element(bytes, element.dataStart) ?: return null
                    if (first.id != ID_BLOCK) return null
                    blockPayloadStart(bytes, first.dataStart, trackNumber) ?: return null
                    return LocatedBlock(offset, first.dataStart, first.end.toInt(), -1L, needed)
                }
                LocatedBlock(offset, payloadStart, payloadEnd, duration, needed)
            }
            else -> null
        }
    }

    /** A block starts with its track number, a two-byte time and one byte of flags. */
    private fun blockPayloadStart(bytes: ByteArray, at: Int, trackNumber: Long): Int? {
        val number = Ebml.vint(bytes, at) ?: return null
        if (number.value != trackNumber) return null
        val start = at + number.length + 3
        return if (start <= bytes.size) start else null
    }

    private fun decodeText(codecId: String, payload: ByteArray): String? {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val text = try {
            decoder.decode(java.nio.ByteBuffer.wrap(payload)).toString()
        } catch (_: CharacterCodingException) {
            return null
        }
        return when (codecId) {
            "S_TEXT/ASS", "S_TEXT/SSA", "S_ASS", "S_SSA" -> {
                // ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                val parts = text.split(",", limit = 9)
                if (parts.size < 9) null else parts[8]
            }
            else -> text
        }?.trim('\u0000', ' ', '\n', '\r')?.takeIf { it.isNotEmpty() }
    }

    private fun inflate(raw: ByteArray): ByteArray? = try {
        val inflater = Inflater()
        inflater.setInput(raw)
        val out = ByteArrayOutputStream(raw.size * 3)
        val buffer = ByteArray(2048)
        while (!inflater.finished()) {
            val count = inflater.inflate(buffer)
            if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
            out.write(buffer, 0, count)
            if (out.size() > MAX_LINE_BYTES) break
        }
        inflater.end()
        out.toByteArray()
    } catch (_: Exception) {
        null
    }

    private fun ticksToMs(ticks: Long): Long = ticks * timestampScaleNs / 1_000_000L

    private suspend fun fetch(start: Long, length: Int): ByteArray? {
        requests++
        return source.read(start, length)?.takeIf { it.isNotEmpty() }
    }

    /**
     * Returns the whole element that starts at [at], reusing the first read when it is inside it. How long it is shows
     * only at its beginning. More than that is read at once, as a server can take seconds to answer each time.
     */
    private suspend fun fetchElement(probe: ByteArray, at: Long, maxBytes: Int): ByteArray? {
        val bytes = if (at + 12 <= probe.size) probe.copyOfRange(at.toInt(), probe.size) else fetch(at, ELEMENT_READ_BYTES) ?: return null
        val element = Ebml.element(bytes, 0) ?: return null
        if (element.size < 0 || element.end > maxBytes) return null
        val total = element.end.toInt()
        if (total <= bytes.size) return bytes.copyOf(total)
        val rest = fetch(at + bytes.size, total - bytes.size) ?: return null
        return if (bytes.size + rest.size >= total) bytes + rest else null
    }

    companion object {
        private val TEXT_CODECS = setOf(
            "S_TEXT/UTF8", "S_TEXT/ASCII", "S_TEXT/ASS", "S_TEXT/SSA", "S_ASS", "S_SSA", "S_TEXT/WEBVTT",
        )

        /**
         * Picks the track to read: a full track in one of the wanted languages, never a "forced"
         * track that only holds a few translated lines.
         */
        fun chooseTrack(
            tracks: List<Track>,
            languages: List<String> = listOf("en"),
            /** The track the viewer has on; taken before another one in the same language. */
            shownTrackNumber: Long? = null,
        ): Track? {
            fun score(track: Track): Int {
                val language = track.language?.lowercase().orEmpty()
                val name = track.name?.lowercase().orEmpty()
                var score = 0
                val wanted = languages.indexOfFirst { code ->
                    language == code || language.startsWith("$code-") ||
                        (code == "en" && (language == "eng" || name.contains("english")))
                }
                if (wanted >= 0) score += 1000 - wanted * 10
                else if (language.isEmpty() || language == "und") score += 400
                if (track.forced || name.contains("forced") || name.contains("signs")) score -= 600
                if (name.contains("sdh") || name.contains("cc") || name.contains("hearing")) score += 5
                if (track.default) score += 1
                if (track.number == shownTrackNumber) score += 100
                return score
            }
            return tracks
                .filter { it.isText && it.lineCount >= MIN_TRACK_LINES }
                .maxWithOrNull(compareBy<Track> { score(it) }.thenBy { it.lineCount })
        }

        private val CODECS_WITHOUT_SET_UP = setOf("V_VP8", "V_VP9", "V_AV1", "V_MPEG2")

        private const val PROBE_BYTES = 256 * 1024

        /** The index of most videos takes less. */
        private const val ELEMENT_READ_BYTES = 256 * 1024
        private const val LINE_READ_BYTES = 768
        private const val MAX_LINE_BYTES = 64 * 1024
        private const val MAX_INFO_BYTES = 1024 * 1024
        private const val MAX_TRACKS_BYTES = 4 * 1024 * 1024
        private const val MAX_CUES_BYTES = 24 * 1024 * 1024
        private const val CLUSTER_ID_BYTES = 4
        private const val DEFAULT_LINE_MS = 3_000L
        private const val USUAL_LINE_MS = 2_000L
        private const val MAX_LINE_MS = 15_000L
        private const val MIN_TRACK_LINES = 30

        /** Some 15 seconds of the largest videos. */
        private const val MAX_PICTURES_BYTES = 60L * 1024 * 1024
        private const val PICTURES_READ_BYTES = 1024L * 1024
        private const val PICTURES_READ_BYTES_IF_SLOW = 3 * PICTURES_READ_BYTES
        private const val MAX_GROUP_BYTES = 8L * 1024 * 1024

        /** Most key pictures take less. */
        private const val KEY_PICTURE_READ_BYTES = 256L * 1024

        /** The largest ones took a seventh of what is usually stored up to the next one, and more where not much is. */
        private const val KEY_PICTURE_SHARE = 4L
        private const val LEAST_READ_BYTES = 16 * 1024
        private const val MAX_BLOCK_BYTES = 8 * 1024 * 1024
        private const val BLOCK_HEAD_BYTES = 16
        private const val MAX_CLUSTER_HEADER_BYTES = 12

        private const val COMPRESSION_NONE = 0
        private const val COMPRESSION_ZLIB = 1
        private const val COMPRESSION_HEADER_STRIPPING = 2
        private const val COMPRESSION_UNSUPPORTED = 3

        private const val ID_EBML = 0x1A45DFA3L
        private const val ID_SEGMENT = 0x18538067L
        private const val ID_SEEK_HEAD = 0x114D9B74L
        private const val ID_SEEK = 0x4DBBL
        private const val ID_SEEK_ID = 0x53ABL
        private const val ID_SEEK_POSITION = 0x53ACL
        private const val ID_INFO = 0x1549A966L
        private const val ID_TIMESTAMP_SCALE = 0x2AD7B1L
        private const val ID_DURATION = 0x4489L
        private const val ID_TRACKS = 0x1654AE6BL
        private const val ID_TRACK_ENTRY = 0xAEL
        private const val ID_TRACK_NUMBER = 0xD7L
        private const val ID_TRACK_TYPE = 0x83L
        private const val ID_CODEC_ID = 0x86L
        private const val ID_CODEC_PRIVATE = 0x63A2L
        private const val ID_LANGUAGE = 0x22B59CL
        private const val ID_LANGUAGE_IETF = 0x22B59DL
        private const val ID_NAME = 0x536EL
        private const val ID_FLAG_DEFAULT = 0x88L
        private const val ID_FLAG_FORCED = 0x55AAL
        private const val ID_CONTENT_ENCODINGS = 0x6D80L
        private const val ID_CONTENT_ENCODING = 0x6240L
        private const val ID_CONTENT_COMPRESSION = 0x5034L
        private const val ID_CONTENT_ENCRYPTION = 0x5035L
        private const val ID_CONTENT_COMP_ALGO = 0x4254L
        private const val ID_CONTENT_COMP_SETTINGS = 0x4255L
        private const val ID_CUES = 0x1C53BB6BL
        private const val ID_CUE_POINT = 0xBBL
        private const val ID_CUE_TIME = 0xB3L
        private const val ID_CUE_TRACK_POSITIONS = 0xB7L
        private const val ID_CUE_TRACK = 0xF7L
        private const val ID_CUE_CLUSTER_POSITION = 0xF1L
        private const val ID_CUE_RELATIVE_POSITION = 0xF0L
        private const val ID_CUE_DURATION = 0xB2L
        private const val ID_CLUSTER = 0x1F43B675L
        private const val ID_TIMESTAMP = 0xE7L
        private const val ID_SIMPLE_BLOCK = 0xA3L
        private const val ID_BLOCK_GROUP = 0xA0L
        private const val ID_BLOCK = 0xA1L
        private const val ID_BLOCK_DURATION = 0x9BL
        private const val ID_REFERENCE_BLOCK = 0xFBL
        private const val TRACK_TYPE_VIDEO = 1L
        private const val TRACK_TYPE_SUBTITLE = 17L
    }
}

/** The handful of EBML (Matroska's container format) reading steps the subtitle reader needs. */
internal object Ebml {
    class Element(val id: Long, val dataStart: Int, /** -1 when the file does not say. */ val size: Long) {
        val end: Long get() = if (size < 0) Long.MAX_VALUE else dataStart + size
    }

    class Vint(val value: Long, val length: Int)

    fun element(bytes: ByteArray, at: Int): Element? {
        if (at < 0 || at >= bytes.size) return null
        val first = bytes[at].toInt() and 0xFF
        val idLength = when {
            first and 0x80 != 0 -> 1
            first and 0x40 != 0 -> 2
            first and 0x20 != 0 -> 3
            first and 0x10 != 0 -> 4
            else -> return null
        }
        if (at + idLength >= bytes.size) return null
        var id = 0L
        for (i in 0 until idLength) id = (id shl 8) or (bytes[at + i].toLong() and 0xFF)
        val size = vint(bytes, at + idLength) ?: return null
        val unknown = size.value == (1L shl (7 * size.length)) - 1
        return Element(id, at + idLength + size.length, if (unknown) -1L else size.value)
    }

    fun vint(bytes: ByteArray, at: Int): Vint? {
        if (at < 0 || at >= bytes.size) return null
        val first = bytes[at].toInt() and 0xFF
        if (first == 0) return null
        val length = Integer.numberOfLeadingZeros(first) - 23
        if (length > 8 || at + length > bytes.size) return null
        var value = (first and (0xFF shr length)).toLong()
        for (i in 1 until length) value = (value shl 8) or (bytes[at + i].toLong() and 0xFF)
        return Vint(value, length)
    }

    inline fun children(bytes: ByteArray, from: Int, to: Int, visit: (Element) -> Unit) {
        var p = from
        val limit = minOf(to, bytes.size)
        while (p < limit) {
            val child = element(bytes, p) ?: return
            if (child.size < 0 || child.end > limit) return
            visit(child)
            p = child.end.toInt()
        }
    }

    fun unsigned(bytes: ByteArray, element: Element): Long {
        var value = 0L
        val end = minOf(element.end, bytes.size.toLong()).toInt()
        for (i in element.dataStart until end) value = (value shl 8) or (bytes[i].toLong() and 0xFF)
        return value
    }

    /** A number that is stored in 4 or 8 bytes. */
    fun float(bytes: ByteArray, element: Element): Double = when (element.size) {
        4L -> java.lang.Float.intBitsToFloat(unsigned(bytes, element).toInt()).toDouble()
        8L -> java.lang.Double.longBitsToDouble(unsigned(bytes, element))
        else -> 0.0
    }

    fun text(bytes: ByteArray, element: Element): String {
        val end = minOf(element.end, bytes.size.toLong()).toInt()
        return String(bytes, element.dataStart, maxOf(0, end - element.dataStart), Charsets.UTF_8).trimEnd('\u0000')
    }
}
