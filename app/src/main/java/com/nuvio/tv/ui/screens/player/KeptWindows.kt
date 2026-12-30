package com.nuvio.tv.ui.screens.player

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A stretch of a video's file that is in memory already. */
internal class KeptWindow(val startPosition: Long, val bytes: ByteArray) {
    val endPosition: Long get() = startPosition + bytes.size
}

/**
 * What the player reads first of a video that is about to be opened: the index at the end of its file, and then the
 * place it begins at. A server can take seconds to answer each of these requests, and the second one is only made after
 * the first one is answered. With both of them here, the video opens at once.
 */
internal object KeptWindows {
    private const val TAG = "ParallelRangeDS"

    /** The next episode has been opened by then, or the windows were renewed. */
    private const val KEPT_FOR_MS = 330_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var link: String? = null
    private var windows: List<KeptWindow> = emptyList()
    private var end: Job? = null

    /** Keeps what was [read] of the video that the player is going to open by this [link], and nothing of another one. */
    @Synchronized
    fun keep(link: String, read: List<KeptWindow>) {
        this.link = link
        windows = joined(read)
        letGoLater()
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
    @Synchronized
    fun at(link: String, position: Long): KeptWindow? {
        if (this.link != link) return null
        val window = windows.firstOrNull { position in it.startPosition until it.endPosition } ?: return null
        Log.i(TAG, "KEPT_WINDOW hit pos=$position start=${window.startPosition} bytes=${window.bytes.size}")
        return window
    }

    /** Lets go of the windows if they are of the video behind the [link]. */
    @Synchronized
    fun letGo(link: String) {
        if (this.link != link) return
        end?.cancel()
        this.link = null
        windows = emptyList()
    }

    private fun letGoLater() {
        val link = link ?: return
        end?.cancel()
        end = scope.launch {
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
            out.add(KeptWindow(startPosition, bytes))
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
