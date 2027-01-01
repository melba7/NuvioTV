package com.nuvio.tv.core.topten

import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate

class SambaChartTest {
    private val published = LocalDate.of(2026, 12, 17)
    private val samba = """"samba":[{"published":"2026-12-10","shows":["Older"]},{"published":"2026-12-17","shows":["Fifth"]}]"""
    private val weeks = """"weeks":[{"ending":"2026-12-06","library":[],"movies":[],
        "originals":[{"title":"Something Else","services":["netflix"],"minutes":1000}]}]"""

    @Test
    fun `shows on the newest chart get a clear lead, others keep their score`() {
        val chart = SambaChart.parse("{$samba}", published.plusDays(1))!!
        assertEquals(3.0, chart.factor(show("Fifth")), 0.0)
        assertEquals(1.0, chart.factor(show("Older")), 0.0)
    }

    @Test
    fun `a late chart counts for less and then not at all`() {
        fun lead(days: Long) = SambaChart.parse("{$samba}", published.plusDays(days))?.factor(show("Fifth"))
        assertEquals(3.0, lead(9)!!, 0.0)
        assertEquals(1.5, lead(10)!!, 0.0)
        assertNull(lead(17))
    }

    @Test
    fun `files without a chart or with a broken one are fine`() {
        assertNull(SambaChart.parse("{$weeks}", published))
        assertNull(SambaChart.parse("""{"samba":[{"published":"soon"}]}""", published))
        assertNotNull(NielsenLists.parse("{$weeks}", published))
    }

    @Test
    fun `the chart moves its show up in the row`() {
        val netflix = StreamingServiceSizes.all.single { it.id == "netflix" }
        val charts = listOf(ServiceChart(netflix, listOf("First", "Second", "Third", "Fourth", "Fifth").map(::show)))
        fun place(json: String) = TopTenRanking
            .combine(charts, nielsen = NielsenLists.parse(json, published), today = published)
            .shows.indexOfFirst { it.name == "Fifth" }
        assertEquals(4, place("{$weeks}"))
        assertTrue(place("{$samba,$weeks}") < 2)
    }

    @Test
    fun `the file in the app has a chart`() {
        val json = File("src/main/assets/top_ten_nielsen.json").readText()
        assertNotNull(SambaChart.parse(json, published))
    }

    private fun show(name: String) = MetaPreview(
        id = name, type = ContentType.SERIES, name = name, poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null, imdbRating = null, genres = emptyList()
    )
}
