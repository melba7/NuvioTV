package com.nuvio.tv.core.recap

/**
 * Tells which pictures of a video are needed to decode others. Half of them usually are not, so
 * leaving those out halves the work.
 */
class PictureUse(private val isHevc: Boolean) {
    private var highestLayer = 0

    /** For one picture as it is stored, each piece of it behind a start code. */
    fun isNeededByOthers(data: ByteArray, offset: Int, length: Int): Boolean {
        val end = offset + length
        var i = offset
        while (i + 4 < end) {
            if (data[i].toInt() != 0 || data[i + 1].toInt() != 0 || data[i + 2].toInt() != 1) {
                i++
                continue
            }
            val head = data[i + 3].toInt() and 0xFF
            i += 3
            if (!isHevc) {
                // The first piece with something of the picture itself.
                if (head and 0x1F in 1..5) return head and 0x60 != 0
                continue
            }
            val type = head shr 1 and 0x3F
            if (type >= 32) continue
            val layer = data[i + 1].toInt() and 0x07
            if (layer > highestLayer) highestLayer = layer
            // Even numbers are for pictures that no other one of the same layer needs.
            return type >= 16 || type and 1 == 1 || layer < highestLayer
        }
        return true
    }
}
