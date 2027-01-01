package com.nuvio.tv.core.topten

import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WikipediaReadersTest {
    private val unlisted = readers("Main_Page" to 1_000_000).factor(item("Quiet Show"))

    @Test
    fun `more readers raise a title, a title that is not listed goes down`() {
        val readers = readers("Big_Show" to 40_000, "Usual_Show" to 10_000)
        assertTrue(readers.factor(item("Big Show")) > 1.3)
        assertEquals(1.0, readers.factor(item("Usual Show")), 0.0001)
        assertTrue(unlisted < 0.7)
    }

    @Test
    fun `a page counts only for its own kind and year`() {
        val readers = readers("Echo_(2026_film)" to 40_000, "Echo_(singer)" to 90_000)
        assertTrue(readers.factor(item("Echo", ContentType.MOVIE, "2026")) > 1.3)
        val unlistedMovie = readers.factor(item("Not Read About", ContentType.MOVIE))
        assertEquals(unlistedMovie, readers.factor(item("Echo", ContentType.MOVIE, "1995")), 0.0)
        // Reading says more about shows than about movies.
        assertTrue(unlisted < unlistedMovie && unlistedMovie < 1)
        assertEquals(unlisted, readers.factor(item("Echo", ContentType.SERIES, "2026")), 0.0)
    }

    @Test
    fun `a one-word page about something else is left out when the show has its own`() {
        val readers = readers("Harbor" to 90_000, "Harbor_(TV_series)" to 10_000)
        assertEquals(1.0, readers.factor(item("Harbor")), 0.0001)
    }

    @Test
    fun `season pages belong to the show`() {
        val readers = readers("Some_Show_season_2" to 6_000, "Some_Show" to 4_000)
        assertEquals(1.0, readers.factor(item("Some Show")), 0.0001)
    }

    @Test
    fun `other languages and other files are ignored`() {
        val french = """{"items":[{"articles":[{"article":"Big_Show","project":"fr.wikipedia","views_ceil":9}]}]}"""
        listOf("", "<html>", "{}", """{"items":[]}""", french).forEach { assertNull(it, WikipediaReaders.parse(it)) }
    }

    @Test
    fun `readers settle a close call between titles but not a clear one`() {
        val netflix = StreamingServiceSizes.all.single { it.id == "netflix" }
        val chart = ServiceChart(netflix, (1..10).map { item("Show Number $it") })
        val ranked = TopTenRanking.combine(
            listOf(chart),
            readers = readers("Show_Number_2" to 20_000, "Show_Number_10" to 20_000)
        ).shows.map { it.name }
        assertEquals("Show Number 2", ranked.first())
        assertTrue(ranked.indexOf("Show Number 10") > ranked.indexOf("Show Number 1"))
    }

    private fun readers(vararg pages: Pair<String, Int>): WikipediaReaders {
        val articles = pages.joinToString(",") { (page, views) ->
            """{"article":"$page","project":"en.wikipedia","views_ceil":$views}"""
        }
        return WikipediaReaders.parse("""{"items":[{"articles":[$articles]}]}""")!!
    }

    private fun item(name: String, type: ContentType = ContentType.SERIES, year: String? = null) = MetaPreview(
        id = name, type = type, name = name, poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = year,
        imdbRating = null, genres = emptyList()
    )
}
