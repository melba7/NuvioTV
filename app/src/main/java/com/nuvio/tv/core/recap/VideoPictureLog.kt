package com.nuvio.tv.core.recap

/**
 * How many bytes each picture of the video takes, as far as the player has loaded it. A black
 * screen or a still title card takes next to nothing, so its exact place shows in the sizes well
 * before it is on screen, and nothing has to be downloaded or decoded for it.
 *
 * Written by the player's loading thread and read by the search for recaps and previews.
 */
class VideoPictureLog {
    class Picture(
        val timeMs: Long,
        val bytes: Int,
        /** Can be shown without the pictures before it. */
        val isKey: Boolean,
        /** Its place in the file: pictures are not stored in the order they are shown. */
        val order: Int,
    )

    private var times = IntArray(INITIAL)
    private var sizes = IntArray(INITIAL)
    private var count = 0

    /** Grows with every picture, so a reader can tell whether there is anything new. */
    @get:Synchronized
    val size: Int get() = count

    @Synchronized
    fun add(timeMs: Long, bytes: Int, isKey: Boolean) {
        if (timeMs !in 0..MAX_TIME_MS || bytes < 0) return
        if (count == times.size) {
            if (count >= MAX_PICTURES) dropOldest() else {
                times = times.copyOf(count * 2)
                sizes = sizes.copyOf(count * 2)
            }
        }
        times[count] = timeMs.toInt()
        // The lowest bit tells whether it is a key picture; no picture comes near a gigabyte.
        sizes[count] = (bytes.coerceAtMost(MAX_BYTES) shl 1) or (if (isKey) 1 else 0)
        count++
    }

    /** Another video, or the same one from the beginning. */
    @Synchronized
    fun clear() {
        count = 0
    }

    /** The pictures shown inside [fromMs, untilMs) in the order they are shown, each one once. */
    fun between(fromMs: Long, untilMs: Long): List<Picture> {
        val found = ArrayList<Picture>()
        synchronized(this) {
            for (i in 0 until count) {
                val time = times[i].toLong()
                if (time in fromMs until untilMs) found.add(Picture(time, sizes[i] ushr 1, sizes[i] and 1 == 1, order = i))
            }
        }
        found.sortBy { it.timeMs }
        // A stretch that was loaded twice is in the log twice.
        val out = ArrayList<Picture>(found.size)
        for (picture in found) if (out.isEmpty() || out.last().timeMs != picture.timeMs) out.add(picture)
        return out
    }

    private fun dropOldest() {
        val kept = count / 2
        times.copyInto(times, 0, count - kept, count)
        sizes.copyInto(sizes, 0, count - kept, count)
        count = kept
    }

    private companion object {
        const val INITIAL = 8 * 1024
        const val MAX_PICTURES = 512 * 1024
        const val MAX_BYTES = 0x3FFFFFFF
        const val MAX_TIME_MS = Int.MAX_VALUE.toLong()
    }
}
