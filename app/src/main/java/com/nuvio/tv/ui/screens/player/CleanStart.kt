@file:androidx.annotation.OptIn(UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * Has a video decoder go on at a key picture right after one from another place. In some videos the
 * pictures around a key picture still lean on each other, and a decoder that has not been emptied
 * in between would mix them up.
 */
internal object CleanStart {

    /**
     * True when a decoder can go on at a key picture, once it has been [marked][mark]. [picture]
     * holds it from its beginning up to its position.
     */
    fun isPossible(mimeType: String?, picture: ByteBuffer): Boolean = when (mimeType) {
        MimeTypes.VIDEO_H264 -> firstSliceType(picture, { it and 0x1F }, 1..5)?.let { it == H264_IDR } ?: true
        MimeTypes.VIDEO_H265 -> firstSliceType(picture, ::h265Type, 0..31)?.let { it in H265_KEY_PICTURES } ?: true
        MimeTypes.VIDEO_DOLBY_VISION -> firstSliceType(picture, ::h265Type, 0..31)?.let { it in H265_IDR } ?: true
        // Other formats only call it a key picture when nothing leans on what came before it.
        else -> true
    }

    /**
     * Makes the key picture in [picture] the start of something new. HEVC has a kind of key picture
     * that the ones around it still lean on, and another kind for the place where two pieces of
     * video are joined. They are stored alike in all but the name, so giving it that name will do.
     */
    fun mark(mimeType: String?, picture: ByteBuffer) {
        if (mimeType != MimeTypes.VIDEO_H265) return
        val bytes = ByteArray(picture.position())
        picture.duplicate().apply { position(0) }.get(bytes)
        // Every piece of the picture has its kind in the byte behind a start code of 0, 0 and 1.
        var i = 2
        while (i < bytes.size - 1) {
            val byte = bytes[i].toInt()
            if (byte == 0) {
                i++
                continue
            }
            if (byte == 1 && bytes[i - 1].toInt() == 0 && bytes[i - 2].toInt() == 0) {
                val head = bytes[i + 1].toInt() and 0xFF
                if (h265Type(head) == H265_LEANED_ON) picture.put(i + 1, (head and H265_TYPE.inv() or (H265_JOINT shl 1)).toByte())
            }
            i += 3
        }
    }

    private fun h265Type(head: Int): Int = (head and H265_TYPE) shr 1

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
    private const val H265_TYPE = 0x7E
    private val H265_IDR = 19..20

    /** In the order of the standard: three kinds of joint (BLA), two of IDR, and the one leaned on (CRA). */
    private val H265_KEY_PICTURES = 16..21
    private const val H265_JOINT = 16
    private const val H265_LEANED_ON = 21
    private const val LOOK_AT_MOST = 16 * 1024
}
