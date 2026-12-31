@file:androidx.annotation.OptIn(UnstableApi::class)

package com.nuvio.tv.core.seek

import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.ui.screens.player.PictureTaker
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.channels.Channel

/**
 * Takes key pictures out of what the player loads, for a video that nothing else can be read of. So there are pictures of
 * what was watched and of what is loaded ahead.
 */
internal class LoadedKeyPictures : PictureTaker {
    class Taken(val timeMs: Long, val coding: PictureCoding, val stored: ByteArray)

    /** False once nobody makes anything of them. */
    @Volatile
    var isWanted = true

    /** Tells whether there is a picture close to a place already. */
    @Volatile
    var isThere: (timeMs: Long) -> Boolean = { true }

    private val waiting = Channel<Taken>(MOST_WAITING)
    private val waitingBytes = AtomicInteger()

    // Only used by the thread that loads the video.
    private var coding: PictureCoding? = null
    private var lastMs = Long.MIN_VALUE

    suspend fun next(): Taken = waiting.receive().also { waitingBytes.addAndGet(-it.stored.size) }

    override val isTaking: Boolean get() = isWanted && coding != null

    override fun onNewVideo() {
        coding = null
        onJump()
    }

    override fun onFormat(format: Format) {
        coding = format.pictureCoding()
    }

    override fun onJump() {
        lastMs = Long.MIN_VALUE
    }

    override fun onPicture(timeMs: Long, isKey: Boolean, data: ByteArray, offset: Int, length: Int) {
        val coding = coding ?: return
        if (!isKey || timeMs < 0L || lastMs != Long.MIN_VALUE && timeMs - lastMs in 0 until STEP_MS || isThere(timeMs)) return
        if (waitingBytes.get() + length > MOST_WAITING_BYTES) return
        waitingBytes.addAndGet(length)
        if (waiting.trySend(Taken(timeMs, coding, data.copyOfRange(offset, offset + length))).isSuccess) lastMs = timeMs
        else waitingBytes.addAndGet(-length)
    }

    companion object {
        /** A little less than ten seconds, as key pictures are seldom in time. */
        const val STEP_MS = 8_000L
        private const val MOST_WAITING = 12
        private const val MOST_WAITING_BYTES = 8 * 1024 * 1024
    }
}
