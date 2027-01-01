package com.nuvio.tv.core.topten

import android.content.Context
import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.nuvio.tv.domain.model.MetaPreview
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The last weeks of Nielsen's US streaming lists: how many minutes were watched, across services.
 *
 * They come out two to three weeks late, so they only inform the ranking and never add a title.
 * Checked against the daily lists and Nielsen's own numbers of fifteen weeks of 2026:
 * - Library shows are watched about as much week after week. Old numbers say a lot about them.
 * - New shows change quickly, so there the numbers count for little and fade within weeks.
 * - A show that was in a daily list during a Nielsen week without making Nielsen's lists has fewer
 *   viewers than its place suggests. Counting that was the largest gain of all.
 * - What a show had months ago still says a little about it when it is back in a daily list.
 * - Movies come and go within days. Old numbers made no difference, so they are not used.
 */
internal class NielsenLists private constructor(
    private val shows: Map<String, Listing>,
    private val earlierShows: Map<String, Listing>,
    private val lowBars: List<LowBar>,
    private val minutesByService: Map<Kind, Map<String, Double>>,
    /** From the same file, as both are updated there every week. */
    val samba: SambaChart?
) {
    enum class Kind { SHOWS, MOVIES }

    /** @property size next to a usual number one among new shows, which is 1. */
    private class Listing(val size: Double, val share: Double)

    /** What to assume of a show that was in a daily list from [from] to [to] but not in Nielsen's. */
    private class LowBar(
        val from: LocalDate,
        val to: LocalDate,
        val listing: Listing,
        /** Daily places the file has for that week, for when this device has none of its own. */
        val places: Map<String, List<DailyPlace>>
    )

    private class DailyPlace(val title: String, val service: StreamingServiceSize, val place: Int)

    /**
     * Moves [score] towards what Nielsen measured for a show, less so the older that is.
     *
     * @param earlier the show's own scores on earlier days, to tell whether Nielsen left it out while
     * it was in a daily list. The file has the first places, for days this device has not seen. It no
     * longer counts once the show scores clearly higher [today] than it did then, as with a new season.
     */
    fun adjust(
        show: MetaPreview,
        score: Double,
        today: Double = score,
        earlier: Map<LocalDate, Double> = emptyMap()
    ): Double {
        findTitle(shows, titleKey(show.name), MIN_PARTIAL_WORDS)?.let { return it.pull(score) }
        val missed = lowBars.firstOrNull { bar ->
            val then = earlier.filterKeys { it in bar.from..bar.to }.values.maxOrNull()
                ?: bar.places[titleKey(show.name)]?.maxOfOrNull { scoreOf(it) }
            then != null && today <= then * CLEARLY_HIGHER
        } ?: return score
        return minOf(score, missed.listing.pull(score))
    }

    /** Whether one of the weeks in the file has [show]. */
    fun lists(show: MetaPreview): Boolean = findTitle(shows, titleKey(show.name), MIN_PARTIAL_WORDS) != null

    /** Moves [score] a little towards what Nielsen measured months ago for a show it has not listed lately. */
    fun recall(show: MetaPreview, score: Double): Double {
        if (lists(show)) return score
        return findTitle(earlierShows, titleKey(show.name), MIN_PARTIAL_WORDS)?.pull(score) ?: score
    }

    private fun scoreOf(daily: DailyPlace): Double {
        val weight = TopTenRanking.weight(daily.service) * daily.service.showFactor
        return weight * serviceFactor(daily.service, weight, Kind.SHOWS) * TopTenRanking.rankValue(daily.place, isShow = true)
    }

    private fun Listing.pull(score: Double): Double = score.pow(1 - share) * size.pow(share)

    /**
     * How much stronger or weaker a service is in shows or movies than its size suggests, 1 for no
     * difference. It goes half of the way, which did better than none or all of it.
     */
    fun serviceFactor(service: StreamingServiceSize, weight: Double, kind: Kind): Double {
        if (weight <= 0 || minutesByService.values.none { service.id in it }) return 1.0
        val minutes = minutesByService[kind].orEmpty()
        val largest = minutes[LARGEST_SERVICE] ?: return 1.0
        // Being absent from ten titles is not the same as having no viewers.
        val floor = largest * UNLISTED_SHARE
        val measured = sqrt(((minutes[service.id] ?: 0.0) + floor) / (largest + floor))
        return sqrt((measured / weight).coerceIn(MIN_FACTOR, MAX_FACTOR))
    }

    private class Week(
        val ending: LocalDate,
        val ageDays: Long,
        val originals: List<Entry>,
        val library: List<Entry>,
        val movies: List<Entry>,
        val daily: List<DailyPlace>
    )

    private class Entry(val title: String, val services: List<String>, val minutes: Double)

    companion object {
        private const val LARGEST_SERVICE = "netflix"
        private const val MAX_AGE_DAYS = 70L
        private const val MIN_PARTIAL_WORDS = 3
        private const val UNLISTED_SHARE = 0.02
        private const val MIN_FACTOR = 0.5
        private const val MAX_FACTOR = 1.5

        private const val LIBRARY_SHARE = 0.75
        private const val LIBRARY_HALF_LIFE_DAYS = 56.0
        private const val ORIGINAL_SHARE = 0.5
        private const val ORIGINAL_HALF_LIFE_DAYS = 14.0

        private const val EARLIER_SHARE = 0.5
        private const val EARLIER_HALF_LIFE_DAYS = 360.0

        /** Next to the last new show that Nielsen lists. */
        private const val UNLISTED_SIZE = 0.15
        private const val UNLISTED_SHOW_SHARE = 0.7
        private const val UNLISTED_HALF_LIFE_DAYS = 28.0
        private const val CLEARLY_HIGHER = 1.5

        /** Null when the text is not such a file or holds no week that is recent enough. */
        fun parse(json: String, today: LocalDate): NielsenLists? {
            val weeks = runCatching {
                JsonParser.parseString(json).asJsonObject.getAsJsonArray("weeks").map { it.asJsonObject.toWeek(today) }
            }
                .getOrNull()
                .orEmpty()
                .filter { it.ageDays in 0..MAX_AGE_DAYS }
                .sortedBy { it.ageDays }
            val usualNumberOne = weeks
                .mapNotNull { week -> week.originals.maxOfOrNull { it.minutes } }
                .sorted()
                .let { it.getOrNull(it.size / 2) }
                ?: return null

            val shows = mutableMapOf<String, Listing>()
            fun add(entries: List<Entry>, share: Double) = entries.forEach { entry ->
                // The newest week comes first and wins.
                shows.getOrPut(titleKey(entry.title)) { Listing(entry.minutes / usualNumberOne, share) }
            }
            weeks.forEach { week ->
                add(week.originals, ORIGINAL_SHARE * 0.5.pow(week.ageDays / ORIGINAL_HALF_LIFE_DAYS))
                add(week.library, LIBRARY_SHARE * 0.5.pow(week.ageDays / LIBRARY_HALF_LIFE_DAYS))
            }
            val lowBars = weeks.mapNotNull { week ->
                val last = week.originals.minOfOrNull { it.minutes } ?: return@mapNotNull null
                LowBar(
                    // Monday to Wednesday: a show that starts later has had little time to be watched.
                    from = week.ending.minusDays(6),
                    to = week.ending.minusDays(4),
                    listing = Listing(
                        size = UNLISTED_SIZE * last / usualNumberOne,
                        share = UNLISTED_SHOW_SHARE * 0.5.pow(week.ageDays / UNLISTED_HALF_LIFE_DAYS)
                    ),
                    places = week.daily.groupBy { titleKey(it.title) }
                )
            }
            return NielsenLists(
                shows,
                earlierShows(json, usualNumberOne, today),
                lowBars,
                mapOf(
                    Kind.SHOWS to minutesByService(weeks.flatMap { it.originals + it.library }),
                    Kind.MOVIES to minutesByService(weeks.flatMap { it.movies })
                ),
                SambaChart.parse(json, today)
            )
        }

        /** The last time Nielsen listed a show before the file's weeks. Older files do not have this. */
        private fun earlierShows(json: String, usualNumberOne: Double, today: LocalDate): Map<String, Listing> =
            runCatching {
                JsonParser.parseString(json).asJsonObject.getAsJsonArray("earlier").map { it.asJsonObject }
                    .associate { entry ->
                        val ageDays = ChronoUnit.DAYS.between(LocalDate.parse(entry["ending"].asString), today)
                        titleKey(entry["title"].asString) to Listing(
                            size = entry["minutes"].asDouble / usualNumberOne,
                            share = EARLIER_SHARE * 0.5.pow(maxOf(ageDays, 0) / EARLIER_HALF_LIFE_DAYS)
                        )
                    }
            }.getOrNull().orEmpty()

        // Read by hand: the release build renames fields, which reading by reflection depends on.
        private fun JsonObject.toWeek(today: LocalDate): Week {
            val ending = LocalDate.parse(this["ending"].asString)
            return Week(
                ending = ending,
                ageDays = ChronoUnit.DAYS.between(ending, today),
                originals = entries("originals"),
                library = entries("library"),
                movies = entries("movies"),
                daily = getAsJsonArray("daily")?.map { it.asJsonObject }.orEmpty().mapNotNull { entry ->
                    val service = StreamingServiceSizes.all.find { it.id == entry["service"].asString }
                    service?.let { DailyPlace(entry["title"].asString, it, entry["place"].asInt) }
                }
            )
        }

        private fun JsonObject.entries(list: String): List<Entry> =
            getAsJsonArray(list).map { it.asJsonObject }.map { entry ->
                Entry(
                    title = entry["title"].asString,
                    services = entry.getAsJsonArray("services").map { it.asString },
                    minutes = entry["minutes"].asDouble
                )
            }.filter { it.minutes > 0 }

        /** Nielsen does not split a title's minutes, so its services get equal parts. */
        private fun minutesByService(entries: List<Entry>): Map<String, Double> {
            val minutes = mutableMapOf<String, Double>()
            entries.forEach { entry ->
                entry.services.forEach { minutes.merge(it, entry.minutes / entry.services.size, Double::plus) }
            }
            return minutes
        }
    }
}

/**
 * Reads the lists from this repository, where they are updated every week without a new release.
 * The copy inside the app is the fallback.
 */
@Singleton
class NielsenListsSource @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: OkHttpClient
) {
    internal suspend fun load(): NielsenLists? = withContext(Dispatchers.IO) {
        val today = LocalDate.now()
        attempt("repository") {
            client.newCall(Request.Builder().url(URL).build()).execute().use { response ->
                if (response.isSuccessful) NielsenLists.parse(response.body.string(), today) else null
            }
        } ?: attempt("app") {
            NielsenLists.parse(context.assets.open(FILE).bufferedReader().use { it.readText() }, today)
        }
    }

    private inline fun attempt(source: String, read: () -> NielsenLists?): NielsenLists? =
        try {
            read()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("NielsenLists", "Could not read Nielsen's lists from the $source", error)
            null
        }

    private companion object {
        const val FILE = "top_ten_nielsen.json"
        const val URL = "https://raw.githubusercontent.com/melba7/NuvioTV/dev/app/src/main/assets/$FILE"
    }
}
