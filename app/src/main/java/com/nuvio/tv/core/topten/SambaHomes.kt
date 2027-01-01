package com.nuvio.tv.core.topten

import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.nuvio.tv.domain.model.MetaPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * How many US homes streamed each show over the last seven days, as Samba TV measures it on TVs.
 *
 * These are people instead of places in a list or minutes, and no more than a day or two old, so the
 * shows in it lead the row, the one with the most homes first. It has only about ten that stream, those
 * with the most minutes on all of TV, so every other show follows by the other sources.
 */
internal class SambaHomes private constructor(private val homes: Map<String, Double>) {

    /** Streaming homes for each of [shows] that is listed, by [MetaPreview.id]. */
    fun of(shows: List<MetaPreview>): Map<String, Double> {
        val exact = shows.mapNotNull { show -> titleKey(show.name).takeIf { it in homes } }.toSet()
        return shows.mapNotNull { show ->
            val title = titleKey(show.name)
            val count = homes[title] ?: homes.entries
                // Only a longer title there, such as one with the name of its book series in front. A longer one
                // here is another show more often than not, such as a spin-off.
                .filter { (other, _) -> other !in exact && title.contains(' ') }
                .firstOrNull { (other, _) -> other.startsWith("$title ") || other.endsWith(" $title") }
                ?.value
            count?.let { show.id to it }
        }.toMap()
    }

    companion object {
        private const val MAX_AGE_DAYS = 5L

        /** Below this a show is mostly watched on ordinary channels, and its homes say little about streaming. */
        private const val MIN_STREAMED_SHARE = 0.7
        private val NOT_SHOWS = setOf("sports", "news")

        /** Null when the text is not such a list, holds nothing useful or ends too long ago. */
        fun parse(json: String, today: LocalDate): SambaHomes? = runCatching {
            val file = JsonParser.parseString(json).asJsonObject
            val age = ChronoUnit.DAYS.between(LocalDate.parse(file["period_end"].asString), today)
            if (age !in 0..MAX_AGE_DAYS) return null
            val homes = mutableMapOf<String, Double>()
            file.getAsJsonArray("data").map { it.asJsonObject }.forEach { show ->
                val total = show.number("total_watch_time_s")
                val share = if (total > 0) show.number("streaming_watch_time_s") / total else 0.0
                val count = show.number("households_reached") * share
                val isLive = show.text("content_kind").startsWith("live")
                if (count > 0 && share >= MIN_STREAMED_SHARE && !isLive && show.text("ai_category") !in NOT_SHOWS) {
                    homes.merge(titleKey(show.text("title")), count, ::maxOf)
                }
            }
            homes.remove("")
            homes.takeIf { it.isNotEmpty() }?.let(::SambaHomes)
        }.getOrNull()

        private fun JsonObject.number(name: String): Double =
            this[name]?.takeUnless { it.isJsonNull }?.asDouble ?: 0.0

        private fun JsonObject.text(name: String): String =
            this[name]?.takeUnless { it.isJsonNull }?.asString.orEmpty()
    }
}

/**
 * The list behind the chart on samba.tv, renewed every day. Nobody promises that it stays there: without
 * it the row goes by the weekly [SambaChart] and the other sources.
 */
@Singleton
class SambaHomesSource @Inject constructor(
    private val client: OkHttpClient
) {
    internal suspend fun load(): SambaHomes? = withContext(Dispatchers.IO) {
        try {
            client.newCall(Request.Builder().url(URL).build()).execute().use { response ->
                if (response.isSuccessful) SambaHomes.parse(response.body.string(), LocalDate.now()) else null
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("SambaHomes", "Could not read Samba TV's list", error)
            null
        }
    }

    private companion object {
        const val URL = "https://cdn.landing.samba.com/prod/samba-com/tvshows-US-latest.json"
    }
}
