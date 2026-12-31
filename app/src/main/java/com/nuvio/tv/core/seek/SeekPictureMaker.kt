package com.nuvio.tv.core.seek

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope

/**
 * Reads one key picture of a video after the other and keeps a little one of each in the [store]. All that this takes is
 * left over by playback: it asks before every one whether there [hasRoom], and rests in between.
 *
 * Only to be used on one thread, the main one, as nothing here takes any time.
 */
internal class SeekPictureMaker(
    private val source: KeyPictureSource,
    private val store: SeekPictureStore,
    private val shrinker: PictureShrinker,
    private val positionMs: () -> Long,
    /** The place that the viewer looks for right now. */
    private val soughtMs: () -> Long?,
    private val hasRoom: () -> Boolean,
    private val nowMs: () -> Long,
) {
    private val order = SeekPictureOrder(source.timesMs, store::nearest)
    private val reading = HashSet<Deferred<ByteArray?>>()
    private var failures = 0

    var made = 0
        private set
    var readBytes = 0L
        private set

    /** How long it took to make them all, without what it took to read them. */
    var madeInMs = 0L
        private set

    /** Goes on until [MOST_FAILURES] in a row could not be made. */
    suspend fun run() = supervisorScope {
        repeat(if (source.canReadMany) AT_ONCE else 1) { launch { makeOneByOne() } }
    }

    /** What the player reads after a jump comes before anything that is read here. */
    fun stopReading() {
        for (read in reading.toList()) read.cancel()
    }

    private suspend fun makeOneByOne() {
        var idleMs = 0L
        while (failures < MOST_FAILURES) {
            val timeMs = if (hasRoom()) order.next(positionMs(), soughtMs()) else null
            if (timeMs == null) {
                delay(LOOK_EVERY_MS)
                idleMs += LOOK_EVERY_MS
                if (idleMs == REST_AFTER_MS) shrinker.rest()
                continue
            }
            idleMs = 0L
            val startedMs = nowMs()
            val stored = read(timeMs)
            if (stored.isStopped) {
                order.giveBack(timeMs)
                continue
            }
            val isAwaited = soughtMs() != null
            val readMs = nowMs()
            val jpeg = stored.bytes?.let { shrinker.shrink(source.coding, it, isAwaited) }
            if (jpeg == null) {
                failures++
                // A server that is busy gets more time with every one that fails.
                delay(LOOK_EVERY_MS shl failures)
                continue
            }
            failures = 0
            made++
            madeInMs += nowMs() - readMs
            readBytes += stored.bytes.size
            store.add(timeMs, jpeg)
            // Nobody rests while somebody waits.
            if (soughtMs() == null) delay((nowMs() - startedMs).coerceIn(SHORTEST_REST_MS, LONGEST_REST_MS))
        }
    }

    private class Read(val bytes: ByteArray?, val isStopped: Boolean)

    private suspend fun read(timeMs: Long): Read = supervisorScope {
        val read = async { source.read(timeMs) }
        reading += read
        try {
            Read(read.await(), isStopped = false)
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            Read(null, isStopped = true)
        } finally {
            reading -= read
        }
    }

    private companion object {
        /** One is read while the other is made. */
        const val AT_ONCE = 2
        const val LOOK_EVERY_MS = 250L
        const val REST_AFTER_MS = 5_000L
        const val SHORTEST_REST_MS = 100L
        const val LONGEST_REST_MS = 2_000L
        const val MOST_FAILURES = 6
    }
}
