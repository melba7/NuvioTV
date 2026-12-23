package com.nuvio.tv.core.topten

import android.util.Log
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.isSeriesLikeType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/** How many views each title had in the newest week that Netflix has published, in millions. */
internal class NetflixViews(
    private val shows: Map<String, Double>,
    private val movies: Map<String, Double>
) {
    /**
     * How big a title is next to a usual number one: 1 for the same number of views, 2 for twice as
     * many. Null when it is not in Netflix's lists, as with one that came out after that week.
     */
    fun sizeOf(item: MetaPreview): Double? {
        val isShow = isSeriesLikeType(item.apiType)
        val views = findTitle(if (isShow) shows else movies, titleKey(item.name)) ?: return null
        return views / if (isShow) USUAL_NUMBER_ONE_SHOW else USUAL_NUMBER_ONE_MOVIE
    }

    companion object {
        /**
         * The median weekly views of the number one of Netflix's English lists, in millions, over
         * the 52 weeks to 2026-12-20. Reviewed together with [StreamingServiceSizes].
         */
        private const val USUAL_NUMBER_ONE_SHOW = 12.75
        private const val USUAL_NUMBER_ONE_MOVIE = 22.8

        private const val OLDEST_USABLE_DAYS = 21L

        /** Reads only the newest week, which Netflix puts first, and leaves the other lines unread. */
        fun parse(lines: Sequence<String>, today: LocalDate): NetflixViews? {
            val iterator = lines.iterator()
            if (!iterator.hasNext()) return null
            val header = iterator.next().trim().split('\t')
            val week = header.indexOf("week")
            val category = header.indexOf("category")
            val title = header.indexOf("show_title")
            val views = header.indexOf("weekly_views")
            if (minOf(week, category, title, views) < 0) return null

            val shows = mutableMapOf<String, Double>()
            val movies = mutableMapOf<String, Double>()
            var newestWeek: String? = null
            while (iterator.hasNext()) {
                val cells = iterator.next().split('\t')
                if (cells.size < header.size) continue
                if (newestWeek == null) {
                    newestWeek = cells[week]
                    val date = runCatching { LocalDate.parse(cells[week]) }.getOrNull() ?: return null
                    if (date.isBefore(today.minusDays(OLDEST_USABLE_DAYS))) return null
                }
                if (cells[week] != newestWeek) break
                val millions = (cells[views].toDoubleOrNull() ?: continue) / 1_000_000
                val target = if (cells[category].startsWith("TV")) shows else movies
                // Each season has a line of its own.
                target.merge(titleKey(cells[title]), millions, Double::plus)
            }
            return NetflixViews(shows, movies).takeIf { shows.isNotEmpty() && movies.isNotEmpty() }
        }
    }
}

/** Netflix's public weekly Top 10 file: netflix.com/tudum/top10. */
@Singleton
class NetflixViewsSource @Inject constructor(
    private val client: OkHttpClient
) {
    /** Null when the file cannot be read; the lists are then merged by rank alone. */
    internal suspend fun load(): NetflixViews? = withContext(Dispatchers.IO) {
        try {
            client.newCall(Request.Builder().url(URL).build()).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                NetflixViews.parse(response.body.charStream().buffered().lineSequence(), LocalDate.now())
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("NetflixViews", "Could not read Netflix's weekly views", error)
            null
        }
    }

    private companion object {
        const val URL = "https://www.netflix.com/tudum/top10/data/all-weeks-global.tsv"
    }
}
