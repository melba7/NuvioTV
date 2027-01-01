package com.nuvio.tv.core.topten

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.time.LocalDate
import kotlin.math.pow

class ShowDetailsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val today = LocalDate.of(2026, 12, 31)

    @Test
    fun `only regular episodes that are out count as hours to watch`() {
        val details = parse(
            "60 min", listOf("Drama"),
            (0..4).map { 0 to today } + (1..24).map { 1 to today.minusDays(400) } + (1..10).map { 1 to today.plusDays(1) }
        )
        assertEquals(2.0.pow(0.2), details.factor(today), 1e-9)
        assertEquals((34 / 12.0).pow(0.2), details.factor(today.plusDays(1)), 1e-9)
    }

    @Test
    fun `of a weekly kind of show only the last year counts`() {
        val episodes = (1..500).map { 1 to today.minusDays(366) } + (1..12).map { 1 to today.minusDays(365) }
        assertEquals(1.0, parse("60 min", listOf("Talk-Show"), episodes).factor(today), 1e-9)
        assertEquals((200 / 12.0).pow(0.2), parse("60 min", listOf("Drama"), episodes).factor(today), 1e-9)
    }

    @Test
    fun `a returning show gains and a documentary loses`() {
        val first = (1..12).map { 1 to today.minusDays(300) }
        assertEquals(0.7, parse("60 min", listOf("Documentary"), first).factor(today), 1e-9)
        val returning = parse("60 min", listOf("Drama"), first.drop(6) + (1..6).map { 2 to today })
        assertEquals(1.2, returning.factor(today), 1e-9)
        assertEquals(0.5.pow(0.2), returning.factor(today.minusDays(1)), 1e-9)
    }

    @Test
    fun `a title that the database does not have as a show counts as a one-off`() {
        val details = ShowDetails.parse("{}".reader())
        assertFalse(details.isKnown)
        assertEquals(0.7, details.factor(today), 1e-9)
    }

    @Test
    fun `missing and odd fields do no harm`() {
        val details = ShowDetails.parse(
            """{"meta":{"id":"tt1","runtime":null,"genres":null,"videos":[null,{"season":1},{"released":"2026"},
                {"season":"1","released":"2026-01-02T05:00:00.000Z","extra":{"a":[1]}}]},"more":1}""".reader()
        )
        assertEquals(mapOf(LocalDate.of(2026, 1, 2).toEpochDay() to 1), details.episodes)
        assertEquals(45, details.episodeMinutes)
        assertTrue(details.isKnown)
    }

    @Test
    fun `answers are kept, and a failed one is asked for again`() = runBlocking {
        val asked = mutableListOf<String>()
        var online = true
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val id = chain.request().url.pathSegments.last().removeSuffix(".json")
            asked += id
            if (!online || id == "tt2") throw IOException("offline")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(json("60 min", listOf("Drama"), listOf(1 to today, 2 to today)).toResponseBody()).build()
        }.build()
        val context = mockk<Context> { every { filesDir } returns folder.root }

        val first = ShowDetailsSource(context, client).load(listOf("tt1", "tt2"))
        assertEquals(setOf("tt1"), first.keys)
        online = false
        val second = ShowDetailsSource(context, client).load(listOf("tt1", "tt2"))
        assertEquals(first, second)
        assertEquals(listOf("tt1", "tt2", "tt2"), asked.sorted())
    }

    private fun parse(runtime: String, genres: List<String>, episodes: List<Pair<Int, LocalDate>>) =
        ShowDetails.parse(json(runtime, genres, episodes).reader())

    private fun json(runtime: String, genres: List<String>, episodes: List<Pair<Int, LocalDate>>) =
        episodes.joinToString(
            ",",
            """{"meta":{"runtime":"$runtime","genres":[${genres.joinToString(",") { "\"$it\"" }}],"id":"tt1","videos":[""",
            "]}}"
        ) { (season, day) -> """{"name":"x","season":$season,"released":"${day}T05:00:00.000Z"}""" }
}
