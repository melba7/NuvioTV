package com.nuvio.tv.core.seek

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SeekPictureStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val path get() = File(folder.root, "video/1.pictures")

    private fun picture(number: Int, bytes: Int = 200) = ByteArray(bytes) { (number + it).toByte() }

    private fun open() = checkNotNull(SeekPictureStore.open(path))

    @Test
    fun `pictures are there again when the video is opened another time`() {
        open().use { store ->
            assertTrue(store.add(20_000, picture(2)))
            assertTrue(store.add(0, picture(0, 3_000)))
            assertTrue(store.add(10_000, picture(1)))
            assertArrayEquals(picture(0, 3_000), store.read(0))
        }
        open().use { store ->
            assertEquals(3, store.size)
            assertArrayEquals(picture(2), store.read(20_000))
            assertArrayEquals(picture(0, 3_000), store.read(0))
            assertTrue(store.add(30_000, picture(3)))
        }
        open().use { assertArrayEquals(picture(3), it.read(30_000)) }
    }

    @Test
    fun `the closest one is found within a distance`() {
        open().use { store ->
            for (timeMs in listOf(10_000L, 20_000L, 40_000L)) store.add(timeMs, picture(1))
            assertEquals(10_000L, store.nearest(0, 10_000))
            assertNull(store.nearest(0, 9_999))
            assertEquals(10_000L, store.nearest(15_000, 30_000))
            assertEquals(20_000L, store.nearest(15_001, 30_000))
            assertEquals(40_000L, store.nearest(900_000, 1_000_000))
        }
    }

    @Test
    fun `one that was not written to its end is not taken for a picture`() {
        open().use { store ->
            store.add(0, picture(0))
            store.add(10_000, picture(1))
        }
        RandomAccessFile(path, "rw").use { it.setLength(it.length() - 5) }
        open().use { store ->
            assertEquals(1, store.size)
            assertTrue(store.add(20_000, picture(2)))
        }
        open().use { store ->
            assertEquals(2, store.size)
            assertNull(store.read(10_000))
            assertArrayEquals(picture(2), store.read(20_000))
        }
    }

    @Test
    fun `a file of another kind is begun anew`() {
        checkNotNull(path.parentFile).mkdirs()
        path.writeBytes(picture(9, 500))
        open().use { store ->
            assertEquals(0, store.size)
            store.add(0, picture(0))
        }
        open().use { assertEquals(1, it.size) }
    }

    @Test
    fun `nothing is added beyond the largest size or after it is closed`() {
        val store = open()
        val large = ByteArray(10 * 1024 * 1024) { 1 }
        val added = (0L until 6L).count { store.add(it * 10_000, large) }
        assertEquals(4, added)
        store.close()
        assertFalse(store.add(90_000, picture(1)))
        assertNull(store.read(0))
    }

    @Test
    fun `the shelf knows a video by its mark and by its name`() {
        val shelf = SeekPictureShelf(folder.root)
        val mark = -1234567890123L
        assertNull(shelf.markOf("a name"))
        shelf.rememberName("a name", mark)
        assertNull("there are no pictures yet", shelf.markOf("a name"))
        checkNotNull(shelf.open(mark)).use { it.add(0, picture(0)) }
        assertEquals(mark, shelf.markOf("a name"))
        assertNull(shelf.markOf("another name"))
        checkNotNull(shelf.open(mark)).use { assertEquals(1, it.size) }
        checkNotNull(shelf.open(mark + 1)).use { assertEquals(0, it.size) }
        shelf.rememberName("a name", mark + 1)
        assertEquals(mark + 1, shelf.markOf("a name"))
    }

    @Test
    fun `the videos watched longest ago make room`() {
        val shelf = SeekPictureShelf(folder.root, mostBytes = SeekPictureStore.MOST_BYTES + 5_000)
        for (mark in 1L..4L) {
            checkNotNull(shelf.open(mark)).use { it.add(0, picture(0, 2_000)) }
            File(folder.root, "$mark.pictures").setLastModified(mark * 100_000)
        }
        checkNotNull(shelf.open(9L)).close()
        assertEquals(listOf("3.pictures", "4.pictures", "9.pictures"), folder.root.list().orEmpty().sorted())
        // The one that is opened stays, however old it is.
        checkNotNull(shelf.open(3L)).use { assertNotNull(it.read(0)) }
    }
}
