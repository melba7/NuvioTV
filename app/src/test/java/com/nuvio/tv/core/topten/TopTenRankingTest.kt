package com.nuvio.tv.core.topten

import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val TODAY = java.time.LocalDate.of(2026, 12, 22)

class TopTenRankingTest {

    @Test
    fun `every service's general Top 10 is recognised`() {
        val expected = mapOf(
            "Netflix Top 10" to "netflix",
            "🌐 HBO Max Top 10" to "hbomax",
            "Max Top 10 Movies" to "hbomax",
            "Apple TV+ Top 10" to "appletv",
            "Disney+ Top 10" to "disney",
            "Paramount+ Top 10 (US)" to "paramount",
            "Peacock Top 10" to "peacock",
            "Prime Video Top 10" to "prime",
            "Amazon Prime Video: Top 10 Series" to "prime",
            "Hulu Top 10" to "hulu",
            "Starz Top 10" to "starz",
            "Discovery+ Top 10" to "discovery",
            "ViX Top 10" to "vix",
            "Tubi Top 10" to "tubi",
            "Pluto TV Top 10" to "pluto",
            "Top 10 on Netflix today" to "netflix"
        )
        assertEquals(expected, expected.mapValues { (name, _) -> TopTenRanking.serviceFor(name)?.id })
    }

    @Test
    fun `other catalogs, special lists and rental stores are left out`() {
        listOf(
            "Netflix", "Trending Movies", "Top 10", "Netflix Top 100", "Netflix Kids Top 10",
            "Fandango at Home Top 10", "Apple TV Store Top 10", "Viki Top 10", "Netflix Hulu Top 10"
        ).forEach { assertNull(it, TopTenRanking.serviceFor(it)) }
    }

    @Test
    fun `a bigger service outranks a smaller one at the same place`() {
        val result = combine("starz" to listOf(show("s")), "peacock" to listOf(show("k")), "netflix" to listOf(show("n")))
        assertEquals(listOf("n", "k", "s"), result.shows.map { it.id })
    }

    @Test
    fun `a small service's first place does not beat a big service's tenth`() {
        val netflix = (1..10).map { show("n$it") }
        val result = combine("starz" to listOf(show("s")), "netflix" to netflix)
        assertEquals(netflix.map { it.id }, result.shows.map { it.id })
    }

    @Test
    fun `being on several services gives no boost, only the strongest list counts`() {
        val both = show("both")
        val result = combine(
            "hbomax" to listOf(show("h"), both),
            "paramount" to listOf(show("p"), both),
            "hulu" to listOf(show("u"), both),
            "disney" to listOf(show("d"), both)
        )
        assertEquals("both", result.shows.last().id)
        assertEquals(5, result.shows.size)

        val scores = TopTenRanking.showScores(
            listOf("hulu", "disney", "peacock").map { ServiceChart(service(it), listOf(both)) }
        )
        val alone = TopTenRanking.showScores(listOf(ServiceChart(service("hulu"), listOf(both))))
        assertEquals(alone, scores)
    }

    @Test
    fun `a mixed list is split by each title's own type`() {
        val result = combine("tubi" to listOf(movie("m1"), show("s1"), movie("m2")))
        assertEquals(listOf("s1"), result.shows.map { it.id })
        assertEquals(listOf("m1", "m2"), result.movies.map { it.id })
    }

    @Test
    fun `at most ten titles, and only the first ten of a list count`() {
        val result = combine("netflix" to (1..15).map { movie("m$it") }, "hulu" to (1..15).map { movie("h$it") })
        assertEquals(10, result.movies.size)
        assertTrue(result.movies.none { it.id in setOf("m11", "h11") })
    }

    @Test
    fun `a huge Netflix number one scores above an ordinary one`() {
        val others = arrayOf("hulu" to listOf(show("Hulu One")), "peacock" to listOf(show("Peacock One")))
        fun place(views: Int) = combine(
            "netflix" to listOf(show("Hit")), *others,
            netflixViews = views("TV (English)\tHit\t$views")
        ).shows.indexOfFirst { it.id == "Hit" }

        assertEquals(0, place(39_700_000))
        assertEquals(1, place(3_500_000))
        assertEquals(2, place(1_000_000))
    }

    @Test
    fun `views never turn Netflix's own US order around, and an unlisted new title keeps its place`() {
        val netflix = listOf(show("Brand New"), show("Small"), show("Big"))
        val views = views("TV (English)\tBig\t20000000", "TV (English)\tSmall\t2000000")
        val result = combine("netflix" to netflix, netflixViews = views)
        assertEquals(netflix.map { it.id }, result.shows.map { it.id })
    }

    @Test
    fun `a title that is huge abroad but low in the US does not lift Netflix's whole list`() {
        val netflix = (1..8).map { movie("Film $it") } + movie("Abroad")
        val result = combine(
            "netflix" to netflix,
            "prime" to listOf(movie("Prime One")),
            netflixViews = views("Films (Non-English)\tAbroad\t22000000")
        )
        assertTrue(result.movies.indexOfFirst { it.id == "Prime One" } <= 2)
    }

    @Test
    fun `Netflix's file is read for the newest week only, seasons added up and titles matched`() {
        val views = checkNotNull(
            views(
                "TV (English)\tThe Hunting Wives\t6600000",
                "TV (English)\tThe Hunting Wives\t6150000",
                "TV (Non-English)\tCafé Tomorrow\t12750000",
                "Films (English)\tDr. Seuss' The Grinch\t22800000",
                older = "TV (English)\tThe Hunting Wives\t90000000"
            )
        )
        assertEquals(1.0, views.sizeOf(show("The Hunting Wives"))!!, 0.001)
        assertEquals(1.0, views.sizeOf(show("Cafe Tomorrow"))!!, 0.001)
        assertEquals(1.0, views.sizeOf(movie("The Grinch"))!!, 0.001)
        assertNull(views.sizeOf(show("The Grinch")))
        assertNull(views.sizeOf(movie("Grinch")))
    }

    @Test
    fun `an outdated or changed Netflix file is not used`() {
        assertNull(views("TV (English)\tHit\t1", today = java.time.LocalDate.of(2027, 2, 1)))
        assertNull(NetflixViews.parse(sequenceOf("<html>"), java.time.LocalDate.of(2026, 12, 22)))
    }

    @Test
    fun `earlier days even out a one-day spike for shows but not for movies`() {
        val yesterday = mapOf("series:steady" to 0.6, "movie:steady" to 0.6)
        val result = TopTenRanking.combine(
            listOf(
                ServiceChart(service("netflix"), listOf(show("spike"), show("steady"))),
                ServiceChart(service("netflix"), listOf(movie("spike"), movie("steady")))
            ),
            history = mapOf(TODAY.minusDays(1) to yesterday),
            today = TODAY
        )
        assertEquals(listOf("steady", "spike"), result.shows.map { it.id })
        assertEquals(listOf("spike", "steady"), result.movies.map { it.id })
    }

    @Test
    fun `days outside the last week do not count`() {
        val scores = mapOf("series:b" to 100.0)
        val result = TopTenRanking.combine(
            listOf(ServiceChart(service("netflix"), listOf(show("a"), show("b")))),
            history = mapOf(TODAY.minusDays(7) to scores, TODAY to scores, TODAY.plusDays(1) to scores),
            today = TODAY
        )
        assertEquals(listOf("a", "b"), result.shows.map { it.id })
    }

    @Test
    fun `Hulu's movies count for less than its shows`() {
        val lists = combine(
            "hulu" to listOf(show("hulu-show"), movie("hulu-movie")),
            "peacock" to listOf(show("peacock-show"), movie("peacock-movie"))
        )
        assertEquals(listOf("hulu-show", "peacock-show"), lists.shows.map { it.id })
        assertEquals(listOf("peacock-movie", "hulu-movie"), lists.movies.map { it.id })
    }

    @Test
    fun `a show with more to watch can pass the one above it, and movies stay as they are`() {
        val day = TODAY.minusDays(1).toEpochDay()
        fun hours(count: Int) = ShowDetails(mapOf(day to count), 60, emptyMap(), weeklyKind = false, documentary = false)
        val result = TopTenRanking.combine(
            listOf(ServiceChart(service("netflix"), listOf(show("short"), show("long"), movie("short"), movie("long")))),
            today = TODAY,
            details = mapOf("short" to hours(3), "long" to hours(100))
        )
        assertEquals(listOf("long", "short"), result.shows.map { it.id })
        assertEquals(listOf("short", "long"), result.movies.map { it.id })
    }

    @Test
    fun `a day's scores hold every listed show and no movies`() {
        val scores = TopTenRanking.showScores(
            listOf(ServiceChart(service("netflix"), (1..10).map { show("n$it") } + movie("m")))
        )
        assertEquals((1..10).map { "series:n$it" }, scores.keys.toList())
    }

    private fun service(id: String) = StreamingServiceSizes.all.single { it.id == id }

    private fun views(
        vararg rows: String,
        older: String = "TV (English)\tOld\t1",
        today: java.time.LocalDate = java.time.LocalDate.of(2026, 12, 22)
    ): NetflixViews? = NetflixViews.parse(
        sequenceOf("week\tcategory\tshow_title\tweekly_views") +
            rows.asSequence().map { "2026-12-20\t$it" } +
            "2026-12-20\tFilms (English)\tSome Film\t1000000" +
            "2026-12-13\t$older",
        today
    )

    private fun combine(
        vararg charts: Pair<String, List<MetaPreview>>,
        netflixViews: NetflixViews? = null
    ) = TopTenRanking.combine(
        charts.map { (id, items) -> ServiceChart(StreamingServiceSizes.all.single { it.id == id }, items) },
        netflixViews
    )

    private fun show(id: String) = item(id, ContentType.SERIES)
    private fun movie(id: String) = item(id, ContentType.MOVIE)
    private fun item(id: String, type: ContentType) = MetaPreview(
        id = id, type = type, name = id, poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null,
        imdbRating = null, genres = emptyList()
    )
}
