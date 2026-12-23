@file:androidx.annotation.OptIn(UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.core.recap.PictureLook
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
 * it takes a few more where a new shot starts shortly before. See [PictureQueue] for the order.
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

    /** Where no sign of a preview may be missed, in milliseconds. */
    @Volatile
    var forSigns: List<LongRange> = emptyList()

    /** Tells whether a new shot can start between two times, as far as has been loaded. */
    @Volatile
    var hasCutIn: (LongRange) -> Boolean = { true }

    /** True while there is somebody who wants to know. Nothing is copied otherwise. */
    @Volatile
    var isWanted = false

    /** Decoding waits until this is so, as the start of the video comes first. */
    @Volatile
    var mayDecode: () -> Boolean = { false }

    private val queue = PictureQueue(MAX_WAITING_BYTES)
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
    private var group: PictureGroup? = null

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
        this.format = format.takeIf { isSupported(it) }
        isPossible = this.format != null
        use = PictureUse(isHevc = format.sampleMimeType == MimeTypes.VIDEO_H265)
        val headers = ByteArrayOutputStream()
        format.initializationData.forEach { headers.write(it) }
        setUp = headers.toByteArray()
    }

    override fun onJump() {
        group = null
        keyMs = NONE
        // What waits is of a place that the viewer has left, and there can be a preview close to the new one.
        queue.clear()
    }

    override val isTaking: Boolean get() = isWanted && format != null && !isBroken

    override fun onPicture(timeMs: Long, isKey: Boolean, data: ByteArray, offset: Int, length: Int) {
        val format = format ?: return
        if (isKey) {
            handOver()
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
            group = PictureGroup(format, setUp, looks, isClose = closeUntilMs != null, isShort)
        }
        val group = group ?: return
        if (!isKey && !use.isNeededByOthers(data, offset, length)) return
        val fits = group.bytes + length <= MAX_GROUP_BYTES
        if (fits) group.add(PictureGroup.Picture(timeMs, data.copyOfRange(offset, offset + length)))
        if (!fits || timeMs > takeUntilMs) handOver()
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

    /** Ends by itself when there is nothing to do for a while. */
    private fun work() {
        var decoder: PictureDecoder? = null
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            var idleSinceMs = SystemClock.elapsedRealtime()
            var decoded = 0
            var tookMs = 0L
            while (true) {
                val next = if (isWanted && mayDecode()) queue.next(closely) else null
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
                decoder.decode(group.setUp, pictures) { group.looks.add(it) }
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

    private fun isSupported(format: Format): Boolean =
        (format.sampleMimeType == MimeTypes.VIDEO_H264 || format.sampleMimeType == MimeTypes.VIDEO_H265) &&
            format.width in 1..MAX_WIDTH && format.height in 1..MAX_HEIGHT && format.initializationData.isNotEmpty()

    private companion object {
        const val NONE = Long.MIN_VALUE
        const val MAX_WIDTH = 1920
        const val MAX_HEIGHT = 1088
        const val SHORTEST_GROUP_MS = 2_500L
        const val LONGEST_GROUP_MS = 12_000L
        const val REORDERED_MS = 1_000L

        /** The sign is gone two seconds after the first picture, and the sizes show a cut up to 0.13 seconds late. */
        const val CUT_BEHIND_KEY_MS = 250L
        const val MOST_FAILURES = 3
        const val MAX_GROUP_BYTES = 12 * 1024 * 1024
        const val MAX_WAITING_BYTES = 32 * 1024 * 1024
        const val LOOK_EVERY_MS = 100L
        const val IDLE_MS = 30_000L
        const val NOTE_EVERY = 100
        const val REST = 0.25f
        const val LONGEST_REST_MS = 500L
    }
}

/** Decodes a few pictures on the processor. */
private class PictureDecoder(val format: Format) {
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()

    init {
        val mimeType = checkNotNull(format.sampleMimeType)
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { it.isSoftwareDecoder(mimeType) }?.name
            ?: throw IllegalStateException("no decoder for $mimeType")
        codec = MediaCodec.createByCodecName(name)
        try {
            val setUp = MediaFormat.createVideoFormat(mimeType, format.width, format.height)
            setUp.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setUp.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_PICTURE_BYTES)
            // Not in a hurry.
            setUp.setInteger(MediaFormat.KEY_PRIORITY, 1)
            codec.configure(setUp, null, null, 0)
            codec.start()
        } catch (error: Exception) {
            codec.release()
            throw error
        }
    }

    private fun MediaCodecInfo.isSoftwareDecoder(mimeType: String): Boolean {
        val isSoftware = if (Build.VERSION.SDK_INT >= 29) isSoftwareOnly && !isAlias else {
            name.startsWith("OMX.google.") || name.startsWith("c2.android.")
        }
        return !isEncoder && isSoftware && supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
    }

    /** Hands on what the [pictures] look like. The first of them can be decoded without others. */
    fun decode(setUp: ByteArray, pictures: List<PictureGroup.Picture>, onLook: (PictureLook) -> Unit) {
        val untilMs = SystemClock.elapsedRealtime() + PATIENCE_MS + pictures.size * PATIENCE_PER_PICTURE_MS
        var given = 0
        while (true) {
            check(SystemClock.elapsedRealtime() < untilMs) { "too slow" }
            while (given < pictures.size) {
                val index = codec.dequeueInputBuffer(0)
                if (index < 0) break
                val picture = pictures[given]
                val buffer = checkNotNull(codec.getInputBuffer(index))
                buffer.clear()
                if (given == 0) buffer.put(setUp)
                buffer.put(picture.bytes)
                given++
                val flags = if (given == pictures.size) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                codec.queueInputBuffer(index, 0, buffer.position(), picture.timeMs * 1_000L, flags)
            }
            val index = codec.dequeueOutputBuffer(info, WAIT_US)
            if (index < 0) continue
            if (info.size > 0) {
                val look = lookAt(info.presentationTimeUs / 1_000L, checkNotNull(codec.getOutputImage(index)) { "no image" })
                // One that is shown before the first may need pictures that are not here.
                if (look.timeMs >= pictures[0].timeMs) onLook(look)
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        // Ready for others, which do not have to follow these.
        codec.flush()
    }

    private fun lookAt(timeMs: Long, image: Image): PictureLook {
        // Anything else has more than one byte for every point.
        check(image.format == ImageFormat.YUV_420_888) { "format ${image.format}" }
        val planes = image.planes.map { PictureLook.Companion.Plane(it.buffer, it.rowStride, it.pixelStride) }
        val shown = image.cropRect
        return PictureLook.of(timeMs, shown.width(), shown.height(), planes[0], planes[1], planes[2])
    }

    fun release() {
        try {
            codec.stop()
        } catch (_: Exception) {
            // It is let go of in any case.
        }
        codec.release()
    }

    private companion object {
        const val MAX_PICTURE_BYTES = 3 * 1024 * 1024
        const val WAIT_US = 10_000L
        const val PATIENCE_MS = 4_000L
        const val PATIENCE_PER_PICTURE_MS = 250L
    }
}
