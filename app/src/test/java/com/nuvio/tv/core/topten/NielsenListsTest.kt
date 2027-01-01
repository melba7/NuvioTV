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

class NielsenListsTest {
    private val ending = LocalDate.of(2026, 12, 6)
    private val json = """{"weeks":[{"ending":"2026-12-06",
        "originals":[{"title":"New Show","services":["netflix"],"minutes":1000}],
        "library":[{"title":"Old Show","services":["hulu","netflix"],"minutes":1000}],
        "movies":[{"title":"Film","services":["peacock"],"minutes":900},
                  {"title":"Other Film","services":["netflix"],"minutes":900}]}]}"""

    @Test
    fun `a library show moves far towards its measured size, a new show only a little`() {
        val lists = NielsenLists.parse(json, ending.plusWeeks(3))!!
        val library = lists.adjust(show("Old Show"), 0.2)
        val original = lists.adjust(show("New Show"), 0.2)
        assertTrue("$library", library in 0.45..0.6)
        assertTrue("$original", original in 0.25..0.3)
        assertEquals(0.2, lists.adjust(show("Not Listed"), 0.2), 0.0)
    }

    @Test
    fun `the numbers count for less as they get older, and then not at all`() {
        val fresh = NielsenLists.parse(json, ending.plusWeeks(1))!!.adjust(show("Old Show"), 0.2)
        val old = NielsenLists.parse(json, ending.plusWeeks(9))!!.adjust(show("Old Show"), 0.2)
        assertTrue(fresh > old && old > 0.2)
        assertNull(NielsenLists.parse(json, ending.plusDays(71)))
    }

    @Test
    fun `a service counts more for the kind of title it is watched for`() {
        val lists = NielsenLists.parse(json, ending.plusWeeks(3))!!
        fun factor(id: String, kind: NielsenLists.Kind): Double {
            val service = StreamingServiceSizes.all.single { it.id == id }
            return lists.serviceFactor(service, TopTenRanking.weight(service), kind)
        }
        assertTrue(factor("peacock", NielsenLists.Kind.MOVIES) > 1)
        assertTrue(factor("peacock", NielsenLists.Kind.SHOWS) < 1)
        assertEquals(1.0, factor("netflix", NielsenLists.Kind.MOVIES), 0.001)
        // Nielsen says nothing about it here.
        assertEquals(1.0, factor("starz", NielsenLists.Kind.SHOWS), 0.0)
    }

    @Test
    fun `a show Nielsen left out while it was in a daily list moves down`() {
        val today = ending.plusWeeks(2)
        val lists = NielsenLists.parse(json, today)!!
        val monday = ending.minusDays(6)
        fun adjusted(day: LocalDate, then: Double, now: Double = 0.6, title: String = "Not Listed") =
            lists.adjust(show(title), now, now, mapOf(day to then))
        assertTrue(adjusted(monday, 0.6) < 0.5)
        // It only started at the end of that week, or was not in a list at all.
        assertEquals(0.6, adjusted(ending, 0.6), 0.0)
        assertEquals(0.6, adjusted(monday.minusDays(1), 0.6), 0.0)
        // Much bigger now than it was then, as with a new season.
        assertEquals(0.6, adjusted(monday, 0.3), 0.0)
        // Never up, and nothing changes for a show that Nielsen does list.
        assertEquals(0.05, adjusted(monday, 0.05, now = 0.05), 0.0)
        assertEquals(lists.adjust(show("New Show"), 0.6), adjusted(monday, 0.6, title = "New Show"), 0.0)
    }

    @Test
    fun `the file's daily places stand in for days the device has not seen`() {
        val today = ending.plusWeeks(2)
        val daily = """"daily":[{"title":"Left Out","service":"netflix","place":1}],"originals""""
        val lists = NielsenLists.parse(json.replace("\"originals\"", daily), today)!!
        assertTrue(lists.adjust(show("Left Out"), 0.8) < 0.6)
        assertEquals(0.8, lists.adjust(show("Not Listed"), 0.8), 0.0)
        // What the device saw itself comes first: far lower then than now.
        assertEquals(0.8, lists.adjust(show("Left Out"), 0.8, 0.8, mapOf(ending.minusDays(6) to 0.2)), 0.0)
    }

    @Test
    fun `a show that Nielsen listed months ago moves a little towards that`() {
        val earlier = """{"title":"Returning Show","minutes":2000,"ending":"2026-01-01"},
            {"title":"New Show","minutes":9000,"ending":"2026-01-01"}"""
        val lists = NielsenLists.parse(json.dropLast(1) + ""","earlier":[$earlier]}""", ending.plusWeeks(3))!!
        assertTrue(lists.recall(show("Returning Show"), 0.2) in 0.28..0.4)
        // The weeks in the file say more.
        assertEquals(0.2, lists.recall(show("New Show"), 0.2), 0.0)
        assertEquals(0.2, lists.recall(show("Not Listed"), 0.2), 0.0)
        // A file from before there was such a list.
        assertEquals(0.2, NielsenLists.parse(json, ending)!!.recall(show("Returning Show"), 0.2), 0.0)
    }

    @Test
    fun `short titles must match exactly, long ones may be part of a longer title`() {
        val lists = NielsenLists.parse(
            json.replace("Old Show", "The Rings of Power").replace("New Show", "The Body"), ending.plusWeeks(3)
        )!!
        assertTrue(lists.adjust(show("The Lord of the Rings: The Rings of Power"), 0.2) > 0.2)
        assertEquals(0.2, lists.adjust(show("The Body in the Basement"), 0.2), 0.0)
    }

    @Test
    fun `anything else than such a file is ignored`() {
        listOf("", "<html>", "[]", "{}", """{"weeks":[{}]}""").forEach { assertNull(it, NielsenLists.parse(it, ending)) }
    }

    @Test
    fun `the lists in the app are complete and name known services`() {
        val file = listOf("src/main/assets", "app/src/main/assets").map { File(it, "top_ten_nielsen.json") }.first { it.exists() }
        val weeks = com.google.gson.JsonParser.parseString(file.readText()).asJsonObject.getAsJsonArray("weeks")
        val known = StreamingServiceSizes.all.map { it.id }.toSet()
        weeks.map { it.asJsonObject }.forEach { week ->
            listOf("originals", "library", "movies").forEach { list ->
                val entries = week.getAsJsonArray(list).map { it.asJsonObject }
                assertEquals(10, entries.size)
                entries.forEach { entry ->
                    assertTrue(entry["minutes"].asDouble > 0)
                    assertTrue(entry.toString(), entry.getAsJsonArray("services").all { it.asString in known })
                }
            }
            val daily = week.getAsJsonArray("daily").map { it.asJsonObject }
            assertTrue(daily.size >= known.size)
            daily.forEach { assertTrue(it.toString(), it["service"].asString in known && it["place"].asInt in 1..3) }
        }
        val newest = LocalDate.parse(weeks.first().asJsonObject["ending"].asString)
        assertNotNull(NielsenLists.parse(file.readText(), newest.plusWeeks(3)))
    }

    private fun show(name: String) = MetaPreview(
        id = name, type = ContentType.SERIES, name = name, poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null, imdbRating = null, genres = emptyList()
    )
}
