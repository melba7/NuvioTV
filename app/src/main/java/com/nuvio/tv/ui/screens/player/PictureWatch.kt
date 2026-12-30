@file:androidx.annotation.OptIn(UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import android.os.Process
import android.os.SystemClock
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.core.recap.LooksInTurn
import com.nuvio.tv.core.recap.PictureLooks
import com.nuvio.tv.core.recap.PictureUse
import java.io.ByteArrayOutputStream

/**
 * Looks at pictures while the player loads them, long before they are on screen. That tells where
 * a preview starts: its first picture shows another place than the scene before it.
 *
 * It takes copies of what the player loads, and a second decoder, which runs on the processor and
 * not in the TV's video chip, turns them into [looks]. One picture every two seconds or so is
 * enough to know a place again. Only [closely] around the starts it takes all of them that others
 * need to be decoded. The rest cannot be told apart from those in the video either. Elsewhere there
 * can be a preview that nobody knows of. Its sign shows for less than those two seconds, so [forSigns]
 * it takes a few more where a new shot starts shortly before. The rest is kept for a while: once a sign
 * has been seen, [closely] is around it as well, and where key pictures are farther apart, a sign that
 * shows in none of them can be [searched] for. See [PictureQueue] for the order.
 *
 * Nothing depends on it: without a decoder, or when it is too slow, there are just no looks.
 */
internal class PictureWatch(private val note: (String) -> Unit) : PictureTaker {

    @Volatile
    var looks = PictureLooks()
        private set

    /** Where every picture is looked at, in milliseconds. What is no longer in there is left out. */
    @Volatile
    var closely: List<LongRange> = emptyList()

    /** The parts of [closely] where the sign of a preview has been seen, which come first. The most urgent place is the first one. */
    @Volatile
    var atSigns: List<LongRange> = emptyList()

    /** Where no sign of a preview may be missed, in milliseconds. */
    @Volatile
    var forSigns: List<LongRange> = emptyList()

    /** Where there has to be a sign that nobody has seen, if a preview begins there. The most urgent place comes first. */
    @Volatile
    var searched: List<LongRange> = emptyList()

    /** Where playback is going to begin, in milliseconds. What has been loaded before that place does not have to be looked at. */
    @Volatile
    var beginsAtMs = 0L

    /** Tells whether a new shot can start between two times, as far as has been loaded. */
    @Volatile
    var hasCutIn: (LongRange) -> Boolean = { true }

    /** True while there is somebody who wants to know. Nothing is copied otherwise. */
    @Volatile
    var isWanted = false

    /** Decoding waits until this is so, as the start of the video comes first. */
    @Volatile
    var mayDecode: () -> Boolean = { false }

    private val queue =
        PictureQueue(MAX_WAITING_BYTES, maxKeptBytes = minOf(MAX_WAITING_BYTES.toLong(), Runtime.getRuntime().maxMemory() / KEPT_SHARE_OF_MEMORY).toInt())
    private var worker: Thread? = null

    private var failures = 0

    @Volatile
    private var isBroken = false

    /** True when what comes in is looked at, so that there will be looks of it before long. */
    val isLooking: Boolean get() = isWanted && !isBroken && isPossible

    @Volatile
    private var isPossible = false

    // Only used by the thread that loads the video.
    private var format: Format? = null
    private var setUp = ByteArray(0)

    /** What is going to be looked at of the pictures since the last key picture, until it is complete. */
    private var group: PictureGroup? = null

    /** All of them, where the [group] will not have them. */
    private var whole: PictureGroup? = null

    /** True when the key picture of the [group] came before its time, which is so at the beginning of a shot. */
    private var isEarly = false

    /** The pictures of the [group] are wanted up to the first one behind this, or [NONE] when the key picture is enough. */
    private var takeUntilMs = NONE
    private var keyMs = NONE
    private var longestGroupMs = 0L
    private var use = PictureUse(isHevc = false)

    override fun onNewVideo() {
        onJump()
        format = null
        longestGroupMs = 0L
        forget()
    }

    /** Told as soon as another video is going to be opened, long before there is anything of it. */
    fun forget() {
        isPossible = false
        looks = PictureLooks()
        queue.clear()
    }

    override fun onFormat(format: Format) {
        this.format = format.takeIf { PictureDecoder.canDecode(it) }
        isPossible = this.format != null
        use = PictureUse(isHevc = format.sampleMimeType == MimeTypes.VIDEO_H265)
        val headers = ByteArrayOutputStream()
        format.initializationData.forEach { headers.write(it) }
        setUp = headers.toByteArray()
    }

    override fun onJump() {
        group = null
        whole = null
        keyMs = NONE
        beginsAtMs = 0L
        // What waits is of a place that the viewer has left, and there can be a preview close to the new one.
        queue.clear()
    }

    override val isTaking: Boolean get() = isWanted && format != null && !isBroken

    override fun onPicture(timeMs: Long, isKey: Boolean, data: ByteArray, offset: Int, length: Int) {
        val format = format ?: return
        if (isKey) {
            handOver()
            keepWhole()
            isEarly = keyMs != NONE && timeMs - keyMs < longestGroupMs * 9 / 10
            if (keyMs != NONE) longestGroupMs = maxOf(longestGroupMs, timeMs - keyMs)
            keyMs = timeMs
            val untilMs = timeMs + longestGroupMs.coerceIn(SHORTEST_GROUP_MS, LONGEST_GROUP_MS)
            val closeUntilMs = closely.filter { it.first <= untilMs && it.last >= timeMs }.maxOfOrNull { it.last }
            val isShort = longestGroupMs in 1..SHORTEST_GROUP_MS
            takeUntilMs = when {
                // Some pictures shown shortly before the end are stored behind later ones.
                closeUntilMs != null -> closeUntilMs + REORDERED_MS
                (isShort || isEarly) && forSigns.any { timeMs in it } -> timeMs + PictureQueue.SIGN_BEHIND_KEY_MS
                else -> NONE
            }
            val isClose = closeUntilMs != null
            group = PictureGroup(format, setUp, looks, isClose, isShort)
            whole = if (isClose) null else PictureGroup(format, setUp, looks, isClose = true, isShort)
        }
        val largest = whole ?: group ?: return
        if (!isKey && !use.isNeededByOthers(data, offset, length)) return
        val fits = largest.bytes + length <= MAX_GROUP_BYTES
        if (fits) {
            val picture = PictureGroup.Picture(timeMs, data.copyOfRange(offset, offset + length))
            group?.add(picture)
            whole?.add(picture)
        }
        if (!fits || timeMs > takeUntilMs) handOver()
        // The ones behind one that is missing cannot be decoded.
        if (!fits) keepWhole()
    }

    private fun handOver() {
        val complete = group ?: return
        group = null
        if (complete.pictures.isEmpty()) return
        if (complete.pictures.size > 1) {
            val around = complete.keyMs - PictureQueue.SIGN_BEHIND_KEY_MS..complete.keyMs + CUT_BEHIND_KEY_MS
            complete.isAtCut = isEarly || hasCutIn(around)
            // The key picture shows the sign, unless the preview began right before or behind it.
            if (!complete.isAtCut && !complete.isClose) complete.keepOnlyKeyPicture()
        }
        synchronized(queue) {
            if (isBroken) return
            queue.add(complete)
            if (worker == null) worker = Thread(::work, "PictureWatch").also { it.start() }
        }
    }

    private fun keepWhole() {
        val complete = whole ?: return
        whole = null
        synchronized(queue) {
            if (!isBroken && complete.pictures.size > 1) queue.keep(complete)
        }
    }

    /** Ends by itself when there is nothing to do for a while. */
    private fun work() {
        var decoder: PictureDecoder? = null
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            var idleSinceMs = SystemClock.elapsedRealtime()
            var decoded = 0
            var tookMs = 0L
            while (true) {
                val next = if (isWanted && mayDecode()) queue.next(closely, searched, atSigns, beginsAtMs) else null
                if (next == null) {
                    if (!isWanted) queue.clear()
                    if (SystemClock.elapsedRealtime() - idleSinceMs > IDLE_MS) {
                        synchronized(queue) {
                            if (queue.isEmpty) {
                                worker = null
                                return
                            }
                        }
                    }
                    Thread.sleep(LOOK_EVERY_MS)
                    continue
                }
                val group = next.group
                if (decoder?.format !== group.format) {
                    decoder?.release()
                    decoder = PictureDecoder(group.format)
                }
                val startedMs = SystemClock.elapsedRealtime()
                val pictures = next.pictures
                val inTurn = LooksInTurn(group.looks, lastMs = pictures.maxOf { it.timeMs })
                decoder.decode(group.setUp, pictures) { inTurn.add(it) }
                inTurn.finish()
                queue.onDone(next)
                val spentMs = SystemClock.elapsedRealtime() - startedMs
                decoded += pictures.size
                tookMs += spentMs
                if (decoded >= NOTE_EVERY) {
                    note("looks: $decoded pictures in $tookMs ms, ${looks.count} so far")
                    decoded = 0
                    tookMs = 0
                }
                // Leaves most of the processor to everything else.
                Thread.sleep((spentMs * REST).toLong().coerceAtMost(LONGEST_REST_MS))
                idleSinceMs = SystemClock.elapsedRealtime()
            }
        } catch (error: Throwable) {
            synchronized(queue) {
                // The TV can have been busy with something else.
                isBroken = ++failures >= MOST_FAILURES
                note("looks: ${if (isBroken) "given up" else "starting over"}, ${error.javaClass.simpleName} ${error.message}")
                queue.clear()
                worker = null
            }
        } finally {
            decoder?.release()
        }
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
        const val SHORTEST_GROUP_MS = 2_500L
        const val LONGEST_GROUP_MS = 12_000L
        const val REORDERED_MS = 1_000L

        /** The sign is gone two seconds after the first picture, and the sizes show a cut up to 0.13 seconds late. */
        const val CUT_BEHIND_KEY_MS = 250L
        const val MOST_FAILURES = 3
        const val MAX_GROUP_BYTES = 12 * 1024 * 1024
        const val MAX_WAITING_BYTES = 32 * 1024 * 1024

        /** Those are kept all the time, so it has to be little where there is little. */
        const val KEPT_SHARE_OF_MEMORY = 16
        const val LOOK_EVERY_MS = 100L
        const val IDLE_MS = 30_000L
        const val NOTE_EVERY = 100
        const val REST = 0.25f
        const val LONGEST_REST_MS = 500L
    }
}
