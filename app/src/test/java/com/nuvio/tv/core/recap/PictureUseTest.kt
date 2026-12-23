package com.nuvio.tv.core.recap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureUseTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    /** Pieces with these heads, each behind a start code and followed by some of its content. */
    private fun picture(vararg heads: List<Int>) = heads.fold(ByteArray(0)) { all, head ->
        all + bytes(0, 0, 0, 1) + bytes(*head.toIntArray()) + bytes(0x9A, 0x24, 0x6C, 0x41)
    }

    private fun PictureUse.takes(data: ByteArray): Boolean {
        val shifted = ByteArray(7) + data + ByteArray(5)
        return isNeededByOthers(shifted, 7, data.size)
    }

    @Test
    fun `tells which H264 pictures others are made from`() {
        val use = PictureUse(isHevc = false)
        assertTrue("a key picture behind its settings", use.takes(picture(listOf(0x67), listOf(0x68), listOf(0x65))))
        assertTrue("P", use.takes(picture(listOf(0x41))))
        assertTrue("B that others use", use.takes(picture(listOf(0x09), listOf(0x21))))
        assertFalse("B that none uses", use.takes(picture(listOf(0x01))))
        assertFalse("with a note in front of it", use.takes(picture(listOf(0x06), listOf(0x01))))
    }

    @Test
    fun `tells which HEVC pictures others are made from`() {
        fun head(type: Int, layer: Int = 0) = listOf(type shl 1, layer + 1)
        val use = PictureUse(isHevc = true)
        assertTrue("a key picture behind its settings", use.takes(picture(head(32), head(33), head(34), head(19))))
        assertTrue(use.takes(picture(head(1))))
        assertFalse(use.takes(picture(head(0))))
        assertFalse(use.takes(picture(head(39), head(8))))
        // With several layers only the highest one can be left out.
        assertFalse(use.takes(picture(head(0, layer = 2))))
        assertTrue(use.takes(picture(head(0, layer = 1))))
        assertFalse(use.takes(picture(head(0, layer = 2))))
    }

    @Test
    fun `what cannot be told is taken`() {
        assertTrue(PictureUse(isHevc = false).takes(bytes(1, 2, 3, 4, 5, 6)))
        assertEquals(true, PictureUse(isHevc = true).isNeededByOthers(ByteArray(0), 0, 0))
    }
}
