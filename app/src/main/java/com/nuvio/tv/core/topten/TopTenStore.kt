package com.nuvio.tv.core.topten

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.domain.model.MetaPreview
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

internal data class StoredTopTen(
    /** The lists it was made from; another set of lists needs a new result. */
    val signature: String,
    val storedAtMs: Long,
    val lists: CombinedTopTen
)

/** Keeps the last combined Top 10 of each profile, so Home can show it at once when it opens. */
@Singleton
class TopTenStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val gson = Gson()

    internal suspend fun read(profileId: Int): StoredTopTen? = withContext(Dispatchers.IO) {
        try {
            val file = file(profileId)
            if (!file.exists()) return@withContext null
            val json = JsonParser.parseString(file.readText()).asJsonObject
            // Written by another version of the app, whose titles may have other fields.
            if (json["version"].asInt != BuildConfig.VERSION_CODE) return@withContext null
            StoredTopTen(
                signature = json["signature"].asString,
                storedAtMs = json["storedAtMs"].asLong,
                lists = CombinedTopTen(shows = json.items("shows"), movies = json.items("movies"))
            )
        } catch (error: Exception) {
            Log.w(TAG, "Could not read the combined Top 10", error)
            null
        }
    }

    internal suspend fun write(profileId: Int, value: StoredTopTen) = withContext(Dispatchers.IO) {
        try {
            val json = JsonObject().apply {
                addProperty("version", BuildConfig.VERSION_CODE)
                addProperty("signature", value.signature)
                addProperty("storedAtMs", value.storedAtMs)
                add("shows", value.lists.shows.toJson())
                add("movies", value.lists.movies.toJson())
            }
            file(profileId).replaceWith(json.toString())
        } catch (error: Exception) {
            Log.w(TAG, "Could not save the combined Top 10", error)
        }
        Unit
    }

    /** The show scores of the last days, made from the lists in [signature]. */
    internal suspend fun readHistory(profileId: Int, signature: String): Map<LocalDate, Map<String, Double>> =
        withContext(Dispatchers.IO) {
            try {
                val file = historyFile(profileId)
                if (!file.exists()) return@withContext emptyMap()
                val json = JsonParser.parseString(file.readText()).asJsonObject
                if (json["signature"].asString != signature) return@withContext emptyMap()
                json.getAsJsonObject("days").entrySet().associate { (date, scores) ->
                    LocalDate.parse(date) to
                        scores.asJsonObject.entrySet().associate { (title, score) -> title to score.asDouble }
                }
            } catch (error: Exception) {
                Log.w(TAG, "Could not read the Top 10 of earlier days", error)
                emptyMap()
            }
        }

    internal suspend fun writeHistory(
        profileId: Int,
        signature: String,
        days: Map<LocalDate, Map<String, Double>>
    ) = withContext(Dispatchers.IO) {
        try {
            val json = JsonObject().apply {
                addProperty("signature", signature)
                add("days", gson.toJsonTree(days.mapKeys { (date, _) -> date.toString() }))
            }
            historyFile(profileId).replaceWith(json.toString())
        } catch (error: Exception) {
            Log.w(TAG, "Could not save the Top 10 of earlier days", error)
        }
        Unit
    }

    private fun File.replaceWith(text: String) {
        val temporary = File("$path.tmp")
        temporary.writeText(text)
        if (!temporary.renameTo(this)) temporary.delete()
    }

    private fun historyFile(profileId: Int) = File(context.filesDir, "combined_top_ten_history_$profileId.json")

    private fun file(profileId: Int) = File(context.filesDir, "combined_top_ten_$profileId.json")

    private fun List<MetaPreview>.toJson() = JsonArray().also { array ->
        forEach { array.add(gson.toJsonTree(it, MetaPreview::class.java)) }
    }

    private fun JsonObject.items(name: String): List<MetaPreview> =
        getAsJsonArray(name).map { gson.fromJson(it, MetaPreview::class.java) }

    private companion object {
        const val TAG = "TopTenStore"
    }
}
