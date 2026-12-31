@file:androidx.annotation.OptIn(UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import android.graphics.Bitmap
import android.os.Process
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.core.recap.PictureLook.Companion.Plane
import java.io.ByteArrayOutputStream
import java.util.TreeMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

/** The little pictures of one video that are shown while the viewer looks for a place in it, as JPEG files. */
internal class SeekPictureStore(private val mostBytes: Int = MOST_BYTES) {
    class Kept(val timeMs: Long, val jpeg: ByteArray)

    private val pictures = TreeMap<Long, ByteArray>()

    @get:Synchronized
    var bytes = 0
        private set

    @get:Synchronized
    val size: Int get() = pictures.size

    @get:Synchronized
    val isFull: Boolean get() = bytes >= mostBytes

    @Synchronized
    fun add(timeMs: Long, jpeg: ByteArray) {
        if (bytes + jpeg.size > mostBytes) return
        val before = pictures.put(timeMs, jpeg)
        bytes += jpeg.size - (before?.size ?: 0)
    }

    /** The one that is shown closest to [timeMs], if there is one at most [withinMs] away. */
    @Synchronized
    fun nearest(timeMs: Long, withinMs: Long): Kept? =
        listOfNotNull(pictures.floorEntry(timeMs), pictures.ceilingEntry(timeMs))
            .minByOrNull { abs(it.key - timeMs) }
            ?.takeIf { abs(it.key - timeMs) <= withinMs }
            ?.let { Kept(it.key, it.value) }

    private companion object {
        /** A film of three hours takes some 6 MB. */
        const val MOST_BYTES = 12 * 1024 * 1024
    }
}

/** Tells which picture is read next, so that there is soon one for every place, if not a close one. */
internal object SeekPictureOrder {
    /**
     * One of the [keysMs], which are all key pictures of the video in their order, or null when there are enough. Where the
     * viewer looks right now, at [soughtMs], comes first. [isTried] tells of those that could not be read.
     */
    fun next(
        keysMs: List<Long>,
        positionMs: Long,
        soughtMs: Long?,
        store: SeekPictureStore,
        isTried: (Long) -> Boolean,
    ): Long? {
        val lastMs = keysMs.lastOrNull() ?: return null
        fun missingAt(placeMs: Long, stepMs: Long): Long? {
            if (store.nearest(placeMs, stepMs / 2) != null) return null
            return nearestKey(keysMs, placeMs).takeIf { !isTried(it) && store.nearest(it, 0) == null }
        }
        if (soughtMs != null) missingAt(soughtMs, CLOSE_STEP_MS)?.let { return it }
        for (stepMs in STEPS_MS) {
            (0..lastMs step stepMs).sortedBy { abs(it - positionMs) }.firstNotNullOfOrNull { missingAt(it, stepMs) }?.let { return it }
        }
        val close = (positionMs - CLOSE_BEFORE_MS).coerceAtLeast(0)..(positionMs + CLOSE_BEHIND_MS).coerceAtMost(lastMs)
        // Counted from the beginning of the video, so that they stay the same while it plays.
        return (close.first / CLOSE_STEP_MS * CLOSE_STEP_MS..close.last step CLOSE_STEP_MS)
            .sortedBy { abs(it - positionMs) }.firstNotNullOfOrNull { missingAt(it, CLOSE_STEP_MS) }
    }

    private fun nearestKey(keysMs: List<Long>, timeMs: Long): Long {
        val at = keysMs.binarySearch(timeMs)
        if (at >= 0) return keysMs[at]
        val behind = -at - 1
        return listOfNotNull(keysMs.getOrNull(behind - 1), keysMs.getOrNull(behind)).minBy { abs(it - timeMs) }
    }

    /** As far as one press on the remote goes. */
    const val CLOSE_STEP_MS = 10_000L
    private val STEPS_MS = listOf(120_000L, 60_000L, 30_000L)
    private const val CLOSE_BEFORE_MS = 180_000L
    private const val CLOSE_BEHIND_MS = 300_000L
}

/**
 * Takes a key picture every ten seconds out of what the player loads anyway, so that nothing has to be loaded for places
 * close by. They wait in [waiting] until somebody makes them smaller.
 */
internal class SeekPictureTaker(private val store: SeekPictureStore) : PictureTaker {
    class Taken(val timeMs: Long, val format: Format, val setUp: ByteArray, val bytes: ByteArray)

    /** Little, as each of them takes some 200 KB. The oldest one is given up when nobody comes for them. */
    val waiting = Channel<Taken>(MOST_WAITING, BufferOverflow.DROP_OLDEST)

    private var format: Format? = null
    private var setUp = ByteArray(0)
    private var takenMs = Long.MIN_VALUE

    /** False once pictures cannot be decoded here. */
    @Volatile
    var isWanted = true

    override val isTaking: Boolean get() = isWanted && format != null

    override fun onNewVideo() {
        format = null
        takenMs = Long.MIN_VALUE
    }

    override fun onFormat(format: Format) {
        this.format = format.takeIf { PictureDecoder.canDecode(it) } ?: return
        val headers = ByteArrayOutputStream()
        format.initializationData.forEach { headers.write(it) }
        setUp = headers.toByteArray()
    }

    override fun onJump() {
        takenMs = Long.MIN_VALUE
    }

    override fun onPicture(timeMs: Long, isKey: Boolean, data: ByteArray, offset: Int, length: Int) {
        val format = format ?: return
        if (!isKey || takenMs != Long.MIN_VALUE && timeMs - takenMs in 0 until SeekPictureOrder.CLOSE_STEP_MS - SLACK_MS) return
        if (store.isFull || store.nearest(timeMs, SeekPictureOrder.CLOSE_STEP_MS / 2) != null) return
        takenMs = timeMs
        waiting.trySend(Taken(timeMs, format, setUp, data.copyOfRange(offset, offset + length)))
    }

    private companion object {
        const val MOST_WAITING = 12
        const val SLACK_MS = 500L
    }
}

/** Gives every picture to two takers. Each of them gets only what it wants. */
internal class BothTakers(private val first: PictureTaker, private val second: PictureTaker) : PictureTaker {
    override val isTaking: Boolean get() = first.isTaking || second.isTaking

    override fun onNewVideo() {
        first.onNewVideo()
        second.onNewVideo()
    }

    override fun onFormat(format: Format) {
        first.onFormat(format)
        second.onFormat(format)
    }

    override fun onJump() {
        first.onJump()
        second.onJump()
    }

    override fun onPicture(timeMs: Long, isKey: Boolean, data: ByteArray, offset: Int, length: Int) {
        if (first.isTaking) first.onPicture(timeMs, isKey, data, offset, length)
        if (second.isTaking) second.onPicture(timeMs, isKey, data, offset, length)
    }
}

/** Makes little pictures out of key pictures. Only to be used on [SmallPictures.thread]. */
internal class SmallPictures {
    private var decoder: PictureDecoder? = null

    /** Null when the decoder has nothing to show for it. */
    fun make(format: Format, setUp: ByteArray, picture: PictureGroup.Picture): ByteArray? {
        val ready = decoder?.takeIf { it.format.isLike(format) } ?: run {
            release()
            PictureDecoder(format).also { decoder = it }
        }
        var jpeg: ByteArray? = null
        ready.decodeAll(setUp, listOf(picture), { false }) { jpeg = jpegOf(it) }
        return jpeg
    }

    /** A decoder keeps some 20 MB, so nobody holds on to one without a use for it. */
    fun release() {
        decoder?.release()
        decoder = null
    }

    private fun Format.isLike(other: Format) =
        sampleMimeType == other.sampleMimeType && width == other.width && height == other.height

    private fun jpegOf(decoded: DecodedPicture): ByteArray {
        val height = (WIDTH.toLong() * decoded.height / decoded.width).toInt().coerceIn(2, 2 * WIDTH)
        val colours = coloursOf(decoded, WIDTH, height)
        val bitmap = Bitmap.createBitmap(colours, WIDTH, height, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream(24 * 1024)
        bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    companion object {
        const val WIDTH = 400
        private const val QUALITY = 78

        /** One for all of them, behind everything else that the TV has to do. It ends when there is nothing to do. */
        val thread = ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue()) { work ->
            Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                } catch (_: Exception) {
                    // It is only slower to get out of the way then.
                }
                work.run()
            }, "SmallPictures")
        }.apply { allowCoreThreadTimeOut(true) }.asCoroutineDispatcher()

        /** The picture in [width] x [height] points. Each is the average of some that it stands for. */
        fun coloursOf(decoded: DecodedPicture, width: Int, height: Int): IntArray {
            val brightness = shrink(decoded.brightness, decoded.width, decoded.height, width, height)
            val blue = shrink(decoded.blue, decoded.width / 2, decoded.height / 2, width, height)
            val red = shrink(decoded.red, decoded.width / 2, decoded.height / 2, width, height)
            // Small videos are stored with the colours of old TVs, all others with those of new ones.
            val isOld = decoded.height < 600 && decoded.width < 1200
            val redToRed = if (isOld) 1.596f else 1.793f
            val blueToGreen = if (isOld) 0.392f else 0.213f
            val redToGreen = if (isOld) 0.813f else 0.533f
            val blueToBlue = if (isOld) 2.017f else 2.112f
            return IntArray(width * height) { i ->
                val y = 1.164f * (brightness[i] - 16)
                val u = blue[i] - 128
                val v = red[i] - 128
                val r = (y + redToRed * v + 0.5f).toInt().coerceIn(0, 255)
                val g = (y - blueToGreen * u - redToGreen * v + 0.5f).toInt().coerceIn(0, 255)
                val b = (y + blueToBlue * u + 0.5f).toInt().coerceIn(0, 255)
                0xFF shl 24 or (r shl 16) or (g shl 8) or b
            }
        }

        private fun shrink(plane: Plane, width: Int, height: Int, columns: Int, rows: Int): IntArray {
            val out = IntArray(columns * rows)
            val at = IntArray(columns * POINTS) { ((2L * it + 1) * width / (2L * columns * POINTS)).toInt() * plane.pixelStride }
            for (row in 0 until rows) {
                for (point in 0 until POINTS) {
                    val line = ((2L * (row * POINTS + point) + 1) * height / (2L * rows * POINTS)).toInt() * plane.rowStride
                    for (i in at.indices) out[row * columns + i / POINTS] += plane.bytes.get(line + at[i]).toInt() and 0xFF
                }
            }
            for (i in out.indices) out[i] /= POINTS * POINTS
            return out
        }

        private const val POINTS = 2
    }
}
