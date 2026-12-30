package com.nuvio.tv.core.recap

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpeningPicturesTest {
    /** A key picture every two seconds, none of which shows a title card. */
    private val file = RecapTestVideo.build(
        pictures = List(24 * 260) { RecapTestVideo.Picture(it * 1_001L / 24, if (it % 48 == 0) 900 else 60, isKey = it % 48 == 0) },
    )
    private val film = LookFilm().apply { scene(untilMs = 260_000, place = 1) }

    /** Which key pictures are looked at first, in full seconds. The four that are read together are in the order of the file. */
    private fun lookedAt(talk: OpeningTalk, most: Int = OpeningPictures.LIKELIEST): List<Long> = runBlocking {
        val lookedAt = ArrayList<Long>()
        val source = ByteRangeSource { start, length -> file.copyOfRange(start.toInt(), minOf(file.size.toLong(), start + length).toInt()) }
        val reader = MatroskaSubtitleTextReader(source)
        assertTrue(reader.open())
        val request = RecapSkipEngine.Request("tt0000001", 1, 5, source, looksOf = { _, keys ->
            lookedAt += keys.keys
            film.looks(keys.keys.min()..keys.keys.max()).filter { it.timeMs in keys }
        })

        assertNull(OpeningPictures(request, reader, RecapLength(emptyList(), OpeningHabits.MEASURED)) { talk }.findEnd(most))
        lookedAt.map { it / 1_000 }
    }

    @Test
    fun `as long as only the pauses are known, the likeliest ones are all seen before any is seen in full`() {
        val pauses = arrayOf(60..66, 110..120, 180..188)

        assertEquals(listOf(110L, 114L, 118L, 122L, 60L, 180L, 184L, 188L), lookedAt(talk(*pauses)))
        // After that, what was left out of them follows.
        assertEquals(listOf(64L, 68L, 112L, 116L, 120L, 182L, 186L, 190L), lookedAt(talk(*pauses), most = 16).drop(8))
    }

    @Test
    fun `where the words end the recap is seen in full before anything else`() {
        val talk = talk(60..66, 110..120, 180..188, lastWordOfRecapMs = 59_500)

        assertEquals(listOf(60L, 62L, 64L, 66L, 68L, 110L, 114L, 118L), lookedAt(talk))
    }

    @Test
    fun `without any words the search begins where recaps usually end`() {
        val first = lookedAt(OpeningTalk(emptyList())).first()

        assertTrue("$first s", first in 100L..130L)
    }
}
