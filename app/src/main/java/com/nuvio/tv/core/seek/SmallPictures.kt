package com.nuvio.tv.core.seek

import android.graphics.Bitmap
import android.os.Process
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

/** Makes a little JPEG of a key picture. */
internal interface PictureShrinker {
    /** Null when the picture cannot be decoded. */
    suspend fun shrink(coding: PictureCoding, stored: ByteArray, need: PictureNeed): ByteArray?

    /** To be told when the viewer waits for the next one, so that the one before it gets done. */
    fun hurry()

    /** Lets go of the memory it needs for that, until the next one comes. */
    suspend fun rest()
}

/**
 * Does it on the processor, on a thread that everything else goes before. The TV's video chip belongs to the video that
 * is being played.
 */
internal class SmallPictures : PictureShrinker {
    private val thread = Executors.newSingleThreadExecutor { Thread(it, "seek-pictures") }.asCoroutineDispatcher()

    @Volatile
    private var threadId = 0

    // Only used by that thread.
    private var opened: PictureCoding? = null
    private var decoder = 0L
    private var threads = 0

    override suspend fun shrink(coding: PictureCoding, stored: ByteArray, need: PictureNeed): ByteArray? = withContext(thread) {
        threadId = Process.myTid()
        Process.setThreadPriority(
            when (need) {
                PictureNeed.SOUGHT -> Process.THREAD_PRIORITY_DEFAULT
                PictureNeed.NEAR -> PRIORITY_NEAR
                // Android gives all that have this one together only a small part of the processor. Right after a video is
                // opened there are many of them, and a picture took more than a second on a TV that needs a tenth of one.
                else -> Process.THREAD_PRIORITY_BACKGROUND
            }
        )
        // One is enough for what nobody waits for. They keep the priority that they begin with, so they are begun anew.
        val wanted = if (need.isUrgent) URGENT_THREADS else 1
        if (opened?.isSameAs(coding) != true || threads != wanted) {
            letGo()
            decoder = NativePictures.open(coding.decoder, coding.setUp, coding.width, coding.height, wanted)
            opened = coding
            threads = wanted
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

    override fun hurry() {
        try {
            if (threadId != 0) Process.setThreadPriority(threadId, Process.THREAD_PRIORITY_DEFAULT)
        } catch (_: RuntimeException) {
            // It has come to its end already.
        }
    }

    override suspend fun rest() = withContext(thread) { letGo() }

    /** What is being made is finished before that. */
    fun close() {
        thread.executor.execute {
            letGo()
            threadId = 0
        }
        thread.close()
    }

    private fun letGo() {
        if (decoder != 0L) NativePictures.close(decoder)
        decoder = 0L
        opened = null
    }

    private companion object {
        /** Behind all that plays and draws, but not among what works in the background. */
        const val PRIORITY_NEAR = 4 * Process.THREAD_PRIORITY_LESS_FAVORABLE

        /** On a TV with four processor cores, one of 3840 times 2160 points then takes 180 ms and not 480. */
        const val URGENT_THREADS = 3

        /** As many points as they get on a screen of 1080 lines. */
        const val MOST_WIDE = 480
        const val MOST_HIGH = 270
        const val QUALITY = 80
        const val FIRST_BYTES = 32 * 1024
    }
}
