package com.nuvio.tv.core.recap

import java.io.ByteArrayOutputStream

/**
 * The same [picture] as a decoder wants it. In a file each piece of it stands behind its length, a number of
 * [lengthBytes] bytes, and a decoder is given a start code in its place.
 */
internal fun withStartCodes(picture: ByteArray, lengthBytes: Int): ByteArray {
    val out = ByteArrayOutputStream(picture.size + 64)
    var at = 0
    while (at + lengthBytes <= picture.size) {
        var length = 0L
        repeat(lengthBytes) { length = length shl 8 or (picture[at++].toLong() and 0xFF) }
        if (length > picture.size - at) break
        out.write(START_CODE)
        out.write(picture, at, length.toInt())
        at += length.toInt()
    }
    return out.toByteArray()
}

private val START_CODE = byteArrayOf(0, 0, 0, 1)
