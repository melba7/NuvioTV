package com.nuvio.tv.core.topten

import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class SambaHomesTest {
    private val end = LocalDate.of(2026, 12, 30)

    private fun row(title: String, homes: Int, streamed: Int = 100, kind: String = "original", category: String = "drama") =
        """{"title":"$title","households_reached":$homes,"total_watch_time_s":100,"streaming_watch_time_s":$streamed,
            "content_kind":"$kind","ai_category":"$category"}"""

    private fun json(vararg rows: String) = """{"period_end":"$end","data":[${rows.joinToString(",")}]}"""

    @Test
    fun `only shows that are mostly streamed count, by their streaming homes`() {
        val homes = SambaHomes.parse(
            json(
                row("Streamed", 400), row("Partly", 1000, streamed = 80), row("On Channels", 9000, streamed = 50),
                row("Big Game", 9000, kind = "live_sports"), row("Headlines", 9000, category = "news")
            ), end
        )!!.of(listOf("Streamed", "Partly", "On Channels", "Big Game", "Headlines").map(::show))
        assertEquals(mapOf("Streamed" to 400.0, "Partly" to 800.0), homes)
    }

    @Test
    fun `a longer title there is the same show, a longer one here is not`() {
        val homes = SambaHomes.parse(
            json(row("The Long Saga: The Second Age", 5), row("City Police", 7), row("Saga", 8), row("Saga Two", 9)), end
        )!!
        assertEquals(mapOf("The Second Age" to 5.0), homes.of(listOf(show("The Second Age"), show("City Police: Special Unit"))))
        assertEquals(mapOf("Saga" to 8.0, "Saga Two" to 9.0), homes.of(listOf(show("Saga"), show("Saga Two"))))
    }

    @Test
    fun `old, empty and broken lists are left out`() {
        assertNotNull(SambaHomes.parse(json(row("Show", 5)), end.plusDays(5)))
        assertNull(SambaHomes.parse(json(row("Show", 5)), end.plusDays(6)))
        assertNull(SambaHomes.parse(json(), end))
        assertNull(SambaHomes.parse("<html>", end))
        assertNull(SambaHomes.parse("""{"data":[{"title":null}]}""", end))
    }

    @Test
    fun `shows with the most homes lead and the rest keep their order`() {
        val netflix = StreamingServiceSizes.all.single { it.id == "netflix" }
        val charts = listOf(ServiceChart(netflix, listOf("First", "Second", "Third", "Fourth").map(::show)))
        val homes = SambaHomes.parse(json(row("Third", 5), row("Fourth", 9), row("Not On A Chart", 50)), end)
        val names = TopTenRanking.combine(charts, today = end, sambaHomes = homes).shows.map { it.name }
        assertEquals(listOf("Fourth", "Third", "First", "Second"), names)
        assertTrue(TopTenRanking.combine(charts, today = end).shows.first().name == "First")
    }

    private fun show(name: String) = MetaPreview(
        id = name, type = ContentType.SERIES, name = name, poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null, imdbRating = null, genres = emptyList()
    )
}
