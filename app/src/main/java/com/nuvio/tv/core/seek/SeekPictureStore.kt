package com.nuvio.tv.core.seek

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.TreeMap
import kotlin.math.abs

/**
 * The little pictures of one video, as JPEG files in one file on the device, so that they are there again when the video is
 * opened another time. In memory there is only where each of them is.
 */
internal class SeekPictureStore private constructor(private val file: RandomAccessFile, private val path: File) : Closeable {
    private class Place(val at: Long, val bytes: Int)

    private val places = TreeMap<Long, Place>()
    private var end = 0L
    private var isClosed = false

    /** Goes up with every picture that is added. */
    @Volatile
    var changes = 0
        private set

    @get:Synchronized
    val size: Int get() = places.size

    @get:Synchronized
    val bytes: Long get() = end

    /** False when there is no room for it, or when the file is no longer there. */
    @Synchronized
    fun add(timeMs: Long, jpeg: ByteArray): Boolean {
        if (isClosed || jpeg.isEmpty() || end + jpeg.size > MOST_BYTES || timeMs !in 0..Int.MAX_VALUE) return false
        try {
            // Its length comes last, so that one that was not written to its end is not taken for a picture later on.
            file.seek(end + HEAD_BYTES)
            file.write(jpeg)
            file.seek(end)
            file.writeInt(PICTURE)
            file.writeInt(timeMs.toInt())
            file.writeInt(jpeg.size)
        } catch (_: IOException) {
            return false
        }
        places[timeMs] = Place(end + HEAD_BYTES, jpeg.size)
        end += HEAD_BYTES + jpeg.size
        changes++
        return true
    }

    /** The time of the picture that is shown closest to [timeMs], if there is one at most [withinMs] away. */
    @Synchronized
    fun nearest(timeMs: Long, withinMs: Long): Long? {
        val before = places.floorKey(timeMs)
        val behind = places.ceilingKey(timeMs)
        val closest = when {
            before == null -> behind
            behind == null -> before
            else -> if (timeMs - before <= behind - timeMs) before else behind
        }
        return closest?.takeIf { abs(it - timeMs) <= withinMs }
    }

    @Synchronized
    fun read(timeMs: Long): ByteArray? {
        val place = places[timeMs]?.takeIf { !isClosed } ?: return null
        return try {
            ByteArray(place.bytes).also {
                file.seek(place.at)
                file.readFully(it)
            }
        } catch (_: IOException) {
            null
        }
    }

    @Synchronized
    override fun close() {
        if (isClosed) return
        isClosed = true
        try {
            file.close()
        } catch (_: IOException) {
            // Nothing of it was held back.
        }
        // The device forgets those first that nobody has watched for the longest time.
        path.setLastModified(System.currentTimeMillis())
    }

    private fun findPictures() {
        val length = file.length()
        var at = file.filePointer
        while (at + HEAD_BYTES < length) {
            file.seek(at)
            if (file.readInt() != PICTURE) break
            val timeMs = file.readInt().toLong()
            val bytes = file.readInt()
            if (timeMs < 0L || bytes <= 0 || at + HEAD_BYTES + bytes > length) break
            places[timeMs] = Place(at + HEAD_BYTES, bytes)
            at += HEAD_BYTES + bytes
        }
        end = at
    }

    companion object {
        /** A film of three hours takes some 20 MB. */
        const val MOST_BYTES = 48L * 1024 * 1024
        private const val HEAD_BYTES = 12L
        private const val PICTURE = 0x50494354

        /** To be raised when pictures are made another way, so that old ones are not used any longer. */
        private const val VERSION = 1
        private const val HEADER = 0x4e535000 or VERSION

        /** Opens the pictures at this [path], or begins with none. Null when the device does not let us. */
        fun open(path: File): SeekPictureStore? {
            var file: RandomAccessFile? = null
            return try {
                path.parentFile?.mkdirs()
                file = RandomAccessFile(path, "rw")
                val isOurs = file.length() >= 4 && file.readInt() == HEADER
                if (!isOurs) {
                    file.setLength(0)
                    file.writeInt(HEADER)
                }
                SeekPictureStore(file, path).apply { findPictures() }
            } catch (_: IOException) {
                file?.close()
                null
            }
        }
    }
}

/** The little pictures of the videos that were watched last. */
internal class SeekPictureShelf(private val directory: File, private val mostBytes: Long = MOST_BYTES) {
    /** The pictures of the video with this [mark], see [KeyPictureSource.mark]. */
    fun open(mark: Long): SeekPictureStore? {
        val path = fileOf(mark)
        makeRoom(except = path)
        return SeekPictureStore.open(path)
    }

    /** The same for a video that was opened with this [name] before, as long as its own mark is not known yet. */
    fun markOf(name: String): Long? = try {
        nameFileOf(name).takeIf { it.isFile }?.readText()?.toULongOrNull(16)?.toLong()?.takeIf { fileOf(it).isFile }
    } catch (_: IOException) {
        null
    }

    fun rememberName(name: String, mark: Long) {
        if (markOf(name) == mark) return
        try {
            nameFileOf(name).writeText(mark.toULong().toString(16))
        } catch (_: IOException) {
            // They are only found later then.
        }
    }

    private fun makeRoom(except: File) {
        val files = directory.listFiles().orEmpty().sortedByDescending { it.lastModified() }
        var kept = SeekPictureStore.MOST_BYTES
        for (file in files) {
            kept += file.length()
            if (kept > mostBytes && file != except) file.delete()
        }
    }

    private fun fileOf(mark: Long) = File(directory, "${mark.toULong().toString(16)}.pictures")

    private fun nameFileOf(name: String): File {
        val hash = VideoMark().apply { for (letter in name) add(letter.code.toLong()) }.value
        return File(directory, "${hash.toULong().toString(16)}.name")
    }

    private companion object {
        /** Some 40 films or 60 episodes. */
        const val MOST_BYTES = 400L * 1024 * 1024
    }
}
