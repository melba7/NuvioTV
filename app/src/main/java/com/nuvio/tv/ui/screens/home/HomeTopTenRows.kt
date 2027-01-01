package com.nuvio.tv.ui.screens.home

import android.util.Log
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.R
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.topten.KidsShows
import com.nuvio.tv.core.topten.ServiceChart
import com.nuvio.tv.core.topten.ShowDetails
import com.nuvio.tv.core.topten.StoredTopTen
import com.nuvio.tv.core.topten.StreamingServiceSize
import com.nuvio.tv.core.topten.TopTenRanking
import com.nuvio.tv.core.topten.ownImdbId
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.catalogRowLegacyKey
import com.nuvio.tv.domain.model.catalogTypeKey
import com.nuvio.tv.domain.model.isSeriesLikeType
import com.nuvio.tv.domain.model.requiredExtraDefaults
import com.nuvio.tv.domain.model.skipStep
import com.nuvio.tv.domain.model.stableKey
import com.nuvio.tv.domain.model.supportsExtra
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.LocalDate

/*
 * "Top 10 Shows" and "Top 10 Movies": the Top 10 lists that Home already has for each streaming
 * service, merged into one row each by TopTenRanking. The rows live in catalogsMap like any other
 * catalog, under the keys below, and always come first in the catalog order.
 */

internal const val TOP_TEN_ADDON_ID = "com.melba7.nuviotv.topten"
private const val TOP_TEN_CATALOG_ID = "combined"
internal val TOP_TEN_SHOWS_KEY = catalogRowLegacyKey(TOP_TEN_ADDON_ID, "series", TOP_TEN_CATALOG_ID)
internal val TOP_TEN_MOVIES_KEY = catalogRowLegacyKey(TOP_TEN_ADDON_ID, "movie", TOP_TEN_CATALOG_ID)
internal val TOP_TEN_KEYS = listOf(TOP_TEN_SHOWS_KEY, TOP_TEN_MOVIES_KEY)

/** The lists change once a night. Checking this often picks the new ones up the same morning. */
private const val TOP_TEN_MAX_AGE_MS = 6 * 60 * 60 * 1000L

/** A row that holds focus is not reshuffled under the user until it is this old. */
private const val TOP_TEN_MAX_AGE_WHILE_FOCUSED_MS = 24 * 60 * 60 * 1000L

/** Lets the rest of Home load first when there is already something to show. */
private const val TOP_TEN_REFRESH_DELAY_MS = 5_000L
private const val TOP_TEN_CONCURRENCY = 3

/** Enough to still fill the row once children's shows are taken out. */
private const val TOP_TEN_SHOW_CANDIDATES = 30

/** Below this share of the total weight a result is shown but not kept, and is tried again. */
private const val TOP_TEN_MIN_COVERAGE = 0.8

internal data class TopTenSource(
    val addon: Addon,
    val catalog: CatalogDescriptor,
    val service: StreamingServiceSize
)

/** The services' Top 10 catalogs among those shown on Home, one for each service and type. */
internal fun findTopTenSources(
    addons: List<Addon>,
    disabledHomeCatalogKeys: Set<String>,
    customCatalogTitles: Map<String, String> = emptyMap()
): List<TopTenSource> =
    collectHomeCatalogsToLoad(addons, disabledHomeCatalogKeys, emptySet()).first
        .mapNotNull { (addon, catalog) ->
            val customTitle = customCatalogTitles[catalogRowLegacyKey(addon.id, catalog.apiType, catalog.id)]
            val service = TopTenRanking.serviceFor(catalog.name)
                ?: customTitle?.let { TopTenRanking.serviceFor(it) }
            service?.let { TopTenSource(addon, catalog, it) }
        }
        .distinctBy { it.service.id to catalogTypeKey(it.catalog.apiType) }

internal fun HomeViewModel.currentTopTenSources(addons: List<Addon>): List<TopTenSource> =
    findTopTenSources(addons, disabledHomeCatalogKeys, customCatalogTitles)

private fun List<TopTenSource>.signature(): String =
    map { "${it.addon.baseUrl}|${it.catalog.apiType}|${it.catalog.id}" }
        .sorted()
        .joinToString("\n")
        .hashCode()
        .toString()

/** Puts the last saved rows in place, before the first catalogs arrive. */
internal suspend fun HomeViewModel.restoreTopTenRows(addons: List<Addon>) {
    val sources = currentTopTenSources(addons)
    if (sources.isEmpty()) return
    val profileId = profileManager.activeProfileId.value
    val stored = topTenStore.read(profileId) ?: return
    if (stored.signature != sources.signature()) return
    if (profileId != profileManager.activeProfileId.value) return
    // No update of its own: the rows go up together with the first catalogs.
    putTopTen(stored, sources, replaceFocused = true)
}

/** Reads the services' lists again when the rows are missing or old, or always with [force]. */
internal fun HomeViewModel.refreshTopTenRows(force: Boolean = false) {
    val sources = currentTopTenSources(addonsCache)
    topTenJob?.cancel()
    if (sources.isEmpty()) return
    val profileId = profileManager.activeProfileId.value
    val signature = sources.signature()

    topTenJob = viewModelScope.launch {
        val stored = topTenStore.read(profileId)?.takeIf { it.signature == signature }
        if (stored != null && !force) {
            val age = System.currentTimeMillis() - stored.storedAtMs
            // An update that was held back while the row had focus goes in here.
            showTopTen(stored, sources, replaceFocused = age > TOP_TEN_MAX_AGE_WHILE_FOCUSED_MS)
            if (age in 0 until TOP_TEN_MAX_AGE_MS) return@launch
            delay(TOP_TEN_REFRESH_DELAY_MS)
        }

        val charts = loadTopTenCharts(sources)
        if (charts.isEmpty() || profileId != profileManager.activeProfileId.value) return@launch
        val netflixViews = netflixViewsSource.load()
        val nielsen = nielsenListsSource.load()
        val readers = wikipediaReadersSource.load()
        val sambaHomes = sambaHomesSource.load()
        val details = loadShowDetails(charts)
        val today = LocalDate.now()
        val history = topTenStore.readHistory(profileId, signature)
        if (profileId != profileManager.activeProfileId.value) return@launch
        val ranked = TopTenRanking.combine(
            charts, netflixViews, nielsen, history, today,
            showLimit = TOP_TEN_SHOW_CANDIDATES, readers = readers, details = details, sambaHomes = sambaHomes
        )
        val lists = ranked.copy(shows = withoutKidsShows(ranked.shows))
        if (profileId != profileManager.activeProfileId.value) return@launch
        val fresh = StoredTopTen(signature, System.currentTimeMillis(), lists)

        val wantedWeight = sources.sumOf { TopTenRanking.weight(it.service) }
        val loadedWeight = charts.sumOf { TopTenRanking.weight(it.service) }
        val complete = loadedWeight >= wantedWeight * TOP_TEN_MIN_COVERAGE
        Log.d(
            HomeViewModel.TAG,
            "Combined Top 10: lists=${charts.size}/${sources.size} complete=$complete " +
                "netflixViews=${netflixViews != null} nielsen=${nielsen != null} readers=${readers != null} details=${details.size} sambaHomes=${sambaHomes != null} earlierDays=${history.size} " +
                "shows=${fresh.lists.shows.size} movies=${fresh.lists.movies.size}"
        )
        if (!complete && stored != null) return@launch
        if (complete) {
            topTenStore.write(profileId, fresh)
            // The last lists of a day stand for that day.
            val days = history.filterKeys { it > today.minusDays(TopTenRanking.KEEP_DAYS) && it < today } +
                (today to TopTenRanking.showScores(charts, netflixViews, nielsen))
            topTenStore.writeHistory(profileId, signature, days)
        }
        val storedAge = stored?.let { System.currentTimeMillis() - it.storedAtMs } ?: Long.MAX_VALUE
        showTopTen(
            fresh,
            sources,
            replaceFocused = force || storedAge > TOP_TEN_MAX_AGE_WHILE_FOCUSED_MS
        )
    }
}

/** The episodes of all listed shows by the id they have in the lists, as far as they can be found. */
private suspend fun HomeViewModel.loadShowDetails(charts: List<ServiceChart>): Map<String, ShowDetails> {
    val imdbIds = charts.flatMap { it.items.take(TopTenRanking.LIST_SIZE) }
        .filter { isSeriesLikeType(it.apiType) }
        .distinctBy { it.id }
        .mapNotNull { show -> imdbIdOf(show)?.let { show.id to it } }
        .toMap()
    val details = showDetailsSource.load(imdbIds.values)
    return imdbIds.mapNotNull { (id, imdbId) -> details[imdbId]?.let { id to it } }.toMap()
}

private suspend fun HomeViewModel.imdbIdOf(show: MetaPreview): String? =
    show.ownImdbId() ?: try {
        tmdbService.ensureTmdbId(show.id, show.apiType)?.toIntOrNull()?.let { tmdbService.tmdbToImdb(it, show.apiType) }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Log.w(HomeViewModel.TAG, "Combined Top 10: no IMDb id for ${show.id}", error)
        null
    }

/** The first ten [shows] that are not made for children, in the same order. */
private suspend fun HomeViewModel.withoutKidsShows(shows: List<MetaPreview>): List<MetaPreview> {
    val kept = mutableListOf<MetaPreview>()
    for (show in shows) {
        if (kept.size == TopTenRanking.LIST_SIZE) break
        if (!isKidsShow(show)) kept += show
    }
    return kept
}

private suspend fun HomeViewModel.isKidsShow(show: MetaPreview): Boolean {
    if (KidsShows.isKnown(show.name) || KidsShows.isKidsShow(show.genres, show.ageRating)) return true
    // Add-ons often leave the age rating out and call a children's cartoon just "Animation".
    val details = try {
        tmdbService.ensureTmdbId(show.id, show.apiType, show.imdbId)
            ?.let { tmdbMetadataService.fetchEnrichment(it, show.type, language = "en") }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Log.w(HomeViewModel.TAG, "Combined Top 10: no details for ${show.id}", error)
        null
    }
    return details != null && KidsShows.isKidsShow(details.genres, details.ageRating)
}

private suspend fun HomeViewModel.loadTopTenCharts(sources: List<TopTenSource>): List<ServiceChart> =
    coroutineScope {
        val semaphore = Semaphore(TOP_TEN_CONCURRENCY)
        sources.map { source ->
            async {
                semaphore.withPermit {
                    val (addon, catalog) = source
                    try {
                        val result = catalogRepository.getCatalog(
                            addonBaseUrl = addon.baseUrl,
                            addonId = addon.id,
                            addonName = addon.displayName,
                            catalogId = catalog.id,
                            catalogName = catalog.name,
                            type = catalog.apiType,
                            skipStep = catalog.skipStep(),
                            extraArgs = catalog.requiredExtraDefaults(),
                            supportsSkip = catalog.supportsExtra("skip")
                        ).first { it !is NetworkResult.Loading }
                        (result as? NetworkResult.Success)?.data?.items
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { ServiceChart(source.service, it) }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Log.w(HomeViewModel.TAG, "Combined Top 10: ${source.service.id} failed", error)
                        null
                    }
                }
            }
        }.awaitAll().filterNotNull()
    }

private fun HomeViewModel.showTopTen(
    topTen: StoredTopTen,
    sources: List<TopTenSource>,
    replaceFocused: Boolean
) {
    if (putTopTen(topTen, sources, replaceFocused)) scheduleUpdateCatalogRows()
}

private fun HomeViewModel.putTopTen(
    topTen: StoredTopTen,
    sources: List<TopTenSource>,
    replaceFocused: Boolean
): Boolean {
    // Titles open through the add-on that listed them, as they do from the services' own rows.
    val addonBaseUrl = sources.first().addon.baseUrl
    val showsChanged = putTopTenRow(
        TOP_TEN_SHOWS_KEY, "series", R.string.home_top_ten_shows, topTen.lists.shows, addonBaseUrl, replaceFocused
    )
    val moviesChanged = putTopTenRow(
        TOP_TEN_MOVIES_KEY, "movie", R.string.home_top_ten_movies, topTen.lists.movies, addonBaseUrl, replaceFocused
    )
    return showsChanged || moviesChanged
}

private fun HomeViewModel.putTopTenRow(
    key: String,
    type: String,
    titleRes: Int,
    items: List<MetaPreview>,
    addonBaseUrl: String,
    replaceFocused: Boolean
): Boolean {
    val current = readCatalogRow(key)
    val row = CatalogRow(
        addonId = TOP_TEN_ADDON_ID,
        addonName = appContext.getString(R.string.home_top_ten_source),
        addonBaseUrl = addonBaseUrl,
        catalogId = TOP_TEN_CATALOG_ID,
        catalogName = appContext.getString(titleRes),
        type = ContentType.fromString(type),
        rawType = type,
        items = items,
        hasMore = false
    )
    if (current != null) {
        // The same titles with the artwork and ratings Home has added since are worth keeping.
        val sameTitles = current.items.map { it.id to it.poster } == items.map { it.id to it.poster }
        if (sameTitles && current.catalogName == row.catalogName) return false
        if (!replaceFocused && liveFocusedRowKey == row.stableKey()) return false
    }
    replaceCatalogRow(key, row)
    onCatalogRowItemsChanged(key)
    return true
}
