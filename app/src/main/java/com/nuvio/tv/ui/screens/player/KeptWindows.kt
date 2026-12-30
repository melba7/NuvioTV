package com.nuvio.tv.ui.screens.player

import android.util.Log
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** A stretch of a video's file that is in memory already. */
internal class KeptWindow(val startPosition: Long, val bytes: ByteArray, /** True when nothing is behind it in the file. */ val isEnd: Boolean = false) {
    val endPosition: Long get() = startPosition + bytes.size

    /** The [length] bytes from [start] on, or up to the end of the file. Null when some of them are not in this window. */
    fun read(start: Long, length: Int): ByteArray? {
        val end = if (isEnd) minOf(start + length, endPosition) else start + length
        if (start !in startPosition until endPosition || end > endPosition) return null
        return bytes.copyOfRange((start - startPosition).toInt(), (end - startPosition).toInt())
    }
}

/**
 * What the player reads first of a video that is about to be opened: the index at the end of its file, and then the
 * place it begins at. A server can take seconds to answer each of these requests, and the second one is only made after
 * the first one is answered. With both of them here, the video opens at once.
 *
 * Whoever else has to read them while the video opens finds them here as well.
 */
internal object KeptWindows {
    private const val TAG = "ParallelRangeDS"

    /** The next episode has been opened by then, or the windows were renewed. */
    private const val KEPT_FOR_MS = 330_000L

    /** The index of a video of two hours takes less, and in most files nothing is behind it. */
    const val END_BYTES = 1024 * 1024L
    private const val END_PATIENCE_MS = 4_000L
    private const val LOOK_EVERY_MS = 25L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var link: String? = null
    private var windows: List<KeptWindow> = emptyList()
    private var letGo: Job? = null

    /** Done once the end of the file is there, or is not going to come. Null when nobody has asked for it. */
    private var askingForEnd: CompletableFuture<Unit>? = null

    /** Keeps what was [read] of the video that the player is going to open by this [link], and nothing of another one. */
    @Synchronized
    fun keep(link: String, read: List<KeptWindow>) {
        this.link = link
        windows = joined(read)
        askingForEnd = null
        letGoLater()
    }

    /** To be told before the player asks the [link], so that what is read of the video behind it is kept from now on. */
    @Synchronized
    fun expect(link: String) {
        if (this.link != link) keep(link, emptyList())
    }

    /** Keeps this [piece] of the video behind the [link] as well, unless it is no longer the one that is kept. */
    @Synchronized
    fun add(link: String, piece: KeptWindow) {
        if (this.link == link) windows = joined(windows + piece)
    }

    /** Somebody asks for the end of that video's file, and is going to [add] it before [asking] is done. */
    @Synchronized
    fun expectEnd(link: String, asking: CompletableFuture<Unit>) {
        if (this.link == link) askingForEnd = asking
    }

    /**
     * Keeps the windows for longer, if there are any of the video behind the [link]. That is the same one as before when
     * its beginning is the same.
     */
    @Synchronized
    fun renew(link: String, beginning: ByteArray): Boolean {
        val first = windows.firstOrNull()?.takeIf { this.link == link && it.startPosition == 0L } ?: return false
        if (first.bytes.size < beginning.size || beginning.indices.any { first.bytes[it] != beginning[it] }) return false
        letGoLater()
        return true
    }

    /** The window that has this [position] in it, for the player when it opens the video behind the [link]. */
    fun at(link: String, position: Long): KeptWindow? = windowAt(link, position)?.also {
        Log.i(TAG, "KEPT_WINDOW hit pos=$position start=${it.startPosition} bytes=${it.bytes.size}")
    }

    private fun windowAt(link: String, position: Long): KeptWindow? =
        windowsOf(link).firstOrNull { position in it.startPosition until it.endPosition }

    /**
     * The same, but waits for the end of the file if that is asked for and the [position] can be in it. A request of its
     * own would take the player longer.
     */
    @Throws(IOException::class)
    fun await(link: String, position: Long, totalBytes: Long): KeptWindow? {
        if (windowAt(link, position) == null) {
            val asking = askingForEndOf(link)?.takeIf { totalBytes - position <= END_BYTES } ?: return null
            try {
                asking.get(END_PATIENCE_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                // The player interrupts the thread that loads a video when it goes to another place in it.
                Thread.currentThread().interrupt()
                throw InterruptedIOException()
            } catch (_: TimeoutException) {
                return null
            }
        }
        // The link can lead to another video when it is asked a second time.
        return at(link, position)?.takeIf { !it.isEnd || it.endPosition == totalBytes }
    }

    /** What there is of these bytes of the video behind the [link], for the search. Waits for the end of the file as well. */
    suspend fun read(link: String, start: Long, length: Int): ByteArray? {
        windowsOf(link).firstNotNullOfOrNull { it.read(start, length) }?.let { return it }
        val asking = askingForEndOf(link)?.takeIf { !it.isDone } ?: return null
        withTimeoutOrNull(END_PATIENCE_MS) { while (!asking.isDone) delay(LOOK_EVERY_MS) }
        return windowsOf(link).firstNotNullOfOrNull { it.read(start, length) }
    }

    @Synchronized
    private fun windowsOf(link: String): List<KeptWindow> = if (this.link == link) windows else emptyList()

    @Synchronized
    private fun askingForEndOf(link: String): CompletableFuture<Unit>? = if (this.link == link) askingForEnd else null

    /** Lets go of the windows if they are of the video behind the [link]. */
    @Synchronized
    fun letGo(link: String) {
        if (this.link != link) return
        letGo?.cancel()
        this.link = null
        windows = emptyList()
        askingForEnd = null
    }

    private fun letGoLater() {
        val link = link ?: return
        letGo?.cancel()
        letGo = scope.launch {
            delay(KEPT_FOR_MS)
            letGo(link)
        }
    }

    /** What was [read] in several pieces, so that each window goes on for as long as there is something behind it. */
    private fun joined(read: List<KeptWindow>): List<KeptWindow> {
        val out = ArrayList<KeptWindow>()
        val group = ArrayList<KeptWindow>()
        fun close() {
            val startPosition = group.firstOrNull()?.startPosition ?: return
            if (group.size == 1) {
                out.add(group.removeAt(0))
                return
            }
            val bytes = ByteArray((group.maxOf { it.endPosition } - startPosition).toInt())
            for (piece in group) piece.bytes.copyInto(bytes, (piece.startPosition - startPosition).toInt())
            out.add(KeptWindow(startPosition, bytes, isEnd = group.any { it.isEnd }))
            group.clear()
        }
        for (piece in read.sortedBy { it.startPosition }) {
            if (group.isNotEmpty() && piece.startPosition > group.maxOf { it.endPosition }) close()
            group.add(piece)
        }
        close()
        return out
    }
}
