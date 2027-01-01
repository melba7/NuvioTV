package com.nuvio.tv.core.topten

import android.util.Log
import com.google.gson.JsonParser
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.isSeriesLikeType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.pow

/**
 * How many people in the US read the Wikipedia page of a show or movie on one day.
 *
 * It is the only free, daily number that covers every service. Reading is not watching, so it only
 * nudges the ranking. Checked against Nielsen's lists of sixteen weeks of 2026 it made both lists a
 * little better.
 */
internal class WikipediaReaders private constructor(private val pages: Map<String, List<Page>>) {
    private enum class Kind { SHOW, MOVIE, UNKNOWN }

    private class Page(val kind: Kind, val year: Int?, val readers: Double)

    /** What to multiply a title's score by: 1 for [USUAL_READERS], more for more. */
    fun factor(item: MetaPreview): Double =
        (maxOf(readers(item), UNLISTED_READERS) / USUAL_READERS)
            .pow(if (isSeriesLikeType(item.apiType)) SHOW_SHARE else MOVIE_SHARE)

    private fun readers(item: MetaPreview): Double {
        val key = titleKey(item.name)
        val kind = if (isSeriesLikeType(item.apiType)) Kind.SHOW else Kind.MOVIE
        val year = item.releaseInfo?.let { YEAR.find(it) }?.value?.toInt()
        val candidates = pages[key].orEmpty()
        // "(2026 film)" is another film than one of the same name from 1995.
        val own = candidates
            .filter { it.kind == kind && (it.year == null || year == null || abs(it.year - year) <= 1) }
            .sumOf { it.readers }
        val plain = candidates.filter { it.kind == Kind.UNKNOWN }.sumOf { it.readers }
        // A page called just "Paradise" is about something else when there is a "Paradise (TV series)".
        return if (own > 0 && ' ' !in key) own else own + plain
    }

    companion object {
        private const val SHOW_SHARE = 0.35
        private const val MOVIE_SHARE = 0.25
        private const val USUAL_READERS = 10_000.0

        /** For titles outside the day's 1,000 most read pages, of which the last has about 4,000. */
        private const val UNLISTED_READERS = 1_500.0

        private val YEAR = Regex("\\b(?:19|20)\\d{2}\\b")
        private val SEASON = Regex(" season \\d+$")
        private val LABEL = Regex(" \\(([^()]*)\\)$")
        private val SHOW_LABEL = Regex("\\b(?:TV|web|television) series$|\\bminiseries$")
        private val MOVIE_LABEL = Regex("\\bfilm$")

        /** Null when the text is not such a list. */
        fun parse(json: String): WikipediaReaders? {
            val articles = runCatching {
                JsonParser.parseString(json).asJsonObject
                    .getAsJsonArray("items")[0].asJsonObject
                    .getAsJsonArray("articles")
                    .map { it.asJsonObject }
                    .filter { it["project"].asString == "en.wikipedia" }
                    .map { it["article"].asString.replace('_', ' ') to it["views_ceil"].asDouble }
            }.getOrNull()
            if (articles.isNullOrEmpty()) return null

            val pages = mutableMapOf<String, MutableList<Page>>()
            articles.forEach { (article, readers) ->
                val title = article.replace(SEASON, "")
                val label = LABEL.find(title)?.groupValues?.get(1)
                val kind = when {
                    label == null -> if (title == article) Kind.UNKNOWN else Kind.SHOW
                    SHOW_LABEL.containsMatchIn(label) -> Kind.SHOW
                    MOVIE_LABEL.containsMatchIn(label) -> Kind.MOVIE
                    // A person, a place, a song.
                    else -> return@forEach
                }
                val year = label?.let { YEAR.find(it) }?.value?.toInt()
                pages.getOrPut(titleKey(title.replace(LABEL, ""))) { mutableListOf() } += Page(kind, year, readers)
            }
            return WikipediaReaders(pages)
        }
    }
}

/** Wikimedia's public list of the pages that are read most in the US on a day. */
@Singleton
class WikipediaReadersSource @Inject constructor(
    private val client: OkHttpClient
) {
    /** Null when the list cannot be read; the ranking then does without it. */
    internal suspend fun load(): WikipediaReaders? = withContext(Dispatchers.IO) {
        try {
            val today = LocalDate.now(ZoneOffset.UTC)
            // A day's list comes out some hours after it ends, now and then a day later.
            (1L..3L).firstNotNullOfOrNull { daysAgo -> read(today.minusDays(daysAgo)) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("WikipediaReaders", "Could not read Wikipedia's most read pages", error)
            null
        }
    }

    private fun read(day: LocalDate): WikipediaReaders? {
        val request = Request.Builder()
            .url(URL + day.format(DateTimeFormatter.ofPattern("yyyy/MM/dd")))
            // Wikimedia refuses clients that do not say what they are.
            .header("User-Agent", "TopTenRows/1.0 (Android TV app; a few requests a day)")
            .build()
        return client.newCall(request).execute().use { response ->
            if (response.isSuccessful) WikipediaReaders.parse(response.body.string()) else null
        }
    }

    private companion object {
        const val URL = "https://wikimedia.org/api/rest_v1/metrics/pageviews/top-per-country/US/all-access/"
    }
}
