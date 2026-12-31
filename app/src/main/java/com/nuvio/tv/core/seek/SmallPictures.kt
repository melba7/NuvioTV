package com.nuvio.tv.core.seek

import android.graphics.Bitmap
import android.os.Process
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

/** Makes a little JPEG of a key picture. */
internal interface PictureShrinker {
    /** Null when the picture cannot be decoded. One that the viewer waits for [isAwaited]. */
    suspend fun shrink(coding: PictureCoding, stored: ByteArray, isAwaited: Boolean): ByteArray?

    /** Lets go of the memory it needs for that, until the next one comes. */
    suspend fun rest()
}

/**
 * Does it on the processor, on a thread that everything else goes before. The TV's video chip belongs to the video that
 * is being played.
 */
internal class SmallPictures : PictureShrinker {
    private val thread = Executors.newSingleThreadExecutor { Thread(it, "seek-pictures") }.asCoroutineDispatcher()

    // Only used by that thread.
    private var opened: PictureCoding? = null
    private var decoder = 0L

    override suspend fun shrink(coding: PictureCoding, stored: ByteArray, isAwaited: Boolean): ByteArray? = withContext(thread) {
        Process.setThreadPriority(if (isAwaited) Process.THREAD_PRIORITY_DEFAULT else Process.THREAD_PRIORITY_BACKGROUND)
        if (opened?.isSameAs(coding) != true) {
            letGo()
            decoder = NativePictures.open(coding.decoder, coding.setUp, coding.width, coding.height)
            opened = coding
        }
        if (decoder == 0L) return@withContext null
        val picture = NativePictures.make(decoder, stored, stored.size, MOST_WIDE, MOST_HIGH) ?: return@withContext null
        val bitmap = Bitmap.createBitmap(picture, 2, picture[0], picture[0], picture[1], Bitmap.Config.ARGB_8888)
        try {
            ByteArrayOutputStream(FIRST_BYTES).also { bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, it) }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    override suspend fun rest() = withContext(thread) { letGo() }

    /** What is being made is finished before that. */
    fun close() {
        thread.executor.execute { letGo() }
        thread.close()
    }

    private fun letGo() {
        if (decoder != 0L) NativePictures.close(decoder)
        decoder = 0L
        opened = null
    }

    private companion object {
        /** As many points as they get on a screen of 1080 lines. */
        const val MOST_WIDE = 480
        const val MOST_HIGH = 270
        const val QUALITY = 80
        const val FIRST_BYTES = 32 * 1024
    }
}
