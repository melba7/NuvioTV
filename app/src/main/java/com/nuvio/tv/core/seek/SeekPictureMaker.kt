package com.nuvio.tv.core.seek

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Reads one key picture of a video after the other and keeps a little one of each in the [store]. What the viewer may ask
 * for next is made as soon as the video plays. All else takes only what playback leaves over, and rests in between. It asks
 * before every one whether it [isTimeFor] it.
 *
 * Only to be used on one thread, the main one, as nothing here takes any time.
 */
internal class SeekPictureMaker(
    private val source: KeyPictureSource,
    private val store: SeekPictureStore,
    private val shrinker: PictureShrinker,
    private val positionMs: () -> Long,
    /** The place that the viewer looks at right now, and those where that may move. */
    private val soughtMs: () -> List<Long>,
    private val isTimeFor: (PictureNeed) -> Boolean,
    private val nowMs: () -> Long,
) {
    private val order = SeekPictureOrder(source.timesMs, store::nearest)
    private val reading = HashMap<Deferred<ByteArray?>, PictureNeed>()
    private val calls = MutableStateFlow(0)
    private var failures = 0

    /** True while the picture is read or made that the viewer looks at. */
    private val isLookedAt = MutableStateFlow(false)

    /** Of the others, only one at a time is given to the [shrinker], so that there is never more than that to wait for. */
    private val turn = Mutex()
    private var busySinceMs = 0L
    private var isResting = true

    var made = 0
        private set
    var readBytes = 0L
        private set

    /** How long it took to make them all, without what it took to read them. */
    var madeInMs = 0L
        private set

    /** Goes on until [MOST_FAILURES] in a row could not be made. */
    suspend fun run() = supervisorScope {
        launch { makeOneByOne(isTimeFor) }
        if (source.canReadMany) {
            launch { makeOneByOne(isTimeFor) }
            // So that somebody is always free for the place that the viewer looks at.
            launch { makeOneByOne { it == PictureNeed.SOUGHT && isTimeFor(it) } }
        }
    }

    /** What the player reads after a jump comes before anything that is read here, but for the few that the viewer may look at. */
    fun stopReading() {
        for ((read, need) in reading.toList()) if (!need.isUrgent) read.cancel()
    }

    /** To be told when the viewer begins to look for a place or moves on, so that nobody rests any longer. */
    fun hurry() {
        calls.value++
    }

    /** For [ms], or until there is something to [hurry] for. */
    private suspend fun pause(ms: Long) {
        val heard = calls.value
        withTimeoutOrNull(ms) { calls.first { it != heard } }
    }

    private suspend fun makeOneByOne(isTimeFor: (PictureNeed) -> Boolean) {
        while (failures < MOST_FAILURES) {
            val next = order.next(positionMs(), soughtMs(), isTimeFor)
            if (next == null) {
                pause(LOOK_EVERY_MS)
                if (!isResting && nowMs() - busySinceMs >= REST_AFTER_MS) {
                    isResting = true
                    shrinker.rest()
                }
                continue
            }
            val startedMs = nowMs()
            busySinceMs = startedMs
            isResting = false
            if (next.need == PictureNeed.SOUGHT) isLookedAt.value = true
            val stored: Read
            val jpeg: ByteArray?
            try {
                stored = read(next)
                if (stored.isStopped) {
                    order.giveBack(next.timeMs)
                    continue
                }
                jpeg = stored.bytes?.let { make(it, next.need) }
            } finally {
                if (next.need == PictureNeed.SOUGHT) isLookedAt.value = false
            }
            val tookMs = nowMs() - startedMs
            busySinceMs = nowMs()
            if (jpeg == null) {
                failures++
                // A server that is busy gets more time with every one that fails.
                delay(LOOK_EVERY_MS shl failures)
                continue
            }
            failures = 0
            made++
            readBytes += stored.bytes.size
            store.add(next.timeMs, jpeg)
            // Nobody rests while somebody waits, or may do so in a moment.
            if (next.need.isUrgent) continue
            val isLight = next.need == PictureNeed.SPARSE && madeInMs / made <= LIGHT_MS
            pause(if (isLight) SHORTEST_REST_MS else tookMs.coerceIn(SHORTEST_REST_MS, LONGEST_REST_MS))
        }
    }

    private suspend fun make(stored: ByteArray, need: PictureNeed): ByteArray? {
        suspend fun make(): ByteArray? {
            val startedMs = nowMs()
            return shrinker.shrink(source.coding, stored, need)?.also { madeInMs += nowMs() - startedMs }
        }
        if (need == PictureNeed.SOUGHT) {
            shrinker.hurry()
            return make()
        }
        return turn.withLock {
            isLookedAt.first { !it }
            make()
        }
    }

    private class Read(val bytes: ByteArray?, val isStopped: Boolean)

    private suspend fun read(next: SeekPictureOrder.Next): Read = supervisorScope {
        val read = async { source.read(next.timeMs) }
        reading[read] = next.need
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
        const val LOOK_EVERY_MS = 250L
        const val REST_AFTER_MS = 5_000L
        const val SHORTEST_REST_MS = 100L
        const val LONGEST_REST_MS = 2_000L

        /** When they are made that quickly, they are no burden. */
        const val LIGHT_MS = 250L
        const val MOST_FAILURES = 6
    }
}
