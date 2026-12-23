package com.nuvio.tv.core.topten

import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.isSeriesLikeType
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.pow
import kotlin.math.sqrt

/** One service's Top 10 as its catalog lists it, best first. */
internal data class ServiceChart(
    val service: StreamingServiceSize,
    val items: List<MetaPreview>
)

internal data class CombinedTopTen(
    val shows: List<MetaPreview>,
    val movies: List<MetaPreview>
)

/** Merges the Top 10 lists of several streaming services into one for shows and one for movies. */
internal object TopTenRanking {
    private const val LIST_SIZE = 10
    private const val NETFLIX = "netflix"
    private const val VIEWS_SHARE = 0.5

    /** How much each day further back counts for shows, compared with the day after it. */
    private const val HISTORY_FADE = 0.7
    const val HISTORY_DAYS = 7L

    /** Only this much of a bundled service's second list counts: its viewers are mostly the same. */
    private const val BUNDLED_REPEAT_FACTOR = 0.5

    private val TOP_TEN = Regex("\\btop 10\\b")
    private val NOT_LETTERS_OR_DIGITS = Regex("[^\\p{L}\\p{N}]+")

    /** Words that may stand beside the service's name. Any other word means a special list. */
    private val PLAIN_CHART_WORDS = setOf(
        "movie", "movies", "film", "films", "series", "show", "shows", "tv", "and",
        "us", "usa", "united", "states", "overall", "daily", "today", "in", "the", "on"
    )

    /**
     * The service whose general Top 10 a catalog called [catalogName] holds. Null for anything else:
     * other catalogs, special lists such as a kids Top 10, and services without a known size, such
     * as rental stores.
     */
    fun serviceFor(
        catalogName: String,
        services: List<StreamingServiceSize> = StreamingServiceSizes.all
    ): StreamingServiceSize? {
        val name = catalogName.lowercase(Locale.ROOT)
            .replace("+", " plus ")
            .replace(NOT_LETTERS_OR_DIGITS, " ")
            .trim()
        if (!TOP_TEN.containsMatchIn(name)) return null
        val rest = " " + name.replace(TOP_TEN, " ").replace(NOT_LETTERS_OR_DIGITS, " ").trim() + " "
        return services
            .flatMap { service -> service.names.map { it to service } }
            .sortedByDescending { (serviceName, _) -> serviceName.length }
            .firstOrNull { (serviceName, _) ->
                " $serviceName " in rest &&
                    rest.replaceFirst(" $serviceName ", " ")
                        .split(' ')
                        .all { it.isEmpty() || it in PLAIN_CHART_WORDS }
            }
            ?.second
    }

    /**
     * How much a service's list counts, from 0 to 1: the average of its subscribers and its viewing,
     * each compared with the largest service. Subscribers alone would put services that many
     * households have but watch little on a level with the ones people actually watch.
     */
    fun weight(
        service: StreamingServiceSize,
        services: List<StreamingServiceSize> = StreamingServiceSizes.all
    ): Double {
        val mostSubscribers = services.maxOf { it.subscribersMillions ?: 0.0 }
        val mostViewing = services.maxOf { it.viewingSharePercent ?: 0.0 }
        val subscribers = if (mostSubscribers > 0) (service.subscribersMillions ?: 0.0) / mostSubscribers else 0.0
        val viewing = if (mostViewing > 0) (service.viewingSharePercent ?: 0.0) / mostViewing else 0.0
        return (subscribers + viewing) / 2
    }

    /**
     * What a place in a list is worth. In Nielsen's weekly lists the title in fifth place gets
     * about half the viewing of the first one, which is what this curve gives.
     */
    fun rankValue(rank: Int): Double = 1 / sqrt(rank.toDouble())

    /**
     * @param history the [showScores] of earlier days. Shows are ranked by the last week, with today
     * counting most, which evens out one-day spikes. Movies rise and fall too fast for that: with
     * it their order came out worse, so they are ranked by today alone.
     */
    fun combine(
        charts: List<ServiceChart>,
        netflixViews: NetflixViews? = null,
        nielsen: NielsenLists? = null,
        history: Map<LocalDate, Map<String, Double>> = emptyMap(),
        today: LocalDate = LocalDate.now(),
        services: List<StreamingServiceSize> = StreamingServiceSizes.all
    ): CombinedTopTen {
        val scored = score(charts, netflixViews, nielsen, services)
        val earlier = history.mapNotNull { (date, scores) ->
            val age = ChronoUnit.DAYS.between(date, today)
            if (age in 1 until HISTORY_DAYS) HISTORY_FADE.pow(age.toDouble()) to scores else null
        }
        val total = 1 + earlier.sumOf { (share, _) -> share }
        val shows = scored.filter { it.isShow }.map { title ->
            val overDays = earlier.sumOf { (share, scores) -> share * (scores[title.identity] ?: 0.0) }
            val average = (title.score + overDays) / total
            title.copy(score = nielsen?.adjust(title.item, average) ?: average)
        }
        val movies = scored.filter { it.item.apiType.equals("movie", ignoreCase = true) }
        return CombinedTopTen(shows = shows.best(), movies = movies.best())
    }

    /** One day's scores of all listed shows, to pass to [combine] as history on later days. */
    fun showScores(
        charts: List<ServiceChart>,
        netflixViews: NetflixViews? = null,
        nielsen: NielsenLists? = null,
        services: List<StreamingServiceSize> = StreamingServiceSizes.all
    ): Map<String, Double> =
        score(charts, netflixViews, nielsen, services).filter { it.isShow }.associate { it.identity to it.score }

    private data class ScoredTitle(val item: MetaPreview, val identity: String, val score: Double) {
        val isShow get() = isSeriesLikeType(item.apiType)
    }

    private fun List<ScoredTitle>.best(): List<MetaPreview> =
        sortedByDescending { it.score }.take(LIST_SIZE).map { it.item }

    private fun score(
        charts: List<ServiceChart>,
        netflixViews: NetflixViews?,
        nielsen: NielsenLists?,
        services: List<StreamingServiceSize>
    ): List<ScoredTitle> {
        class Entry(val item: MetaPreview) {
            val pointsByService = linkedMapOf<StreamingServiceSize, Double>()
        }

        val entries = linkedMapOf<String, Entry>()
        // The biggest service first, so that equal scores and artwork always resolve the same way.
        charts.sortedByDescending { weight(it.service, services) }.forEach { chart ->
            val weight = weight(chart.service, services)
            val items = chart.items.distinctBy { it.identity() }.take(LIST_SIZE)
            val audiences = audiences(items, netflixViews.takeIf { chart.service.id == NETFLIX })
            items.forEachIndexed { index, item ->
                val entry = entries.getOrPut(item.identity()) { Entry(item) }
                val kind = if (isSeriesLikeType(item.apiType)) NielsenLists.Kind.SHOWS else NielsenLists.Kind.MOVIES
                val factor = nielsen?.serviceFactor(chart.service, weight, kind) ?: 1.0
                // A service can list a title twice, in a mixed list and in its own type's list.
                entry.pointsByService.merge(chart.service, weight * factor * audiences[index], ::maxOf)
            }
        }
        return entries.map { (identity, entry) -> ScoredTitle(entry.item, identity, score(entry.pointsByService)) }
    }

    /**
     * How big the audience of each title in one service's list is, 1 for a usual number one.
     *
     * A number one can be an ordinary hit or a huge one. Netflix publishes its views, so there the
     * views count for half. They are worldwide and up to a week old, so the daily US rank is the
     * other half, and it always keeps the order. No other service publishes such numbers. Popularity on
     * Trakt and TMDB is no stand-in: against Nielsen's minutes for shows it was no better than chance.
     */
    private fun audiences(items: List<MetaPreview>, views: NetflixViews?): List<Double> {
        val sizes = items.mapIndexed { index, item ->
            val byRank = rankValue(index + 1)
            val byViews = views?.sizeOf(item) ?: return@mapIndexed byRank
            byViews.pow(VIEWS_SHARE) * byRank.pow(1 - VIEWS_SHARE)
        }
        return inDescendingOrder(sizes)
    }

    /**
     * The closest sizes that never rise from one place to the next: neighbours in the wrong order
     * share their average. One title that is huge abroad then cannot lift the whole list above it.
     */
    private fun inDescendingOrder(sizes: List<Double>): List<Double> {
        val groups = mutableListOf<Pair<Double, Int>>()
        sizes.forEach { size ->
            var average = size
            var count = 1
            while (groups.isNotEmpty() && groups.last().first < average) {
                val (previous, previousCount) = groups.removeAt(groups.lastIndex)
                average = (average * count + previous * previousCount) / (count + previousCount)
                count += previousCount
            }
            groups += average to count
        }
        return groups.flatMap { (average, count) -> List(count) { average } }
    }

    private fun score(pointsByService: Map<StreamingServiceSize, Double>): Double =
        pointsByService.entries
            .groupBy { (service, _) -> service.bundle ?: service.id }
            .values
            .sumOf { group ->
                val best = group.maxOf { it.value }
                best + (group.sumOf { it.value } - best) * BUNDLED_REPEAT_FACTOR
            }

    private fun MetaPreview.identity(): String {
        val kind = if (isSeriesLikeType(apiType)) "series" else apiType.lowercase(Locale.ROOT)
        return "$kind:${imdbId?.takeIf { it.isNotBlank() } ?: id}"
    }
}
