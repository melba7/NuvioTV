@file:androidx.annotation.OptIn(UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * Tells whether a video decoder can go on at a key picture right after one from another place. In
 * some videos the pictures around a key picture still lean on each other, and a decoder that has
 * not been emptied in between would mix them up.
 */
internal object CleanStart {

    /** [picture] holds a key picture from its beginning up to its position. */
    fun isCleanStart(mimeType: String?, picture: ByteBuffer): Boolean = when (mimeType) {
        MimeTypes.VIDEO_H264 -> firstSliceType(picture, { it and 0x1F }, 1..5)?.let { it == H264_IDR } ?: true
        MimeTypes.VIDEO_H265, MimeTypes.VIDEO_DOLBY_VISION ->
            firstSliceType(picture, { (it shr 1) and 0x3F }, 0..31)?.let { it in H265_CLEAN } ?: true
        // Other formats only call it a key picture when nothing leans on what came before it.
        else -> true
    }

    /** The type of the first piece of picture, after the headers that can come before it. */
    private fun firstSliceType(picture: ByteBuffer, typeOf: (Int) -> Int, slices: IntRange): Int? {
        val until = minOf(picture.position(), LOOK_AT_MOST)
        var zeros = 0
        for (i in 0 until until - 1) {
            val byte = picture.get(i).toInt() and 0xFF
            if (byte == 1 && zeros >= 2) {
                val type = typeOf(picture.get(i + 1).toInt() and 0xFF)
                if (type in slices) return type
            }
            zeros = if (byte == 0) zeros + 1 else 0
        }
        return null
    }

    private const val H264_IDR = 5

    /** The two kinds of IDR picture. */
    private val H265_CLEAN = 19..20
    private const val LOOK_AT_MOST = 16 * 1024
}
