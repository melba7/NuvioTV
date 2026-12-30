package com.nuvio.tv.ui.screens.player

import android.content.Context
import com.nuvio.tv.core.recap.ByteRangeSource
import com.nuvio.tv.core.recap.MatroskaSubtitleTextReader
import com.nuvio.tv.core.recap.RecapVideoMark
import java.io.Closeable
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

/**
 * What the device has of a video that is likely to be opened next: the beginning of its file, the index of it, and what
 * is stored from the place on that it is going to begin at.
 */
internal class KeptStart(
    val totalBytes: Long,
    /** The time of that place. */
    val startMs: Long,
    /** The first one is the beginning of the file. */
    val windows: List<KeptWindow>,
) {
    /** True when the video that begins with this [head] is the same one. */
    fun isOf(head: LinkHead): Boolean {
        val beginning = windows.first().bytes
        val compared = minOf(beginning.size, head.bytes.size)
        return head.totalBytes == totalBytes && (0 until compared).all { head.bytes[it] == beginning[it] }
    }
}

/**
 * Keeps the start of a few videos on the device. The first episode of an evening is opened by an app that has only just
 * been started, and a server can take seconds to answer each of the requests that are made for it one after the other.
 * With its start on the device, the episode plays while its link is still being asked.
 */
internal class KeptStarts(private val directory: File) {
    constructor(context: Context) : this(File(context.cacheDir, "kept-starts"))

    /** What there is of an [episode], if it is of the file with this [name][fileName]. */
    fun load(episode: String, fileName: String?): KeptStart? = read(episode) { nameHash, totalBytes, startMs ->
        if (nameHash != RecapVideoMark.hashOf(fileName)) return@read null
        val pieces = ArrayList<Piece>()
        while (true) {
            val piece = Piece(at = readLong(), size = readInt(), checksum = readInt(), storedAt = filePointer)
            if (piece.at == END) break
            if (piece.at < 0L || piece.size < 0 || piece.storedAt + piece.size > length()) return@read null
            pieces.add(piece)
            seek(piece.storedAt + piece.size)
        }
        val windows = ArrayList<KeptWindow>()
        while (pieces.isNotEmpty()) {
            // Those that follow each other are one window.
            var end = pieces[0].at
            val joined = pieces.takeWhile { piece -> (piece.at == end).also { end += piece.size } }
            val bytes = ByteArray(joined.sumOf { it.size })
            for (piece in joined) {
                val offset = (piece.at - joined[0].at).toInt()
                seek(piece.storedAt)
                readFully(bytes, offset, piece.size)
                if (checksumOf(bytes, offset, piece.size) != piece.checksum) return@read null
            }
            windows.add(KeptWindow(joined[0].at, bytes))
            pieces.subList(0, joined.size).clear()
        }
        if (windows.firstOrNull()?.startPosition == 0L) KeptStart(totalBytes, startMs, windows) else null
    }

    /** True when there is a start of an [episode] that begins at [startMs]. */
    fun has(episode: String, startMs: Long): Boolean = read(episode) { _, _, at -> at == startMs } == true

    /** To be called when this is not what the video is like any longer. */
    fun delete(episode: String) {
        fileOf(episode).delete()
    }

    /** What [store] has got of a video: how much that is, whether nothing is missing, and whether it is on the device. */
    class Stored(val bytes: Long, val isWhole: Boolean, val isOnDevice: Boolean)

    /**
     * Reads what a player needs of a [video] for what is [played] of it first, see [playedFrom], and stores it for the
     * [episode]: the beginning of its file, its index, and what is shown then. Tells [onRead] of each piece, if somebody can
     * use it right away.
     */
    suspend fun store(
        episode: String,
        fileName: String?,
        head: LinkHead,
        played: List<LongRange>,
        video: ByteRangeSource,
        onRead: ((KeptWindow) -> Unit)? = null,
    ): Stored {
        val writer = write(episode, fileName, head.totalBytes, played.first().first, MOST_BYTES)
        if (writer == null && onRead == null) return Stored(0L, isWhole = false, isOnDevice = false)
        var bytes = 0L
        fun keep(piece: KeptWindow) {
            bytes += piece.bytes.size
            onRead?.invoke(piece)
            writer?.add(piece)
        }
        try {
            keep(KeptWindow(0L, head.bytes))
            val reader = MatroskaSubtitleTextReader { start, length ->
                if (start + length <= head.bytes.size) head.bytes.copyOfRange(start.toInt(), start.toInt() + length)
                else video.read(start, length)?.also { keep(KeptWindow(start, it)) }
            }
            if (!reader.open()) return Stored(bytes, isWhole = false, isOnDevice = false)
            var wanted = 0L
            var missing = 0L
            var isEnough = false
            for (stretch in played) {
                // The player can be asked for a place that is a moment before the one that was noted.
                val fromMs = maxOf(stretch.first - SLACK_MS, 0L)
                val toPlay = reader.bytesToPlay(fromMs, stretch.last - fromMs) ?: break
                val end = minOf(toPlay.last + 1, toPlay.first + MOST_BYTES - wanted, head.totalBytes)
                wanted += end - toPlay.first
                var at = toPlay.first
                while (at < end) {
                    val piece = video.read(at, minOf(end - at, READ_BYTES).toInt())?.takeIf { it.isNotEmpty() } ?: break
                    keep(KeptWindow(at, piece))
                    at += piece.size
                }
                missing = end - at
                // With half of the first stretch the player can begin all the same.
                isEnough = isEnough || wanted > 0L && missing <= wanted / 2
                if (missing > 0L) break
            }
            return Stored(bytes, isWhole = isEnough && missing == 0L, isOnDevice = isEnough && writer?.finish() == true)
        } finally {
            writer?.close()
        }
    }

    /**
     * Stores the start of an [episode] instead of what there was of it. Null when the device has no space for one of up to
     * [mostBytes], when there is no name to know the file again by, or while somebody else stores a start of that episode.
     */
    fun write(episode: String, fileName: String?, totalBytes: Long, startMs: Long, mostBytes: Long): Writer? {
        val nameHash = RecapVideoMark.hashOf(fileName)
        directory.mkdirs()
        val file = fileOf(episode)
        val isFree = synchronized(beingWritten) {
            // What an app that was closed while it wrote has left behind.
            directory.listFiles { left -> left.name.endsWith(UNFINISHED) && left.path !in beingWritten }?.forEach { it.delete() }
            nameHash != 0 && directory.usableSpace >= mostBytes + SPARE_BYTES && beingWritten.add(file.path + UNFINISHED)
        }
        if (!isFree) return null
        return try {
            Writer(file) {
                writeInt(FORMAT)
                writeInt(nameHash)
                writeLong(totalBytes)
                writeLong(startMs)
            }
        } catch (_: IOException) {
            synchronized(beingWritten) { beingWritten.remove(file.path + UNFINISHED) }
            null
        }
    }

    /** Takes the start of a video piece by piece, the beginning of its file first. */
    inner class Writer internal constructor(private val file: File, writeHead: DataOutputStream.() -> Unit) : Closeable {
        private val unfinished = File(file.path + UNFINISHED)
        private val out = DataOutputStream(unfinished.outputStream().buffered())
        private var isAllWritten = true

        init {
            attempt(writeHead)
        }

        fun add(piece: KeptWindow) = attempt {
            writeLong(piece.startPosition)
            writeInt(piece.bytes.size)
            writeInt(checksumOf(piece.bytes, 0, piece.bytes.size))
            write(piece.bytes)
        }

        /** To be called once all of it is there, as nothing of it is kept otherwise. Returns whether it is on the device. */
        fun finish(): Boolean {
            attempt {
                writeLong(END)
                writeInt(0)
                writeInt(0)
                flush()
            }
            val isKept = isAllWritten && unfinished.renameTo(file)
            if (isKept) directory.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(MOST_FILES).forEach { it.delete() }
            return isKept
        }

        override fun close() {
            attempt { close() }
            unfinished.delete()
            synchronized(beingWritten) { beingWritten.remove(unfinished.path) }
        }

        /** A device that cannot store any more is no reason to stop whatever the start was read for. */
        private inline fun attempt(step: DataOutputStream.() -> Unit) {
            try {
                if (isAllWritten) out.step()
            } catch (_: IOException) {
                isAllWritten = false
                // Where there was no space for a piece of it, there is none for the end of it either.
                runCatching { out.close() }
            }
        }
    }

    private class Piece(val at: Long, val size: Int, val checksum: Int, val storedAt: Long)

    private fun <T> read(episode: String, use: RandomAccessFile.(nameHash: Int, totalBytes: Long, startMs: Long) -> T?): T? = try {
        RandomAccessFile(fileOf(episode), "r").use { if (it.readInt() == FORMAT) it.use(it.readInt(), it.readLong(), it.readLong()) else null }
    } catch (_: IOException) {
        null
    }

    private fun checksumOf(bytes: ByteArray, offset: Int, length: Int): Int = CRC32().apply { update(bytes, offset, length) }.value.toInt()

    private fun fileOf(episode: String) = File(directory, episode.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".start")

    companion object {
        private const val FORMAT = 0x6B730001
        private const val END = -1L
        private const val UNFINISHED = ".tmp"

        /** Those of two shows: of the episode that was left in the middle, and of the one behind it. */
        private const val MOST_FILES = 4

        /** A device that is short of space has better uses for it. */
        private const val SPARE_BYTES = 500L * 1024 * 1024

        /** Enough for the player to go on with until its link and then the server have answered, which can take 5 seconds each. */
        private const val VIDEO_MS = 20_000L
        private const val MOST_BYTES = 32L * 1024 * 1024
        private const val READ_BYTES = 2L * 1024 * 1024
        private const val SLACK_MS = 1_000L

        /** The files that are not finished yet, whoever writes them. */
        private val beingWritten = HashSet<String>()

        fun nameOf(showId: String, season: Int, episode: Int): String = "$showId-S${season}E$episode"

        /**
         * What the viewer sees first of an episode that begins at [placeMs], in ms. That is more than one stretch when some of
         * those that are [skipped], in the order that they have in it, come up so soon.
         */
        fun playedFrom(placeMs: Long, skipped: List<LongRange>): List<LongRange> {
            val played = ArrayList<LongRange>()
            var atMs = placeMs
            var restMs = VIDEO_MS
            for (part in skipped) {
                if (part.first <= atMs) continue
                if (part.first >= atMs + restMs) break
                played.add(atMs..part.first)
                restMs -= part.first - atMs
                atMs = part.last
            }
            played.add(atMs..atMs + restMs)
            return played
        }
    }
}

/**
 * Where a video is served from that is opened with a [KeptStart]. Its link is still being asked for that while the video
 * begins to play, and whoever needs more of it waits here for the answer.
 */
internal object AwaitedAddress {
    private class Question(val link: String) {
        val answer = CompletableFuture<String>()
    }

    /** Asking the link takes no longer than this either. */
    private const val PATIENCE_SECONDS = 60L

    @Volatile
    private var question: Question? = null

    /** To be called before a video is opened whose [link] is only now being asked. */
    fun ask(link: String) {
        forget()
        question = Question(link)
    }

    /** True as long as nobody knows where the [link] leads. */
    fun isAsked(link: String): Boolean = question?.let { it.link == link && !it.answer.isDone } == true

    fun answer(link: String, address: String) {
        question?.takeIf { it.link == link }?.answer?.complete(address)
    }

    /** Whoever waits is told that there is no answer, and nobody waits from now on. */
    fun forget() {
        val asked = question ?: return
        question = null
        asked.answer.completeExceptionally(IOException("The link is no longer asked"))
    }

    /** Waits for the answer. Null when the [link] is not asked, so that it is to be used as it is. */
    @Throws(IOException::class)
    fun of(link: String): String? {
        val asked = question?.takeIf { it.link == link } ?: return null
        return try {
            asked.answer.get(PATIENCE_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            // The player interrupts the thread that loads a video when it goes to another place in it.
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        } catch (failed: Exception) {
            throw IOException("It is not known where the video is", failed)
        }
    }
}
