package com.nuvio.tv.core.topten

import android.content.Context
import android.util.Log
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.nuvio.tv.domain.model.MetaPreview
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.Reader
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.pow

/**
 * What a show database knows about a show's episodes.
 *
 * A Top 10 counts viewers or views, Nielsen counts minutes: of two shows with as many viewers the
 * one with more to watch gets more of them. Checked against Nielsen's lists of sixteen weeks of 2026,
 * the three corrections in [factor] brought more of its biggest shows into the row.
 *
 * @property episodes how many regular episodes came or will come out on each day (epoch day).
 * @property secondSeason the day on which the second season began, null without one.
 * @property weeklyKind a talk show, sport, reality show or the like, of which hardly anyone watches
 * old episodes.
 */
internal data class ShowDetails(
    val episodes: Map<Long, Int>,
    val episodeMinutes: Int,
    val secondSeason: Long?,
    val weeklyKind: Boolean,
    val documentary: Boolean,
    /** False when the database has no such show: mostly a one-off special that a chart calls a show. */
    val isKnown: Boolean = true
) {
    /** What to multiply the show's score by, 1 for a first season of [USUAL_HOURS] hours. */
    fun factor(today: LocalDate): Double {
        val day = today.toEpochDay()
        val hours = if (isKnown) hoursToWatch(day) else USUAL_HOURS
        var factor = (hours.coerceIn(MIN_HOURS, MAX_HOURS) / USUAL_HOURS).pow(HOURS_SHARE)
        if (!isKnown || documentary && !weeklyKind) factor *= ONE_OFF_FACTOR
        if (secondSeason != null && secondSeason <= day) factor *= RETURNING_FACTOR
        return factor
    }

    private fun hoursToWatch(today: Long): Double {
        val from = if (weeklyKind) today - DAYS_OF_WEEKLY_KIND else Long.MIN_VALUE
        val count = episodes.entries.sumOf { (day, count) -> if (day in from..today) count else 0 }
        return count * episodeMinutes / 60.0
    }

    companion object {
        private const val USUAL_HOURS = 12.0
        private const val MIN_HOURS = 3.0
        private const val MAX_HOURS = 200.0
        private const val HOURS_SHARE = 0.2
        private const val ONE_OFF_FACTOR = 0.7
        private const val RETURNING_FACTOR = 1.2
        private const val DAYS_OF_WEEKLY_KIND = 365L
        private const val USUAL_EPISODE_MINUTES = 45

        /** Some entries give the length of a whole season here. */
        private const val MAX_EPISODE_MINUTES = 100

        private val WEEKLY_KINDS =
            setOf("reality-tv", "reality", "talk-show", "news", "game-show", "soap", "sport", "music")
        private val MINUTES = Regex("^\\d+")

        val UNKNOWN = ShowDetails(emptyMap(), USUAL_EPISODE_MINUTES, null, weeklyKind = false, documentary = false, isKnown = false)

        /**
         * Reads the answer of a Stremio meta add-on. Piece by piece, as long-running shows have
         * thousands of episodes with a text each.
         */
        fun parse(json: Reader): ShowDetails {
            val reader = JsonReader(json)
            var details = UNKNOWN
            reader.fields { name -> if (name == "meta" && reader.peek() == JsonToken.BEGIN_OBJECT) details = reader.show() else reader.skipValue() }
            return details
        }

        private fun JsonReader.show(): ShowDetails {
            val episodes = mutableMapOf<Long, Int>()
            val genres = mutableSetOf<String>()
            var minutes = 0
            var secondSeason: Long? = null
            var isKnown = false
            fields { name ->
                when {
                    name == "id" -> isKnown = text() != null
                    name == "runtime" -> minutes = text()?.let { MINUTES.find(it) }?.value?.toIntOrNull() ?: 0
                    name == "genres" && peek() == JsonToken.BEGIN_ARRAY ->
                        items { text()?.let { genres += it.lowercase(java.util.Locale.ROOT) } }
                    name == "videos" && peek() == JsonToken.BEGIN_ARRAY -> items {
                        val (season, day) = episode() ?: return@items
                        if (season > 0) {
                            episodes.merge(day, 1, Int::plus)
                            if (season > 1) secondSeason = minOf(day, secondSeason ?: day)
                        }
                    }
                    else -> skipValue()
                }
            }
            return ShowDetails(
                episodes = episodes,
                episodeMinutes = if (minutes < 5) USUAL_EPISODE_MINUTES else minOf(minutes, MAX_EPISODE_MINUTES),
                secondSeason = secondSeason,
                weeklyKind = genres.any { it in WEEKLY_KINDS },
                documentary = "documentary" in genres,
                isKnown = isKnown
            )
        }

        /** The season and the day of an episode, null when one of them is missing. */
        private fun JsonReader.episode(): Pair<Int, Long>? {
            if (peek() != JsonToken.BEGIN_OBJECT) {
                skipValue()
                return null
            }
            var season: Int? = null
            var day: Long? = null
            fields { name ->
                when (name) {
                    "season" -> season = text()?.toDoubleOrNull()?.toInt()
                    "released" -> day = text()?.take(10)
                        ?.let { runCatching { LocalDate.parse(it).toEpochDay() }.getOrNull() }
                    else -> skipValue()
                }
            }
            return season?.let { a -> day?.let { b -> a to b } }
        }

        private inline fun JsonReader.fields(read: (String) -> Unit) {
            beginObject()
            while (hasNext()) read(nextName())
            endObject()
        }

        private inline fun JsonReader.items(read: () -> Unit) {
            beginArray()
            while (hasNext()) read()
            endArray()
        }

        private fun JsonReader.text(): String? =
            if (peek() == JsonToken.STRING || peek() == JsonToken.NUMBER) {
                nextString()
            } else {
                skipValue()
                null
            }
    }
}

/** Episode lists of the shows in the services' Top 10 lists, from Cinemeta, kept for some days. */
@Singleton
class ShowDetailsSource @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: OkHttpClient
) {
    private class Stored(val readAtMs: Long, val details: ShowDetails)

    /**
     * @param imdbIds the shows to look up.
     * @return what is known by IMDb id. Shows that could not be looked up are missing.
     */
    internal suspend fun load(imdbIds: Collection<String>): Map<String, ShowDetails> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val stored = read()
        val wanted = imdbIds.toSet()
        val old = wanted.filter { id -> stored[id].let { it == null || now - it.readAtMs !in 0 until MAX_AGE_MS } }
        val semaphore = Semaphore(CONCURRENCY)
        val fresh = coroutineScope {
            old.map { id ->
                async {
                    semaphore.withPermit {
                        // One slow answer after the other must not hold the rows back for minutes.
                        if (System.currentTimeMillis() - now > MAX_WAIT_MS) null else fetch(id)?.let { id to Stored(now, it) }
                    }
                }
            }.awaitAll().filterNotNull().toMap()
        }
        val all = stored.filterValues { now - it.readAtMs in 0 until FORGET_AFTER_MS } + fresh
        if (fresh.isNotEmpty()) write(all)
        all.filterKeys { it in wanted }.mapValues { (_, it) -> it.details }
    }

    private fun fetch(imdbId: String): ShowDetails? =
        try {
            client.newCall(Request.Builder().url("$URL$imdbId.json").build()).execute().use { response ->
                when {
                    response.isSuccessful -> ShowDetails.parse(response.body.charStream())
                    response.code == 404 -> ShowDetails.UNKNOWN
                    else -> null
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "Could not read the episodes of $imdbId", error)
            null
        }

    private fun read(): Map<String, Stored> =
        try {
            if (!file.exists()) {
                emptyMap()
            } else {
                JsonParser.parseString(file.readText()).asJsonObject.entrySet().associate { (id, value) ->
                    val show = value.asJsonObject
                    id to Stored(
                        show["readAtMs"].asLong,
                        ShowDetails(
                            episodes = show.getAsJsonArray("episodes").map { it.asJsonArray }
                                .associate { it[0].asLong to it[1].asInt },
                            episodeMinutes = show["minutes"].asInt,
                            secondSeason = show["secondSeason"]?.asLong,
                            weeklyKind = show["weeklyKind"].asBoolean,
                            documentary = show["documentary"].asBoolean,
                            isKnown = show["known"].asBoolean
                        )
                    )
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Could not read the saved episode lists", error)
            emptyMap()
        }

    private fun write(shows: Map<String, Stored>) {
        try {
            val json = JsonObject()
            shows.forEach { (id, stored) ->
                json.add(id, JsonObject().apply {
                    addProperty("readAtMs", stored.readAtMs)
                    add("episodes", JsonArray().also { days ->
                        stored.details.episodes.forEach { (day, count) ->
                            days.add(JsonArray().apply { add(day); add(count) })
                        }
                    })
                    addProperty("minutes", stored.details.episodeMinutes)
                    stored.details.secondSeason?.let { addProperty("secondSeason", it) }
                    addProperty("weeklyKind", stored.details.weeklyKind)
                    addProperty("documentary", stored.details.documentary)
                    addProperty("known", stored.details.isKnown)
                })
            }
            val temporary = File("${file.path}.tmp")
            temporary.writeText(json.toString())
            if (!temporary.renameTo(file)) temporary.delete()
        } catch (error: Exception) {
            Log.w(TAG, "Could not save the episode lists", error)
        }
    }

    private val file get() = File(context.filesDir, "combined_top_ten_episodes.json")

    private companion object {
        const val TAG = "ShowDetails"
        const val URL = "https://v3-cinemeta.strem.io/meta/series/"
        const val CONCURRENCY = 3
        val MAX_AGE_MS = TimeUnit.DAYS.toMillis(3)
        val FORGET_AFTER_MS = TimeUnit.DAYS.toMillis(30)
        val MAX_WAIT_MS = TimeUnit.SECONDS.toMillis(60)
    }
}

/** The IMDb id that [this] carries itself, if any. */
internal fun MetaPreview.ownImdbId(): String? =
    listOfNotNull(imdbId, id).firstOrNull { IMDB_ID.matches(it) }

private val IMDB_ID = Regex("tt\\d+")
