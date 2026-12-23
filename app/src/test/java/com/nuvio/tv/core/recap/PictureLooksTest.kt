package com.nuvio.tv.core.recap

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureLooksTest {
    @Test
    fun `a look has the brightness and the colour of the fields of a picture`() {
        val width = 1920
        val height = 1080
        // Brighter from left to right and from top to bottom, with a red corner at the bottom right.
        val look = PictureLook.of(
            timeMs = 2_002,
            width = width,
            height = height,
            brightness = plane(width, height, rowStride = 1_984, pixelStride = 1) { x, y -> x * 100 / width + y * 100 / height },
            blue = plane(width / 2, height / 2, rowStride = 1_920, pixelStride = 2) { _, _ -> 120 },
            red = plane(width / 2, height / 2, rowStride = 1_920, pixelStride = 2) { x, y ->
                if (x > width / 4 && y > height / 4) 230 else 130
            },
        )

        assertEquals(PictureLook.FIELDS, look.fields.size)
        val fields = look.fields.map { it.toInt() and 0xFF }
        assertTrue(fields[0] in 0..5)
        assertTrue(fields[PictureLook.COLUMNS - 1] in 95..100)
        assertTrue(fields[PictureLook.BRIGHTNESS_FIELDS - 1] in 190..198)
        val blue = fields.subList(PictureLook.BRIGHTNESS_FIELDS, PictureLook.BRIGHTNESS_FIELDS + PictureLook.COLOUR_FIELDS)
        assertTrue(blue.all { it == 120 })
        val red = fields.drop(PictureLook.BRIGHTNESS_FIELDS + PictureLook.COLOUR_FIELDS)
        assertEquals(130, red.first())
        assertEquals(230, red.last())
    }

    @Test
    fun `looks are kept in the order the pictures are shown`() {
        val looks = PictureLooks()
        for (timeMs in listOf(0L, 125L, 42L, 83L, 125L)) looks.add(PictureLook(timeMs, ByteArray(PictureLook.FIELDS)))

        assertEquals(listOf(42L, 83L), looks.between(42, 125).map { it.timeMs })
        assertEquals(5, looks.count)
        assertTrue(looks.between(100, 50).isEmpty())
    }

    private fun plane(width: Int, height: Int, rowStride: Int, pixelStride: Int, value: (Int, Int) -> Int): PictureLook.Companion.Plane {
        val bytes = ByteBuffer.allocateDirect(rowStride * height)
        for (y in 0 until height) for (x in 0 until width) bytes.put(y * rowStride + x * pixelStride, value(x, y).toByte())
        return PictureLook.Companion.Plane(bytes, rowStride, pixelStride)
    }
}
