package com.nuvio.tv.core.topten

import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.isSeriesLikeType
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.pow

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
    const val LIST_SIZE = 10
    private const val NETFLIX = "netflix"
    private const val VIEWS_SHARE = 0.5
    private const val SHOW_RANK_FALL = 0.7
    private const val MOVIE_RANK_FALL = 0.5

    /** How much each day further back counts for shows, compared with the day after it. */
    private const val HISTORY_FADE = 0.85
    private const val HISTORY_DAYS = 7L

    /** How long to keep the scores of earlier days: back to the newest week that Nielsen has out. */
    const val KEEP_DAYS = 35L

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
     * What a place in a list is worth, 1 for the first. Shows fall off faster than movies: that
     * matched Nielsen's minutes best over fifteen weeks of 2026.
     */
    fun rankValue(rank: Int, isShow: Boolean): Double =
        rank.toDouble().pow(if (isShow) -SHOW_RANK_FALL else -MOVIE_RANK_FALL)

    /**
     * @param history the [showScores] of earlier days. Shows are ranked by the last week, with today
     * counting most, which evens out one-day spikes. Movies rise and fall too fast for that: with
     * it their order came out worse, so they are ranked by today alone.
     * @param showLimit how many shows to return; more than ten when some are to be left out later.
     * @param readers how much each title is read about today, a small correction on top of the rest.
     * @param details the episodes of the shows by [MetaPreview.id]; a show without them is not corrected.
     * @param sambaHomes how many homes streamed a show; those shows come first. The weekly chart stands in for it.
     */
    fun combine(
        charts: List<ServiceChart>,
        netflixViews: NetflixViews? = null,
        nielsen: NielsenLists? = null,
        history: Map<LocalDate, Map<String, Double>> = emptyMap(),
        today: LocalDate = LocalDate.now(),
        services: List<StreamingServiceSize> = StreamingServiceSizes.all,
        showLimit: Int = LIST_SIZE,
        readers: WikipediaReaders? = null,
        details: Map<String, ShowDetails> = emptyMap(),
        sambaHomes: SambaHomes? = null
    ): CombinedTopTen {
        val scored = score(charts, netflixViews, nielsen, services)
        val earlier = history.mapNotNull { (date, scores) ->
            val age = ChronoUnit.DAYS.between(date, today)
            if (age in 1 until HISTORY_DAYS) HISTORY_FADE.pow(age.toDouble()) to scores else null
        }
        val total = 1 + earlier.sumOf { (share, _) -> share }
        val listedShows = scored.filter { it.isShow }
        val homes = sambaHomes?.of(listedShows.map { it.item }).orEmpty()
        val shows = listedShows.map { title ->
            val overDays = earlier.sumOf { (share, scores) -> share * (scores[title.identity] ?: 0.0) }
            val average = (title.score + overDays) / total
            val ownDays = history.mapNotNull { (date, scores) -> scores[title.identity]?.let { date to it } }.toMap()
            val score = (nielsen?.adjust(title.item, average, title.score, ownDays) ?: average) *
                (readers?.factor(title.item) ?: 1.0) *
                (details[title.item.id]?.hoursFactor(today) ?: 1.0)
            val recalled = nielsen?.recall(title.item, score) ?: score
            // Without Nielsen's lists nobody knows who is missing from them.
            val listed = nielsen?.lists(title.item) ?: true
            title.copy(
                score = recalled *
                    (details[title.item.id]?.kindFactor(today, listed) ?: 1.0) *
                    (nielsen?.samba?.takeIf { sambaHomes == null }?.factor(title.item) ?: 1.0)
            )
        }
        val movies = scored.filter { it.item.apiType.equals("movie", ignoreCase = true) }
            .map { it.corrected(readers) }
        return CombinedTopTen(
            shows = shows.sortedWith(compareByDescending<ScoredTitle> { homes[it.item.id] ?: 0.0 }.thenByDescending { it.score })
                .take(showLimit)
                .map { it.item },
            movies = movies.best()
        )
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

    private fun ScoredTitle.corrected(readers: WikipediaReaders?): ScoredTitle =
        if (readers == null) this else copy(score = score * readers.factor(item))

    private fun List<ScoredTitle>.best(): List<MetaPreview> =
        sortedByDescending { it.score }.take(LIST_SIZE).map { it.item }

    private fun score(
        charts: List<ServiceChart>,
        netflixViews: NetflixViews?,
        nielsen: NielsenLists?,
        services: List<StreamingServiceSize>
    ): List<ScoredTitle> {
        val entries = linkedMapOf<String, ScoredTitle>()
        // The biggest service first, so that equal scores and artwork always resolve the same way.
        charts.sortedByDescending { weight(it.service, services) }.forEach { chart ->
            val size = weight(chart.service, services)
            val items = chart.items.distinctBy { it.identity() }.take(LIST_SIZE)
            val audiences = audiences(items, netflixViews.takeIf { chart.service.id == NETFLIX })
            items.forEachIndexed { index, item ->
                val isShow = isSeriesLikeType(item.apiType)
                val kind = if (isShow) NielsenLists.Kind.SHOWS else NielsenLists.Kind.MOVIES
                val weight = if (isShow) size * chart.service.showFactor else size
                val factor = (nielsen?.serviceFactor(chart.service, weight, kind) ?: 1.0) *
                    (if (isShow) 1.0 else chart.service.movieFactor)
                val title = ScoredTitle(item, item.identity(), weight * factor * audiences[index])
                // Only a title's strongest list counts. Adding them up favoured titles for being on
                // several services, whose viewers are often the same people.
                val best = entries[title.identity]
                if (best == null) {
                    entries[title.identity] = title
                } else if (title.score > best.score) {
                    entries[title.identity] = best.copy(score = title.score)
                }
            }
        }
        return entries.values.toList()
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
            val byRank = rankValue(index + 1, isSeriesLikeType(item.apiType))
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

    private fun MetaPreview.identity(): String {
        val kind = if (isSeriesLikeType(apiType)) "series" else apiType.lowercase(Locale.ROOT)
        return "$kind:${imdbId?.takeIf { it.isNotBlank() } ?: id}"
    }
}
